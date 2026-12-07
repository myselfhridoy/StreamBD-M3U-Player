package com.streambd.iptv.player

import com.streambd.iptv.Brand
import android.content.Context
import android.media.MediaDrm
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import java.io.IOException
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.streambd.iptv.data.addon.AddonResolver
import com.streambd.iptv.data.addon.ResolvedStream
import com.streambd.iptv.torrent.MagnetUtil
import com.streambd.iptv.torrent.TorrentEngine
import com.streambd.iptv.data.addon.WebPlayResolver
import com.streambd.iptv.data.m3u.WebEntry
import com.streambd.iptv.data.db.ChannelEntity
import com.streambd.iptv.data.db.StreamSource
import com.streambd.iptv.data.db.allSources
import com.streambd.iptv.data.repo.WatchProgressRepository
import com.streambd.iptv.data.settings.SettingsStore
import com.streambd.iptv.data.settings.TrackMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import com.streambd.iptv.player.cenc.CencDecryptingDataSource
import java.util.concurrent.atomic.AtomicReference

/** ভিডিওর সাথে বাইরে থেকে জোড়া সাবটাইটেল (SRT/VTT/ASS)। */
data class ExternalSubtitle(val url: String, val label: String?, val language: String?)

@OptIn(UnstableApi::class, FlowPreview::class)
@Singleton
class PlayerManager @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val settings: SettingsStore,
    private val progress: WatchProgressRepository,
    private val okHttp: OkHttpClient,
    private val addonResolver: AddonResolver,
    private val webPlay: WebPlayResolver,
    private val torrent: TorrentEngine,
) {
    private companion object {
        const val TAG = "PlayerManager"

        /** SettingsStore-এর ডিফল্টের সাথে একই রাখতে হবে (10 s)। */
        const val DEFAULT_BUFFER_MS = 10_000
        const val MAX_RETRIES = 3
        const val USER_AGENT = Brand.USER_AGENT
        const val STALL_MS = 15_000L
        const val SINGLE_SOURCE_STALL_MS = 30_000L

        val FORMAT_HINTS = listOf(
            MimeTypes.APPLICATION_M3U8,
            MimeTypes.APPLICATION_MPD,
            MimeTypes.APPLICATION_SS,
        )
    }

    private class DrmSetupException(message: String) : Exception(message)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var requestHeaders: Map<String, String> = emptyMap()

    /** সফটওয়্যার CENC ডিক্রিপশনের key। null হলে ডিক্রিপশন বন্ধ। */
    private val cencContext = AtomicReference<ByteArray?>(null)

    // OkHttp: কানেকশন পুল + HTTP/2 + TLS session reuse। HttpURLConnection-এর চেয়ে
    // প্রতি রিকোয়েস্টের শুরুর দেরি অনেক কম, যা TX3 Mini-র মতো বক্সে বড় পার্থক্য আনে।
    private val httpFactory = OkHttpDataSource.Factory(
        okHttp.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build(),
    )

    private val dataSourceFactory = ResolvingDataSource.Factory(
        DataSource.Factory {
            val base = DefaultDataSource.Factory(appContext, httpFactory).createDataSource()
            val ctx = cencContext.get()
            if (ctx != null) CencDecryptingDataSource(base, cencContext) else base
        },
        ResolvingDataSource.Resolver { dataSpec ->
            val headers = requestHeaders
            val hasUserAgent = headers.keys.any { it.equals("User-Agent", ignoreCase = true) }
            dataSpec.withAdditionalHeaders(
                if (hasUserAgent) headers else headers + ("User-Agent" to USER_AGENT),
            )
        },
    )

    private val drmProvider = AppDrmProvider(dataSourceFactory)

    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    private var retriesLeft = MAX_RETRIES
    private var networkRetries = 0
    private var retryJob: Job? = null
    private var restoredForMediaId: String? = null
    private var currentItem: MediaItem? = null
    private var hintIndex = 0
    private var lastSubtitles: List<ExternalSubtitle> = emptyList()
    private var prefAudioLang = ""
    private var prefSubLang = ""

    private var autoBackup = true
    private var sources: List<StreamSource> = emptyList()
    private var sourceIdx = 0
    private var drmAlt = false
    private var drmAltTried = false
    private var drmAltPending = false
    private var failoverCount = 0
    private var bufferingSince = 0L
    private val lastGoodSource = HashMap<Long, Int>()
    private var noticeJob: Job? = null
    private var resolveJob: Job? = null

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _state.update { it.copy(isPlaying = isPlaying) }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED && torrent.hasNextFile) {
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    if (player.playbackState == Player.STATE_ENDED && torrent.hasNextFile) torrentPlayNext()
                }, 400L)
            }
            _state.update {
                it.copy(
                    isBuffering = playbackState == Player.STATE_BUFFERING || retryJob?.isActive == true,
                    duration = player.duration.coerceAtLeast(0L),
                )
            }
            if (playbackState == Player.STATE_READY) {
                retriesLeft = MAX_RETRIES
                networkRetries = 0
                retryJob?.cancel()
                failoverCount = 0
                rememberGoodSource()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            handleError(error)
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            _state.update {
                it.copy(
                    videoWidth = videoSize.width,
                    videoHeight = videoSize.height,
                    videoAspect = if (videoSize.height > 0) {
                        videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                    } else {
                        0f
                    },
                )
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            val video = ArrayList<Tracks.Group>()
            val audio = ArrayList<Tracks.Group>()
            for (g in tracks.groups) when (g.type) {
                C.TRACK_TYPE_VIDEO -> video += g
                C.TRACK_TYPE_AUDIO -> audio += g
            }
            val keys = currentKeys()
            _state.update {
                it.copy(tracks = TrackInfo(video, audio, keys.first, keys.second))
            }
            restoreIfNewMedia(tracks)
        }
    }

    // DIAG disabled. Re-enable body to restore logging.
    private fun diag(msg: String) {
        // no-op
    }

    private fun diagReset() {
        // no-op
    }

    private val analyticsListener = object : AnalyticsListener {
        override fun onDrmSessionAcquired(eventTime: AnalyticsListener.EventTime, state: Int) {
            diag("drm session acquired")
        }

        override fun onDrmKeysLoaded(eventTime: AnalyticsListener.EventTime) {
            diag("drm keys loaded")
        }

        override fun onDrmSessionManagerError(eventTime: AnalyticsListener.EventTime, error: Exception) {
            diag("drm manager error: ${error.javaClass.simpleName}: ${error.message}")
        }

        override fun onVideoCodecError(eventTime: AnalyticsListener.EventTime, videoCodecError: Exception) {
            diag("video codec error: ${videoCodecError.javaClass.simpleName}: ${videoCodecError.message}")
        }

        override fun onAudioCodecError(eventTime: AnalyticsListener.EventTime, audioCodecError: Exception) {
            diag("audio codec error: ${audioCodecError.javaClass.simpleName}: ${audioCodecError.message}")
        }

        override fun onLoadStarted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData,
        ) {
            val host = loadEventInfo.uri.host.orEmpty()
            val path = loadEventInfo.uri.encodedPath?.take(28) ?: ""
            diag("load start $host$path")
        }

        override fun onLoadCompleted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData,
        ) {
            diag("load done ${loadEventInfo.bytesLoaded}B ${loadEventInfo.loadDurationMs}ms")
        }

        override fun onLoadCanceled(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData,
        ) {
            diag("load cancel")
        }

        override fun onDownstreamFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            mediaLoadData: MediaLoadData,
        ) {
            val f = mediaLoadData.trackFormat ?: return
            if (mediaLoadData.trackType == C.TRACK_TYPE_VIDEO ||
                mediaLoadData.trackType == C.TRACK_TYPE_AUDIO
            ) {
                diag("fmt ${f.sampleMimeType} ${f.width}x${f.height} drm=${f.drmInitData != null}")
            }
        }

        override fun onLoadError(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData,
            error: IOException,
            wasCanceled: Boolean,
        ) {
            diag("load error ${loadEventInfo.uri.host}: ${error.javaClass.simpleName} ${error.message ?: ""}")
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            diag("video ${format.sampleMimeType} ${format.width}x${format.height} codecs=${format.codecs} drm=${format.drmInitData != null}")
        }

        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            diag("audio ${format.sampleMimeType} ch=${format.channelCount} drm=${format.drmInitData != null}")
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            diag("video decoder $decoderName")
            _state.update { it.copy(videoDecoder = decoderName) }
        }

        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            _state.update { it.copy(audioDecoder = decoderName) }
        }

        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long,
        ) {
            _state.update { it.copy(droppedFrames = it.droppedFrames + droppedFrames) }
        }
    }

    private var bufferMs = DEFAULT_BUFFER_MS

    var player: ExoPlayer = createPlayer(bufferMs)
        private set

    /**
     * Settings-এর "Buffer Time" = cushion (জমানো বাফারের গভীরতা)।
     *  - চালু হওয়ার গতি (forPlayback) স্লাইডারে বাঁধা নয়: সবসময় ~১ সেকেন্ডেই শুরু।
     *  - min = স্লাইডারের মান, max = তার দ্বিগুণ (সর্বোচ্চ ৬০ s)।
     *  - মেমোরি সীমা ৬৪ MB, যাতে ছোট RAM-এর বক্সে OOM না হয়।
     */
    private fun createPlayer(bufferMs: Int): ExoPlayer {
        val minMs = bufferMs.coerceAtLeast(2_000)
        val maxMs = (minMs * 2).coerceAtMost(60_000).coerceAtLeast(minMs)
        val forPlaybackMs = minOf(1_000, minMs)
        val afterRebufferMs = minOf(2_500, minMs)
        val renderersFactory = DefaultRenderersFactory(appContext)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)
return ExoPlayer.Builder(appContext, renderersFactory)
    .setMediaSourceFactory(
        RedirectAwareMediaSourceFactory(dataSourceFactory, drmProvider),
    )
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(minMs, maxMs, forPlaybackMs, afterRebufferMs)
                    .setTargetBufferBytes(64 * 1024 * 1024)
                    .build(),
            )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
            .also {
                it.addListener(playerListener)
                it.addAnalyticsListener(analyticsListener)
            }
    }

    init {
        Log.i(TAG, "FFmpeg audio decoders available: ${androidx.media3.decoder.ffmpeg.FfmpegLibrary.isAvailable()}")
        scope.launch {
            var sinceSave = 0
            while (isActive) {
                _state.update {
                    it.copy(
                        position = player.currentPosition.coerceAtLeast(0L),
                        duration = player.duration.coerceAtLeast(0L),
                    )
                }
                if (++sinceSave >= 20) {
                    sinceSave = 0
                    if (player.isPlaying) saveProgress()
                }

                if (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING) {
                    val now = SystemClock.elapsedRealtime()
                    if (bufferingSince == 0L) bufferingSince = now
                    val stalledMs = now - bufferingSince

                    if (stalledMs >= STALL_MS && sources.size > 1) {
                        bufferingSince = 0L
                        tryFailover("stalled")
                    } else if (stalledMs >= SINGLE_SOURCE_STALL_MS && sources.size <= 1) {
                        bufferingSince = 0L
                        Log.w(TAG, "stalled ${SINGLE_SOURCE_STALL_MS / 1000}s single source — surfacing error")
                        _state.update {
                            it.copy(
                                error = "Stream is stuck. The source may be encrypted, geo-blocked, or unreachable.",
                                isBuffering = false,
                            )
                        }
                    }
                } else {
                    bufferingSince = 0L
                }

                delay(500L)
            }
        }

        scope.launch {
            settings.flow.collect { s ->
                _state.update {
                    it.copy(
                        aspectMode = s.aspectMode,
                        seekStepMs = s.seekStepMs.toLong(),
                    )
                }
                autoBackup = s.autoBackup
                if (s.audioLang != prefAudioLang || s.subtitleLang != prefSubLang) {
                    prefAudioLang = s.audioLang
                    prefSubLang = s.subtitleLang
                    applyLanguagePrefs()
                }
            }
        }

        // Buffer Time বদলালে প্লেয়ার নতুন করে বানাতে হয়। স্লাইডারে D-pad চেপে ধরলে
        // বারবার rebuild ঠেকাতে debounce: মান থামার ৬০০ ms পরে একবারই।
        scope.launch {
            settings.flow
                .map { it.bufferTimeMs }
                .distinctUntilChanged()
                .debounce(600L)
                .collect { ms ->
                    if (ms != bufferMs) {
                        bufferMs = ms
                        rebuildPlayer()
                    }
                }
        }
    }

    private fun rebuildPlayer() {
        val item = player.currentMediaItem
        val live = player.isCurrentMediaItemLive
        val position = player.currentPosition
        val playWhenReady = player.playWhenReady
        val volume = player.volume

        player.removeListener(playerListener)
        player.release()
        player = createPlayer(bufferMs)
        applyLanguagePrefs()
        restoredForMediaId = null
        player.volume = volume
        player.playWhenReady = playWhenReady
        if (item != null) {
            player.setMediaItem(item, if (live) C.TIME_UNSET else position)
            player.prepare()
        }
    }

    fun play(
        channel: ChannelEntity,
        force: Boolean = false,
        resumeAtMs: Long = C.TIME_UNSET,
        subtitles: List<ExternalSubtitle> = emptyList(),
    ) {
        val same = _state.value.current?.id == channel.id
        if (!force && same && _state.value.error == null && player.playbackState != Player.STATE_IDLE) return

        saveProgress()

        diagReset()
        sources = channel.allSources()
        if (force && same && _state.value.error != null) lastGoodSource.remove(channel.id)
        val start = lastGoodSource[channel.id]?.takeIf { it in sources.indices } ?: 0
        failoverCount = 0
        bufferingSince = 0L
        startSource(channel, start, resumeAtMs, subtitles, notice = null)
    }

    private fun startSource(
        channel: ChannelEntity,
        idx: Int,
        resumeAtMs: Long,
        subtitles: List<ExternalSubtitle>,
        notice: String?,
        resolved: ResolvedStream? = null,
    ) {
        val src = sources.getOrNull(idx) ?: StreamSource(channel.streamUrl, channel.drmScheme, channel.drmLicense)
        sourceIdx = idx.coerceIn(0, (sources.size - 1).coerceAtLeast(0))

        // Add-on লিংক (addon-resolve://...) হলে আগে resolveStream() চালিয়ে আসল লিংক বের করা হবে
        if (resolved == null) resolveJob?.cancel()
        val (srcUrl, srcHeaders) = splitHeaders(src.url)
        if (resolved == null && (AddonResolver.isResolvable(srcUrl) || WebEntry.isWeb(srcUrl) || MagnetUtil.isMagnet(srcUrl))) {
            beginResolve(channel, idx, srcUrl, resumeAtMs, subtitles, notice)
            return
        }
        // সাধারণ লিংক চালানোর আগে আগের টরেন্ট (থাকলে) বন্ধ ও ফাইল মোছা
        if (resolved == null) {
            torrent.stop()
            if (_state.value.torrentHasNext) _state.update { it.copy(torrentHasNext = false) }
        }

        retryJob?.cancel()
        retriesLeft = MAX_RETRIES
        networkRetries = 0
        hintIndex = 0
        restoredForMediaId = null
        lastSubtitles = subtitles
        if (drmAltPending) {
            drmAltPending = false
        } else {
            drmAlt = false
            drmAltTried = false
        }

        // URL header আগে পার্স করে EFFECTIVE drmScheme/drmLicense বের করা
        // (URL-এর override entity-র ফিল্ডের চেয়ে অগ্রাধিকার পায়)।
        val resolvedParts = resolved?.let { splitHeaders(it.url) }
        val rawUrl = resolvedParts?.first ?: srcUrl
        val rawHeaders = srcHeaders + (resolvedParts?.second ?: emptyMap()) + (resolved?.headers ?: emptyMap())

        val drmScheme = resolved?.drmScheme
            ?: rawHeaders.entries
                .firstOrNull { it.key.equals("drmScheme", ignoreCase = true) }?.value
            ?: src.drmScheme
        val drmLicense = resolved?.drmLicense
            ?: rawHeaders.entries
                .firstOrNull { it.key.equals("drmLicense", ignoreCase = true) }?.value
            ?: src.drmLicense

        val cleanHeaders = rawHeaders.filterKeys {
            !it.equals("drmScheme", ignoreCase = true) &&
                !it.equals("drmLicense", ignoreCase = true)
        }
        requestHeaders = cleanHeaders

        // cencContext রিসেট:
        //   • ClearKey নয়              → null
        //   • ClearKey + CDM আছে        → null (CDM নিজেই ডিক্রিপ্ট করে)
        //   • ClearKey + CDM নেই        → রিসেট নয় (buildMediaItem key বসাবে)
        val isClearKey = !drmScheme.isNullOrBlank() &&
            drmScheme.lowercase().contains("clearkey")
        val cdmSupported = isClearKey && runCatching {
            MediaDrm.isCryptoSchemeSupported(C.CLEARKEY_UUID)
        }.getOrDefault(false)

        if (!isClearKey || cdmSupported) {
            cencContext.set(null)
        }

        _state.update {
            it.copy(
                current = channel,
                isBuffering = true,
                error = null,
                position = 0L,
                duration = 0L,
                videoWidth = 0,
                videoHeight = 0,
                videoAspect = 0f,
                videoDecoder = null,
                audioDecoder = null,
                droppedFrames = 0,
                drmInfo = drmInfoFor(drmScheme),
                sourceIndex = sourceIdx,
                sourceCount = sources.size.coerceAtLeast(1),
                sourceNotice = notice,
            )
        }
        if (notice != null) scheduleNoticeClear()

        val item = try {
            buildMediaItem(channel.id.toString(), rawUrl, cleanHeaders, drmScheme, drmLicense, subtitles)
        } catch (e: DrmSetupException) {
            Log.e(TAG, "DRM setup failed: ${e.message}")
            if (tryFailover("drm setup")) return
            fail(e.message ?: "DRM setup failed")
            return
        } catch (e: Throwable) {
            Log.e(TAG, "Playback start failed: ${e.message}", e)
            if (tryFailover("start failed")) return
            fail("Playback failed: ${e.message}")
            return
        }

        currentItem = item
        Log.i(TAG, "start src ${idx + 1}/${sources.size} drm=${drmScheme ?: "none"} alt=$drmAlt host=${rawUrl.substringAfter("://").substringBefore('/')}")
        applyLanguagePrefs()
        if (resumeAtMs != C.TIME_UNSET) player.setMediaItem(item, resumeAtMs) else player.setMediaItem(item)
        player.prepare()
        player.playWhenReady = true
    }

    /** প্লে-টাইম লিংক রিজলভ: সফল হলে [startSource] আবার resolved সহ চলে; ব্যর্থ হলে ব্যাকআপ সোর্স বা এরর। */
    private fun beginResolve(
        channel: ChannelEntity,
        idx: Int,
        refUrl: String,
        resumeAtMs: Long,
        subtitles: List<ExternalSubtitle>,
        notice: String?,
    ) {
        retryJob?.cancel()
        lastSubtitles = subtitles
        player.pause()
        _state.update {
            it.copy(
                current = channel,
                isBuffering = true,
                error = null,
                position = 0L,
                duration = 0L,
                videoWidth = 0,
                videoHeight = 0,
                videoAspect = 0f,
                videoDecoder = null,
                audioDecoder = null,
                droppedFrames = 0,
                drmInfo = null,
                sourceIndex = sourceIdx,
                sourceCount = sources.size.coerceAtLeast(1),
                sourceNotice = notice,
            )
        }
        if (notice != null) scheduleNoticeClear()

        resolveJob = scope.launch {
            val r = try {
                val first = when {
                    MagnetUtil.isMagnet(refUrl) -> null
                    WebEntry.isWeb(refUrl) -> webPlay.resolve(refUrl, channel.name)
                    else -> addonResolver.resolve(refUrl, channel.name, channel.tvgId, null)
                }
                // সরাসরি magnet, অথবা add-on/ওয়েব রিজলভ করে magnet ফেরত দিলে — টরেন্ট ইঞ্জিন দিয়ে লুপব্যাক URL
                val magnet = if (MagnetUtil.isMagnet(refUrl)) refUrl
                    else first?.url?.takeIf { MagnetUtil.isMagnet(it) }
                if (magnet != null) {
                    torrent.resolve(magnet, { msg -> _state.update { it.copy(sourceNotice = msg) } }, ::askTorrentFile)
                } else { torrent.stop(); first!! }
            } catch (e: CancellationException) {
                throw e
            } catch (e: com.streambd.iptv.torrent.TorrentCancelled) {
                torrent.stop()
                _state.update { it.copy(isBuffering = false, sourceNotice = null) }
                return@launch
            } catch (e: Throwable) {
                Log.w(TAG, "add-on resolve failed: ${e.message}")
                if (tryFailover("resolve failed")) return@launch
                fail("Could not get the stream: ${e.message ?: "add-on error"}")
                return@launch
            }
            // সিজন-প্যাকে প্রতিটি ফাইলের আলাদা অবস্থান নেই; ম্যাগনেট এন্ট্রির পুরনো অবস্থান থেকে চালাবে না
            val resume = if (torrent.isMultiFile) C.TIME_UNSET else resumeAtMs
            startSource(channel, idx, resume, subtitles, notice, resolved = r)
            _state.update { it.copy(torrentHasNext = torrent.hasNextFile) }
        }
    }

    private var torrentChoice: kotlinx.coroutines.CompletableDeferred<Int?>? = null

    /** ইঞ্জিন একাধিক ফাইল পেলে UI-তে তালিকা দেখিয়ে ইউজারের বাছাই (বাতিল হলে null) ফেরত দেয়। */
    private suspend fun askTorrentFile(list: List<com.streambd.iptv.torrent.TorrentFileInfo>): Int? {
        val d = kotlinx.coroutines.CompletableDeferred<Int?>()
        torrentChoice = d
        _state.update { it.copy(torrentChoices = list, sourceNotice = null) }
        return try { d.await() } finally {
            torrentChoice = null
            _state.update { it.copy(torrentChoices = null) }
        }
    }

    /** ডায়ালগ থেকে ফাইল বাছা (key) বা বাতিল (null)। */
    fun chooseTorrentFile(key: Int?) { torrentChoice?.complete(key) }

    /** একই টরেন্টের পরের ফাইল (এপিসোড) চালায়। */
    fun torrentPlayNext() {
        if (!torrent.hasNextFile || resolveJob?.isActive == true) return
        val ch = _state.value.current ?: return
        player.pause()
        _state.update {
            it.copy(isBuffering = true, error = null, position = 0L, duration = 0L, torrentHasNext = false, sourceNotice = null)
        }
        resolveJob = scope.launch {
            val r = try {
                torrent.playNextFile { msg -> _state.update { it.copy(sourceNotice = msg) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                fail("Could not get the next file: ${e.message ?: "torrent error"}")
                return@launch
            }
            if (r == null) { _state.update { it.copy(isBuffering = false) }; return@launch }
            startSource(ch, sourceIdx, C.TIME_UNSET, lastSubtitles, null, resolved = r)
            _state.update { it.copy(torrentHasNext = torrent.hasNextFile) }
        }
    }

    private fun tryFailover(why: String): Boolean {
        val ch = _state.value.current ?: return false
        if (!autoBackup || sources.size <= 1 || failoverCount >= sources.size - 1) return false
        failoverCount++
        val next = (sourceIdx + 1) % sources.size
        Log.i(TAG, "Backup failover: source ${sourceIdx + 1} -> ${next + 1} ($why)")
        startSource(ch, next, C.TIME_UNSET, lastSubtitles, notice = "Switching to source ${next + 1} of ${sources.size}")
        return true
    }

    fun cycleSource() {
        val ch = _state.value.current ?: return
        if (sources.size <= 1) return
        failoverCount = 0
        val next = (sourceIdx + 1) % sources.size
        startSource(ch, next, C.TIME_UNSET, lastSubtitles, notice = "Source ${next + 1} of ${sources.size}")
    }

    private fun scheduleNoticeClear() {
        noticeJob?.cancel()
        noticeJob = scope.launch {
            delay(3_000L)
            _state.update { it.copy(sourceNotice = null) }
        }
    }

    private fun rememberGoodSource() {
        val id = _state.value.current?.id ?: return
        if (sources.size <= 1) return
        if (sourceIdx == 0) lastGoodSource.remove(id) else lastGoodSource[id] = sourceIdx
    }

    private fun isOnline(): Boolean = try {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            true
        } else {
            cm.getNetworkCapabilities(cm.activeNetwork)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }
    } catch (e: Exception) {
        true
    }

    fun recoverWith(fresh: ChannelEntity) {
        val s = _state.value
        val cur = s.current ?: return
        if (cur.id != fresh.id || (cur.allSources() == fresh.allSources())) return
        if (s.error == null && !(s.isBuffering && !s.isPlaying)) return
        val resume = if (!player.isCurrentMediaItemLive && player.currentPosition > 5_000L) {
            player.currentPosition
        } else {
            C.TIME_UNSET
        }
        play(fresh, force = true, resumeAtMs = resume, subtitles = lastSubtitles)
    }

    private fun buildMediaItem(
        mediaId: String,
        url: String,
        headers: Map<String, String>,
        drmScheme: String?,
        drmLicense: String?,
        subtitles: List<ExternalSubtitle> = emptyList(),
    ): MediaItem {
        val builder = MediaItem.Builder().setUri(url).setMediaId(mediaId)
        guessMimeType(url)?.let { builder.setMimeType(it) }
        if (subtitles.isNotEmpty()) {
            builder.setSubtitleConfigurations(
                subtitles.map { s ->
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(s.url))
                        .setMimeType(subtitleMime(s.url))
                        .setLanguage(s.language)
                        .setLabel(s.label)
                        .build()
                },
            )
        }

        if (!drmScheme.isNullOrBlank() && !drmLicense.isNullOrBlank()) {
            val scheme = drmScheme.lowercase()
            val uuid = when {
                scheme.contains("widevine") -> C.WIDEVINE_UUID
                scheme.contains("playready") -> C.PLAYREADY_UUID
                scheme.contains("clearkey") -> C.CLEARKEY_UUID
                else -> null
            } ?: throw DrmSetupException("Unknown DRM type: $drmScheme")

            val frameworkSupported = MediaDrm.isCryptoSchemeSupported(uuid)

            // CDM ছাড়া ডিভাইসে (TX3 Mini / Amlogic) ClearKey → সফটওয়্যার CENC ডিক্রিপশন।
            // license_key-এর তিনটি রূপ সমর্থিত:
            //   1. inline hex:      "kidhex:keyhex" বা "kid1:key1,kid2:key2"
            //   2. inline JSON/JWK: "{\"keys\":[...]}"
            //   3. license URL:     "https://host/clearkey/results.php?keyid=..&key=.."
            if (!frameworkSupported && uuid == C.CLEARKEY_UUID) {
                val licenseText = drmLicense.substringBefore('|').trim()
                val isUrlLicense = licenseText.startsWith("http://", ignoreCase = true) ||
                    licenseText.startsWith("https://", ignoreCase = true)

                val keyBytes: ByteArray
                if (isUrlLicense) {
                    val fromUrl = ClearKeys.parseKeyMapFromLicenseUrl(licenseText)
                    if (fromUrl != null) {
                        keyBytes = fromUrl
                        ClearKeys.buildLicenseJsonFromUrl(licenseText)?.let {
                            drmProvider.setClearKeys(mediaId, it)
                        }
                        Log.i(
                            TAG,
                            "ClearKey URL license parsed inline " +
                                "(keyid/key in query, key=${keyBytes.size}B)",
                        )
                    } else {
                        Log.w(
                            TAG,
                            "ClearKey URL license has no inline kid/key: $licenseText",
                        )
                        throw DrmSetupException(
                            "This ClearKey license uses a POST-based server " +
                                "which requires the system ClearKey CDM. " +
                                "Not supported on this device.",
                        )
                    }
                } else {
                    val licenseJson = ClearKeys.toLicenseJson(licenseText)
                        ?: throw DrmSetupException(
                            "Invalid ClearKey. Use kid:key (32 hex characters each) " +
                                "or a license URL with ?keyid=..&key=.. params.",
                        )
                    val parsed = ClearKeys.parseKeyMap(licenseJson)
                        ?: throw DrmSetupException("ClearKey license missing usable key.")
                    keyBytes = parsed
                    drmProvider.setClearKeys(mediaId, licenseJson)
                    Log.i(TAG, "ClearKey inline license parsed (key=${keyBytes.size}B)")
                }

                cencContext.set(keyBytes)
                Log.i(
                    TAG,
                    "ClearKey CDM unavailable — enabling software CENC decryption " +
                        "(model=${Build.MODEL})",
                )

                // লাইভ এজ থেকে একটু পেছনে চালানো: বাফার জমার জায়গা থাকে, আর পুরনো
                // সেগমেন্ট CDN ক্যাশে থাকে বলে দ্রুত নামে। Buffer Time স্লাইডারের সাথে বাড়ে।
                val liveOffsetMs = (bufferMs + 10_000L).coerceAtMost(45_000L)
                builder.setLiveConfiguration(
                    MediaItem.LiveConfiguration.Builder()
                        .setTargetOffsetMs(liveOffsetMs)
                        .build(),
                )

                builder.setDrmConfiguration(
                    MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID)
                        .setMultiSession(drmAlt)
                        .setPlayClearContentWithoutKey(true)
                        .build(),
                )
                return builder.build()
            }

            if (!frameworkSupported) {
                throw DrmSetupException("This device does not support $drmScheme DRM.")
            }

            val license = drmLicense.substringBefore('|').trim()
            val isUrl = license.startsWith("http://", ignoreCase = true) ||
                license.startsWith("https://", ignoreCase = true)

            if (uuid == C.CLEARKEY_UUID && !isUrl) {
                val json = ClearKeys.toLicenseJson(license)
                    ?: throw DrmSetupException("Invalid ClearKey. Use kid:key (32 hex characters each).")
                drmProvider.setClearKeys(mediaId, json)
                builder.setDrmConfiguration(
                    MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID)
                        .setMultiSession(drmAlt)
                        .setPlayClearContentWithoutKey(true)
                        .build(),
                )
            } else {
                builder.setDrmConfiguration(
                    MediaItem.DrmConfiguration.Builder(uuid)
                        .setLicenseUri(license)
                        .setLicenseRequestHeaders(headers)
                        .setMultiSession(!drmAlt)
                        .setPlayClearContentWithoutKey(true)
                        .build(),
                )
            }
        }
        return builder.build()
    }

    private fun applyLanguagePrefs() {
        val b = player.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage(prefAudioLang.takeIf { it.isNotBlank() })
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        when (prefSubLang) {
            "" -> b.setPreferredTextLanguage(null).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            "off" -> b.setPreferredTextLanguage(null).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            else -> b.setPreferredTextLanguage(prefSubLang)
                .setSelectUndeterminedTextLanguage(true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
        }
        player.trackSelectionParameters = b.build()
    }

    private fun drmInfoFor(scheme: String?): String? {
        if (scheme.isNullOrBlank()) return null
        val s = scheme.lowercase()
        val (name, uuid) = when {
            s.contains("widevine") -> "Widevine" to C.WIDEVINE_UUID
            s.contains("playready") -> "PlayReady" to C.PLAYREADY_UUID
            s.contains("clearkey") -> "ClearKey" to C.CLEARKEY_UUID
            else -> return scheme
        }
        val ok = runCatching { MediaDrm.isCryptoSchemeSupported(uuid) }.getOrDefault(false)
        return when {
            ok -> "$name (device supported)"
            uuid == C.CLEARKEY_UUID -> "$name (software decryptor)"
            else -> "$name (NOT supported)"
        }
    }

    private fun subtitleMime(url: String): String {
        val path = url.lowercase().substringBefore('?').substringBefore('#')
        return when {
            path.endsWith(".vtt") -> MimeTypes.TEXT_VTT
            path.endsWith(".ass") || path.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            else -> MimeTypes.APPLICATION_SUBRIP
        }
    }

    private fun guessMimeType(url: String): String? {
        val lower = url.lowercase()
        val path = lower.substringBefore('?').substringBefore('#')
        return when {
            path.endsWith(".mpd") || "format=mpd" in lower || "type=mpd" in lower -> MimeTypes.APPLICATION_MPD
            path.endsWith(".ism") || ".ism/manifest" in path -> MimeTypes.APPLICATION_SS
            else -> null
        }
    }

    private fun fail(message: String) {
        _state.update { it.copy(error = message, isBuffering = false) }
    }

    fun playCatchup(channel: ChannelEntity, catchupUrl: String) {
        if (catchupUrl.isBlank()) return

        retryJob?.cancel()
        retriesLeft = MAX_RETRIES
        networkRetries = 0
        hintIndex = 0
        restoredForMediaId = null
        sources = emptyList()
        sourceIdx = 0

        val (rawUrl, rawHeaders) = splitHeaders(catchupUrl)
        val cleanHeaders = rawHeaders.filterKeys {
            !it.equals("drmScheme", ignoreCase = true) && !it.equals("drmLicense", ignoreCase = true)
        }
        requestHeaders = cleanHeaders

        _state.update {
            it.copy(
                current = channel,
                isBuffering = true,
                error = null,
                position = 0L,
                duration = 0L,
                videoWidth = 0,
                videoHeight = 0,
                videoAspect = 0f,
                videoDecoder = null,
                audioDecoder = null,
                droppedFrames = 0,
                drmInfo = null,
                sourceIndex = 0,
                sourceCount = 1,
                sourceNotice = null,
            )
        }

        try {
            val builder = MediaItem.Builder()
                .setUri(rawUrl)
                .setMediaId(channel.id.toString())
            guessMimeType(rawUrl)?.let { builder.setMimeType(it) }
            val item = builder.build()

            currentItem = item
            applyLanguagePrefs()
            player.setMediaItem(item)
            player.prepare()
            player.playWhenReady = true
        } catch (e: Throwable) {
            Log.e(TAG, "Catchup start failed: ${e.message}", e)
            fail("Catchup failed: ${e.message}")
        }
    }

    fun retry() {
        _state.value.current?.let { play(it, force = true, subtitles = lastSubtitles) }
    }

    fun stopAndClear() {
        saveProgress()
        retryJob?.cancel()
        resolveJob?.cancel()
        requestHeaders = emptyMap()
        currentItem = null
        sources = emptyList()
        sourceIdx = 0
        failoverCount = 0
        player.stop()
        torrent.stop()
        torrentChoice?.complete(null)
        cencContext.set(null)
        player.clearMediaItems()
        _state.update {
            it.copy(
                torrentHasNext = false,
                current = null,
                sourceIndex = 0,
                sourceCount = 1,
                sourceNotice = null,
                isPlaying = false,
                isBuffering = false,
                position = 0L,
                duration = 0L,
                error = null,
                videoWidth = 0,
                videoHeight = 0,
                videoAspect = 0f,
            )
        }
    }

    fun togglePlayPause() {
        when {
            player.playbackState == Player.STATE_IDLE -> retry()
            player.isPlaying -> { saveProgress(); player.pause() }
            else -> player.play()
        }
    }

    fun pause() {
        if (player.isPlaying) {
            saveProgress()
            player.pause()
        }
    }

    private fun saveProgress() {
        val ch = _state.value.current ?: return
        if (ch.kind != "MOVIE" && ch.kind != "SERIES") return
        if (player.isCurrentMediaItemLive) return
        val duration = player.duration
        if (duration == C.TIME_UNSET || duration <= 0L) return
        val position = player.currentPosition
        scope.launch { runCatching { progress.save(ch, position, duration) } }
    }

    fun setFullscreen(on: Boolean) { _state.update { it.copy(isFullscreen = on) } }
    fun setAspectMode(mode: AspectMode) { _state.update { it.copy(aspectMode = mode) } }
    fun clearError() { _state.update { it.copy(error = null) } }

    private fun handleError(error: PlaybackException) {
        Log.e(TAG, "Player error ${error.errorCodeName}: ${error.cause?.message}", error)
        retryJob?.cancel()

        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            player.seekToDefaultPosition()
            player.prepare()
            return
        }

        val item = currentItem
        val formatGuessWrong = error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED
        if (formatGuessWrong && item != null) {
            val tried = item.localConfiguration?.mimeType
            while (hintIndex < FORMAT_HINTS.size && FORMAT_HINTS[hintIndex] == tried) hintIndex++
            if (hintIndex < FORMAT_HINTS.size) {
                val hinted = item.buildUpon().setMimeType(FORMAT_HINTS[hintIndex++]).build()
                currentItem = hinted
                player.setMediaItem(hinted)
                player.prepare()
                return
            }
        }

        val hasDrm = item?.localConfiguration?.drmConfiguration != null
        val drmError = error.errorCode in 6000..6999 &&
            error.errorCode != PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED
        val cur = _state.value.current
        if (hasDrm && drmError && !drmAltTried && cur != null) {
            drmAltTried = true
            drmAlt = !drmAlt
            drmAltPending = true
            Log.w(TAG, "DRM error ${error.errorCodeName}: retrying with alternate session mode (alt=$drmAlt)")
            val resume = if (!player.isCurrentMediaItemLive && player.currentPosition > 5_000L) player.currentPosition else C.TIME_UNSET
            startSource(cur, sourceIdx, resume, lastSubtitles, notice = null)
            return
        }

        val connectionError = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        if (!(connectionError && !isOnline()) && tryFailover("error ${error.errorCodeName}")) return

        if (error.errorCode in 6000..6999) {
            _state.update { it.copy(error = describe(error), isBuffering = false) }
            return
        }

        val networkDown = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        if (networkDown && networkRetries < 12) {
            val wait = minOf(2_000L * (networkRetries + 1), 10_000L)
            networkRetries++
            _state.update { it.copy(isBuffering = true) }
            retryJob = scope.launch {
                delay(wait)
                player.prepare()
            }
            return
        }

        val cause = error.cause
        val clientError = cause is HttpDataSource.InvalidResponseCodeException &&
            cause.responseCode in 400..499
        if (!clientError && retriesLeft > 0) {
            val attempt = MAX_RETRIES - retriesLeft
            retriesLeft--
            _state.update { it.copy(isBuffering = true) }
            retryJob = scope.launch {
                delay(1_000L shl attempt)
                player.prepare()
            }
        } else {
            _state.update { it.copy(error = describe(error), isBuffering = false) }
        }
    }

    private fun describe(error: PlaybackException): String {
        val cause = error.cause
        return when {
            cause is HttpDataSource.InvalidResponseCodeException ->
                "Stream not available (HTTP ${cause.responseCode})"
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                "Can't reach the stream. Check your connection."
            error.errorCode == PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED ->
                "DRM error: could not get the license." + causeDetail(error)
            error.errorCode in 6000..6999 ->
                "DRM error (${error.errorCodeName})" + causeDetail(error)
            else -> "Playback failed (${error.errorCodeName})" + causeDetail(error)
        }
    }

    private fun causeDetail(error: PlaybackException): String {
        var t: Throwable? = error.cause
        var last: Throwable? = null
        var depth = 0
        while (t != null && depth++ < 8) {
            last = t
            t = t.cause
        }
        val root = last ?: return ""
        val msg = (root.message ?: "").replace('\n', ' ').trim().take(110)
        return " [${root.javaClass.simpleName}${if (msg.isNotEmpty()) ": $msg" else ""}]"
    }

    private fun splitHeaders(raw: String): Pair<String, Map<String, String>> {
        val bar = raw.indexOf('|')
        if (bar < 0) return raw to emptyMap()

        val headers = LinkedHashMap<String, String>()
        for (segment in raw.substring(bar + 1).split('|')) {
            val eq = segment.indexOf('=')
            val colon = segment.indexOf(':')
            if (colon > 0 && (eq < 0 || colon < eq)) {
                val key = segment.substring(0, colon).trim()
                val value = segment.substring(colon + 1).trim()
                if (key.isNotEmpty() && key.none { it.isWhitespace() }) headers[key] = value
            } else {
                for (pair in segment.split('&')) {
                    val e = pair.indexOf('=')
                    if (e <= 0) continue
                    val key = pair.substring(0, e).trim()
                    val rawValue = pair.substring(e + 1)
                    val value = runCatching { URLDecoder.decode(rawValue, "UTF-8") }.getOrDefault(rawValue)
                    if (key.isNotEmpty()) headers[key] = value.trim()
                }
            }
        }
        return raw.substring(0, bar) to headers
    }

    fun applyTrackChoice(type: Int, choice: TrackChoice) {
        val b = player.trackSelectionParameters.buildUpon()
        when (choice) {
            TrackChoice.None -> b.setTrackTypeDisabled(type, true)
            TrackChoice.Auto -> b.setTrackTypeDisabled(type, false).clearOverridesOfType(type)
            is TrackChoice.Specific -> {
                val override = TrackSelectionOverride(
                    choice.group.mediaTrackGroup, choice.index
                )
                b.setTrackTypeDisabled(type, false).setOverrideForType(override)
            }
        }
        player.trackSelectionParameters = b.build()
        persist(type, choice)
        _state.update { it.copy(tracks = it.tracks.withCurrent(currentKeys())) }
    }

    private fun persist(type: Int, choice: TrackChoice) {
        scope.launch {
            when (type) {
                C.TRACK_TYPE_VIDEO -> when (choice) {
                    TrackChoice.None -> settings.setVideoTrack(TrackMode.NONE, "")
                    TrackChoice.Auto -> settings.setVideoTrack(TrackMode.AUTO, "")
                    is TrackChoice.Specific -> settings.setVideoTrack(
                        TrackMode.SPECIFIC,
                        formatKey(choice.group, choice.index),
                    )
                }
                C.TRACK_TYPE_AUDIO -> when (choice) {
                    TrackChoice.None -> settings.setAudioTrack(TrackMode.NONE, "")
                    TrackChoice.Auto -> settings.setAudioTrack(TrackMode.AUTO, "")
                    is TrackChoice.Specific -> settings.setAudioTrack(
                        TrackMode.SPECIFIC,
                        formatKey(choice.group, choice.index),
                    )
                }
            }
        }
    }

    private fun formatKey(group: Tracks.Group, index: Int): String {
        val format = group.getTrackFormat(index)
        return listOf(
            format.id.orEmpty(),
            format.sampleMimeType.orEmpty(),
            format.language.orEmpty(),
            format.label.orEmpty(),
            format.width.toString(),
            format.height.toString(),
            format.bitrate.toString()
        ).joinToString("|")
    }

    private fun currentKeys(): Pair<String?, String?> {
        val params = player.trackSelectionParameters
        val disabledTypes = params.disabledTrackTypes

        fun keyOfType(type: Int): String? {
            if (disabledTypes.contains(type)) return ""

            val hasOverride = params.overrides.keys.any { it.type == type }
            if (!hasOverride) return null

            for (group in player.currentTracks.groups) {
                if (group.type != type) continue
                val override = params.overrides[group.mediaTrackGroup] ?: continue
                for (index in override.trackIndices) {
                    if (index < group.length) {
                        return formatKey(group, index)
                    }
                }
            }
            return null
        }
        return keyOfType(C.TRACK_TYPE_VIDEO) to keyOfType(C.TRACK_TYPE_AUDIO)
    }

    private fun restoreIfNewMedia(tracks: Tracks) {
        val mediaId = player.currentMediaItem?.mediaId ?: return
        if (mediaId == restoredForMediaId) return
        if (tracks.groups.none {
                it.type == C.TRACK_TYPE_VIDEO || it.type == C.TRACK_TYPE_AUDIO
            }
        ) return
        restoredForMediaId = mediaId
        scope.launch {
            val prefs = settings.trackPrefs.first()
            applyStored(C.TRACK_TYPE_VIDEO, prefs.videoMode, prefs.videoKey)
            applyStored(C.TRACK_TYPE_AUDIO, prefs.audioMode, prefs.audioKey)
        }
    }

    private fun applyStored(type: Int, mode: TrackMode, key: String) {
        val builder = player.trackSelectionParameters.buildUpon()
        when (mode) {
            TrackMode.NONE -> builder.setTrackTypeDisabled(type, true)
            TrackMode.AUTO -> builder.setTrackTypeDisabled(type, false).clearOverridesOfType(type)
            TrackMode.SPECIFIC -> {
                for (group in player.currentTracks.groups) {
                    if (group.type != type) continue
                    for (index in 0 until group.length) {
                        if (formatKey(group, index) == key) {
                            builder.setTrackTypeDisabled(type, false)
                                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
                            player.trackSelectionParameters = builder.build()
                            return
                        }
                    }
                }
                builder.setTrackTypeDisabled(type, false).clearOverridesOfType(type)
            }
        }
        player.trackSelectionParameters = builder.build()
    }
}
// TORRENT_SEASON_PATCH
