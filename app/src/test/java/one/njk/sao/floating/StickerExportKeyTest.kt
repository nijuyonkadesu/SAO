package one.njk.sao.floating

import one.njk.sao.source.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class StickerExportKeyTest {
    private val photo = MediaItem("photo", "Photo", "photo.jpg", "image/jpeg", emptyList(), emptyList())
    private val telegramBudgetInPaddedSquare = StickerRequirements(StickerRequirements.TELEGRAM.maxBytes)

    private fun filename(rendition: ExportRendition, requirements: StickerRequirements) =
        MediaExportKey(photo, MediaExportPolicy.Prepared(rendition, requirements)).filename("bin")

    @Test fun stickerFrameIsPartOfTheExportIdentity() {
        assertNotEquals(filename(ExportRendition.STICKER_WEBP, StickerRequirements.TELEGRAM),
            filename(ExportRendition.STICKER_WEBP, telegramBudgetInPaddedSquare))
    }

    @Test fun fittedAndSourceSizedTelegramStickersNeverShareAnExport() {
        assertNotEquals(filename(ExportRendition.STICKER_WEBP, StickerRequirements.TELEGRAM),
            filename(ExportRendition.STICKER_WEBP, StickerRequirements.TELEGRAM_AT_SOURCE_SIZE))
    }

    @Test fun originalMediaCopiesIgnoreTheStickerFrame() {
        assertEquals(filename(ExportRendition.MEDIA, StickerRequirements.TELEGRAM),
            filename(ExportRendition.MEDIA, telegramBudgetInPaddedSquare))
        assertEquals(filename(ExportRendition.MEDIA, StickerRequirements.TELEGRAM),
            filename(ExportRendition.MEDIA, StickerRequirements.TELEGRAM_AT_SOURCE_SIZE))
    }

    @Test fun telegramFitsBelowItsStickerDimensionLimitAndWhatsappKeepsTheSquare() {
        assertEquals(StickerFrame.FitWithin(799), StickerRequirements.TELEGRAM.frame)
        assertEquals(StickerFrame.SourceSize, StickerRequirements.TELEGRAM_AT_SOURCE_SIZE.frame)
        assertEquals(StickerRequirements.TELEGRAM.maxBytes, StickerRequirements.TELEGRAM_AT_SOURCE_SIZE.maxBytes)
        assertEquals(StickerFrame.PaddedSquare512, StickerRequirements.WHATSAPP.frame)
    }

    @Test fun onlyTelegramFollowsTheFitSetting() {
        for (fit in listOf(true, false)) {
            for (target in MessagingTarget.entries.filter { it != MessagingTarget.TELEGRAM })
                assertEquals(StickerRequirements.WHATSAPP, DeliveryPolicy.stickerRequirements(target, fit))
        }
        assertEquals(StickerRequirements.TELEGRAM, DeliveryPolicy.stickerRequirements(MessagingTarget.TELEGRAM, true))
        assertEquals(StickerRequirements.TELEGRAM_AT_SOURCE_SIZE, DeliveryPolicy.stickerRequirements(MessagingTarget.TELEGRAM, false))
    }

    @Test fun telegramStickersFitByDefault() {
        assertEquals(true, FloatingOptions().fitTelegramStickers)
    }
}
