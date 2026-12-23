// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
package app.wewe.sync

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

data class FileInfo(val name: String, val size: Long, val duration: Double)

data class Member(
    val id: String,
    val name: String,
    val file: FileInfo?,
    val buffering: Boolean,
    val ready: Boolean,
    /** Their app understands voice chat. */
    val voice: Boolean = false,
    /** Their microphone is on. */
    val mic: Boolean = false,
    /** Their app can show cameras. */
    val camera: Boolean = false,
    /** Their camera is on. */
    val cam: Boolean = false,
)

/**
 * WebSocket client for the WeWe server. Same protocol as the web client.
 * All [Listener] callbacks are delivered on the main thread.
 */
class SyncClient(
    serverInput: String,
    val room: String,
    private val name: String,
    private val listener: Listener,
) {
    interface Listener {
        fun onConnectionChanged(connected: Boolean, rttMs: Long?)
        /** [iceServers] is null when the server is too old for voice chat. */
        fun onWelcome(myId: String, state: RoomState, members: List<Member>, iceServers: JSONArray?)
        fun onState(state: RoomState, by: String?, reason: String?, waitingOn: List<String>)
        fun onMembers(members: List<Member>)
        fun onChat(from: String?, text: String, system: Boolean)
        fun onReaction(from: String, emoji: String)
        /** A voice or camera connection message from another member. */
        fun onRtc(from: String, data: JSONObject)
        fun onError(message: String)
    }

    val clock = ClockSync()
    val wsUrl = ServerUrl.webSocket(serverInput)
    val inviteLink = ServerUrl.invite(serverInput, room)

    @Volatile var joined = false
        private set
    var myId: String? = null
        private set

    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val main = Handler(Looper.getMainLooper())
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var pingTask: ScheduledFuture<*>? = null
    @Volatile private var ws: WebSocket? = null
    @Volatile private var closed = false
    private var reconnectDelay = 500L
    private var lastFile: FileInfo? = null

    fun serverNow(): Long = clock.serverNow(System.currentTimeMillis())

    fun connect() {
        if (closed) return
        val socket = http.newWebSocket(Request.Builder().url(wsUrl).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectDelay = 500
                for (i in 0 until 8) scheduler.schedule({ ping() }, i * 120L, TimeUnit.MILLISECONDS)
                pingTask?.cancel(false)
                pingTask = scheduler.scheduleWithFixedDelay({ ping() }, 3, 3, TimeUnit.SECONDS)
                send(JSONObject().put("t", "join").put("room", room).put("name", name).put("voice", true).put("camera", true))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== ws) return
                handle(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = dropped(webSocket)
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dropped(webSocket)
        })
        ws = socket
    }

    private fun dropped(socket: WebSocket) {
        if (socket !== ws) return
        joined = false
        main.post { listener.onConnectionChanged(false, null) }
        if (closed) return
        val delay = reconnectDelay
        reconnectDelay = (reconnectDelay * 2).coerceAtMost(8000)
        scheduler.schedule({ connect() }, delay, TimeUnit.MILLISECONDS)
    }

    fun close() {
        closed = true
        joined = false
        pingTask?.cancel(false)
        ws?.close(1000, "bye")
        scheduler.shutdown()
    }

    private fun ping() = send(JSONObject().put("t", "ping").put("c", System.currentTimeMillis()))

    private fun send(o: JSONObject) {
        ws?.send(o.toString())
    }

    // ---- Intents (the server decides; we follow the resulting timeline) ----
    fun play() = send(JSONObject().put("t", "control").put("action", "play"))
    fun pause(position: Double) = send(JSONObject().put("t", "control").put("action", "pause").put("position", position))
    fun seek(position: Double) = send(JSONObject().put("t", "control").put("action", "seek").put("position", position))
    fun setRate(rate: Double) = send(JSONObject().put("t", "control").put("action", "rate").put("rate", rate))
    fun chat(text: String) = send(JSONObject().put("t", "chat").put("text", text))
    fun reaction(emoji: String) = send(JSONObject().put("t", "reaction").put("emoji", emoji))
    fun setMic(on: Boolean) = send(JSONObject().put("t", "mic").put("on", on))
    fun setCam(on: Boolean) = send(JSONObject().put("t", "cam").put("on", on))
    fun rtc(to: String, data: JSONObject) = send(JSONObject().put("t", "rtc").put("to", to).put("data", data))
    fun setBuffering(b: Boolean) = send(JSONObject().put("t", "buffering").put("buffering", b))
    fun setReady(b: Boolean) = send(JSONObject().put("t", "ready").put("ready", b))

    fun announceFile(file: FileInfo) {
        lastFile = file
        if (!joined) return
        send(
            JSONObject().put("t", "file").put(
                "file",
                JSONObject().put("name", file.name).put("size", file.size)
                    .put("duration", file.duration),
            ),
        )
        setReady(true)
    }

    // ---- Incoming ----
    private fun handle(text: String) {
        val msg = try { JSONObject(text) } catch (e: Exception) { return }
        when (msg.optString("t")) {
            "pong" -> {
                clock.addSample(msg.getLong("c"), msg.getLong("s"), System.currentTimeMillis())
                if (joined && clock.calibrated) {
                    val rtt = clock.rtt
                    main.post { listener.onConnectionChanged(true, rtt) }
                }
            }
            "welcome" -> {
                myId = msg.getString("id")
                joined = true
                val state = parseState(msg.getJSONObject("state"))
                val members = parseMembers(msg.getJSONArray("members"))
                val iceServers = msg.optJSONArray("iceServers")
                lastFile?.let { announceFile(it) }
                main.post {
                    listener.onConnectionChanged(true, if (clock.calibrated) clock.rtt else null)
                    listener.onWelcome(myId!!, state, members, iceServers)
                }
            }
            "state" -> {
                val state = parseState(msg.getJSONObject("state"))
                val by = msg.optString("by").ifEmpty { null }
                val reason = msg.optString("reason").ifEmpty { null }
                val waiting = msg.optJSONArray("waitingOn")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
                main.post { listener.onState(state, by, reason, waiting) }
            }
            "members" -> {
                val members = parseMembers(msg.getJSONArray("members"))
                main.post { listener.onMembers(members) }
            }
            "chat" -> {
                val system = msg.optBoolean("system")
                val from = msg.optString("from").ifEmpty { null }
                val t = msg.optString("text")
                main.post { listener.onChat(from, t, system) }
            }
            "reaction" -> {
                val from = msg.optString("from")
                val emoji = msg.optString("emoji")
                main.post { listener.onReaction(from, emoji) }
            }
            "rtc" -> {
                val from = msg.optString("from")
                val data = msg.optJSONObject("data") ?: return
                main.post { listener.onRtc(from, data) }
            }
            "error" -> {
                val e = msg.optString("error")
                main.post { listener.onError(e) }
            }
        }
    }

    private fun parseState(o: JSONObject) = RoomState(
        playing = o.optBoolean("playing"),
        position = o.optDouble("position", 0.0),
        at = o.optLong("at"),
        rate = o.optDouble("rate", 1.0),
        version = o.optInt("version"),
    )

    private fun parseMembers(a: JSONArray): List<Member> = (0 until a.length()).map { i ->
        val m = a.getJSONObject(i)
        val f = m.optJSONObject("file")
        Member(
            id = m.optString("id"),
            name = m.optString("name"),
            file = f?.let {
                FileInfo(it.optString("name"), it.optLong("size"), it.optDouble("duration", 0.0))
            },
            buffering = m.optBoolean("buffering"),
            ready = m.optBoolean("ready"),
            voice = m.optBoolean("voice"),
            mic = m.optBoolean("mic"),
            camera = m.optBoolean("camera"),
            cam = m.optBoolean("cam"),
        )
    }
}

/** Other members whose movie length differs from mine by more than the tolerance. */
fun lengthMismatches(myDuration: Double, members: List<Member>, myId: String?): List<Member> =
    members.filter { m -> m.id != myId && m.file != null && m.file.duration > 0 && !durationsMatch(myDuration, m.file.duration) }
