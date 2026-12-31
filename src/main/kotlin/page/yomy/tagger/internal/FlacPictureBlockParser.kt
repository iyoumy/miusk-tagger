package page.yomy.tagger.internal

import page.yomy.tagger.EmbeddedPicture
import page.yomy.tagger.PictureType
import page.yomy.tagger.ReadOptions
import page.yomy.tagger.TagWarning

/** ID3v2 and FLAC pictures use this MIME type when the payload is a URL instead of image bytes. */
internal const val PICTURE_LINK_MIME = "-->"

internal object FlacPictureBlockParser {
    fun parse(
        bytes: ByteArray,
        options: ReadOptions,
        warnings: MutableList<TagWarning>,
    ): EmbeddedPicture? {
        if (!options.readPictures) return null
        if (bytes.size < 32) {
            warnings += TagWarning("TRUNCATED_PICTURE", "FLAC picture block is too short (${bytes.size} bytes)")
            return null
        }

        var pos = 0
        val pictureTypeCode = ChannelReader.readUInt32BE(bytes, pos).toInt()
        pos += 4

        val mimeLen = ChannelReader.readUInt32BE(bytes, pos)
        pos += 4
        if (mimeLen < 0 || pos + mimeLen > bytes.size) {
            warnings += TagWarning("CORRUPT_PICTURE", "Invalid picture MIME length: $mimeLen")
            return null
        }
        val declaredMime = String(bytes, pos, mimeLen.toInt(), Charsets.ISO_8859_1)
        if (declaredMime == PICTURE_LINK_MIME) {
            warnings += TagWarning("PICTURE_EXTERNAL_LINK", "FLAC picture links to an external file and was skipped")
            return null
        }
        pos += mimeLen.toInt()

        if (pos + 4 > bytes.size) return null
        val descLen = ChannelReader.readUInt32BE(bytes, pos)
        pos += 4
        if (descLen < 0 || pos + descLen > bytes.size) {
            warnings += TagWarning("CORRUPT_PICTURE", "Invalid picture description length: $descLen")
            return null
        }
        val description = if (descLen > 0) String(bytes, pos, descLen.toInt(), Charsets.UTF_8) else null
        pos += descLen.toInt()

        if (pos + 20 > bytes.size) return null
        val declaredWidth = ChannelReader.readUInt32BE(bytes, pos).toInt().takeIf { it > 0 }
        pos += 4
        val declaredHeight = ChannelReader.readUInt32BE(bytes, pos).toInt().takeIf { it > 0 }
        pos += 4
        pos += 8 // colorDepth + indexedColors

        val dataLen = ChannelReader.readUInt32BE(bytes, pos)
        pos += 4
        if (dataLen <= 0) return null
        if (dataLen > options.maxPictureBytes.toLong()) {
            warnings += TagWarning("PICTURE_TOO_LARGE", "Embedded picture skipped ($dataLen bytes exceeds limit)")
            return null
        }
        if (pos + dataLen > bytes.size) {
            warnings += TagWarning("TRUNCATED_PICTURE", "Picture data exceeds block bounds")
            return null
        }

        val imageData = bytes.copyOfRange(pos, pos + dataLen.toInt())
        val sniffed = ImageSniffer.sniff(imageData, declaredMime)
        return EmbeddedPicture(
            mimeType = sniffed.mimeType,
            pictureType = PictureType.fromCode(pictureTypeCode),
            description = description?.takeIf { it.isNotBlank() },
            data = imageData,
            width = sniffed.width ?: declaredWidth,
            height = sniffed.height ?: declaredHeight,
        )
    }
}
