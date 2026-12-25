package com.youmy.tagger.internal

import com.youmy.tagger.PictureType
import com.youmy.tagger.ReadOptions
import com.youmy.tagger.TagWarning
import com.youmy.tagger.testutil.ByteBuilder
import com.youmy.tagger.testutil.buildFlacPictureBlock
import com.youmy.tagger.testutil.minimalBmpCoreHeader
import com.youmy.tagger.testutil.minimalBmpInfoHeader
import com.youmy.tagger.testutil.minimalGif
import com.youmy.tagger.testutil.minimalJpeg
import com.youmy.tagger.testutil.minimalPng
import com.youmy.tagger.testutil.minimalWebpVp8
import com.youmy.tagger.testutil.minimalWebpVp8l
import com.youmy.tagger.testutil.minimalWebpVp8x
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImageSnifferAndPictureParserTest {

    // -----------------------------------------------------------------------
    // ImageSniffer
    // -----------------------------------------------------------------------

    @Test
    fun `ImageSniffer parses PNG dimensions and handles zero and truncated PNG`() {
        assertEquals(ImageInfo("image/png", 1024, 768), ImageSniffer.sniff(minimalPng(1024, 768)))
        assertEquals(ImageInfo("image/png", null, null), ImageSniffer.sniff(minimalPng(0, 0)))

        val truncatedPng = minimalPng(100, 100).copyOf(16)
        assertEquals(ImageInfo("image/png", null, null), ImageSniffer.sniff(truncatedPng, "image/png"))
    }

    @Test
    fun `ImageSniffer parses JPEG SOF0 and SOF2 with APP0 fill bytes and restart markers`() {
        assertEquals(ImageInfo("image/jpeg", 640, 480), ImageSniffer.sniff(minimalJpeg(640, 480, sofMarker = 0xC0)))
        assertEquals(
            ImageInfo("image/jpeg", 1200, 900),
            ImageSniffer.sniff(minimalJpeg(1200, 900, sofMarker = 0xC2, includeApp0AndFillBytes = true)),
        )
    }

    @Test
    fun `ImageSniffer exits safely on malformed JPEG segmentLength and truncated JPEG`() {
        val badSegment = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x01, 0x00, 0x00)
        assertEquals(ImageInfo("image/jpeg", null, null), ImageSniffer.sniff(badSegment))

        val truncated = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xC0.toByte())
        assertEquals(ImageInfo("image/jpeg", null, null), ImageSniffer.sniff(truncated))
    }

    @Test
    fun `ImageSniffer parses WebP VP8X VP8L VP8 and rejects truncated WebP dimensions`() {
        assertEquals(ImageInfo("image/webp", 1920, 1080), ImageSniffer.sniff(minimalWebpVp8x(1920, 1080)))
        assertEquals(ImageInfo("image/webp", 800, 600), ImageSniffer.sniff(minimalWebpVp8l(800, 600)))
        assertEquals(ImageInfo("image/webp", 512, 384), ImageSniffer.sniff(minimalWebpVp8(512, 384)))

        // Exact 25-byte minimal VP8L must succeed without trailing padding bytes
        val exactVp8l = minimalWebpVp8l(321, 123)
        assertEquals(25, exactVp8l.size)
        assertEquals(ImageInfo("image/webp", 321, 123), ImageSniffer.sniff(exactVp8l))

        val truncatedWebp = minimalWebpVp8x(100, 100).copyOf(20)
        assertEquals(ImageInfo("image/webp", null, null), ImageSniffer.sniff(truncatedWebp))
    }

    @Test
    fun `ImageSniffer parses GIF87a and GIF89a and handles truncated GIF`() {
        assertEquals(ImageInfo("image/gif", 320, 240), ImageSniffer.sniff(minimalGif(320, 240, "GIF87a")))
        assertEquals(ImageInfo("image/gif", 160, 120), ImageSniffer.sniff(minimalGif(160, 120, "GIF89a")))

        val truncatedGif = "GIF89a".toByteArray(Charsets.ISO_8859_1)
        assertEquals(ImageInfo("image/gif", null, null), ImageSniffer.sniff(truncatedGif, "image/gif"))
    }

    @Test
    fun `ImageSniffer parses BMP info and core headers handles negative heights and rejects invalid DIB headers`() {
        assertEquals(ImageInfo("image/bmp", 640, 480), ImageSniffer.sniff(minimalBmpInfoHeader(640, 480)))
        // Top-down BMP uses negative height
        assertEquals(ImageInfo("image/bmp", 300, 200), ImageSniffer.sniff(minimalBmpInfoHeader(300, -200)))
        // Int.MIN_VALUE height must not overflow abs()
        assertEquals(ImageInfo("image/bmp", 300, null), ImageSniffer.sniff(minimalBmpInfoHeader(300, Int.MIN_VALUE)))
        // OS/2 BITMAPCOREHEADER (12-byte DIB header, 16-bit unsigned dims)
        assertEquals(ImageInfo("image/bmp", 256, 128), ImageSniffer.sniff(minimalBmpCoreHeader(256, 128)))
        // Random data starting with "BM" but invalid DIB header size must not be misidentified as BMP
        val fakeBm = minimalBmpInfoHeader(100, 100, dibHeaderSize = 9999)
        assertEquals(ImageInfo("application/octet-stream"), ImageSniffer.sniff(fakeBm))
    }

    @Test
    fun `ImageSniffer normalizes fallback MIME types and rejects unsafe non-raster MIMEs`() {
        val unknown = byteArrayOf(1, 2, 3, 4)
        assertEquals(ImageInfo("image/jpeg"), ImageSniffer.sniff(unknown, "  IMAGE/JPG  "))
        assertEquals(ImageInfo("image/bmp"), ImageSniffer.sniff(unknown, "image/bmp"))
        assertEquals(ImageInfo("application/octet-stream"), ImageSniffer.sniff(unknown, "image/svg+xml"))
        assertEquals(ImageInfo("application/octet-stream"), ImageSniffer.sniff(unknown, "text/html"))
        assertEquals(ImageInfo("application/octet-stream"), ImageSniffer.sniff(unknown, "text/plain"))
        assertEquals(ImageInfo("application/octet-stream"), ImageSniffer.sniff(unknown, null))
    }

    // -----------------------------------------------------------------------
    // FlacPictureBlockParser
    // -----------------------------------------------------------------------

    @Test
    fun `FlacPictureBlockParser overrides declared dims with sniffed PNG dims and normalizes blank description`() {
        val png = minimalPng(500, 500)
        val block = buildFlacPictureBlock(
            pictureType = 3,
            mime = "image/jpg", // intentionally wrong; sniffer should detect image/png
            description = "   ",
            width = 0,
            height = 0,
            data = png,
        )
        val warnings = mutableListOf<TagWarning>()
        val pic = FlacPictureBlockParser.parse(block, ReadOptions(), warnings)

        assertTrue(warnings.isEmpty())
        assertEquals("image/png", pic?.mimeType)
        assertEquals(PictureType.FRONT_COVER, pic?.pictureType)
        assertNull(pic?.description)
        assertEquals(500, pic?.width)
        assertEquals(500, pic?.height)
        assertContentEquals(png, pic?.data)
    }

    @Test
    fun `FlacPictureBlockParser falls back to declared dims and maps unknown picture type to OTHER`() {
        val fakeData = byteArrayOf(0x42, 0x4D, 0x00, 0x01, 0x02) // unknown magic
        val block = buildFlacPictureBlock(
            pictureType = 99,
            mime = "IMAGE/JPG",
            description = "Front",
            width = 300,
            height = 200,
            data = fakeData,
        )
        val warnings = mutableListOf<TagWarning>()
        val pic = FlacPictureBlockParser.parse(block, ReadOptions(), warnings)

        assertTrue(warnings.isEmpty())
        assertEquals("image/jpeg", pic?.mimeType)
        assertEquals(PictureType.OTHER, pic?.pictureType)
        assertEquals("Front", pic?.description)
        assertEquals(300, pic?.width)
        assertEquals(200, pic?.height)
    }

    @Test
    fun `FlacPictureBlockParser respects readPictures=false and maxPictureBytes`() {
        val png = minimalPng(100, 100)
        val block = buildFlacPictureBlock(data = png)

        val disabledWarnings = mutableListOf<TagWarning>()
        assertNull(FlacPictureBlockParser.parse(block, ReadOptions(readPictures = false), disabledWarnings))
        assertTrue(disabledWarnings.isEmpty())

        val linkWarnings = mutableListOf<TagWarning>()
        val link = buildFlacPictureBlock(mime = "-->", data = "http://example.com/a.jpg".toByteArray())
        assertNull(FlacPictureBlockParser.parse(link, ReadOptions(), linkWarnings))
        assertEquals(listOf("PICTURE_EXTERNAL_LINK"), linkWarnings.map { it.code })

        val sizeWarnings = mutableListOf<TagWarning>()
        assertNull(FlacPictureBlockParser.parse(block, ReadOptions(maxPictureBytes = png.size - 1), sizeWarnings))
        assertEquals(listOf("PICTURE_TOO_LARGE"), sizeWarnings.map { it.code })
    }

    @Test
    fun `FlacPictureBlockParser handles truncated and corrupt length fields safely`() {
        // Shorter than 32 bytes
        run {
            val warnings = mutableListOf<TagWarning>()
            assertNull(FlacPictureBlockParser.parse(ByteArray(31), ReadOptions(), warnings))
            assertEquals(listOf("TRUNCATED_PICTURE"), warnings.map { it.code })
        }

        // Huge mimeLen (0xFFFFFFFF)
        run {
            val block = ByteBuilder()
                .writeUInt32BE(3)
                .writeUInt32BE(0xFFFFFFFFL)
                .writeZeros(28)
                .toByteArray()
            val warnings = mutableListOf<TagWarning>()
            assertNull(FlacPictureBlockParser.parse(block, ReadOptions(), warnings))
            assertEquals(listOf("CORRUPT_PICTURE"), warnings.map { it.code })
        }

        // Huge descLen
        run {
            val block = ByteBuilder()
                .writeUInt32BE(3)
                .writeUInt32BE(9)
                .writeAscii("image/png")
                .writeUInt32BE(5000)
                .writeZeros(20)
                .toByteArray()
            val warnings = mutableListOf<TagWarning>()
            assertNull(FlacPictureBlockParser.parse(block, ReadOptions(), warnings))
            assertEquals(listOf("CORRUPT_PICTURE"), warnings.map { it.code })
        }

        // dataLen == 0 -> returns null without warning
        run {
            val block = buildFlacPictureBlock(data = ByteArray(0))
            val warnings = mutableListOf<TagWarning>()
            assertNull(FlacPictureBlockParser.parse(block, ReadOptions(), warnings))
            assertTrue(warnings.isEmpty())
        }

        // Truncated image payload
        run {
            val block = buildFlacPictureBlock(data = ByteArray(10)).let { it.copyOf(it.size - 3) }
            val warnings = mutableListOf<TagWarning>()
            assertNull(FlacPictureBlockParser.parse(block, ReadOptions(), warnings))
            assertEquals(listOf("TRUNCATED_PICTURE"), warnings.map { it.code })
        }
    }
}
