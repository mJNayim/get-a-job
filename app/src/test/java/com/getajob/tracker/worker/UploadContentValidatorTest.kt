package com.getajob.tracker.worker

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream

class UploadContentValidatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun detectsValidMagicBytesAndRejectsSpoofedContent() {
        assertEquals(
            "application/pdf",
            UploadContentValidator.detectMimeTypeFromMagicBytes("%PDF-1.7\n".toByteArray())
        )
        assertEquals(
            "image/jpeg",
            UploadContentValidator.detectMimeTypeFromMagicBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
        )
        assertEquals(
            "image/png",
            UploadContentValidator.detectMimeTypeFromMagicBytes(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            )
        )
        assertEquals(
            "image/webp",
            UploadContentValidator.detectMimeTypeFromMagicBytes("RIFF1234WEBP".toByteArray())
        )
        assertNull(UploadContentValidator.detectMimeTypeFromMagicBytes("MZ\u0090\u0000fake".toByteArray()))
        assertNull(UploadContentValidator.detectMimeTypeFromMagicBytes("<html>not a pdf</html>".toByteArray()))
    }

    @Test(expected = UploadValidationException::class)
    fun rejectsPdfWhenImagesOnlyRequired() {
        val dest = tempFolder.newFile("out.tmp")
        UploadContentValidator.validateAndCopyStream(
            input = ByteArrayInputStream("%PDF-1.4 content".toByteArray()),
            dest = dest,
            imagesOnly = true
        )
    }

    @Test(expected = UploadValidationException::class)
    fun rejectsEmptyInput() {
        val dest = tempFolder.newFile("empty.tmp")
        UploadContentValidator.validateAndCopyStream(
            input = ByteArrayInputStream(ByteArray(0)),
            dest = dest
        )
    }

    @Test
    fun validatesAndCopiesLegitimatePdf() {
        val dest = tempFolder.newFile("valid.tmp")
        val content = "%PDF-1.5\nhello world".toByteArray()
        val (mime, size) = UploadContentValidator.validateAndCopyStream(ByteArrayInputStream(content), dest)
        assertEquals("application/pdf", mime)
        assertEquals(content.size.toLong(), size)
    }

    @Test(expected = UploadValidationException::class)
    fun rejectsNonHttpsRemoteDownloadUrl() = runTest {
        val cache = PendingUploadCache(tempFolder.newFolder("pending"))
        cache.stageFromUrl(OkHttpClient(), "http://example.com/circular.pdf")
    }
}
