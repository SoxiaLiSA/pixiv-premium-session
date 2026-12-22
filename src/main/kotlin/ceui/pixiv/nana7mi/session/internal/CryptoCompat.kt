package ceui.pixiv.nana7mi.session.internal

import java.security.MessageDigest
import java.util.Locale

/**
 * Android API 21+ safe Base64 / Base64URL and SHA-256 / MD5 helpers (avoids `java.util.Base64`,
 * which was added in Android API 26).
 */
internal object CryptoCompat {
    private val BASE64_STD: CharArray =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray()
    private val BASE64_URL: CharArray =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".toCharArray()

    fun encodeBase64(bytes: ByteArray): String = encode(bytes, BASE64_STD, pad = true)

    fun encodeBase64UrlNoPadding(bytes: ByteArray): String = encode(bytes, BASE64_URL, pad = false)

    fun sha256Hex(input: String): String = hashHex("SHA-256", input)

    fun md5Hex(input: String): String = hashHex("MD5", input)

    private fun hashHex(algorithm: String, input: String): String {
        val digest = MessageDigest.getInstance(algorithm).digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xff) }
    }

    private fun encode(bytes: ByteArray, alphabet: CharArray, pad: Boolean): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i++].toInt() and 0xff
            val hasB1 = i < bytes.size
            val b1 = if (hasB1) bytes[i++].toInt() and 0xff else 0
            val hasB2 = i < bytes.size
            val b2 = if (hasB2) bytes[i++].toInt() and 0xff else 0

            val triple = (b0 shl 16) or (b1 shl 8) or b2
            out.append(alphabet[(triple ushr 18) and 0x3f])
            out.append(alphabet[(triple ushr 12) and 0x3f])
            if (hasB1) {
                out.append(alphabet[(triple ushr 6) and 0x3f])
            } else if (pad) {
                out.append('=')
            }
            if (hasB2) {
                out.append(alphabet[triple and 0x3f])
            } else if (pad) {
                out.append('=')
            }
        }
        return out.toString()
    }
}
