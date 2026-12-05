package one.njk.sao.floating

import one.njk.sao.source.*

enum class MessagingTarget(val packages: List<String>) {
    WHATSAPP(listOf("com.whatsapp")),
    WHATSAPP_BUSINESS(listOf("com.whatsapp.w4b")),
    TELEGRAM(listOf("org.telegram.messenger", "org.telegram.messenger.web", "nu.gpu.nagram", "nu.gpu.nagramx")),
    DISCORD(listOf("com.discord")),
    INSTAGRAM(listOf("com.instagram.android")),
    OTHER(emptyList());

    val isWhatsapp get() = this == WHATSAPP || this == WHATSAPP_BUSINESS

    companion object {
        fun fromPackage(packageName: String?) = entries.firstOrNull { packageName in it.packages } ?: OTHER
    }
}

enum class ExportRendition { MEDIA, STICKER_PNG, STICKER_WEBP }

data class DeliveryChoice(val rendition: ExportRendition, val mediaFallback: Boolean)

object DeliveryPolicy {
    fun stickerRequirements(target: MessagingTarget, fitTelegramStickers: Boolean) = when {
        target != MessagingTarget.TELEGRAM -> StickerRequirements.WHATSAPP
        fitTelegramStickers -> StickerRequirements.TELEGRAM
        else -> StickerRequirements.TELEGRAM_AT_SOURCE_SIZE
    }
    // Discord's native composer receives image/* URIs, including GIFs, but not video/*.
    // Verified against the unmodified 348.10 composer; see docs/discord-apk-analysis.md.
    fun supportsPaste(item: MediaItem, target: MessagingTarget) = when (target) {
        MessagingTarget.DISCORD -> item.mimeType.startsWith("image/")
        // Instagram exposes keyboard commitContent, which does not establish clipboard
        // support. Its LSPosed photo Paste capability is checked by the native bridge.
        MessagingTarget.INSTAGRAM -> false
        else -> true
    }
    /** Ordinary-media compatibility, independent of the source and sticker preference. */
    fun mediaMime(original: String, target: MessagingTarget, motion: Boolean,
        route: MotionDelivery = MotionDelivery.ORIGINAL): String = when {
        motion && route == MotionDelivery.GIF -> "image/gif"
        // WhatsApp's media composer accepts GIF animation, not animated WebP/APNG/AVIF.
        target.isWhatsapp && motion && original.startsWith("image/") && original != "image/gif" -> "image/gif"
        target.isWhatsapp && original.startsWith("video/") && original != "video/mp4" -> "video/mp4"
        else -> original
    }
    fun clipboard(item: MediaItem, preferStickers: Boolean, target: MessagingTarget): DeliveryChoice {
        val rendition = when {
            !preferStickers || item.hasMotion -> ExportRendition.MEDIA
            target.isWhatsapp -> ExportRendition.STICKER_PNG
            target == MessagingTarget.TELEGRAM -> ExportRendition.STICKER_WEBP
            else -> ExportRendition.MEDIA
        }
        return DeliveryChoice(rendition, preferStickers && rendition == ExportRendition.MEDIA)
    }
}
