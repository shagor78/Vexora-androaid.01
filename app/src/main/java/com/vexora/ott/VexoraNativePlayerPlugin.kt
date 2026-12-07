package com.vexora.ott

import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.session.MediaSession
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import kotlin.math.max
import kotlin.math.roundToInt

@OptIn(UnstableApi::class)
@CapacitorPlugin(name = "VexoraNativePlayer")
class VexoraNativePlayerPlugin : Plugin() {

    private data class TrackSlot(
        val group: Tracks.Group,
        val trackIndex: Int
    )

    private var player: ExoPlayer? = null
    private var trackSelector: DefaultTrackSelector? = null
    private var playerView: PlayerView? = null
    private var mediaSession: MediaSession? = null

    private var currentSwitchSeq: Int = 0
    private var isLiveStream: Boolean = false
    private var hasRenderedFirstFrameForSeq: Boolean = false
    private var liveWindowRecoveryAttempts: Int = 0
    private var lastReportedReadySeq: Int = -1
    private var lastLoadReusedInstance: Boolean = false
    private var lastVolume: Float = 0.9f
    private var isMuted: Boolean = false
    private var lowMemoryProfile: Boolean = false

    private val videoTrackSlots = mutableListOf<TrackSlot>()
    private val audioTrackSlots = mutableListOf<TrackSlot>()
    private val subtitleTrackSlots = mutableListOf<TrackSlot>()

    private val mainHandler = Handler(Looper.getMainLooper())
    private var progressTickScheduled = false

    private val progressRunnable = object : Runnable {
        override fun run() {
            val activePlayer = player
            if (activePlayer == null || !progressTickScheduled) return
            emitProgress(activePlayer)
            mainHandler.postDelayed(this, 500L)
        }
    }

    @PluginMethod
    fun load(call: PluginCall) {
        val url = call.getString("url")?.trim().orEmpty()
        if (url.isEmpty()) {
            call.reject("Missing stream URL")
            return
        }

        val isLive = call.getBoolean("isLive", false) ?: false
        val initialTimeSeconds = call.getDouble("initialTimeSeconds") ?: 0.0
        val shouldAutoPlay = call.getBoolean("shouldAutoPlay", true) ?: true
        val volume = (call.getDouble("volume") ?: 0.9).toFloat().coerceIn(0f, 1f)
        val muted = call.getBoolean("muted", false) ?: false
        val lowMemory = call.getBoolean("lowMemoryMode", false) ?: false
        val switchSeq = call.getInt("switchSeq", 0) ?: 0
        val videoFit = call.getString("videoFit", "contain") ?: "contain"
        val headersObj = call.getObject("headers")

        val requestHeaders = mutableMapOf<String, String>()
        if (headersObj != null) {
            val keys = headersObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = headersObj.optString(key, "")
                if (value.isNotEmpty()) {
                    requestHeaders[key] = value
                }
            }
        }

        activity.runOnUiThread {
            try {
                val reused = player != null && lowMemory == lowMemoryProfile
                if (!reused && player != null) {
                    releasePlayerOnly()
                }

                ensurePlayerViewAttached()
                val activePlayer = ensurePlayer(lowMemory)

                currentSwitchSeq = switchSeq
                isLiveStream = isLive
                hasRenderedFirstFrameForSeq = false
                liveWindowRecoveryAttempts = 0
                lastReportedReadySeq = -1
                lastLoadReusedInstance = reused
                lastVolume = volume
                isMuted = muted

                videoTrackSlots.clear()
                audioTrackSlots.clear()
                subtitleTrackSlots.clear()

                // Reset any previous manual overrides when switching channel or episode
                trackSelector?.let { selector ->
                    selector.parameters = selector.buildUponParameters()
                        .clearOverrides()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        .build()
                }

                playerView?.resizeMode = if (videoFit == "cover") {
                    AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                } else {
                    AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
                playerView?.visibility = View.VISIBLE

                val userAgent = bridge?.webView?.settings?.userAgentString ?: "VEXORA-AndroidTV/1.0"
                val httpFactory = DefaultHttpDataSource.Factory()
                    .setUserAgent(userAgent)
                    .setAllowCrossProtocolRedirects(true)
                    .setConnectTimeoutMs(8_000)
                    .setReadTimeoutMs(10_000)
                if (requestHeaders.isNotEmpty()) {
                    httpFactory.setDefaultRequestProperties(requestHeaders)
                }

                val uri = Uri.parse(url)
                val mediaItemBuilder = MediaItem.Builder().setUri(uri)
                if (isLive) {
                    mediaItemBuilder.setLiveConfiguration(
                        MediaItem.LiveConfiguration.Builder()
                            .setTargetOffsetMs(3_500L)
                            .setMinOffsetMs(1_500L)
                            .setMaxOffsetMs(12_000L)
                            .build()
                    )
                }
                val mediaItem = mediaItemBuilder.build()

                val isHls = isLive ||
                    url.contains(".m3u8", ignoreCase = true) ||
                    url.contains("manifest.m3u8", ignoreCase = true)

                val mediaSource = if (isHls) {
                    HlsMediaSource.Factory(httpFactory)
                        .setAllowChunklessPreparation(true)
                        .createMediaSource(mediaItem)
                } else {
                    DefaultMediaSourceFactory(httpFactory).createMediaSource(mediaItem)
                }

                activePlayer.volume = if (muted) 0f else volume
                activePlayer.setMediaSource(mediaSource)

                if (!isLive && initialTimeSeconds > 1.0) {
                    activePlayer.seekTo((initialTimeSeconds * 1000.0).toLong())
                }

                activePlayer.playWhenReady = shouldAutoPlay
                activePlayer.prepare()

                emitPlaybackState("loading")
                call.resolve(JSObject().put("reusedInstance", reused))
            } catch (ex: Exception) {
                call.reject(ex.message ?: "Failed to load native stream", ex)
            }
        }
    }

    @PluginMethod
    fun play(call: PluginCall) {
        activity.runOnUiThread {
            player?.let {
                it.playWhenReady = true
                it.play()
            }
            call.resolve()
        }
    }

    @PluginMethod
    fun pause(call: PluginCall) {
        activity.runOnUiThread {
            player?.let {
                it.playWhenReady = false
                it.pause()
            }
            call.resolve()
        }
    }

    @PluginMethod
    fun stop(call: PluginCall) {
        activity.runOnUiThread {
            stopProgressTicker()
            player?.let {
                it.playWhenReady = false
                it.stop()
                it.clearMediaItems()
            }
            playerView?.visibility = View.GONE
            call.resolve()
        }
    }

    @PluginMethod
    fun seek(call: PluginCall) {
        val timeSeconds = call.getDouble("timeSeconds") ?: 0.0
        activity.runOnUiThread {
            player?.seekTo(max(0L, (timeSeconds * 1000.0).toLong()))
            call.resolve()
        }
    }

    @PluginMethod
    fun setVolume(call: PluginCall) {
        val volume = (call.getDouble("volume") ?: 0.9).toFloat().coerceIn(0f, 1f)
        activity.runOnUiThread {
            lastVolume = volume
            if (!isMuted) {
                player?.volume = volume
            }
            call.resolve()
        }
    }

    @PluginMethod
    fun setMuted(call: PluginCall) {
        val muted = call.getBoolean("muted", false) ?: false
        activity.runOnUiThread {
            isMuted = muted
            player?.volume = if (muted) 0f else lastVolume
            call.resolve()
        }
    }

    @PluginMethod
    fun setQualityLevel(call: PluginCall) {
        val levelIndex = call.getInt("levelIndex", -1) ?: -1
        activity.runOnUiThread {
            val selector = trackSelector ?: run {
                call.resolve()
                return@runOnUiThread
            }
            val builder = selector.buildUponParameters()
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO)

            if (levelIndex >= 0 && levelIndex < videoTrackSlots.size) {
                val slot = videoTrackSlots[levelIndex]
                builder.addOverride(TrackSelectionOverride(slot.group.mediaTrackGroup, slot.trackIndex))
            }
            selector.parameters = builder.build()
            call.resolve()
        }
    }

    @PluginMethod
    fun setAudioTrack(call: PluginCall) {
        val trackIndex = call.getInt("trackIndex", 0) ?: 0
        activity.runOnUiThread {
            val selector = trackSelector ?: run {
                call.resolve()
                return@runOnUiThread
            }
            val builder = selector.buildUponParameters()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            if (trackIndex >= 0 && trackIndex < audioTrackSlots.size) {
                val slot = audioTrackSlots[trackIndex]
                builder.addOverride(TrackSelectionOverride(slot.group.mediaTrackGroup, slot.trackIndex))
            }
            selector.parameters = builder.build()
            call.resolve()
        }
    }

    @PluginMethod
    fun setSubtitleTrack(call: PluginCall) {
        val trackIndex = call.getInt("trackIndex", -1) ?: -1
        activity.runOnUiThread {
            val selector = trackSelector ?: run {
                call.resolve()
                return@runOnUiThread
            }
            val builder = selector.buildUponParameters()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            if (trackIndex < 0) {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            } else if (trackIndex < subtitleTrackSlots.size) {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                val slot = subtitleTrackSlots[trackIndex]
                builder.addOverride(TrackSelectionOverride(slot.group.mediaTrackGroup, slot.trackIndex))
            }
            selector.parameters = builder.build()
            call.resolve()
        }
    }

    @PluginMethod
    fun setVideoFit(call: PluginCall) {
        val fit = call.getString("fit", "contain") ?: "contain"
        activity.runOnUiThread {
            playerView?.resizeMode = if (fit == "cover") {
                AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            } else {
                AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            call.resolve()
        }
    }

    @PluginMethod
    fun setViewportRect(call: PluginCall) {
        val x = call.getDouble("x") ?: 0.0
        val y = call.getDouble("y") ?: 0.0
        val width = call.getDouble("width") ?: 0.0
        val height = call.getDouble("height") ?: 0.0
        val viewportWidth = max(1.0, call.getDouble("viewportWidth") ?: 1920.0)
        val viewportHeight = max(1.0, call.getDouble("viewportHeight") ?: 1080.0)
        val visible = call.getBoolean("visible", true) ?: true

        activity.runOnUiThread {
            ensurePlayerViewAttached()
            val pv = playerView ?: run {
                call.resolve()
                return@runOnUiThread
            }
            val webView = bridge?.webView ?: run {
                call.resolve()
                return@runOnUiThread
            }
            val parent = webView.parent as? ViewGroup ?: run {
                call.resolve()
                return@runOnUiThread
            }
            val rootW = max(1, parent.width)
            val rootH = max(1, parent.height)

            val scaledLeft = ((x / viewportWidth) * rootW).roundToInt()
            val scaledTop = ((y / viewportHeight) * rootH).roundToInt()
            val scaledWidth = max(1, ((width / viewportWidth) * rootW).roundToInt())
            val scaledHeight = max(1, ((height / viewportHeight) * rootH).roundToInt())

            val existingLp = pv.layoutParams
            val lp = (existingLp as? ViewGroup.MarginLayoutParams) ?: if (parent is CoordinatorLayout) {
                CoordinatorLayout.LayoutParams(scaledWidth, scaledHeight)
            } else {
                ViewGroup.MarginLayoutParams(scaledWidth, scaledHeight)
            }

            if (lp.width != scaledWidth || lp.height != scaledHeight || lp.leftMargin != scaledLeft || lp.topMargin != scaledTop || existingLp == null) {
                lp.width = scaledWidth
                lp.height = scaledHeight
                lp.leftMargin = scaledLeft
                lp.topMargin = scaledTop
                pv.layoutParams = lp
            }
            pv.visibility = if (visible && width > 0 && height > 0) View.VISIBLE else View.GONE
            webView.bringToFront()
            call.resolve()
        }
    }

    @PluginMethod
    fun destroy(call: PluginCall) {
        activity.runOnUiThread {
            releaseAll()
            call.resolve()
        }
    }

    override fun handleOnPause() {
        super.handleOnPause()
        activity.runOnUiThread {
            player?.let {
                if (it.isPlaying) {
                    it.pause()
                    emitPlaybackState("paused")
                }
            }
        }
    }

    override fun handleOnDestroy() {
        releaseAll()
        super.handleOnDestroy()
    }

    private fun ensurePlayerViewAttached() {
        if (playerView != null) return
        val webView = bridge?.webView ?: return
        val parent = webView.parent as? ViewGroup ?: return

        webView.setBackgroundColor(Color.TRANSPARENT)
        parent.setBackgroundColor(Color.parseColor("#0A0A0D"))
        parent.clipChildren = true
        parent.clipToPadding = true

        val pv = PlayerView(context).apply {
            useController = false
            keepScreenOn = true
            setShutterBackgroundColor(Color.BLACK)
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            visibility = View.GONE
            (videoSurfaceView as? SurfaceView)?.apply {
                setZOrderOnTop(false)
                setZOrderMediaOverlay(false)
            }
        }

        val lp = if (parent is CoordinatorLayout) {
            CoordinatorLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        } else {
            ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        parent.addView(pv, 0, lp)
        webView.bringToFront()
        playerView = pv
    }

    private fun ensurePlayer(lowMemory: Boolean): ExoPlayer {
        player?.let { return it }

        lowMemoryProfile = lowMemory
        val selector = DefaultTrackSelector(context).apply {
            parameters = buildUponParameters()
                .setAllowVideoMixedMimeTypeAdaptiveness(true)
                .setAllowAudioMixedMimeTypeAdaptiveness(true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        }
        trackSelector = selector

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (lowMemory) 8_000 else 15_000,
                if (lowMemory) 16_000 else 30_000,
                if (lowMemory) 1_000 else 1_200,
                if (lowMemory) 2_000 else 2_500
            )
            .build()

        val exo = ExoPlayer.Builder(context)
            .setTrackSelector(selector)
            .setLoadControl(loadControl)
            .build()

        exo.addListener(playerListener)
        playerView?.player = exo
        mediaSession = MediaSession.Builder(context, exo).build()
        player = exo
        return exo
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val active = player ?: return
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    emitPlaybackState("buffering")
                }
                Player.STATE_READY -> {
                    if (lastReportedReadySeq != currentSwitchSeq) {
                        lastReportedReadySeq = currentSwitchSeq
                        emitReady(active)
                    }
                    emitPlaybackState(if (active.isPlaying) "playing" else "paused")
                }
                Player.STATE_ENDED -> {
                    stopProgressTicker()
                    emitPlaybackState("ended")
                    notifyListeners(
                        "onEnded",
                        JSObject().put("switchSeq", currentSwitchSeq)
                    )
                }
                Player.STATE_IDLE -> {
                    stopProgressTicker()
                }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                hasRenderedFirstFrameForSeq = true
                liveWindowRecoveryAttempts = 0
                emitPlaybackState("playing")
                startProgressTicker()
            } else {
                stopProgressTicker()
                val st = player?.playbackState ?: Player.STATE_IDLE
                if (st == Player.STATE_READY) {
                    emitPlaybackState("paused")
                }
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            emitTracksSnapshot(tracks)
        }

        override fun onPlayerError(error: PlaybackException) {
            val active = player
            if (
                isLiveStream &&
                active != null &&
                error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW &&
                liveWindowRecoveryAttempts < 2
            ) {
                liveWindowRecoveryAttempts += 1
                emitPlaybackState("buffering")
                active.seekToDefaultPosition()
                active.prepare()
                return
            }

            stopProgressTicker()
            emitPlaybackState("error")
            val payload = JSObject()
                .put("reason", error.localizedMessage ?: error.errorCodeName)
                .put("fatal", true)
                .put("isStartupFailure", !hasRenderedFirstFrameForSeq)
                .put("switchSeq", currentSwitchSeq)
            notifyListeners("onError", payload)
        }
    }

    private fun emitReady(active: ExoPlayer) {
        val snapshot = buildTracksPayload(active.currentTracks)
        val durSeconds = if (active.duration != C.TIME_UNSET && active.duration > 0) {
            active.duration.toDouble() / 1000.0
        } else {
            0.0
        }
        snapshot
            .put("duration", durSeconds)
            .put("reusedInstance", lastLoadReusedInstance)
            .put("switchSeq", currentSwitchSeq)
        notifyListeners("onReady", snapshot)
    }

    private fun emitTracksSnapshot(tracks: Tracks) {
        val payload = buildTracksPayload(tracks)
        payload
            .put("reusedInstance", lastLoadReusedInstance)
            .put("switchSeq", currentSwitchSeq)
        notifyListeners("onTracksChanged", payload)
    }

    private fun buildTracksPayload(tracks: Tracks): JSObject {
        videoTrackSlots.clear()
        audioTrackSlots.clear()
        subtitleTrackSlots.clear()

        val levelsArr = JSArray()
        val audioArr = JSArray()
        val subsArr = JSArray()

        var activeAudioIdx = 0
        var activeSubtitleIdx = -1

        for (group in tracks.groups) {
            when (group.type) {
                C.TRACK_TYPE_VIDEO -> {
                    for (i in 0 until group.length) {
                        if (!group.isTrackSupported(i)) continue
                        val format = group.getTrackFormat(i)
                        val height = format.height
                        val bitrateKbps = if (format.bitrate > 0) format.bitrate / 1000 else 0
                        val label = when {
                            height > 0 -> "${height}p"
                            bitrateKbps > 0 -> "${bitrateKbps} kbps"
                            else -> "Video ${levelsArr.length() + 1}"
                        }
                        val slotIndex = levelsArr.length()
                        videoTrackSlots.add(TrackSlot(group, i))
                        levelsArr.put(
                            JSObject()
                                .put("index", slotIndex)
                                .put("label", label)
                        )
                    }
                }
                C.TRACK_TYPE_AUDIO -> {
                    for (i in 0 until group.length) {
                        if (!group.isTrackSupported(i)) continue
                        val format = group.getTrackFormat(i)
                        val lang = format.language?.takeIf { it.isNotBlank() && it != "und" }
                        val label = format.label?.takeIf { it.isNotBlank() }
                            ?: lang?.uppercase()
                            ?: "Audio ${audioArr.length() + 1}"
                        val slotIndex = audioArr.length()
                        audioTrackSlots.add(TrackSlot(group, i))
                        if (group.isTrackSelected(i)) {
                            activeAudioIdx = slotIndex
                        }
                        audioArr.put(
                            JSObject()
                                .put("index", slotIndex)
                                .put("label", label)
                        )
                    }
                }
                C.TRACK_TYPE_TEXT -> {
                    for (i in 0 until group.length) {
                        if (!group.isTrackSupported(i)) continue
                        val format = group.getTrackFormat(i)
                        val lang = format.language?.takeIf { it.isNotBlank() && it != "und" }
                        val label = format.label?.takeIf { it.isNotBlank() }
                            ?: lang?.uppercase()
                            ?: "Subtitle ${subsArr.length() + 1}"
                        val slotIndex = subsArr.length()
                        subtitleTrackSlots.add(TrackSlot(group, i))
                        if (group.isTrackSelected(i)) {
                            activeSubtitleIdx = slotIndex
                        }
                        subsArr.put(
                            JSObject()
                                .put("index", slotIndex)
                                .put("label", label)
                        )
                    }
                }
            }
        }

        return JSObject()
            .put("levels", levelsArr)
            .put("audioTracks", audioArr)
            .put("activeAudioIndex", activeAudioIdx)
            .put("subtitleTracks", subsArr)
            .put("activeSubtitleIndex", activeSubtitleIdx)
    }

    private fun emitPlaybackState(state: String) {
        notifyListeners(
            "onPlaybackStateChanged",
            JSObject()
                .put("state", state)
                .put("switchSeq", currentSwitchSeq)
        )
    }

    private fun emitProgress(active: ExoPlayer) {
        val currentSec = max(0.0, active.currentPosition.toDouble() / 1000.0)
        val durationSec = if (active.duration != C.TIME_UNSET && active.duration > 0) {
            active.duration.toDouble() / 1000.0
        } else {
            0.0
        }
        notifyListeners(
            "onProgress",
            JSObject()
                .put("currentTime", currentSec)
                .put("duration", durationSec)
                .put("switchSeq", currentSwitchSeq)
        )
    }

    private fun startProgressTicker() {
        if (progressTickScheduled) return
        progressTickScheduled = true
        mainHandler.post(progressRunnable)
    }

    private fun stopProgressTicker() {
        progressTickScheduled = false
        mainHandler.removeCallbacks(progressRunnable)
    }

    private fun releasePlayerOnly() {
        stopProgressTicker()
        playerView?.player = null
        mediaSession?.release()
        mediaSession = null
        player?.removeListener(playerListener)
        player?.release()
        player = null
    }

    private fun releaseAll() {
        releasePlayerOnly()
        playerView?.let { pv ->
            (pv.parent as? ViewGroup)?.removeView(pv)
        }
        playerView = null
    }
}
