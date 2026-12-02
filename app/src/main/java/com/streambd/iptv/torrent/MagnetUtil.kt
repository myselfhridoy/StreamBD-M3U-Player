package com.streambd.iptv.torrent

import java.util.Locale

/** magnet: লিংকের ছোট হেল্পার — Android/libtorrent-এর উপর নির্ভর করে না, তাই JVM-এ টেস্ট করা যায়। */
object MagnetUtil {
    fun isMagnet(url: String): Boolean = url.trim().startsWith("magnet:?", ignoreCase = true)

    /** `xt=urn:btih:<40 hex | 32 base32>` থেকে ছোট হাতের ৪০-অক্ষরের hex info-hash; না পেলে null। */
    fun infoHashHex(magnet: String): String? {
        val q = magnet.substringAfter('?', "")
        for (part in q.split('&')) {
            val k = part.substringBefore('=').lowercase(Locale.ROOT)
            if (k != "xt") continue
            val v = part.substringAfter('=', "")
            if (!v.startsWith("urn:btih:", ignoreCase = true)) continue
            val h = v.substring(9)
            if (h.length == 40 && h.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                return h.lowercase(Locale.ROOT)
            }
            if (h.length == 32) return base32ToHex(h)
        }
        return null
    }

    private fun base32ToHex(s: String): String? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        var bits = 0
        var acc = 0
        val sb = StringBuilder()
        for (c in s.uppercase(Locale.ROOT)) {
            val v = alphabet.indexOf(c)
            if (v < 0) return null
            acc = (acc shl 5) or v
            bits += 5
            if (bits >= 8) {
                bits -= 8
                sb.append("%02x".format((acc shr bits) and 0xFF))
            }
        }
        return if (sb.length == 40) sb.toString() else null
    }

    private val VIDEO_EXT = setOf("mkv", "mp4", "m4v", "avi", "mov", "ts", "webm", "wmv", "flv", "mpg", "mpeg", "m2ts")

    fun isVideoName(name: String): Boolean = name.substringAfterLast('.', "").lowercase(Locale.ROOT) in VIDEO_EXT

    /** সবচেয়ে বড় ভিডিও ফাইলের ইন্ডেক্স (padding ফাইল বাদ); ভিডিও না থাকলে -1। */
    fun pickVideoIndex(names: List<String>, sizes: List<Long>): Int {
        var best = -1
        for (i in names.indices) {
            if (!isVideoName(names[i])) continue
            if (best < 0 || sizes[i] > sizes[best]) best = i
        }
        return best
    }

    fun mimeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "mkv" -> "video/x-matroska"
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        "ts", "m2ts" -> "video/mp2t"
        else -> "application/octet-stream"
    }
}
