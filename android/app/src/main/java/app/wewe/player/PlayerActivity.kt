// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
package app.wewe.player

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.annotation.OptIn
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import app.wewe.Prefs
import app.wewe.R
import app.wewe.sync.Correction
import app.wewe.sync.FileInfo
import app.wewe.sync.Member
import app.wewe.sync.RoomState
import app.wewe.sync.SyncClient
import app.wewe.sync.VoiceChat
import app.wewe.sync.correction
import app.wewe.sync.expectedPosition
import app.wewe.sync.DURATION_TOLERANCE_SEC
import app.wewe.sync.durationsMatch
import app.wewe.sync.lengthMismatches
import app.wewe.sync.formatTime
import app.wewe.sync.normalizeRoomId
import app.wewe.sync.randomRoomId
import com.google.android.material.textfield.TextInputEditText
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(UnstableApi::class)
@SuppressLint("ClickableViewAccessibility", "SetTextI18n")
class PlayerActivity : AppCompatActivity(), SyncClient.Listener, PlayerGestures.Callbacks, VoiceChat.Listener {

    private lateinit var player: ExoPlayer
    private lateinit var prefs: Prefs
    private lateinit var audio: AudioManager
    private val handler = Handler(Looper.getMainLooper())

    // Views
    private lateinit var playerView: PlayerView
    private lateinit var controls: View
    private lateinit var btnPlay: ImageButton
    private lateinit var btnUnlock: ImageButton
    private lateinit var seekBar: SeekBar
    private lateinit var positionText: TextView
    private lateinit var durationText: TextView
    private lateinit var indicator: View
    private lateinit var indicatorIcon: ImageView
    private lateinit var indicatorText: TextView
    private lateinit var indicatorBar: ProgressBar
    private lateinit var banner: TextView
    private lateinit var syncStatus: TextView
    private lateinit var speedText: TextView
    private lateinit var syncPanel: View
    private lateinit var togetherCount: TextView
    private lateinit var membersToggle: TextView
    private lateinit var membersScroll: View
    private lateinit var chatPops: LinearLayout
    private lateinit var cams: FrameLayout

    // Media
    private lateinit var videoUri: Uri
    private var subtitleUri: Uri? = null
    private var videoTitle = ""
    private var fileInfo: FileInfo? = null
    private var orientationDecided = false

    // UI state
    private var locked = false
    private var userScrubbing = false
    private var brightness = -1f
    private var volumeLevel = 0f
    private var resizeIndex = 0
    private val resizeModes = listOf(
        AspectRatioFrameLayout.RESIZE_MODE_FIT to "Fit to screen",
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM to "Crop",
        AspectRatioFrameLayout.RESIZE_MODE_FILL to "Stretch",
    )
    private var started = false

    // Sync state
    private var sync: SyncClient? = null
    private var roomState: RoomState? = null
    private var members: List<Member> = emptyList()
    private var baseRate = 1.0
    private var seekingUntil = 0L
    private var reportedBuffering = false
    private var startRunnable: Runnable? = null
    private var voice: VoiceChat? = null
    private var micBeforeStop = false
    private var camBeforeStop = false

    private class CamTile(val view: FrameLayout, val renderer: SurfaceViewRenderer, val track: VideoTrack)

    /** Cameras on screen by member id; null is my own. */
    private val camTiles = linkedMapOf<String?, CamTile>()

    /** Space the cameras take from the movie, see [placeCams]. */
    private var camsLeft = 0
    private var camsTop = 0
    private val inRoom get() = sync?.joined == true

    private val hideControls = Runnable { setControlsVisible(false) }
    private val hideIndicator = Runnable { indicator.visibility = View.GONE }
    private val hideBanner = Runnable { banner.visibility = View.GONE }
    private val hideUnlock = Runnable { btnUnlock.visibility = View.GONE }
    private val bufferingCheck = Runnable {
        if (inRoom && roomState?.playing == true && player.playbackState == Player.STATE_BUFFERING && !reportedBuffering) {
            reportedBuffering = true
            sync?.setBuffering(true)
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            updateProgress()
            if (started && inRoom) syncTick()
            handler.postDelayed(this, 250)
        }
    }

    private val pickSubtitle = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) loadSubtitle(uri)
    }

    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) voice?.setMic(true)
        else showBanner("Allow the microphone in Settings → Apps → WeWe to talk", 5000)
    }

    private val askCam = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) voice?.setCam(true)
        else showBanner("Allow the camera in Settings → Apps → WeWe to be seen", 5000)
    }

    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) openVideo(uri, null)
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        prefs = Prefs(this)
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enterImmersive()

        videoUri = intent.data ?: run { finish(); return }
        videoTitle = intent.getStringExtra(EXTRA_TITLE) ?: queryName(videoUri) ?: "Video"

        bindViews()

        player = ExoPlayer.Builder(this).build()
        playerView.player = player
        player.addListener(playerListener)
        player.volume = prefs.movieVolume
        player.setMediaItem(buildMediaItem(), prefs.resumePosition(videoUri))
        player.prepare()
        player.playWhenReady = true

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    syncPanel.visibility == View.VISIBLE -> showPanel(false)
                    locked -> flashUnlock()
                    else -> finish()
                }
            }
        })

        updateMyFile()
        handler.post(ticker)
        scheduleHide()
        handleJoinExtras(intent)
    }

    /** Opened from an invite link: join that room right away (asking for a name the first time). */
    private fun handleJoinExtras(intent: Intent) {
        val room = intent.getStringExtra(EXTRA_JOIN_ROOM) ?: return
        val server = intent.getStringExtra(EXTRA_JOIN_SERVER) ?: defaultServer()
        intent.removeExtra(EXTRA_JOIN_ROOM)
        if (sync?.room == room && sync?.joined == true) return
        prefs.lastRoom = room
        if (prefs.name.isBlank()) showJoinDialog(room, server)
        else joinRoom(server, room, prefs.name)
    }

    private fun defaultServer() = prefs.server.ifEmpty { DEFAULT_SERVER }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val uri = intent.data ?: return
        setIntent(intent)
        openVideo(uri, intent.getStringExtra(EXTRA_TITLE))
        handleJoinExtras(intent)
    }

    /** Switch to another video file, staying in the room if we're in one. */
    private fun openVideo(uri: Uri, title: String?) {
        saveResume()
        videoUri = uri
        subtitleUri = null
        fileInfo = null
        orientationDecided = false
        videoTitle = title ?: queryName(uri) ?: "Video"
        findViewById<TextView>(R.id.title).text = videoTitle
        player.setMediaItem(buildMediaItem(), if (inRoom) 0 else prefs.resumePosition(uri))
        player.prepare()
        sync?.setReady(false)
        updateMyFile()
        roomState?.let { applyState(it, force = true) }
    }

    override fun onStart() {
        super.onStart()
        started = true
        if (micBeforeStop) voice?.setMic(true)
        micBeforeStop = false
        if (camBeforeStop) voice?.setCam(true)
        camBeforeStop = false
        roomState?.let { applyState(it, force = true) }
    }

    override fun onStop() {
        super.onStop()
        started = false
        // Nobody expects to be heard or seen after leaving the app; Android would cut us off anyway.
        micBeforeStop = voice?.micOn == true
        voice?.setMic(false)
        camBeforeStop = voice?.camOn == true
        voice?.setCam(false)
        player.pause()
        saveResume()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        movieFade?.cancel()
        voice?.close()
        sync?.close()
        if (::player.isInitialized) player.release()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersive()
    }

    private fun enterImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun saveResume() {
        if (!::player.isInitialized || inRoom) return
        prefs.saveResume(videoUri, player.currentPosition, player.duration.takeIf { it != C.TIME_UNSET } ?: 0)
    }

    // ------------------------------------------------------------------ views

    private fun bindViews() {
        playerView = findViewById(R.id.playerView)
        controls = findViewById(R.id.controls)
        btnPlay = findViewById(R.id.btnPlay)
        btnUnlock = findViewById(R.id.btnUnlock)
        seekBar = findViewById(R.id.seekBar)
        positionText = findViewById(R.id.position)
        durationText = findViewById(R.id.duration)
        indicator = findViewById(R.id.indicator)
        indicatorIcon = findViewById(R.id.indicatorIcon)
        indicatorText = findViewById(R.id.indicatorText)
        indicatorBar = findViewById(R.id.indicatorBar)
        banner = findViewById(R.id.banner)
        syncStatus = findViewById(R.id.syncStatus)
        speedText = findViewById(R.id.btnSpeed)
        syncPanel = findViewById(R.id.syncPanel)
        togetherCount = findViewById(R.id.togetherCount)
        membersToggle = findViewById(R.id.membersToggle)
        membersScroll = findViewById(R.id.membersScroll)
        chatPops = findViewById(R.id.chatPops)
        cams = findViewById(R.id.cams)

        findViewById<TextView>(R.id.title).text = videoTitle
        findViewById<View>(R.id.gestureLayer).setOnTouchListener(PlayerGestures(this, this))

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        btnPlay.setOnClickListener { userPlayPause(); scheduleHide() }
        findViewById<View>(R.id.btnRewind).setOnClickListener { userSeekBy(-10_000); scheduleHide() }
        findViewById<View>(R.id.btnForward).setOnClickListener { userSeekBy(10_000); scheduleHide() }
        findViewById<View>(R.id.btnLock).setOnClickListener { setLocked(true) }
        btnUnlock.setOnClickListener { setLocked(false) }
        findViewById<View>(R.id.btnAspect).setOnClickListener { cycleResize() }
        findViewById<View>(R.id.btnRotate).setOnClickListener { rotate() }
        speedText.setOnClickListener { showSpeedDialog() }
        findViewById<View>(R.id.btnVolumes).setOnClickListener { showVolumeDialog() }
        findViewById<View>(R.id.btnAudio).setOnClickListener { showTrackDialog(C.TRACK_TYPE_AUDIO) }
        findViewById<View>(R.id.btnSubs).setOnClickListener { showTrackDialog(C.TRACK_TYPE_TEXT) }
        findViewById<View>(R.id.btnTogether).setOnClickListener {
            if (sync == null) showJoinDialog() else showPanel(true)
        }
        syncStatus.setOnClickListener { showPanel(true) }

        // Sync panel
        findViewById<View>(R.id.btnClosePanel).setOnClickListener { showPanel(false) }
        findViewById<View>(R.id.btnInvite).setOnClickListener { shareInvite() }
        findViewById<View>(R.id.btnLeave).setOnClickListener { leaveRoom() }
        membersToggle.setOnClickListener { showMembers(membersScroll.visibility != View.VISIBLE) }
        findViewById<View>(R.id.btnMic).setOnClickListener { toggleMic(); scheduleHide() }
        findViewById<View>(R.id.btnPanelMic).setOnClickListener { toggleMic() }
        findViewById<View>(R.id.btnCam).setOnClickListener { toggleCam(); scheduleHide() }
        findViewById<View>(R.id.btnPanelCam).setOnClickListener { toggleCam() }
        fitPanelToKeyboard()
        syncPanel.rootView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> placeChatPops() }
        findViewById<View>(R.id.root).addOnLayoutChangeListener { v, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r - l != oldR - oldL || b - t != oldB - oldT) v.post { placeCams() }
        }
        val chatInput = findViewById<EditText>(R.id.chatInput)
        val sendChat = {
            val t = chatInput.text.toString().trim()
            if (t.isNotEmpty()) sync?.chat(t)
            chatInput.setText("")
        }
        findViewById<View>(R.id.btnSend).setOnClickListener { sendChat() }
        chatInput.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEND) { sendChat(); true } else false
        }
        val emojiRow = findViewById<LinearLayout>(R.id.emojiRow)
        for (e in listOf("😂", "😍", "😱", "😭", "❤️", "👏")) {
            emojiRow.addView(TextView(this).apply {
                text = e
                textSize = 22f
                gravity = Gravity.CENTER
                setPadding(0, dp(4), 0, dp(4))
                setBackgroundResource(R.drawable.bg_input)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                }
                setOnClickListener { sync?.reaction(e) }
            })
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) positionText.text = formatTime(progress / 1000.0 * durationSec())
            }
            override fun onStartTrackingTouch(sb: SeekBar) {
                userScrubbing = true
                handler.removeCallbacks(hideControls)
            }
            override fun onStopTrackingTouch(sb: SeekBar) {
                userScrubbing = false
                userSeekTo((sb.progress / 1000.0 * durationSec() * 1000).toLong())
                scheduleHide()
            }
        })
    }

    private fun setControlsVisible(visible: Boolean) {
        controls.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) scheduleHide()
    }

    private fun scheduleHide() {
        handler.removeCallbacks(hideControls)
        handler.postDelayed(hideControls, 3500)
    }

    private fun setLocked(lock: Boolean) {
        locked = lock
        if (lock) {
            setControlsVisible(false)
            flashUnlock()
        } else {
            btnUnlock.visibility = View.GONE
            setControlsVisible(true)
        }
    }

    private fun flashUnlock() {
        btnUnlock.visibility = View.VISIBLE
        handler.removeCallbacks(hideUnlock)
        handler.postDelayed(hideUnlock, 2500)
    }

    private fun showIndicator(icon: Int, text: String, percent: Int?) {
        indicatorIcon.setImageResource(icon)
        indicatorText.text = text
        indicatorBar.visibility = if (percent == null) View.GONE else View.VISIBLE
        if (percent != null) indicatorBar.progress = percent
        indicator.visibility = View.VISIBLE
        handler.removeCallbacks(hideIndicator)
    }

    private fun showBanner(text: String, ms: Long = 2200) {
        banner.text = text
        banner.visibility = View.VISIBLE
        handler.removeCallbacks(hideBanner)
        if (ms > 0) handler.postDelayed(hideBanner, ms)
    }

    private fun cycleResize() {
        resizeIndex = (resizeIndex + 1) % resizeModes.size
        applyResize()
    }

    private fun applyResize() {
        val (mode, label) = resizeModes[resizeIndex]
        playerView.resizeMode = mode
        showBanner(label, 1200)
    }

    private fun rotate() {
        requestedOrientation = if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        else
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        orientationDecided = true
    }

    private fun updateProgress() {
        val dur = durationSec()
        val pos = player.currentPosition / 1000.0
        if (!userScrubbing) {
            positionText.text = formatTime(pos)
            seekBar.progress = if (dur > 0) (pos / dur * 1000).roundToInt() else 0
        }
        durationText.text = formatTime(dur)
        val playing = if (inRoom) roomState?.playing == true else player.playWhenReady
        btnPlay.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
    }

    private fun durationSec(): Double = player.duration.let { if (it == C.TIME_UNSET || it <= 0) 0.0 else it / 1000.0 }

    // ------------------------------------------------------------------ gestures

    override fun isLocked() = locked

    override fun onTap() {
        when {
            locked -> flashUnlock()
            syncPanel.visibility == View.VISIBLE -> showPanel(false)
            else -> setControlsVisible(controls.visibility != View.VISIBLE)
        }
    }

    override fun onDoubleTap(zone: Int) {
        when (zone) {
            -1 -> { userSeekBy(-10_000); showIndicator(R.drawable.ic_rewind, "-10s", null); handler.postDelayed(hideIndicator, 600) }
            1 -> { userSeekBy(10_000); showIndicator(R.drawable.ic_forward, "+10s", null); handler.postDelayed(hideIndicator, 600) }
            else -> userPlayPause()
        }
    }

    override fun onSeekPreview(deltaMs: Long) {
        val target = (currentLogicalMs() + deltaMs).coerceIn(0, (durationSec() * 1000).toLong())
        val sign = if (deltaMs >= 0) "+" else "-"
        showIndicator(
            if (deltaMs >= 0) R.drawable.ic_forward else R.drawable.ic_rewind,
            "$sign${formatTime(abs(deltaMs) / 1000.0)}  [${formatTime(target / 1000.0)}]",
            null,
        )
    }

    override fun onSeekCommit(deltaMs: Long) {
        if (abs(deltaMs) > 500) userSeekBy(deltaMs)
    }

    override fun onBrightnessDelta(delta: Float) {
        if (brightness < 0) {
            brightness = window.attributes.screenBrightness.takeIf { it >= 0 }
                ?: (Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f)
        }
        brightness = (brightness + delta * 1.2f).coerceIn(0.01f, 1f)
        window.attributes = window.attributes.apply { screenBrightness = brightness }
        val pct = (brightness * 100).roundToInt()
        showIndicator(R.drawable.ic_brightness, "$pct%", pct)
    }

    override fun onVolumeDelta(delta: Float) {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (indicator.visibility != View.VISIBLE) volumeLevel = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
        volumeLevel = (volumeLevel + delta * max * 1.2f).coerceIn(0f, max.toFloat())
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, volumeLevel.roundToInt(), 0)
        val pct = (volumeLevel / max * 100).roundToInt()
        showIndicator(R.drawable.ic_volume, "$pct%", pct)
    }

    override fun onGestureEnd() {
        handler.postDelayed(hideIndicator, 500)
    }

    override fun onPinch(zoomIn: Boolean) {
        resizeIndex = if (zoomIn) 1 else 0
        applyResize()
    }

    // ------------------------------------------------------------------ transport
    // In a room, user actions are *requests* to the server; playback follows the
    // shared timeline that comes back. Solo, they act on the player directly.

    private fun currentLogicalMs(): Long {
        val s = roomState
        val c = sync
        return if (inRoom && s != null && c != null) (expectedPosition(s, c.serverNow()) * 1000).toLong()
        else player.currentPosition
    }

    private fun userPlayPause() {
        if (inRoom) {
            if (roomState?.playing == true) sync?.pause(player.currentPosition / 1000.0) else sync?.play()
        } else {
            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
            player.playWhenReady = !player.playWhenReady
        }
    }

    private fun userSeekBy(deltaMs: Long) = userSeekTo(currentLogicalMs() + deltaMs)

    private fun userSeekTo(ms: Long) {
        val dur = (durationSec() * 1000).toLong()
        val target = if (dur > 0) ms.coerceIn(0, dur) else ms.coerceAtLeast(0)
        if (inRoom) sync?.seek(target / 1000.0) else player.seekTo(target)
    }

    private fun showSpeedDialog() {
        val speeds = doubleArrayOf(0.5, 0.75, 1.0, 1.25, 1.5, 2.0)
        AlertDialog.Builder(this)
            .setTitle("Playback speed")
            .setItems(speeds.map { "$it×" }.toTypedArray()) { _, i ->
                val s = speeds[i]
                if (inRoom) sync?.setRate(s) else player.setPlaybackSpeed(s.toFloat())
                speedText.text = "$s×"
            }
            .show()
    }

    private var someoneTalking = false
    private var movieFade: ValueAnimator? = null

    override fun onTalking(talking: Boolean) {
        someoneTalking = talking
        fadeMovie()
    }

    /** Moves the movie to its volume, which is lower while someone talks: down fast, back up gently. */
    private fun fadeMovie() {
        movieFade?.cancel()
        if (isDestroyed) return
        val target = prefs.movieVolume * if (someoneTalking && prefs.dipMovie) 0.35f else 1f
        movieFade = ValueAnimator.ofFloat(player.volume, target).apply {
            duration = if (target < player.volume) 100 else 600
            addUpdateListener { player.volume = it.animatedValue as Float }
            start()
        }
    }

    /** Two volumes on top of the phone's own: the movie's and everyone's voices. */
    private fun showVolumeDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), 0)
        }
        fun slider(label: String, value: Float, maxPercent: Int, onChange: (Float) -> Unit) {
            val title = TextView(this).apply {
                text = "$label  ${(value * 100).roundToInt()}%"
                setTextColor(color(R.color.text))
                setPadding(0, dp(12), 0, dp(4))
            }
            box.addView(title)
            box.addView(SeekBar(this).apply {
                max = maxPercent
                progress = (value * 100).roundToInt()
                contentDescription = label
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                        title.text = "$label  $progress%"
                        onChange(progress / 100f)
                    }
                    override fun onStartTrackingTouch(sb: SeekBar) {}
                    override fun onStopTrackingTouch(sb: SeekBar) {}
                })
            })
        }
        fun switch(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
            box.addView(CheckBox(this).apply {
                text = label
                setTextColor(color(R.color.text))
                isChecked = value
                setOnCheckedChangeListener { _, on -> onChange(on) }
            })
        }
        slider("🎬 Movie", prefs.movieVolume, 100) { prefs.movieVolume = it; fadeMovie() }
        slider("🎤 Voices", prefs.voiceVolume, 300) { prefs.voiceVolume = it; voice?.volume = it.toDouble() }
        switch("Lower the movie while someone talks", prefs.dipMovie) { prefs.dipMovie = it; fadeMovie() }
        switch("Noise cancelling on my microphone", prefs.noiseCancelling) { prefs.noiseCancelling = it; voice?.noiseCancelling = it }
        val scroll = android.widget.ScrollView(this).apply { addView(box) }
        AlertDialog.Builder(this).setTitle("Volume").setView(scroll).setPositiveButton(android.R.string.ok, null).show()
    }

    // ------------------------------------------------------------------ tracks & subtitles

    private fun buildMediaItem(): MediaItem {
        val b = MediaItem.Builder().setUri(videoUri)
        subtitleUri?.let { sub ->
            val name = (queryName(sub) ?: sub.lastPathSegment ?: "").lowercase()
            val mime = when {
                name.endsWith(".vtt") -> MimeTypes.TEXT_VTT
                name.endsWith(".ass") || name.endsWith(".ssa") -> MimeTypes.TEXT_SSA
                name.endsWith(".ttml") || name.endsWith(".xml") -> MimeTypes.APPLICATION_TTML
                else -> MimeTypes.APPLICATION_SUBRIP
            }
            b.setSubtitleConfigurations(
                listOf(
                    MediaItem.SubtitleConfiguration.Builder(sub)
                        .setMimeType(mime)
                        .setLabel(queryName(sub))
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                        .build(),
                ),
            )
        }
        return b.build()
    }

    private fun loadSubtitle(uri: Uri) {
        subtitleUri = uri
        val pos = player.currentPosition
        val wasPlaying = player.playWhenReady
        player.setMediaItem(buildMediaItem(), pos)
        player.prepare()
        player.playWhenReady = wasPlaying
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
        showBanner("Subtitles: ${queryName(uri) ?: "loaded"}")
        roomState?.let { applyState(it, force = true) }
    }

    private fun showTrackDialog(type: Int) {
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        if (type == C.TRACK_TYPE_TEXT) {
            labels += "Off"
            actions += {
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            }
        }
        var checked = if (type == C.TRACK_TYPE_TEXT) 0 else -1
        for (group in player.currentTracks.groups) {
            if (group.type != type) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val f = group.getTrackFormat(i)
                val label = listOfNotNull(
                    f.label,
                    f.language?.let { java.util.Locale(it).displayLanguage },
                    if (type == C.TRACK_TYPE_AUDIO && f.channelCount > 0) "${f.channelCount}ch" else null,
                ).distinct().joinToString(" · ").ifEmpty { "Track ${labels.size + 1}" }
                if (group.isTrackSelected(i)) checked = labels.size
                labels += label
                actions += {
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(type, false)
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                        .build()
                }
            }
        }
        if (type == C.TRACK_TYPE_TEXT) {
            labels += "Load subtitle file…"
            actions += { pickSubtitle.launch(arrayOf("*/*")) }
        }
        if (labels.isEmpty()) {
            showBanner("No other audio tracks")
            return
        }
        AlertDialog.Builder(this)
            .setTitle(if (type == C.TRACK_TYPE_AUDIO) "Audio" else "Subtitles")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { d, which ->
                actions[which]()
                d.dismiss()
            }
            .show()
    }

    // ------------------------------------------------------------------ player events

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_BUFFERING -> {
                    handler.removeCallbacks(bufferingCheck)
                    handler.postDelayed(bufferingCheck, 900)
                }
                Player.STATE_READY -> {
                    handler.removeCallbacks(bufferingCheck)
                    val now = SystemClock.elapsedRealtime()
                    if (seekingUntil > now) seekingUntil = now + 300
                    if (reportedBuffering) {
                        reportedBuffering = false
                        sync?.setBuffering(false)
                    }
                    if (fileInfo == null || fileInfo?.duration == 0.0) updateMyFile()
                }
                Player.STATE_ENDED -> if (!inRoom) setControlsVisible(true)
                else -> {}
            }
        }

        override fun onVideoSizeChanged(size: VideoSize) {
            if (orientationDecided || size.width == 0 || size.height == 0) return
            orientationDecided = true
            val w = size.width * size.pixelWidthHeightRatio
            requestedOrientation = if (w >= size.height) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }

        override fun onPlayerError(error: PlaybackException) {
            Toast.makeText(this@PlayerActivity, "Can't play: ${error.errorCodeName}", Toast.LENGTH_LONG).show()
        }
    }

    // ------------------------------------------------------------------ my movie & length check

    /** Tells the room which movie I have. Only its length is compared with others. */
    private fun updateMyFile() {
        val size = try {
            contentResolver.query(videoUri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L
            } ?: 0L
        } catch (e: Exception) {
            0L
        }
        val info = FileInfo(videoTitle, size, durationSec())
        fileInfo = info
        if (info.duration > 0) {
            sync?.announceFile(info)
            renderMembers()
        }
    }

    /** Length warnings the user already dismissed: "memberId|theirSec|mySec". */
    private val ackedMismatches = mutableSetOf<String>()
    private var lengthDialog: AlertDialog? = null

    private fun ackKey(m: Member, mine: FileInfo) =
        "${m.id}|${m.file!!.duration.roundToInt()}|${mine.duration.roundToInt()}"

    /**
     * Copies are the same movie if their lengths are within ±5 s, whatever the codec or quality.
     * Otherwise warn once with a pop-up; the user can still watch together.
     */
    private fun checkLengths() {
        val mine = fileInfo ?: return
        if (mine.duration <= 0 || lengthDialog?.isShowing == true || isFinishing) return
        val fresh = lengthMismatches(mine.duration, members, sync?.myId).filter { ackKey(it, mine) !in ackedMismatches }
        if (fresh.isEmpty()) return
        val keys = fresh.map { ackKey(it, mine) }
        val lines = fresh.joinToString("\n") { m ->
            val diff = m.file!!.duration - mine.duration
            "• ${m.name}: ${formatTime(m.file.duration)} (${formatTime(abs(diff).roundToInt().toDouble())} ${if (diff > 0) "longer" else "shorter"})"
        }
        val ack = { ackedMismatches.addAll(keys) }
        lengthDialog = AlertDialog.Builder(this)
            .setTitle("⚠ Movie lengths don't match")
            .setMessage(
                "Your copy is ${formatTime(mine.duration)} long, but:\n\n$lines\n\n" +
                    "Different quality or codec is fine, but more than ${DURATION_TOLERANCE_SEC.toInt()} s difference " +
                    "usually means a different cut or version. You can still watch together; some scenes may be out of step.",
            )
            .setPositiveButton("Watch anyway") { _, _ -> ack() }
            .setNegativeButton("Pick another file") { _, _ ->
                ack()
                pickVideo.launch(arrayOf("video/*"))
            }
            .setOnCancelListener { ack() }
            .show()
    }

    // ------------------------------------------------------------------ watch together

    private fun showJoinDialog(presetRoom: String? = null, presetServer: String? = null) {
        val view = layoutInflater.inflate(R.layout.dialog_join, null)
        val nameIn = view.findViewById<TextInputEditText>(R.id.inputName)
        val roomIn = view.findViewById<TextInputEditText>(R.id.inputRoom)
        val serverIn = view.findViewById<TextInputEditText>(R.id.inputServer)
        nameIn.setText(prefs.name)
        roomIn.setText(presetRoom ?: prefs.lastRoom)
        serverIn.setText(presetServer ?: defaultServer())
        AlertDialog.Builder(this)
            .setTitle(R.string.watch_together)
            .setView(view)
            .setPositiveButton(R.string.join) { _, _ ->
                val name = nameIn.text.toString().trim().ifEmpty { "Guest" }
                val server = serverIn.text.toString().trim()
                if (server.isEmpty()) {
                    showBanner("Enter the server address")
                    return@setPositiveButton
                }
                val room = normalizeRoomId(roomIn.text.toString()) ?: randomRoomId()
                prefs.name = name
                prefs.server = if (server.trimEnd('/') == DEFAULT_SERVER) "" else server
                prefs.lastRoom = room
                joinRoom(server, room, name)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun joinRoom(server: String, room: String, name: String) {
        sync?.close()
        roomState = null
        voice?.close()
        voice = null
        val client = SyncClient(server, room, name, this)
        try {
            client.connect()
        } catch (e: IllegalArgumentException) {
            client.close()
            showBanner("Invalid server address", 4000)
            return
        }
        sync = client
        voice = VoiceChat(applicationContext, client, this).apply {
            volume = prefs.voiceVolume.toDouble()
            noiseCancelling = prefs.noiseCancelling
        }
        onMicChanged(false)
        onCamChanged(false)
        findViewById<View>(R.id.btnMic).visibility = View.VISIBLE
        findViewById<View>(R.id.btnCam).visibility = View.VISIBLE
        findViewById<TextView>(R.id.roomName).text = room
        findViewById<LinearLayout>(R.id.chatList).removeAllViews()
        syncStatus.visibility = View.VISIBLE
        syncStatus.text = "Connecting…"
        fileInfo?.let { if (it.duration > 0) client.announceFile(it) }
        showPanel(true)
    }

    private fun leaveRoom() {
        voice?.close()
        voice = null
        findViewById<View>(R.id.btnMic).visibility = View.GONE
        findViewById<View>(R.id.btnCam).visibility = View.GONE
        sync?.close()
        sync = null
        roomState = null
        members = emptyList()
        handler.removeCallbacks(startRunnable ?: Runnable {})
        player.setPlaybackSpeed(1f)
        syncStatus.visibility = View.GONE
        togetherCount.visibility = View.GONE
        showPanel(false)
        showBanner("Left the room. Playing solo.")
    }

    private fun showPanel(show: Boolean) {
        syncPanel.visibility = if (show) View.VISIBLE else View.GONE
        placeChatPops()
        if (show) {
            showMembers(false)
            handler.removeCallbacks(hideControls)
        } else {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(syncPanel.windowToken, 0)
            enterImmersive()
            scheduleHide()
        }
    }

    private fun showMembers(show: Boolean) {
        membersScroll.visibility = if (show) View.VISIBLE else View.GONE
        renderMembersTitle()
    }

    private fun renderMembersTitle() {
        val arrow = if (membersScroll.visibility == View.VISIBLE) "▾" else "▸"
        val talking = members.filter { it.mic }.joinToString { it.name }
        membersToggle.text = "$arrow  WATCHING · ${members.size}" + if (talking.isEmpty()) "" else " · 🎤 $talking"
    }

    private val landscape get() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    /** Keeps the chat above the keyboard, and where that leaves little room, drops everything but the chat. */
    private fun fitPanelToKeyboard() {
        val padding = syncPanel.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(syncPanel) { v, insets ->
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, padding + keyboard)
            val cramped = keyboard > 0 && (landscape || camTiles.isNotEmpty())
            for (id in intArrayOf(R.id.panelHeader, R.id.membersRow, R.id.emojiRow)) {
                findViewById<View>(id).visibility = if (cramped) View.GONE else View.VISIBLE
            }
            if (cramped) showMembers(false)
            scrollChatToEnd()
            insets
        }
    }

    // ---- Voice

    private fun toggleMic() {
        val v = voice ?: return
        when {
            v.micOn -> v.setMic(false)
            !inRoom -> showBanner("Not connected yet. Try again in a moment")
            !v.supported -> showBanner("This server doesn't support voice chat yet. Update the server", 4000)
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> v.setMic(true)
            else -> askMic.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onMicChanged(on: Boolean) {
        for (id in intArrayOf(R.id.btnMic, R.id.btnPanelMic)) {
            findViewById<ImageButton>(id).apply {
                setImageResource(if (on) R.drawable.ic_mic else R.drawable.ic_mic_off)
                imageTintList = ColorStateList.valueOf(if (on) color(R.color.ok) else 0xFFFFFFFF.toInt())
                contentDescription = if (on) "Turn microphone off" else "Turn microphone on"
            }
        }
        if (!on) return
        val deaf = members.filter { !it.voice }.joinToString { it.name }
        if (deaf.isEmpty()) showBanner("🎤 Mic on. Everyone in the room can hear you")
        else showBanner("🎤 Mic on. $deaf can't hear you until they update WeWe", 5000)
    }

    override fun onUnreachable(memberId: String, camera: Boolean) {
        val name = members.find { it.id == memberId }?.name ?: return
        showBanner("⚠ Can't connect your ${if (camera) "camera" else "voice"} to $name. Still trying…", 5000)
    }

    override fun onMicError() = showBanner("⚠ Couldn't use the microphone. Is another app using it?", 4000)

    // ---- Cameras

    private fun toggleCam() {
        val v = voice ?: return
        when {
            v.camOn -> v.setCam(false)
            !inRoom -> showBanner("Not connected yet. Try again in a moment")
            members.none { it.id == sync?.myId && it.camera } ->
                showBanner("This server doesn't support cameras yet. Update the server", 4000)
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED -> v.setCam(true)
            else -> askCam.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onCamChanged(on: Boolean) {
        for (id in intArrayOf(R.id.btnCam, R.id.btnPanelCam)) {
            findViewById<ImageButton>(id).apply {
                setImageResource(if (on) R.drawable.ic_cam else R.drawable.ic_cam_off)
                imageTintList = ColorStateList.valueOf(if (on) color(R.color.ok) else 0xFFFFFFFF.toInt())
                contentDescription = if (on) "Turn camera off" else "Turn camera on"
            }
        }
        if (!on) return
        val blind = members.filter { !it.camera }.joinToString { it.name }
        if (blind.isEmpty()) showBanner("📷 Camera on. Everyone in the room can see you")
        else showBanner("📷 Camera on. $blind can't see you until they update WeWe", 5000)
    }

    override fun onCamError() = showBanner("⚠ Couldn't use the camera. Is another app using it?", 4000)

    override fun onVideo(memberId: String?, track: VideoTrack) {
        val context = voice?.eglContext ?: return
        onVideoEnded(memberId)
        val renderer = SurfaceViewRenderer(this).apply {
            init(context, null)
            setZOrderMediaOverlay(true) // above the movie, below the controls
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            setMirror(memberId == null)
        }
        val name = TextView(this).apply {
            text = if (memberId == null) "You" else members.find { it.id == memberId }?.name ?: ""
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 12f
            maxLines = 1
            setBackgroundResource(R.drawable.bg_chip)
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }
        val tile = FrameLayout(this).apply {
            addView(renderer, FrameLayout.LayoutParams(-1, -1))
            addView(name, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(6), 0, dp(6), dp(6)) })
        }
        camTiles[memberId] = CamTile(tile, renderer, track)
        cams.addView(tile)
        track.addSink(renderer)
        placeCams()
    }

    override fun onVideoEnded(memberId: String?) {
        val tile = camTiles.remove(memberId) ?: return
        tile.track.removeSink(tile.renderer)
        cams.removeView(tile.view)
        tile.renderer.release()
        placeCams()
    }

    /**
     * The cameras never cover the movie. Upright, they share a strip on top as wide as the phone
     * and a third of its height, with the movie or the chat panel below it. Sideways, they are
     * stacked in a column on the left, a quarter of the width, and the movie gets the rest.
     */
    private fun placeCams() {
        val root = findViewById<View>(R.id.root)
        val n = camTiles.size
        cams.visibility = if (n == 0) View.GONE else View.VISIBLE
        val upright = root.height >= root.width
        val width = if (upright) root.width else root.width / 4
        val height = if (upright) root.height / 3 else root.height
        camsLeft = if (n > 0 && !upright) width else 0
        camsTop = if (n > 0 && upright) height else 0
        for (view in listOf<View>(playerView, controls, findViewById(R.id.gestureLayer), findViewById(R.id.reactionLayer))) {
            view.layoutParams = (view.layoutParams as FrameLayout.LayoutParams).apply {
                leftMargin = camsLeft
                topMargin = camsTop
            }
        }
        syncPanel.layoutParams = (syncPanel.layoutParams as FrameLayout.LayoutParams).apply { topMargin = camsTop }
        placeChatPops()
        if (n == 0) return
        cams.layoutParams = cams.layoutParams.apply {
            this.width = width
            this.height = height
        }
        val long = if (n <= 3) n else (n + 1) / 2 // tiles along the strip or column
        val cols = if (upright) long else (n + long - 1) / long
        val rows = if (upright) (n + long - 1) / long else long
        val tileW = width / cols
        // In the column, one or two people don't need tall, narrow pictures.
        val tileH = if (upright) height / rows else minOf(height / rows, tileW * 4 / 3)
        val top = (height - tileH * rows) / 2
        camTiles.values.forEachIndexed { i, tile ->
            tile.view.layoutParams = FrameLayout.LayoutParams(tileW, tileH, Gravity.TOP or Gravity.LEFT).apply {
                leftMargin = i % cols * tileW
                topMargin = top + i / cols * tileH
            }
        }
    }

    override fun onRtc(from: String, data: JSONObject) {
        voice?.onSignal(from, data)
    }

    private fun shareInvite() {
        val c = sync ?: return
        val text = "Watch \"$videoTitle\" with me on WeWe!\nRoom code: ${c.room}\n${c.inviteLink}"
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Invite"))
    }

    // ---- SyncClient.Listener

    override fun onConnectionChanged(connected: Boolean, rttMs: Long?) {
        val conn = findViewById<TextView>(R.id.connStatus)
        if (!connected) {
            conn.text = "Reconnecting…"
            conn.setTextColor(color(R.color.bad))
            syncStatus.text = "Offline. Playing on"
            return
        }
        conn.text = if (rttMs != null) "● Connected · ${rttMs} ms" else "● Connected"
        conn.setTextColor(color(if (rttMs == null || rttMs < 150) R.color.ok else if (rttMs < 400) R.color.warn else R.color.bad))
    }

    override fun onWelcome(myId: String, state: RoomState, members: List<Member>, iceServers: JSONArray?) {
        voice?.onWelcome(myId, iceServers)
        onMembers(members)
        // First one in an empty room: carry over where I already am in the movie.
        if (members.size == 1 && !state.playing && state.position == 0.0 && player.currentPosition > 5_000) {
            sync?.seek(player.currentPosition / 1000.0)
        }
        applyState(state, force = true)
        addChat(null, "Joined room \"${sync?.room}\". Tap share to invite people.", true)
    }

    override fun onState(state: RoomState, by: String?, reason: String?, waitingOn: List<String>) {
        applyState(state)
        speedText.text = "${state.rate}×"
        if (by != null && reason != null) {
            when (reason) {
                "buffering" -> showBanner("⏳ Waiting for ${waitingOn.joinToString().ifEmpty { by }}…", 0)
                "resumed" -> showBanner("▶ Everyone caught up. Resuming")
                "seeked" -> showBanner("$by seeked to ${formatTime(state.position)}")
                else -> showBanner("$by $reason")
            }
        }
    }

    override fun onMembers(members: List<Member>) {
        this.members = members
        togetherCount.text = members.size.toString()
        togetherCount.visibility = View.VISIBLE
        voice?.onMembers(members)
        renderMembers()
    }

    override fun onChat(from: String?, text: String, system: Boolean) {
        addChat(from, text, system)
        if (!system) popChat(from ?: "", text)
        else if (syncPanel.visibility != View.VISIBLE) showBanner(text, 3500)
    }

    /** Shows a message over the movie, also while the panel is open (see [placeChatPops]). */
    private fun popChat(from: String, text: String) {
        val pop = TextView(this).apply {
            this.text = chatLine(from, text)
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            maxWidth = dp(320)
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            setBackgroundResource(R.drawable.bg_chip)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(6) }
        }
        chatPops.addView(pop)
        while (chatPops.childCount > 3) chatPops.removeViewAt(0)
        handler.postDelayed({ chatPops.removeView(pop) }, 4500)
    }

    /**
     * Centers pop-ups on the part of the movie the panel leaves free. On an upright phone the
     * open panel leaves none, and they would only cover the same messages in the chat.
     */
    private fun placeChatPops() {
        val panel = if (syncPanel.visibility == View.VISIBLE) syncPanel.layoutParams.width else 0
        val fits = panel == 0 || syncPanel.rootView.width - panel - camsLeft >= dp(340)
        chatPops.visibility = if (fits) View.VISIBLE else View.INVISIBLE
        chatPops.translationX = (camsLeft - panel) / 2f
        chatPops.translationY = camsTop.toFloat()
    }

    override fun onReaction(from: String, emoji: String) = floatReaction(emoji, from)

    override fun onError(message: String) = showBanner("⚠ $message", 4000)

    private fun renderMembers() {
        val list = findViewById<LinearLayout>(R.id.membersList)
        list.removeAllViews()
        renderMembersTitle()
        val mine = fileInfo
        for (m in members) {
            val isMe = m.id == sync?.myId
            val (status, col) = when {
                m.file == null -> "○ no movie open" to R.color.warn
                isMe || mine == null -> (if (m.ready) "● ready" else "● loading") to (if (m.ready) R.color.ok else R.color.warn)
                durationsMatch(mine.duration, m.file.duration) -> "✓ same movie" to R.color.ok
                else -> "⚠ length differs by ${formatTime(abs(m.file.duration - mine.duration).roundToInt().toDouble())}" to R.color.bad
            }
            list.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_input)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) }
                addView(TextView(context).apply {
                    text = m.name + (if (m.mic) " 🎤" else "") + (if (m.cam) " 📷" else "") + if (isMe) "  (you)" else ""
                    setTextColor(color(R.color.text))
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                })
                addView(TextView(context).apply {
                    text = status + if (m.buffering) " · buffering" else ""
                    setTextColor(color(col))
                    textSize = 12f
                })
            })
        }
        checkLengths()
    }

    private fun addChat(from: String?, text: String, system: Boolean) {
        val chat = findViewById<LinearLayout>(R.id.chatList)
        chat.addView(TextView(this).apply {
            if (system) {
                this.text = text
                setTextColor(color(R.color.muted))
                textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.ITALIC)
            } else {
                this.text = chatLine(from ?: "", text)
                setTextColor(color(R.color.text))
                textSize = 14f
            }
            setPadding(0, dp(2), 0, dp(2))
        })
        scrollChatToEnd()
    }

    private fun chatLine(from: String, text: String) = android.text.SpannableStringBuilder().apply {
        append("$from: ", android.text.style.ForegroundColorSpan(color(R.color.accent)), 0)
        append(text)
    }

    private fun scrollChatToEnd() {
        // Not fullScroll(): that would move keyboard focus out of the message box.
        val scroll = findViewById<android.widget.ScrollView>(R.id.chatScroll)
        scroll.post { scroll.scrollTo(0, scroll.getChildAt(0).height) }
    }

    private fun floatReaction(emoji: String, from: String) {
        val layer = findViewById<FrameLayout>(R.id.reactionLayer)
        val v = TextView(this).apply {
            text = "$emoji\n$from"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(0xFFFFFFFF.toInt())
            setShadowLayer(4f, 0f, 1f, 0xFF000000.toInt())
            text = android.text.SpannableString("$emoji\n$from").apply {
                setSpan(android.text.style.RelativeSizeSpan(2.6f), 0, emoji.length, 0)
            }
        }
        val lp = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START)
        lp.leftMargin = ((0.1 + Math.random() * 0.7) * layer.width).toInt()
        lp.bottomMargin = dp(90)
        layer.addView(v, lp)
        v.alpha = 0f
        v.animate().alpha(1f).translationY(-dp(40).toFloat()).setDuration(300).withEndAction {
            v.animate().alpha(0f).translationY(-dp(260).toFloat()).setDuration(2200).withEndAction { layer.removeView(v) }.start()
        }.start()
    }

    // ---- Following the shared timeline

    private fun applyState(state: RoomState, force: Boolean = false) {
        val prev = roomState
        if (!force && prev != null && state.version < prev.version) return
        roomState = state
        baseRate = state.rate
        startRunnable?.let { handler.removeCallbacks(it) }
        startRunnable = null
        val client = sync ?: return
        if (!started || player.duration == C.TIME_UNSET) return

        val now = client.serverNow()
        val cur = player.currentPosition / 1000.0
        val target = expectedPosition(state, now)
        if (!state.playing) {
            player.pause()
            if (abs(cur - target) > 0.05) hardSeek(target)
        } else {
            val wait = state.at - now
            if (wait > 0) {
                // Scheduled start: park on the start frame, then everyone starts together.
                player.pause()
                if (abs(cur - state.position) > 0.05) hardSeek(state.position)
                val r = Runnable { startPlayback() }
                startRunnable = r
                handler.postDelayed(r, wait)
            } else {
                if (abs(cur - target) > 0.25) hardSeek(target)
                startPlayback()
            }
        }
    }

    private fun startPlayback() {
        if (roomState?.playing != true || !started) return
        player.setPlaybackSpeed(baseRate.toFloat())
        player.play()
    }

    private fun hardSeek(seconds: Double) {
        val dur = durationSec()
        val t = if (dur > 0) seconds.coerceIn(0.0, dur) else seconds.coerceAtLeast(0.0)
        seekingUntil = SystemClock.elapsedRealtime() + 1500
        player.seekTo((t * 1000).toLong())
    }

    /** Every 250 ms: measure drift from the room timeline and correct it. */
    private fun syncTick() {
        val s = roomState ?: return
        val client = sync ?: return
        if (userScrubbing || player.duration == C.TIME_UNSET) return
        val now = client.serverNow()
        val dur = durationSec()
        var target = expectedPosition(s, now)
        if (dur > 0) target = target.coerceAtMost(dur)
        val drift = player.currentPosition / 1000.0 - target
        val seeking = SystemClock.elapsedRealtime() < seekingUntil || player.playbackState == Player.STATE_BUFFERING

        if (s.playing && now >= s.at) {
            val ms = (drift * 1000).roundToInt()
            syncStatus.text = if (abs(ms) < 60) "● In sync · ${members.size} watching" else "Syncing ${if (ms > 0) "+" else ""}$ms ms"
            syncStatus.setTextColor(color(if (abs(ms) < 60) R.color.ok else if (abs(ms) < 400) R.color.warn else R.color.bad))
        } else if (!s.playing) {
            syncStatus.text = "❚❚ Paused · ${members.size} watching"
            syncStatus.setTextColor(0xFFFFFFFF.toInt())
        }

        if (!s.playing) {
            if (player.playWhenReady) player.pause()
            if (abs(drift) > 0.05 && !seeking) hardSeek(target)
            return
        }
        if (now < s.at || seeking) return
        if (dur > 0 && target >= dur) return

        if (!player.playWhenReady) startPlayback()

        when (val c = correction(drift, baseRate)) {
            is Correction.Seek -> {
                hardSeek(target + 0.1)
                player.setPlaybackSpeed(baseRate.toFloat())
            }
            is Correction.Rate -> {
                if (abs(player.playbackParameters.speed - c.rate) > 0.001) player.setPlaybackSpeed(c.rate.toFloat())
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun queryName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (e: Exception) {
        null
    } ?: uri.lastPathSegment

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
    private fun color(id: Int) = ContextCompat.getColor(this, id)

    companion object {
        const val EXTRA_TITLE = "title"
        const val EXTRA_JOIN_ROOM = "join_room"
        const val EXTRA_JOIN_SERVER = "join_server"
        /** The public WeWe server (set in app/build.gradle.kts). */
        val DEFAULT_SERVER: String = app.wewe.BuildConfig.DEFAULT_SERVER
    }
}
