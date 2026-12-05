package one.njk.sao.floating

import one.njk.sao.source.*
import one.njk.sao.usage.*

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** A newer request invalidates older work before its next platform publication. */
class ClipboardRequest {
    private val version = AtomicLong()
    fun next() = version.incrementAndGet()
    fun current(expected: Long) = version.get() == expected
}

@Singleton
class ClipboardPublisher @Inject constructor(@ApplicationContext private val context: Context,
    private val dispatchers: FloatingDispatchers,
    private val exports: MediaExportStore = MediaExportStore(context,dispatchers),
    private val usage: UsageRecorder = NoUsageRecorder) {
    private val publications = Mutex()
    /** Hosts that cannot resolve one.njk.sao's FileProvider need a MediaStore URI. */
    private val galleryTargets = setOf(MessagingTarget.WHATSAPP, MessagingTarget.WHATSAPP_BUSINESS,
        MessagingTarget.DISCORD)
    suspend fun shared(media: ExportedMedia, target: MessagingTarget): ExportedMedia =
        withContext(dispatchers.io) {
            if (target !in galleryTargets) return@withContext media
            val uri = gallery(media)
            val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
            for (pkg in target.packages) try {
                if (context.checkUriPermission(uri, -1, context.packageManager.getPackageUid(pkg, 0), read) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED) context.grantUriPermission(pkg, uri, read)
            } catch (_: android.content.pm.PackageManager.NameNotFoundException) { }
            catch (_: SecurityException) { }
            catch (_: IllegalArgumentException) { }
            media.copy(uri = uri)
        }
    private fun gallery(media: ExportedMedia): Uri {
        val video = media.mimeType.startsWith("video/")
        val pictures = if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
        val relative = "$pictures/SAO/"
        val collection = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val resolver = context.contentResolver
        runCatching {
            resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.OWNER_PACKAGE_NAME}=?",
                arrayOf(relative, context.packageName), null)?.use { cursor ->
                while (cursor.moveToNext()) resolver.delete(ContentUris.withAppendedId(collection, cursor.getLong(0)), null, null)
            }
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, media.file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, media.mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: return media.uri
        try {
            resolver.openOutputStream(uri)?.use { output -> media.file.inputStream().use { it.copyTo(output) } }
            values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            return media.uri
        }
        return uri
    }
    suspend fun publish(item: MediaItem, media: ExportedMedia, request: ClipboardRequest, version: Long,
        recordUsage: Boolean = true, surface: UsageSurface = UsageSurface.PICKER): Boolean =
        withContext(dispatchers.clipboard) {
            publications.withLock {
                if (!request.current(version)) return@withLock false
                // Explicit MIME avoids a provider query while composing ClipData on the UI thread.
                val clip = ClipData(ClipDescription(item.title, arrayOf(media.mimeType)), ClipData.Item(media.uri))
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                if(recordUsage) usage.record(mediaUsage(UsageAction.COPY_MEDIA,surface,item,route=UsageRoute.CLIPBOARD))
                withContext(NonCancellable) { exports.clipboard(media.file) }
                request.current(version)
            }
        }
    suspend fun publishFilename(item: MediaItem, request: ClipboardRequest, version: Long, surface: UsageSurface = UsageSurface.PICKER): Boolean =
        withContext(dispatchers.clipboard) {
            publications.withLock {
                val name=item.filename?.takeIf { it.isNotBlank() } ?: return@withLock false
                if(!request.current(version)) return@withLock false
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(
                    ClipData.newPlainText(context.getString(one.njk.sao.R.string.media_filename),name))
                usage.record(mediaUsage(UsageAction.COPY_FILENAME,surface,item,route=UsageRoute.CLIPBOARD))
                withContext(NonCancellable) { exports.clipboard(null) }
                request.current(version)
            }
        }

}
