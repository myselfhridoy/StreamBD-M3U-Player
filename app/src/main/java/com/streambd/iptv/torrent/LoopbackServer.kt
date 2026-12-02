package com.streambd.iptv.torrent

import java.io.BufferedInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * শুধু 127.0.0.1-এ শোনা ছোট HTTP/1.1 সার্ভার (GET/HEAD + Range)। ExoPlayer এটার URL থেকেই প্লে করে।
 * প্রতিটি সোর্সের জন্য র‍্যান্ডম টোকেন থাকে, তাই ডিভাইসের অন্য অ্যাপ আন্দাজে URL খুলতে পারবে না।
 */
class LoopbackServer {
    private class Entry(val source: RangeSource)

    private val entries = ConcurrentHashMap<String, Entry>()
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "sb-loopback").apply { isDaemon = true } }
    @Volatile private var server: ServerSocket? = null

    @Synchronized
    fun start() {
        if (server != null) return
        val s = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        server = s
        pool.execute {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (e: IOException) { break }
                pool.execute { handle(c) }
            }
        }
    }

    @Synchronized
    fun stop() {
        try { server?.close() } catch (_: IOException) {}
        server = null
        entries.clear()
    }

    val port: Int get() = server?.localPort ?: -1

    /** সোর্স রেজিস্টার করে প্লেয়ারকে দেওয়ার URL ফেরত দেয়। [fileName]-এর এক্সটেনশন URL-এ থাকে (extractor বাছাইয়ের জন্য)। */
    fun register(source: RangeSource, fileName: String): String {
        start()
        val token = UUID.randomUUID().toString().replace("-", "")
        entries[token] = Entry(source)
        val safe = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
        return "http://127.0.0.1:$port/t/$token/$safe"
    }

    fun unregisterAll() = entries.clear()

    private fun handle(sock: Socket) {
        sock.use { s ->
            try {
                s.tcpNoDelay = true
                val input = BufferedInputStream(s.getInputStream())
                val out = s.getOutputStream()
                val reqLine = readLine(input) ?: return
                val headers = HashMap<String, String>()
                while (true) {
                    val l = readLine(input) ?: return
                    if (l.isEmpty()) break
                    val i = l.indexOf(':')
                    if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
                }
                val parts = reqLine.split(' ')
                if (parts.size < 2) return respond(out, 400, "Bad Request")
                val method = parts[0].uppercase()
                if (method != "GET" && method != "HEAD") return respond(out, 405, "Method Not Allowed")
                val segs = parts[1].substringBefore('?').split('/')
                // /t/<token>/<name>
                val entry = (if (segs.size >= 3 && segs[1] == "t") entries[segs[2]] else null)
                    ?: return respond(out, 404, "Not Found")
                val src = entry.source
                val total = src.length

                var start = 0L
                var end = total - 1
                var partial = false
                val range = headers["range"]
                if (range != null) {
                    val r = parseRange(range, total)
                        ?: return respond(out, 416, "Range Not Satisfiable", "Content-Range: bytes */$total\r\n")
                    start = r.first; end = r.second; partial = true
                }
                val n = end - start + 1
                val sb = StringBuilder()
                sb.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                sb.append("Content-Type: ${src.mime}\r\n")
                sb.append("Accept-Ranges: bytes\r\n")
                sb.append("Content-Length: $n\r\n")
                if (partial) sb.append("Content-Range: bytes $start-$end/$total\r\n")
                sb.append("Connection: close\r\n\r\n")
                out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                out.flush()
                if (method == "HEAD" || n <= 0) return

                val buf = ByteArray(64 * 1024)
                var pos = start
                while (pos <= end) {
                    val want = minOf(buf.size.toLong(), end - pos + 1).toInt()
                    val got = src.read(pos, buf, 0, want)
                    if (got <= 0) break
                    out.write(buf, 0, got)
                    pos += got
                }
                out.flush()
            } catch (_: IOException) {
                // প্লেয়ার কানেকশন বন্ধ করেছে (সিক/স্টপ) বা সোর্স টাইমআউট — স্বাভাবিক
            }
        }
    }

    private fun respond(out: OutputStream, code: Int, msg: String, extra: String = "") {
        out.write("HTTP/1.1 $code $msg\r\n${extra}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        out.flush()
    }

    private fun readLine(i: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = i.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 8192) return null
            sb.append(b.toChar())
        }
    }

    companion object {
        /** `bytes=a-b`, `bytes=a-`, `bytes=-n` → (start, end) সংযুক্ত; অবৈধ হলে null। */
        fun parseRange(h: String, total: Long): Pair<Long, Long>? {
            if (!h.startsWith("bytes=", ignoreCase = true) || total <= 0) return null
            val spec = h.substring(6).substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash < 0) return null
            val a = spec.substring(0, dash).trim()
            val b = spec.substring(dash + 1).trim()
            return if (a.isEmpty()) {
                val n = b.toLongOrNull() ?: return null
                if (n <= 0) null else maxOf(0L, total - n) to total - 1
            } else {
                val s = a.toLongOrNull() ?: return null
                val e = if (b.isEmpty()) total - 1 else minOf(b.toLongOrNull() ?: return null, total - 1)
                if (s < 0 || s >= total || e < s) null else s to e
            }
        }
    }
}
