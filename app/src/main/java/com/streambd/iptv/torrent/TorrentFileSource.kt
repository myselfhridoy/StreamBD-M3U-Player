package com.streambd.iptv.torrent

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** টরেন্ট ইঞ্জিনের যে অংশটুকু ফাইল-সোর্সের লাগে (টেস্টে ফেক করা যায়)। */
interface PieceAccess {
    fun havePiece(piece: Int): Boolean
    /** [first] থেকে [count]টি পিসে ক্রমানুসারে ডেডলাইন বসায় (আগেরগুলো মুছে)। */
    fun focus(first: Int, count: Int)
    fun isAlive(): Boolean
}

/**
 * টরেন্টের একটি ফাইলকে [RangeSource] হিসেবে দেখায়। যে পিসগুলো এখনো নামেনি সেগুলোর জন্য read() ব্লক করে
 * (সর্বোচ্চ [timeoutMs]) এবং সেই জায়গার পিসে ডেডলাইন বসায় — ফলে সিক করলে ডাউনলোড সেখান থেকে শুরু হয়।
 */
class TorrentFileSource(
    private val file: File,
    private val fileOffset: Long,
    override val length: Long,
    private val pieceLength: Int,
    private val numPieces: Int,
    override val mime: String,
    private val access: PieceAccess,
    private val timeoutMs: Long = 45_000L,
    private val window: Int = 8,
) : RangeSource {

    private val lock = Any()
    private var raf: RandomAccessFile? = null
    private var lastFocus = -1

    @Throws(IOException::class)
    override fun read(pos: Long, dst: ByteArray, off: Int, len: Int): Int {
        if (pos >= length) return -1
        val want = minOf(len.toLong(), length - pos).toInt()
        val abs = fileOffset + pos
        val first = (abs / pieceLength).toInt()

        if (lastFocus < 0 || first < lastFocus || first >= lastFocus + window / 2) {
            access.focus(first, window)
            lastFocus = first
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        while (!access.havePiece(first)) {
            if (!access.isAlive()) throw IOException("torrent stopped")
            if (System.currentTimeMillis() > deadline) throw IOException("torrent piece timeout ($first)")
            try { Thread.sleep(80) } catch (e: InterruptedException) { throw IOException("interrupted") }
        }

        // প্রথম পিস থেকে শুরু করে যতটুকু ধারাবাহিক ডাউনলোড হয়ে আছে
        val lastWanted = ((abs + want - 1) / pieceLength).toInt().coerceAtMost(numPieces - 1)
        var lastHave = first
        while (lastHave < lastWanted && access.havePiece(lastHave + 1)) lastHave++
        val availEnd = (lastHave + 1).toLong() * pieceLength // torrent-absolute
        val n = minOf(want.toLong(), availEnd - abs).toInt()
        if (n <= 0) return -1

        synchronized(lock) {
            val r = raf ?: RandomAccessFile(file, "r").also { raf = it }
            r.seek(pos)
            val got = r.read(dst, off, n)
            return if (got <= 0) -1 else got
        }
    }

    fun close() {
        synchronized(lock) {
            try { raf?.close() } catch (_: IOException) {}
            raf = null
        }
    }
}
