// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
package app.wewe.sync

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.UUID

/**
 * Voice chat over WebRTC, speaking the same protocol as `public/voice.js`.
 *
 * Whoever turns their mic on opens one send-only connection to every other member, and
 * closes them all when the mic goes off. Listeners just answer. Audio goes directly
 * between devices; the server only passes on the connection messages.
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
        /** No connection to this member could be made. It keeps retrying. */
        fun onVoiceUnreachable(memberId: String)
        fun onMicError()
    }

    private class Peer(val id: String, val sid: String, val outgoing: Boolean) {
        var pc: PeerConnection? = null
        var ready = false // remote description set, so candidates can be added
        var closed = false
        val queue = mutableListOf<IceCandidate>()
        var timeout: Runnable? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private var audioModule: JavaAudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var iceServers: List<PeerConnection.IceServer> = emptyList()
    private var myId: String? = null
    private var members: List<Member> = emptyList()
    private val outgoing = mutableMapOf<String, Peer>() // members hearing me
    private val incoming = mutableMapOf<String, Peer>() // members I hear
    private val warned = mutableSetOf<String>()
    private var micSource: AudioSource? = null
    private var micTrack: AudioTrack? = null
    private var closed = false

    /** False until a server that knows about voice chat has welcomed us. */
    var supported = false
        private set
    val micOn get() = micTrack != null

    // ---- Talking

    /** Turning the mic on needs the RECORD_AUDIO permission to be granted already. */
    fun setMic(on: Boolean) {
        if (closed || on == micOn) return
        if (on) {
            val f = factory()
            val source = f.createAudioSource(MediaConstraints())
            micSource = source
            micTrack = f.createAudioTrack("mic", source)
            warned.clear()
        } else {
            closeAll(outgoing)
            micTrack?.dispose()
            micTrack = null
            micSource?.dispose()
            micSource = null
        }
        sync.setMic(on)
        listener.onMicChanged(on)
        syncOutgoing()
    }

    /** Matches outgoing connections to who is in the room right now. */
    private fun syncOutgoing() {
        if (closed) return
        val listeners = if (micOn) members.filter { it.voice && it.id != myId }.map { it.id }.toSet() else emptySet()
        for (id in outgoing.keys - listeners) closePeer(outgoing, id)
        for (id in listeners - outgoing.keys) call(id)
    }

    private fun call(id: String) {
        val track = micTrack ?: return
        val peer = createPeer(outgoing, id, UUID.randomUUID().toString())
        val timeout = Runnable { callFailed(peer) }
        peer.timeout = timeout
        main.postDelayed(timeout, CONNECT_TIMEOUT_MS)
        val pc = peer.pc ?: return
        pc.addTransceiver(
            track,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("voice")),
        )
        pc.createOffer(Sdp(peer, onFailure = { callFailed(peer) }) { sendLocal(peer, it!!) }, MediaConstraints())
    }

    private fun callFailed(peer: Peer) {
        if (peer.closed) return
        if (warned.add(peer.id)) listener.onVoiceUnreachable(peer.id)
        closePeer(outgoing, peer.id)
        main.postDelayed({ syncOutgoing() }, RETRY_MS)
    }

    // ---- Listening

    private fun answer(from: String, sid: String, sdp: String) {
        val peer = createPeer(incoming, from, sid)
        val giveUp = { closePeer(incoming, from) }
        val pc = peer.pc ?: return giveUp()
        pc.setRemoteDescription(
            Sdp(peer, giveUp) {
                remoteReady(peer)
                pc.createAnswer(Sdp(peer, giveUp) { sendLocal(peer, it!!) }, MediaConstraints())
            },
            SessionDescription(SessionDescription.Type.OFFER, sdp),
        )
    }

    // ---- Messages from the server

    fun onSignal(from: String, data: JSONObject) {
        if (closed) return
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

    /** I (re)joined: everyone's ids are new, so all connections start over. */
    fun onWelcome(id: String, servers: JSONArray?) {
        if (closed) return
        myId = id
        supported = servers != null
        iceServers = servers?.let(::parseIceServers) ?: emptyList()
        closeAll(incoming)
        closeAll(outgoing)
        if (micOn) sync.setMic(true)
    }

    fun onMembers(list: List<Member>) {
        members = list
        val talking = list.filter { it.mic }.map { it.id }.toSet()
        for (id in incoming.keys - talking) closePeer(incoming, id)
        syncOutgoing()
    }

    fun close() {
        if (closed) return
        setMic(false)
        closed = true
        closeAll(incoming)
        main.removeCallbacksAndMessages(null)
        factory?.dispose()
        factory = null
        audioModule?.release()
        audioModule = null
    }

    // ---- Connections

    private fun createPeer(map: MutableMap<String, Peer>, id: String, sid: String): Peer {
        closePeer(map, id)
        val peer = Peer(id, sid, outgoing = map === outgoing)
        map[id] = peer
        val config = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        peer.pc = factory().createPeerConnection(config, Observer(peer))
        return peer
    }

    private fun closePeer(map: MutableMap<String, Peer>, id: String) {
        val peer = map.remove(id) ?: return
        peer.closed = true
        peer.timeout?.let(main::removeCallbacks)
        peer.pc?.dispose()
        peer.pc = null
    }

    private fun closeAll(map: MutableMap<String, Peer>) {
        for (id in map.keys.toList()) closePeer(map, id)
    }

    private fun sendLocal(peer: Peer, sdp: SessionDescription) {
        peer.pc?.setLocalDescription(
            Sdp(peer) {
                signal(peer, if (peer.outgoing) "offer" else "answer", JSONObject().put("sdp", sdp.description))
            },
            sdp,
        )
    }

    private fun remoteReady(peer: Peer) {
        peer.ready = true
        for (c in peer.queue) peer.pc?.addIceCandidate(c)
        peer.queue.clear()
    }

    private fun signal(peer: Peer, kind: String, data: JSONObject) =
        sync.rtc(peer.id, data.put("sid", peer.sid).put("kind", kind))

    private fun parseIceServers(a: JSONArray) = (0 until a.length()).map { i ->
        val s = a.getJSONObject(i)
        val urls = s.getJSONArray("urls")
        PeerConnection.IceServer.builder((0 until urls.length()).map { urls.getString(it) })
            .setUsername(s.optString("username"))
            .setPassword(s.optString("credential"))
            .createIceServer()
    }

    /** Created on first use, so people who never use voice don't load WebRTC. */
    private fun factory(): PeerConnectionFactory = factory ?: run {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions(),
        )
        val adm = JavaAudioDeviceModule.builder(context)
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
        PeerConnectionFactory.builder().setAudioDeviceModule(adm).createPeerConnectionFactory().also { factory = it }
    }

    private fun micFailed() {
        main.post {
            if (closed || !micOn) return@post
            setMic(false)
            listener.onMicError()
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

    private inner class Observer(private val peer: Peer) : PeerConnection.Observer {
        override fun onIceCandidate(c: IceCandidate) = onMain(peer) {
            signal(
                peer, "ice",
                JSONObject().put("candidate", c.sdp).put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex),
            )
        }

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) = onMain(peer) {
            if (!peer.outgoing) return@onMain
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> {
                    peer.timeout?.let(main::removeCallbacks)
                    warned.remove(peer.id)
                }
                PeerConnection.PeerConnectionState.FAILED -> callFailed(peer)
                else -> {}
            }
        }

        // Received audio plays by itself; nothing to do for the rest.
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

    private companion object {
        const val RETRY_MS = 3000L
        const val CONNECT_TIMEOUT_MS = 20_000L
    }
}
