package app.leafdam.chatgpt

private const val APP1 = 0xE1
private const val APP15 = 0xEF
private const val COMMENT = 0xFE
private const val START_OF_SCAN = 0xDA

/**
 * Drops every segment of a JPEG that can carry something other than the picture: EXIF and XMP (place, time, phone),
 * colour profiles, vendor data and comments. The picture data is copied as it is. Throws on anything that is not a
 * plain JPEG, so an unreadable file is never sent.
 */
internal fun withoutMetadata(jpeg: ByteArray): ByteArray {
    fun byte(at: Int): Int {
        require(at < jpeg.size) { "cut JPEG" }
        return jpeg[at].toInt() and 0xFF
    }
    require(byte(0) == 0xFF && byte(1) == 0xD8) { "not a JPEG" }
    val kept = java.io.ByteArrayOutputStream(jpeg.size)
    kept.write(jpeg, 0, 2)
    var at = 2
    while (true) {
        require(byte(at) == 0xFF) { "damaged JPEG" }
        val marker = byte(at + 1)
        val end = at + 2 + (byte(at + 2) shl 8) + byte(at + 3)
        require(end <= jpeg.size) { "cut JPEG" }
        if (marker !in APP1..APP15 && marker != COMMENT) kept.write(jpeg, at, end - at)
        at = end
        if (marker == START_OF_SCAN) break
    }
    // Up to the first end marker only: a second picture or a video can be glued on behind it.
    var last = at
    while (!(byte(last) == 0xFF && byte(last + 1) == 0xD9)) last++
    kept.write(jpeg, at, last + 2 - at)
    return kept.toByteArray()
}
