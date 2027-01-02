@file:OptIn(UnstableApi::class)

package dev.finalish.ui.viewer

import android.content.Context
import android.net.Uri
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import dev.finalish.FinalishApp
import dev.finalish.core.util.toHex
import kotlin.math.roundToLong

/**
 * Compose-friendly wrapper around ExoPlayer. Lives in a ViewModel so playback
 * survives rotation and fullscreen transitions without re-buffering.
 */
@Stable
open class PlayerController(context: Context, private val maxBufferMs: Int = 40_000) {

    private val container = FinalishApp.container(context)

    /**
     * Built on first use: a viewer page for an image or PDF never needs one, and swiping
     * through a folder's images would otherwise keep an ExoPlayer per page.
     */
    private val exo = lazy {
        build(context).also {
            it.addListener(listener)
            it.repeatMode = if (looping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            it.volume = if (muted) 0f else 1f
            if (speed != 1f) it.playbackParameters = PlaybackParameters(speed)
        }
    }
    val player: ExoPlayer by exo

    private fun build(context: Context): ExoPlayer = run {
        val upstream = OkHttpDataSource.Factory(container.baseHttp)
        val cached = CacheDataSource.Factory()
            .setCache(container.mediaCache)
            .setUpstreamDataSourceFactory(DefaultDataSource.Factory(context, upstream))
            .setCacheKeyFactory { spec -> cacheKey(spec.uri) }
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        // If a device's preferred decoder fails on a stream, retry with the next one
        // (e.g. a software decoder) instead of surfacing "decoding failed".
        val renderers = androidx.media3.exoplayer.DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(codecSelector)
        ExoPlayer.Builder(context, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(cached))
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(2_500, maxBufferMs, 600, 1_200)
                    .build(),
            )
            .setSeekBackIncrementMs(5_000)
            .setSeekForwardIncrementMs(5_000)
            .build()
            .apply {
                setSeekParameters(SeekParameters.EXACT)
                setHandleAudioBecomingNoisy(true)
            }
    }

    var isPlaying by mutableStateOf(false); private set
    var isBuffering by mutableStateOf(false); private set
    var durationMs by mutableLongStateOf(0L); private set
    var bufferedMs by mutableLongStateOf(0L); private set
    var videoAspect by mutableFloatStateOf(16f / 9f); private set
    var frameRate by mutableFloatStateOf(0f); private set
    var speed by mutableFloatStateOf(1f); private set
    var looping by mutableStateOf(false); private set
    var muted by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set

    var hasVideo by mutableStateOf(false); private set

    /** Where the video surface sits in the window: the picture-in-picture animation starts from it. */
    var surfaceBounds by mutableStateOf<android.graphics.Rect?>(null)

    /** Nominal resolution of the rendition currently playing (1080 for 1080p). */
    var videoHeight by mutableIntStateOf(0); private set

    private var unappliedRotationDegrees: Int = 0
    private var pixelWidthHeightRatio: Float = 1f
    private var surface: TextureView? = null
    private val surfaceLayoutListener = android.view.View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        applySurfaceTransform()
    }

    /** Updated by the UI frame loop for buttery-smooth scrubber motion. */
    var positionMs by mutableLongStateOf(0L)

    private var currentUri: String? = null

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(playing: Boolean) {
            isPlaying = playing
        }

        override fun onPlaybackStateChanged(state: Int) {
            isBuffering = state == Player.STATE_BUFFERING
            if (state == Player.STATE_READY) {
                durationMs = player.duration.takeIf { it != C.TIME_UNSET } ?: 0L
                onReady?.invoke()
            }
            syncPosition()
        }

        override fun onVideoSizeChanged(size: VideoSize) {
            if (size.width > 0 && size.height > 0) {
                @Suppress("DEPRECATION")
                val rot = ((size.unappliedRotationDegrees % 360) + 360) % 360
                unappliedRotationDegrees = rot
                pixelWidthHeightRatio = size.pixelWidthHeightRatio.takeIf { it > 0f && it.isFinite() } ?: 1f
                val rotated = rot % 180 != 0
                val displayW = if (rotated) size.height.toFloat() else size.width * pixelWidthHeightRatio
                val displayH = if (rotated) size.width * pixelWidthHeightRatio else size.height.toFloat()
                videoAspect = (displayW / displayH).coerceIn(0.2f, 5f)
                // Nominal "p": 1920×804 scope and vertical 1080×1920 are both 1080p.
                videoHeight = Rendition.nominalHeight(size.width, size.height) ?: minOf(size.width, size.height)
                hasVideo = true
                applySurfaceTransform()
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (tracks.isEmpty) return
            // Audio-only media has no rate: don't keep the previous video's.
            frameRate = tracks.groups.flatMap { g -> (0 until g.length).map { g.getTrackFormat(it).frameRate } }
                .firstOrNull { it > 0f } ?: 0f
            // A picture in a codec the player doesn't know is no error for it: only the sound plays.
            if (!tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) onNoPicture?.invoke()
        }

        override fun onPlayerError(e: PlaybackException) {
            val http = generateSequence(e as Throwable) { it.cause }
                .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>().firstOrNull()
            dev.finalish.core.util.AppLog.w(
                "Playback error ${e.errorCodeName} http=${http?.responseCode} host=${http?.dataSpec?.uri?.host} " +
                    "path=${http?.dataSpec?.uri?.path?.takeLast(40)} pos=${http?.dataSpec?.position}",
                e,
            )
            // The owner may switch to another rendition (e.g. a WMA original → Frame.io's AAC), or show
            // the error while it asks for a fresh link.
            if (onError?.invoke(currentUri, e) == true) return
            error = e.errorCodeName.removePrefix("ERROR_CODE_").replace('_', ' ').lowercase()
                .replaceFirstChar { it.uppercase() }
        }

        override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
            syncPosition()
        }
    }

    /** The playhead, without building a player for media that has none (images, PDFs). */
    val currentPositionMs: Long get() = if (exo.isInitialized()) player.currentPosition else 0L

    /** Whether the user wants it playing, also while it buffers or after an error. */
    open val playWhenReady: Boolean get() = exo.isInitialized() && player.playWhenReady

    /** The loaded media's length, or 0 (also when no player was needed). */
    val currentDurationMs: Long get() = if (exo.isInitialized()) player.duration.coerceAtLeast(0L) else 0L

    /** Called with the failing URL; return true when there is no error to show (another rendition was loaded instead). */
    var onError: ((String?, PlaybackException) -> Boolean)? = null

    /** Called when Play is pressed while [error] shows. */
    var onRetry: (() -> Unit)? = null

    /** Called when what was loaded has no video track this device can play. */
    var onNoPicture: (() -> Unit)? = null

    /** Called when playback reaches [Player.STATE_READY]. */
    var onReady: (() -> Unit)? = null

    /** Reloads a (refreshed) URL at the given position, even if it was loaded before. */
    open fun reload(uri: String, positionMs: Long, play: Boolean) {
        currentUri = uri
        error = null
        frameRate = 0f
        unappliedRotationDegrees = 0
        player.setMediaItem(MediaItem.fromUri(uri.toUri()), positionMs)
        player.prepare()
        player.playWhenReady = play
    }

    open fun load(uri: String, startMs: Long = 0, autoplay: Boolean) {
        if (uri == currentUri) return
        val keepPosition = currentUri != null
        val pos = if (keepPosition) player.currentPosition else startMs
        currentUri = uri
        error = null
        // Reset previous track metadata so another version doesn't inherit stale FPS/duration/rotation.
        frameRate = 0f
        unappliedRotationDegrees = 0
        durationMs = 0L
        player.setMediaItem(MediaItem.fromUri(uri.toUri()), pos)
        player.prepare()
        player.playWhenReady = autoplay || (keepPosition && player.playWhenReady)
    }

    /** The URI currently loaded in the player, if any. */
    open val loadedUri: String? get() = currentUri

    fun attach(view: TextureView) {
        surface?.removeOnLayoutChangeListener(surfaceLayoutListener)
        surface = view
        view.addOnLayoutChangeListener(surfaceLayoutListener)
        player.setVideoTextureView(view)
        applySurfaceTransform()
        // A new surface (after a rotation) stays black while paused or ended.
        redraw()
    }

    /** Applies a rotation Matrix to [TextureView] when Media3 reports non-zero unapplied rotation. */
    private fun applySurfaceTransform() {
        val view = surface ?: return
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        val matrix = android.graphics.Matrix()
        val rot = unappliedRotationDegrees
        if (rot != 0 && w > 0f && h > 0f) {
            val cx = w / 2f
            val cy = h / 2f
            if (rot % 180 != 0) {
                matrix.postScale(h / w, w / h, cx, cy)
            }
            matrix.postRotate(rot.toFloat(), cx, cy)
        }
        view.setTransform(matrix)
    }

    /** While paused or ended, seeks to the same spot so the decoder draws the frame again (at the end, just before it). */
    fun redraw() {
        if (!exo.isInitialized() || surface == null) return
        if (!player.isPlaying && player.playbackState != androidx.media3.common.Player.STATE_IDLE) {
            val d = player.duration
            val at = player.currentPosition.let { if (d > 0) it.coerceAtMost(d - 50) else it }.coerceAtLeast(0)
            player.seekTo(at)
        }
    }

    fun detach(view: TextureView) {
        view.removeOnLayoutChangeListener(surfaceLayoutListener)
        if (surface === view) surface = null
        player.clearVideoTextureView(view)
    }

    /** Current frame at full decoded resolution, corrected for anamorphic PAR and rotation. */
    fun captureFrame(): android.graphics.Bitmap? {
        val view = surface ?: return null
        val size = player.videoSize
        @Suppress("DEPRECATION")
        val target = displayFrameSize(size.width, size.height, size.pixelWidthHeightRatio, size.unappliedRotationDegrees)
        return if (target != null) view.getBitmap(target.first, target.second) else view.bitmap
    }

    /** Pixel aspect ratio of the current video stream (1.0 for square pixels). */
    val videoPixelAspectRatio: Float get() = pixelWidthHeightRatio

    fun toggle() {
        // After an error the player has nothing prepared: play() alone would do nothing.
        if (error != null) onRetry?.let {
            player.play()
            it()
            return
        }
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        if (player.isPlaying) player.pause() else player.play()
    }

    fun play() = player.play()
    open fun pause() {
        if (exo.isInitialized()) player.pause()
    }

    open fun seekTo(ms: Long) {
        val clamped = ms.coerceIn(0, durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE)
        player.seekTo(clamped)
        positionMs = clamped
    }

    /** Scrubbing uses fast keyframe seeks; release snaps to the exact frame. */
    fun scrubTo(ms: Long, exact: Boolean) {
        player.setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
        seekTo(ms)
        if (exact) player.setSeekParameters(SeekParameters.EXACT)
    }

    fun fps(fallback: Double = 24.0): Double = frameRate.takeIf { it > 1f }?.toDouble() ?: fallback

    // The frame the last step landed on, and where: positions are whole milliseconds, so the
    // next step continues from that frame instead of re-deriving it from a rounded position.
    private var steppedFrame = -1L
    private var steppedAt = -1L

    fun stepFrames(frames: Int, fps: Double) {
        player.pause()
        val effectiveFps = fps.takeIf { it > 1.0 } ?: fps()
        val frameMs = 1000.0 / effectiveFps
        val pos = player.currentPosition
        // Frame numbers as the timecode counts them (Format.timecode rounds).
        val current = if (pos == steppedAt && steppedFrame >= 0) steppedFrame else (pos / frameMs).roundToLong()
        val target = (current + frames).coerceAtLeast(0)
        // The first whole millisecond at or after the frame's start: an exact seek shows that
        // frame, and the timecode rounds back to it. (The middle of the frame sat on the
        // timecode's rounding edge, so the label and picture jumped by 0 or 2.)
        val at = kotlin.math.ceil(target * frameMs).toLong()
        seekTo(at)
        steppedAt = positionMs
        steppedFrame = if (positionMs == at) target else -1L
    }

    fun setPlaybackSpeed(s: Float) {
        speed = s
        player.playbackParameters = PlaybackParameters(s)
    }

    fun setLoop(loop: Boolean) {
        looping = loop
        if (exo.isInitialized()) player.repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    fun setVolume(muted: Boolean) {
        this.muted = muted
        if (exo.isInitialized()) player.volume = if (muted) 0f else 1f
    }

    // Audio-only playback reports its position in coarse steps (the audio sink updates it per
    // buffer), which makes the playhead stutter. Between reports, extrapolate from the wall clock.
    private var anchorPos = -1L
    private var anchorNanos = 0L

    fun syncPosition() {
        if (!exo.isInitialized()) return
        val raw = player.currentPosition
        positionMs = if (player.isPlaying) {
            val now = System.nanoTime()
            if (raw != anchorPos) { anchorPos = raw; anchorNanos = now }
            val est = (raw + (now - anchorNanos) / 1_000_000f * speed).toLong().coerceAtMost(raw + 400)
            // Never step back by a hair when a fresh report lands slightly behind the estimate.
            if (est < positionMs && positionMs - est < 150) positionMs else est
        } else {
            anchorPos = -1L
            raw
        }
        bufferedMs = player.bufferedPosition
        if (durationMs <= 0) durationMs = player.duration.takeIf { it != C.TIME_UNSET } ?: 0L
    }

    fun release() {
        if (exo.isInitialized()) player.release()
    }

    companion object {
        /**
         * Static files on assets.frame.io are uniquely identified by their path, so the rotating
         * signature is ignored. On-the-fly streams (stream-download.frame.io/manifest/...) share
         * one path for every file and quality, so they are keyed by a SHA-256 digest of the full
         * URL rather than persisting raw signed URLs in Media3's SQLite cache index.
         */
        fun cacheKey(uri: Uri): String =
            if (uri.host == "assets.frame.io") "${uri.host}${uri.path}"
            else "stream:" + sha256Hex(uri.toString())

        private fun sha256Hex(value: String): String =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
                .toHex()
    }
}

/**
 * Target display dimensions for a captured video frame, accounting for anamorphic
 * [pixelWidthHeightRatio] (stretching the shorter/wider axis without losing resolution) and
 * [rotationDegrees] (swapping dimensions for 90°/270°).
 */
internal fun displayFrameSize(
    width: Int,
    height: Int,
    pixelWidthHeightRatio: Float = 1f,
    rotationDegrees: Int = 0,
): Pair<Int, Int>? {
    if (width <= 0 || height <= 0) return null
    val pwr = pixelWidthHeightRatio.takeIf { it > 0f && it.isFinite() } ?: 1f
    val correctedW = if (pwr >= 1f) (width * pwr).roundToLong().toInt().coerceAtLeast(1) else width
    val correctedH = if (pwr < 1f) (height / pwr).roundToLong().toInt().coerceAtLeast(1) else height
    val rotated = (((rotationDegrees % 360) + 360) % 360) % 180 != 0
    return if (rotated) correctedH to correctedW else correctedW to correctedH
}

/**
 * The Android 17 emulator's "goldfish" hardware decoders fail mid-stream for apps
 * targeting API 37 (a sepolicy gap in the emulator image), so on emulators prefer
 * the software decoders. Real devices keep the default order.
 */
private val codecSelector = androidx.media3.exoplayer.mediacodec.MediaCodecSelector { mime, secure, tunneling ->
    val infos = androidx.media3.exoplayer.mediacodec.MediaCodecUtil.getDecoderInfos(mime, secure, tunneling)
    if (android.os.Build.HARDWARE == "ranchu" || android.os.Build.HARDWARE == "goldfish") {
        infos.sortedBy { it.name.contains("goldfish") }
    } else infos
}
