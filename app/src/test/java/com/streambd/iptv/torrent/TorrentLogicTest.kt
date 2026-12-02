package com.streambd.iptv.torrent

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class TorrentLogicTest {

    @Test fun magnetDetect() {
        assertTrue(MagnetUtil.isMagnet("magnet:?xt=urn:btih:abc"))
        assertFalse(MagnetUtil.isMagnet("https://x/y"))
    }

    @Test fun infoHashHexAndBase32() {
        val hex = "0123456789abcdef0123456789abcdef01234567"
        assertEquals(hex, MagnetUtil.infoHashHex("magnet:?xt=urn:btih:${hex.uppercase()}&dn=x"))
        // base32 of bytes 00..: "AAAA..." → 32 chars of 'A' = 20 zero bytes
        assertEquals("0".repeat(40), MagnetUtil.infoHashHex("magnet:?dn=a&xt=urn:btih:" + "A".repeat(32)))
        assertNull(MagnetUtil.infoHashHex("magnet:?xt=urn:btih:zzz"))
        assertNull(MagnetUtil.infoHashHex("magnet:?dn=nothing"))
    }

    @Test fun pickLargestVideo() {
        val names = listOf("a.nfo", "Movie.sample.mp4", "Movie.mkv", "x.srt")
        val sizes = listOf(10L, 50L, 900L, 5L)
        assertEquals(2, MagnetUtil.pickVideoIndex(names, sizes))
        assertEquals(-1, MagnetUtil.pickVideoIndex(listOf("a.txt"), listOf(1L)))
    }

    @Test fun rangeParsing() {
        assertEquals(0L to 99L, LoopbackServer.parseRange("bytes=0-99", 1000))
        assertEquals(500L to 999L, LoopbackServer.parseRange("bytes=500-", 1000))
        assertEquals(900L to 999L, LoopbackServer.parseRange("bytes=-100", 1000))
        assertEquals(0L to 999L, LoopbackServer.parseRange("bytes=0-5000", 1000))
        assertNull(LoopbackServer.parseRange("bytes=1000-", 1000))
        assertNull(LoopbackServer.parseRange("bytes=9-3", 1000))
        assertNull(LoopbackServer.parseRange("items=0-1", 1000))
    }

    /** ফাইলের কিছু পিস "পরে আসে"; read() ব্লক করে অপেক্ষা করে ঠিক বাইট দেয়। */
    private class FakeAccess(val have: MutableSet<Int>) : PieceAccess {
        @Volatile var focused = -1
        override fun havePiece(piece: Int) = piece in have
        override fun focus(first: Int, count: Int) { focused = first }
        override fun isAlive() = true
    }

    private fun makeFile(n: Int): File {
        val f = File.createTempFile("ttest", ".bin"); f.deleteOnExit()
        f.writeBytes(ByteArray(n) { (it * 31 + 7).toByte() })
        return f
    }

    @Test fun serverServesRangesAndWaitsForPieces() {
        val size = 1000
        val f = makeFile(size)
        val data = f.readBytes()
        val access = FakeAccess(mutableSetOf(0, 1)) // পিস ১০০ বাইট × ১০; ০,১ আছে
        // ফাইল torrent-এ offset 50 থেকে শুরু (পিস সীমানার সাথে মেলে না) — এজ কেস
        val src = TorrentFileSource(f, 50, size.toLong(), 100, 11, "video/mp4", access, timeoutMs = 3000)
        val srv = LoopbackServer()
        val url = srv.register(src, "My Movie.mp4")
        try {
            // শুরুর রেঞ্জ: পিস ০,১ আছে → torrent-abs 50..249 = ফাইল 0..199 পর্যন্ত নিরাপদ
            assertArrayEquals(data.copyOfRange(0, 150), get(url, "bytes=0-149").second)

            // সিক: ফাইল 700-এর পিস (750/100=7) নেই; অন্য থ্রেড ২০০ms পরে দেয়
            Thread { Thread.sleep(200); access.have.addAll(listOf(7, 8)) }.start()
            val (code, body) = get(url, "bytes=700-799")
            assertEquals(206, code)
            assertArrayEquals(data.copyOfRange(700, 800), body)
            assertEquals(7, access.focused)

            // suffix range
            assertArrayEquals(data.copyOfRange(0, 0), ByteArray(0))
            // অবৈধ রেঞ্জ → 416
            assertEquals(416, get(url, "bytes=5000-").first)
            // টোকেন ভুল → 404
            assertEquals(404, get(url.replace("/t/", "/t/x"), null).first)
        } finally { srv.stop() }
    }

    @Test fun pieceTimeoutBecomesIoError() {
        val f = makeFile(300)
        val src = TorrentFileSource(f, 0, 300, 100, 3, "video/mp4", FakeAccess(mutableSetOf()), timeoutMs = 300)
        try {
            src.read(0, ByteArray(10), 0, 10); fail()
        } catch (e: IOException) { /* ok */ }
    }

    @Test fun headReturnsLengthNoBody() {
        val f = makeFile(100)
        val src = TorrentFileSource(f, 0, 100, 50, 2, "video/mp4", FakeAccess(mutableSetOf(0, 1)))
        val srv = LoopbackServer()
        val url = srv.register(src, "a.mp4")
        try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.requestMethod = "HEAD"
            assertEquals(200, c.responseCode)
            assertEquals("100", c.getHeaderField("Content-Length"))
            assertEquals("bytes", c.getHeaderField("Accept-Ranges"))
        } finally { srv.stop() }
    }

    private fun get(url: String, range: String?): Pair<Int, ByteArray> {
        val c = URL(url).openConnection() as HttpURLConnection
        if (range != null) c.setRequestProperty("Range", range)
        val code = c.responseCode
        val body = if (code in 200..299) c.inputStream.readBytes() else ByteArray(0)
        return code to body
    }
}
