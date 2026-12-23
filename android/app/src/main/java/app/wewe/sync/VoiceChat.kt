// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
package app.wewe.sync

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.AudioTrackSink
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.sqrt

/**
 * Voice and camera over WebRTC, speaking the same protocol as `public/voice.js`.
 *
 * Microphone and camera are two separate [Channel]s that work the same way. Whoever turns
 * one on opens one send-only connection to every other member, and closes them all when it
 * goes off. The others just answer. Sound and picture go directly between devices; the
 * server only passes on the connection messages.
 *
 * Use from the main thread only. WebRTC's own callbacks are moved there.
 */
class VoiceChat(
    private val context: Context,
    private val sync: SyncClient,
    private val listener: Listener,
) {
    interface Listener {
        fun onMicChanged(on: Boolean)
        fun onCamChanged(on: Boolean)
        /** A picture to show. [memberId] is null for my own camera. */
        fun onVideo(memberId: String?, track: VideoTrack)
        /** The picture is about to go away: stop using its track before returning. */
        fun onVideoEnded(memberId: String?)
        /** No connection to this member could be made. It keeps retrying. */
        fun onUnreachable(memberId: String, camera: Boolean)
        /** Someone else started talking, or everyone stopped. */
        fun onTalking(talking: Boolean)
        fun onMicError()
        fun onCamError()
    }

    private class Peer(val id: String, val sid: String) {
        var pc: PeerConnection? = null
        var ready = false // remote description set, so candidates can be added
        var closed = false
        val queue = mutableListOf<IceCandidate>()
        var timeout: Runnable? = null
        var track: MediaStreamTrack? = null // what I receive; belongs to pc
    }

    private val main = Handler(Looper.getMainLooper())
    private var audioModule: JavaAudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var egl: EglBase? = null
    private var iceServers: List<PeerConnection.IceServer> = emptyList()
    private var myId: String? = null
    private var members: List<Member> = emptyList()
    private val mic = Channel(camera = false)
    private val cam = Channel(camera = true)
    private var micSource: AudioSource? = null
    private var camSource: VideoSource? = null
    private var capturer: CameraVideoCapturer? = null
    private var captureHelper: SurfaceTextureHelper? = null
    private var closed = false

    /** False until a server that knows about voice chat has welcomed us. */
    var supported = false
        private set
    val micOn get() = mic.mine != null
    val camOn get() = cam.mine != null

    /** For the views that show the pictures. Valid until [close]. */
    val eglContext: EglBase.Context get() = egl().eglBaseContext

    /** Volume of everyone's voices; above 1 they are boosted. The movie has its own. */
    var volume = 1.0
        set(v) {
            field = v
            for (peer in mic.incoming.values) (peer.track as? AudioTrack)?.setVolume(v)
        }

    /** Off lets every word through, along with the noise around me. */
    var noiseCancelling = true
        set(v) {
            if (field == v) return
            field = v
            if (micOn) { // takes effect on a new recording
                setMic(false)
                setMic(true)
            }
        }

    // ---- Is anyone talking?

    @Volatile private var lastTalk = 0L
    private var talking = false
    private val checkTalking = object : Runnable {
        override fun run() {
            val now = mic.incoming.isNotEmpty() && SystemClock.elapsedRealtime() - lastTalk < TALKING_HOLD_MS
            if (now != talking) {
                talking = now
                listener.onTalking(now)
            }
            if (mic.incoming.isNotEmpty() || talking) main.postDelayed(this, 100)
        }
    }

    /** Gets every 10 ms of a voice, on WebRTC's thread. */
    private val levelMeter = AudioTrackSink { data: ByteBuffer, bits: Int, _: Int, _: Int, _: Int, _: Long ->
        if (bits != 16) return@AudioTrackSink
        val samples = data.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
        val n = samples.remaining()
        if (n == 0) return@AudioTrackSink
        var sum = 0.0
        for (i in 0 until n) samples.get(i).toDouble().let { sum += it * it }
        if (sqrt(sum / n) > TALKING_LEVEL) lastTalk = SystemClock.elapsedRealtime()
    }

    // ---- My microphone and camera

    /** Turning the mic on needs the RECORD_AUDIO permission to be granted already. */
    fun setMic(on: Boolean) {
        if (closed || on == micOn) return
        if (on) {
            val source = factory().createAudioSource(
                MediaConstraints().apply {
                    mandatory += MediaConstraints.KeyValuePair("googNoiseSuppression", noiseCancelling.toString())
                },
            )
            micSource = source
            mic.start(factory().createAudioTrack("mic", source))
        } else {
            mic.stop()
            micSource?.dispose()
            micSource = null
        }
        sync.setMic(on)
        listener.onMicChanged(on)
        mic.syncOutgoing()
    }

    /** Turning the camera on needs the CAMERA permission to be granted already. */
    fun setCam(on: Boolean) {
        if (closed || on == camOn) return
        if (on) {
            val capturer = createCapturer() ?: return listener.onCamError()
            val helper = SurfaceTextureHelper.create("camera", eglContext)
            val source = factory().createVideoSource(false)
            capturer.initialize(helper, context, source.capturerObserver)
            capturer.startCapture(CAM_WIDTH, CAM_HEIGHT, CAM_FPS)
            this.capturer = capturer
            captureHelper = helper
            camSource = source
            val track = factory().createVideoTrack("cam", source)
            cam.start(track)
            listener.onVideo(null, track)
        } else {
            listener.onVideoEnded(null)
            try {
                capturer?.stopCapture()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            capturer?.dispose()
            capturer = null
            cam.stop()
            camSource?.dispose()
            camSource = null
            captureHelper?.dispose()
            captureHelper = null
        }
        sync.setCam(on)
        listener.onCamChanged(on)
        cam.syncOutgoing()
    }

    private fun createCapturer(): CameraVideoCapturer? {
        val cameras = Camera2Enumerator(context)
        val names = cameras.deviceNames
        val name = names.firstOrNull { cameras.isFrontFacing(it) } ?: names.firstOrNull() ?: return null
        return cameras.createCapturer(name, object : CameraVideoCapturer.CameraEventsHandler {
            override fun onCameraError(message: String?) = camFailed()
            override fun onCameraDisconnected() = camFailed() // another app took it
            override fun onCameraFreezed(message: String?) = camFailed()
            override fun onCameraOpening(name: String?) {}
            override fun onFirstFrameAvailable() {}
            override fun onCameraClosed() {}
        })
    }

    private fun micFailed() {
        main.post {
            if (closed || !micOn) return@post
            setMic(false)
            listener.onMicError()
        }
    }

    private fun camFailed() {
        main.post {
            if (closed || !camOn) return@post
            setCam(false)
            listener.onCamError()
        }
    }

    // ---- Messages from the server

    fun onSignal(from: String, data: JSONObject) {
        if (closed) return
        (if (data.optString("media") == "cam") cam else mic).onSignal(from, data)
    }

    /** I (re)joined: everyone's ids are new, so all connections start over. */
    fun onWelcome(id: String, servers: JSONArray?) {
        if (closed) return
        myId = id
        supported = servers != null
        iceServers = servers?.let(::parseIceServers) ?: emptyList()
        mic.closeAll()
        cam.closeAll()
        if (micOn) sync.setMic(true)
        if (camOn) sync.setCam(true)
    }

    fun onMembers(list: List<Member>) {
        if (closed) return
        members = list
        mic.onMembers()
        cam.onMembers()
    }

    fun close() {
        if (closed) return
        setMic(false)
        setCam(false)
        mic.closeAll()
        cam.closeAll()
        closed = true
        main.removeCallbacksAndMessages(null)
        if (talking) {
            talking = false
            listener.onTalking(false)
        }
        factory?.dispose()
        factory = null
        audioModule?.release()
        audioModule = null
        egl?.release()
        egl = null
    }

    // ---- Connections

    /** Everything about either the microphones or the cameras in the room. */
    private inner class Channel(private val camera: Boolean) {
        val outgoing = mutableMapOf<String, Peer>() // members receiving mine
        val incoming = mutableMapOf<String, Peer>() // members I receive
        private val warned = mutableSetOf<String>()
        var mine: MediaStreamTrack? = null
            private set

        fun start(track: MediaStreamTrack) {
            mine = track
            warned.clear()
        }

        fun stop() {
            for (id in outgoing.keys.toList()) closePeer(outgoing, id)
            mine?.dispose()
            mine = null
        }

        /** Matches outgoing connections to who is in the room right now. */
        fun syncOutgoing() {
            if (closed) return
            val receivers = if (mine == null) emptySet()
            else members.filter { (if (camera) it.camera else it.voice) && it.id != myId }.map { it.id }.toSet()
            for (id in outgoing.keys - receivers) closePeer(outgoing, id)
            for (id in receivers - outgoing.keys) call(id)
        }

        fun onMembers() {
            val sending = members.filter { if (camera) it.cam else it.mic }.map { it.id }.toSet()
            for (id in incoming.keys - sending) closePeer(incoming, id)
            syncOutgoing()
        }

        private fun call(id: String) {
            val track = mine ?: return
            val peer = createPeer(outgoing, id, UUID.randomUUID().toString())
            val timeout = Runnable { callFailed(peer) }
            peer.timeout = timeout
            main.postDelayed(timeout, CONNECT_TIMEOUT_MS)
            val pc = peer.pc ?: return
            // Every member gets their own copy of the picture, so keep each one small.
            val encodings = if (camera) listOf(RtpParameters.Encoding(null, true, null).apply { maxBitrateBps = CAM_BITRATE })
            else emptyList()
            pc.addTransceiver(
                track,
                RtpTransceiver.RtpTransceiverInit(
                    RtpTransceiver.RtpTransceiverDirection.SEND_ONLY,
                    listOf(if (camera) "camera" else "voice"),
                    encodings,
                ),
            )
            pc.createOffer(Sdp(peer, onFailure = { callFailed(peer) }) { sendLocal(peer, "offer", it!!) }, MediaConstraints())
        }

        private fun callFailed(peer: Peer) {
            if (peer.closed) return
            if (warned.add(peer.id)) listener.onUnreachable(peer.id, camera)
            closePeer(outgoing, peer.id)
            main.postDelayed({ syncOutgoing() }, RETRY_MS)
        }

        private fun answer(from: String, sid: String, sdp: String) {
            val peer = createPeer(incoming, from, sid)
            val giveUp = { if (!peer.closed) closePeer(incoming, from) }
            val pc = peer.pc ?: return giveUp()
            pc.setRemoteDescription(
                Sdp(peer, giveUp) {
                    remoteReady(peer)
                    pc.createAnswer(Sdp(peer, giveUp) { sendLocal(peer, "answer", it!!) }, MediaConstraints())
                },
                SessionDescription(SessionDescription.Type.OFFER, sdp),
            )
        }

        fun onSignal(from: String, data: JSONObject) {
            val sid = data.optString("sid")
            if (data.optString("kind") == "offer") return answer(from, sid, data.optString("sdp"))
            val peer = listOfNotNull(outgoing[from], incoming[from]).find { it.sid == sid } ?: return
            when (data.optString("kind")) {
                "answer" -> peer.pc?.setRemoteDescription(
                    Sdp(peer) { remoteReady(peer) },
                    SessionDescription(SessionDescription.Type.ANSWER, data.optString("sdp")),
                )
                "ice" -> {
                    val c = IceCandidate(data.optString("sdpMid"), data.optInt("sdpMLineIndex"), data.optString("candidate"))
                    if (peer.ready) peer.pc?.addIceCandidate(c) else peer.queue += c
                }
            }
        }

        private fun createPeer(map: MutableMap<String, Peer>, id: String, sid: String): Peer {
            closePeer(map, id)
            val peer = Peer(id, sid)
            map[id] = peer
            val config = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            }
            peer.pc = factory().createPeerConnection(config, Observer(peer, map === outgoing))
            return peer
        }

        private fun closePeer(map: MutableMap<String, Peer>, id: String) {
            val peer = map.remove(id) ?: return
            peer.closed = true
            peer.timeout?.let(main::removeCallbacks)
            when (val track = peer.track) {
                is AudioTrack -> track.removeSink(levelMeter)
                is VideoTrack -> listener.onVideoEnded(id)
                else -> {}
            }
            peer.track = null
            peer.pc?.dispose()
            peer.pc = null
        }

        fun closeAll() {
            for (id in outgoing.keys.toList()) closePeer(outgoing, id)
            for (id in incoming.keys.toList()) closePeer(incoming, id)
        }

        private fun sendLocal(peer: Peer, kind: String, sdp: SessionDescription) {
            peer.pc?.setLocalDescription(
                Sdp(peer) { signal(peer, kind, JSONObject().put("sdp", sdp.description)) },
                sdp,
            )
        }

        private fun remoteReady(peer: Peer) {
            peer.ready = true
            for (c in peer.queue) peer.pc?.addIceCandidate(c)
            peer.queue.clear()
        }

        private fun signal(peer: Peer, kind: String, data: JSONObject) {
            data.put("sid", peer.sid).put("kind", kind)
            if (camera) data.put("media", "cam")
            sync.rtc(peer.id, data)
        }

        private inner class Observer(private val peer: Peer, private val outgoing: Boolean) : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) = onMain(peer) {
                signal(
                    peer, "ice",
                    JSONObject().put("candidate", c.sdp).put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex),
                )
            }

            override fun onConnectionChange(state: PeerConnection.PeerConnectionState) = onMain(peer) {
                if (!outgoing) return@onMain
                when (state) {
                    PeerConnection.PeerConnectionState.CONNECTED -> {
                        peer.timeout?.let(main::removeCallbacks)
                        warned.remove(peer.id)
                    }
                    PeerConnection.PeerConnectionState.FAILED -> callFailed(peer)
                    else -> {}
                }
            }

            override fun onTrack(transceiver: RtpTransceiver) = onMain(peer) {
                if (outgoing) return@onMain
                val track = transceiver.receiver.track()
                peer.track = track
                when (track) {
                    is AudioTrack -> { // plays by itself
                        track.setVolume(volume)
                        track.addSink(levelMeter)
                        main.removeCallbacks(checkTalking)
                        main.post(checkTalking)
                    }
                    is VideoTrack -> listener.onVideo(peer.id, track)
                    else -> {}
                }
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(channel: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
        }
    }

    /** Runs [block] on the main thread, unless the connection is gone by then. */
    private fun onMain(peer: Peer, block: () -> Unit) {
        main.post { if (!peer.closed) block() }
    }

    private inner class Sdp(
        private val peer: Peer,
        private val onFailure: () -> Unit = {},
        private val onSuccess: (SessionDescription?) -> Unit,
    ) : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) = onMain(peer) { onSuccess(sdp) }
        override fun onSetSuccess() = onMain(peer) { onSuccess(null) }
        override fun onCreateFailure(error: String?) = onMain(peer, onFailure)
        override fun onSetFailure(error: String?) = onMain(peer, onFailure)
    }

    // ---- WebRTC itself, created on first use so people who never use it don't load it

    private fun egl(): EglBase = egl ?: EglBase.create().also { egl = it }

    private fun factory(): PeerConnectionFactory = factory ?: run {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions(),
        )
        val adm = JavaAudioDeviceModule.builder(context)
            // Phones' own noise suppressors tend to swallow the start of a sentence; WebRTC's is gentler.
            .setUseHardwareNoiseSuppressor(false)
            // Play voices like the movie: same speaker or headphones, same volume control.
            // Call mode would lower the movie's quality and move sound to the earpiece.
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(message: String?) = micFailed()
                override fun onWebRtcAudioRecordStartError(
                    code: JavaAudioDeviceModule.AudioRecordStartErrorCode?,
                    message: String?,
                ) = micFailed()
                override fun onWebRtcAudioRecordError(message: String?) = micFailed()
            })
            .createAudioDeviceModule()
        audioModule = adm
        PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglContext, true, false))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglContext))
            .createPeerConnectionFactory()
            .also { factory = it }
    }

    private fun parseIceServers(a: JSONArray) = (0 until a.length()).map { i ->
        val s = a.getJSONObject(i)
        val urls = s.getJSONArray("urls")
        PeerConnection.IceServer.builder((0 until urls.length()).map { urls.getString(it) })
            .setUsername(s.optString("username"))
            .setPassword(s.optString("credential"))
            .createIceServer()
    }

    private companion object {
        const val RETRY_MS = 3000L
        const val CONNECT_TIMEOUT_MS = 20_000L
        const val TALKING_LEVEL = 650.0 // of 32767
        const val TALKING_HOLD_MS = 900L // pauses between words don't count as silence
        const val CAM_WIDTH = 640
        const val CAM_HEIGHT = 480
        const val CAM_FPS = 20
        const val CAM_BITRATE = 500_000
    }
}
