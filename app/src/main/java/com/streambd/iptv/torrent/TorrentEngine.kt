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
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * magnet: লিংক প্লে করার ইঞ্জিন (libtorrent4j)।
 *
 *  1. magnet থেকে মেটাডেটা নামায়
 *  2. ভিডিও ফাইল একটাই হলে সেটা; একাধিক (সিজন প্যাক) হলে [chooser]-এ ইউজার বাছে
 *  3. সেই ফাইলের শুরু/শেষের পিসে ডেডলাইন বসিয়ে প্রি-বাফার করে, লুপব্যাক HTTP URL ফেরত দেয়
 *  4. [playNextFile] একই টরেন্টের পরের ফাইলে (এপিসোড ক্রমে) যায় এবং আগের ফাইল মুছে দেয়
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
    private val lock = Any()

    /** চলমান টরেন্টের অবস্থা। */
    private class Active(
        val hex: String,
        val handle: TorrentHandle,
        val info: TorrentInfo,
        val dir: File,
        val names: List<String>,
        val sizes: List<Long>,
        /** ভিডিও ফাইলের ইন্ডেক্স, এপিসোড ক্রমে */
        val candidates: List<Int>,
        var pos: Int,
        var source: TorrentFileSource? = null,
    )

    @Volatile private var active: Active? = null

    /** এই টরেন্টে একাধিক ভিডিও ফাইল (সিজন প্যাক)? */
    val isMultiFile: Boolean get() = (active?.candidates?.size ?: 0) > 1

    /** পরের ফাইল (এপিসোড) আছে? */
    val hasNextFile: Boolean get() = active?.let { it.pos + 1 < it.candidates.size } == true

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

    /**
     * magnet-কে প্লেয়ারের উপযোগী লুপব্যাক URL-এ রূপান্তর। ব্যর্থ হলে Exception (বার্তা ইউজারকে দেখানো যায়)।
     * [chooser]: একাধিক ভিডিও থাকলে তালিকা দেখিয়ে ফাইলের key ফেরত দেয়; null ফেরত দিলে [TorrentCancelled]।
     * chooser না দিলে সবচেয়ে বড় ভিডিও বাছা হয়।
     */
    suspend fun resolve(
        magnet: String,
        onStatus: (String) -> Unit = {},
        chooser: (suspend (List<TorrentFileInfo>) -> Int?)? = null,
    ): ResolvedStream = withContext(Dispatchers.IO) {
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

        val ti = th.torrentFile()
        val fs = ti.files()
        val names = (0 until ti.numFiles()).map { fs.filePath(it) }
        val sizes = (0 until ti.numFiles()).map { fs.fileSize(it) }
        val candidates = MagnetUtil.videoCandidates(names, sizes)
        if (candidates.isEmpty()) {
            cleanup(sm, hex)
            error("No video file in torrent")
        }

        val chosenKey: Int = when {
            candidates.size == 1 -> candidates[0]
            chooser == null -> MagnetUtil.pickVideoIndex(names, sizes)
            else -> {
                val topFolder = commonTopFolder(names)
                val list = candidates.map { TorrentFileInfo(it, names[it].removePrefix(topFolder), sizes[it]) }
                val picked = try {
                    chooser(list)
                } catch (e: Throwable) {
                    cleanup(sm, hex)
                    throw e
                }
                if (picked == null || picked !in candidates) {
                    cleanup(sm, hex)
                    throw TorrentCancelled()
                }
                picked
            }
        }

        val a = Active(hex, th, ti, dir, names, sizes, candidates, candidates.indexOf(chosenKey))
        active = a
        openFile(a, onStatus)
    }

    /** একই টরেন্টের পরের ভিডিও ফাইল; পরেরটা না থাকলে null। */
    suspend fun playNextFile(onStatus: (String) -> Unit = {}): ResolvedStream? = withContext(Dispatchers.IO) {
        val a = active ?: return@withContext null
        if (a.pos + 1 >= a.candidates.size) return@withContext null
        val old = a.candidates[a.pos]
        a.pos++
        // আগের ফাইলের ডাউনলোড বন্ধ ও ডিস্ক-স্পেস ফেরত
        runCatching {
            a.handle.filePriority(old, Priority.IGNORE)
            a.handle.clearPieceDeadlines()
        }
        a.source?.close(); a.source = null
        runCatching { File(a.info.files().filePath(old, a.dir.absolutePath)).delete() }
        openFile(a, onStatus)
    }

    /** a.pos-এর ফাইলটি ডাউনলোডে নিয়ে প্রি-বাফার করে লুপব্যাক URL বানায়। */
    private suspend fun openFile(a: Active, onStatus: (String) -> Unit): ResolvedStream {
        val th = a.handle
        val ti = a.info
        val fs = ti.files()
        val idx = a.candidates[a.pos]

        th.filePriority(idx, Priority.DEFAULT)
        th.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)

        val pieceLen = ti.pieceLength()
        val numPieces = ti.numPieces()
        val fileOffset = fs.fileOffset(idx)
        val fileSize = a.sizes[idx]
        val firstPiece = (fileOffset / pieceLen).toInt()
        val lastPiece = ((fileOffset + fileSize - 1) / pieceLen).toInt()
        val path = File(fs.filePath(idx, a.dir.absolutePath))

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
            mime = MagnetUtil.mimeFor(a.names[idx]),
            access = access,
        )
        a.source = src
        server.unregisterAll()

        onStatus("Buffering…")
        val ok = withTimeoutOrNull(PREBUFFER_TIMEOUT_MS) {
            while (!access.havePiece(firstPiece)) delay(200)
            true
        }
        if (ok == null) {
            val sm = session
            if (sm != null) cleanup(sm, a.hex)
            error("No data from peers (timed out)")
        }

        val url = server.register(src, a.names[idx].substringAfterLast('/'))
        Log.i(tag, "ready: ${a.names[idx]} size=$fileSize pieceLen=$pieceLen file ${a.pos + 1}/${a.candidates.size}")
        return ResolvedStream(url = url, headers = emptyMap(), drmScheme = null, drmLicense = null)
    }

    /** আপাতত চলা টরেন্ট থামিয়ে ফাইল মুছে দেয় (প্লেয়ার বন্ধ/চ্যানেল বদলালে কল হয়)। */
    fun stop() {
        val a = active ?: return
        active = null
        val sm = session
        server.unregisterAll()
        a.source?.close()
        if (sm != null) {
            runCatching { if (a.handle.isValid) sm.remove(a.handle, SessionHandle.DELETE_FILES) }
        }
        runCatching { cacheRoot.deleteRecursively() }
    }

    private fun cleanup(sm: SessionManager, hex: String) {
        runCatching { sm.find(Sha1Hash.parseHex(hex))?.let { sm.remove(it, SessionHandle.DELETE_FILES) } }
        active = null
        runCatching { File(cacheRoot, hex).deleteRecursively() }
    }

    /** সব ফাইল একই ফোল্ডারের ভেতরে থাকলে সেই "Folder/" প্রিফিক্স (তালিকায় ছোট নাম দেখানোর জন্য)। */
    private fun commonTopFolder(names: List<String>): String {
        val first = names.firstOrNull()?.substringBefore('/', "") ?: return ""
        if (first.isEmpty()) return ""
        return if (names.all { it.startsWith("$first/") }) "$first/" else ""
    }

    private companion object {
        const val METADATA_TIMEOUT_MS = 60_000L
        const val PREBUFFER_TIMEOUT_MS = 60_000L
        const val PREBUFFER_BYTES = 4 * 1024 * 1024
    }
}
