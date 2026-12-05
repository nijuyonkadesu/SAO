package one.njk.sao.floating

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Exercises the opt-in root Paste fallback with a real focused editor in another process. */
class RootPasteDeviceTest {
    @Test fun rootPasteInsertsTheStagedMedia() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val test = InstrumentationRegistry.getInstrumentation().context
        val pkg = test.packageName
        val bytes = test.assets.open("floating/happy.png").use { it.readBytes() }
        val uri = insert(app, bytes)
        app.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val clip = ClipData(ClipDescription("SAO media", arrayOf("image/png")), ClipData.Item(uri))
        app.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)

        val state = AtomicReference<Intent?>(null)
        val ready = CountDownLatch(1)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                state.set(intent)
                if (intent.getBooleanExtra("focused", false)) ready.countDown()
            }
        }
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, IntentFilter(PasteHostActivity.STATE), Context.RECEIVER_EXPORTED)
        else app.registerReceiver(receiver, IntentFilter(PasteHostActivity.STATE))
        try {
            app.startActivity(Intent().setComponent(android.content.ComponentName(pkg, PasteHostActivity::class.java.name))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("return_package", app.packageName))
            assertTrue("Editor never focused", ready.await(8, TimeUnit.SECONDS))
            assertTrue(state.get()!!.getBooleanExtra("focused", false))
            assertTrue("Root paste failed", RootPaste.paste(app, pkg))
            val deadline = System.currentTimeMillis() + 10_000
            while ((state.get()?.getIntExtra("pastes", 0) ?: 0) == 0 && System.currentTimeMillis() < deadline) delay(50)
            val result = state.get()!!
            assertEquals(1, result.getIntExtra("pastes", 0))
            assertEquals(bytes.size, result.getIntExtra("bytes", -1))
            assertEquals("image/png", result.getStringExtra("mime"))
        } finally { app.unregisterReceiver(receiver) }
    }

    private fun insert(context: Context, bytes: ByteArray): Uri {
        val values = android.content.ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "root-paste.png")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/SAO/")
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw AssertionError("MediaStore insert failed")
        context.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
        return uri
    }
}
