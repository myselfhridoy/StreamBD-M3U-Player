package com.streambd.iptv.torrent

import java.io.IOException

/** লুপব্যাক সার্ভার যে বাইট-সোর্স থেকে পড়ে। টরেন্ট ফাইল বা টেস্টের ফেক সোর্স — দুটোই এটা বাস্তবায়ন করে। */
interface RangeSource {
    val length: Long
    val mime: String

    /**
     * [pos] থেকে সর্বোচ্চ [len] বাইট [dst]-এ পড়ে। ডাটা না আসা পর্যন্ত ব্লক করে।
     * @return পড়া বাইট (>0), EOF হলে -1। টাইমআউট/বন্ধ হলে [IOException]।
     */
    @Throws(IOException::class)
    fun read(pos: Long, dst: ByteArray, off: Int, len: Int): Int
}
