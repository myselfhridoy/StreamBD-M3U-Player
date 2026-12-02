package com.streambd.iptv.torrent

import android.content.Context
import android.os.Build
import android.util.Log
import com.streambd.iptv.data.addon.ResolvedStream
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * magnet: লিংক প্লে করার ইঞ্জিন (libtorrent4j)।
 *
 *  1. magnet থেকে মেটাডেটা নামায়  2. সবচেয়ে বড় ভিডিও ফাইল বাছে (বাকিগুলো ignore)
 *  3. ফাইলের শুরু/শেষের পিসে ডেডলাইন বসিয়ে প্রি-বাফার করে  4. লুপব্যাক HTTP URL ফেরত দেয়
 *
 * একসময়ে একটি টরেন্টই চলে; নতুন বা stop() হলে আগেরটা ও তার ফাইল মুছে যায়।
 */
@Singleton
class TorrentEngine @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val tag = "TorrentEngine"
    private val cacheRoot = File(context.cacheDir, "torrent")
    private val server = LoopbackServer()

    private var session: SessionManager? = null
    private var handle: TorrentHandle? = null
    private var source: TorrentFileSource? = null
    private val lock = Any()

    init {
        // আগের রান থেকে বাকি থাকা ফাইল পরিষ্কার
        runCatching { cacheRoot.deleteRecursively() }
    }

    private fun ensureSession(): SessionManager = synchronized(lock) {
        session?.let { if (it.isRunning) return it }
        val sp = SettingsPack()
        sp.setEnableDht(true)
        sp.connectionsLimit(80)
        sp.uploadRateLimit(128 * 1024) // স্ট্রিমিংয়ে আপলোড সীমিত
        sp.activeDownloads(1)
        val params = SessionParams(sp)
        // 32-bit ডিভাইসে (TX3 ইত্যাদি) mmap ডিস্ক-IO-র বদলে সাধারণ POSIX IO
        if (Build.SUPPORTED_64_BIT_ABIS.isNullOrEmpty()) params.setPosixDiskIO()
        val sm = SessionManager(false)
        sm.start(params)
        session = sm
        sm
    }

    /** magnet-কে প্লেয়ারের উপযোগী লুপব্যাক URL-এ রূপান্তর। ব্যর্থ হলে Exception (বার্তা ইউজারকে দেখানো যায়)। */
    suspend fun resolve(magnet: String, onStatus: (String) -> Unit = {}): ResolvedStream =
        withContext(Dispatchers.IO) {
            stop()
            val hex = MagnetUtil.infoHashHex(magnet) ?: error("Invalid magnet link")
            val sm = ensureSession()
            val dir = File(cacheRoot, hex).apply { mkdirs() }

            onStatus("Fetching torrent metadata…")
            sm.download(magnet, dir, TorrentFlags.DEFAULT_DONT_DOWNLOAD)

            val th = withTimeoutOrNull(METADATA_TIMEOUT_MS) {
                var h: TorrentHandle? = null
                while (h == null || !h.isValid || h.torrentFile() == null) {
                    delay(300)
                    h = sm.find(Sha1Hash.parseHex(hex))
                }
                h!!
            } ?: run {
                cleanup(sm, hex)
                error("Torrent metadata timed out (no peers?)")
            }
            handle = th

            val ti = th.torrentFile()
            val fs = ti.files()
            val names = (0 until ti.numFiles()).map { fs.fileName(it) }
            val sizes = (0 until ti.numFiles()).map { fs.fileSize(it) }
            val idx = MagnetUtil.pickVideoIndex(names, sizes)
            if (idx < 0) {
                cleanup(sm, hex)
                error("No video file in torrent")
            }

            th.filePriority(idx, Priority.DEFAULT)
            th.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)

            val pieceLen = ti.pieceLength()
            val numPieces = ti.numPieces()
            val fileOffset = fs.fileOffset(idx)
            val fileSize = sizes[idx]
            val firstPiece = (fileOffset / pieceLen).toInt()
            val lastPiece = ((fileOffset + fileSize - 1) / pieceLen).toInt()
            val path = File(fs.filePath(idx, dir.absolutePath))

            // প্রি-বাফার: শুরুর পিস (~৪ MB) + শেষ পিস (MP4 moov / MKV cues শেষে থাকতে পারে)
            val headCount = (PREBUFFER_BYTES / pieceLen).coerceIn(2, 16)
            for (i in 0 until headCount) {
                val p = firstPiece + i
                if (p <= lastPiece) th.setPieceDeadline(p, 500 + i * 300)
            }
            th.setPieceDeadline(lastPiece, 1500)
            if (lastPiece - 1 >= firstPiece) th.setPieceDeadline(lastPiece - 1, 1800)

            val access = object : PieceAccess {
                override fun havePiece(piece: Int) = runCatching { th.havePiece(piece) }.getOrDefault(false)
                override fun focus(first: Int, count: Int) {
                    runCatching {
                        th.clearPieceDeadlines()
                        for (i in 0 until count) {
                            val p = first + i
                            if (p > lastPiece) break
                            th.setPieceDeadline(p, 300 + i * 250)
                        }
                    }
                }
                override fun isAlive() = runCatching { th.isValid }.getOrDefault(false)
            }

            val src = TorrentFileSource(
                file = path,
                fileOffset = fileOffset,
                length = fileSize,
                pieceLength = pieceLen,
                numPieces = numPieces,
                mime = MagnetUtil.mimeFor(names[idx]),
                access = access,
            )
            source = src

            onStatus("Buffering…")
            val ok = withTimeoutOrNull(PREBUFFER_TIMEOUT_MS) {
                while (!access.havePiece(firstPiece)) delay(200)
                true
            }
            if (ok == null) {
                cleanup(sm, hex)
                error("No data from peers (timed out)")
            }

            val url = server.register(src, names[idx].substringAfterLast('/'))
            Log.i(tag, "ready: ${names[idx]} size=$fileSize pieceLen=$pieceLen peers=${runCatching { th.status().numPeers() }.getOrDefault(-1)}")
            ResolvedStream(url = url, headers = emptyMap(), drmScheme = null, drmLicense = null)
        }

    /** আপাতত চলা টরেন্ট থামিয়ে ফাইল মুছে দেয় (প্লেয়ার বন্ধ/চ্যানেল বদলালে কল হয়)। */
    fun stop() {
        if (handle == null && source == null) return
        val sm: SessionManager?
        val h: TorrentHandle?
        synchronized(lock) {
            sm = session; h = handle; handle = null
        }
        server.unregisterAll()
        source?.close(); source = null
        if (sm != null && h != null) {
            runCatching { if (h.isValid) sm.remove(h, SessionHandle.DELETE_FILES) }
        }
        runCatching { cacheRoot.deleteRecursively() }
    }

    private fun cleanup(sm: SessionManager, hex: String) {
        runCatching { sm.find(Sha1Hash.parseHex(hex))?.let { sm.remove(it, SessionHandle.DELETE_FILES) } }
        handle = null
        runCatching { File(cacheRoot, hex).deleteRecursively() }
    }

    private companion object {
        const val METADATA_TIMEOUT_MS = 60_000L
        const val PREBUFFER_TIMEOUT_MS = 60_000L
        const val PREBUFFER_BYTES = 4 * 1024 * 1024
    }
}
