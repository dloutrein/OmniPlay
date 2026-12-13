package com.omniplay.app.cast

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

// Casting protocols, in plain Kotlin (org.json is the only non-JDK piece; Android ships it) so
// they're tested on a desktop JVM. Same behaviour as the desktop app's castv2.ts / dlna.ts.

/** What the remote-control bar shows. */
data class CastPlayback(val state: String, val position: Double, val duration: Double)

/** A live channel to cast: the stream URL and the DRM details the provider's receiver needs. */
data class CastLiveStream(
    val url: String,
    /** The content type to send in the LOAD (the provider sends video/mp4; the receiver picks the parser). */
    val contentType: String,
    /** 2 = DASH, 4 = HLS. */
    val mediaFormatId: Int,
    val drmToken: String?,
    val drmLicenseUrl: String,
    val drmType: Int,
    val drmContentId: String?,
    /** The TV provider channel id and session (the receiver's own status lists both as channel_id / session_id). */
    val channelId: Int? = null,
    val sessionId: String? = null,
    /**
     * The program on now: its airing id and start/end (epoch seconds). The provider's player ignores the
     * stream URL and looks the channel up itself, and only treats it as live when now is inside this window.
     */
    val scheduleId: Int? = null,
    val programStart: Long? = null,
    val programEnd: Long? = null,
    /** The rest of what the provider's app sends (seen by inspecting its cast). */
    val programId: Int? = null,
    val programTitle: String? = null,
    val channelNumber: Int? = null,
    val channelLogo: String? = null
)

interface CastPlayer {
    fun play()
    fun pause()
    fun seek(seconds: Double)
    /** Current state, or null if it couldn't be read this time. */
    fun status(): CastPlayback?
    fun stop()
}

// ---------------------------------------------------------------- Google Cast (CASTV2)

private const val DEFAULT_MEDIA_RECEIVER = "CC1AD845"
/** The provider's own registered Cast receiver: it does the Widevine playback for a live channel on the TV,
 *  given the stream URL and the DRM token/type/content-id in the media metadata (as the provider's app does). */
private const val PROVIDER_RECEIVER = "559B0340"
private const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
private const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
private const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
private const val NS_MEDIA = "urn:x-cast:com.google.cast.media"
/** The provider's own channel to its player (config, state, metadata). */
private const val NS_PROVIDER = "urn:x-cast:ca.fizztv.gtv"
private const val SENDER = "sender-omniplay"

/**
 * A Cast message for the log: secrets (tokens, licence details, signed URL query strings) shown
 * only by their length, and long messages cut, so the log can be shared.
 */
fun redactForLog(json: JSONObject, maxLength: Int = 1500): String {
    fun clean(v: Any?, key: String): Any? = when (v) {
        is JSONObject -> JSONObject().also { o -> v.keys().forEach { k -> o.put(k, clean(v.opt(k), k)) } }
        is JSONArray -> JSONArray().also { a -> for (i in 0 until v.length()) a.put(clean(v.opt(i), key)) }
        is String -> if (Regex("token|licen[cs]e|signature|secret|password|auth|session", RegexOption.IGNORE_CASE).containsMatchIn(key)) "<${v.length} chars>"
            else v.replace(Regex("\\?[^\"\\s]*")) { m -> if (m.value.length > 1) "?<${m.value.length - 1} chars>" else m.value }
                // Access codes inside a stream address's path (long hex runs).
                .replace(Regex("[0-9a-fA-F]{16,}")) { m -> "<${m.value.length} hex>" }
        else -> v
    }
    val text = (clean(json, "") as JSONObject).toString()
    return if (text.length > maxLength) text.take(maxLength) + "…" else text
}

private fun castLog(message: String) = com.omniplay.app.log.AppLog.log("cast", message)

/** The phone's Wi-Fi (or Ethernet) network, null when it has none: local connections go over it directly. */
@Suppress("DEPRECATION")
fun wifiNetwork(): android.net.Network? {
    val cm = com.omniplay.app.di.ServiceLocator.context.getSystemService(android.net.ConnectivityManager::class.java) ?: return null
    return cm.allNetworks.firstOrNull { n ->
        cm.getNetworkCapabilities(n)?.let {
            it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
        } == true
    }
}

object CastMessages {
    private fun varint(out: ByteArrayOutputStream, value: Int) {
        var v = value
        do {
            var b = v and 0x7f
            v = v ushr 7
            if (v != 0) b = b or 0x80
            out.write(b)
        } while (v != 0)
    }

    private fun string(out: ByteArrayOutputStream, tag: Int, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        out.write(tag)
        varint(out, bytes.size)
        out.write(bytes)
    }

    /** CastMessage { protocol_version=1: 0, source_id=2, destination_id=3, namespace=4, payload_type=5: STRING, payload_utf8=6 }, length-prefixed. */
    fun encode(source: String, destination: String, namespace: String, data: String): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(0x08); body.write(0x00)
        string(body, 0x12, source)
        string(body, 0x1a, destination)
        string(body, 0x22, namespace)
        body.write(0x28); body.write(0x00)
        string(body, 0x32, data)
        val bytes = body.toByteArray()
        val framed = ByteArrayOutputStream()
        framed.write(bytes.size ushr 24); framed.write(bytes.size ushr 16 and 0xff); framed.write(bytes.size ushr 8 and 0xff); framed.write(bytes.size and 0xff)
        framed.write(bytes)
        return framed.toByteArray()
    }

    /** Returns (source, destination, namespace, data). */
    fun decode(body: ByteArray): List<String> {
        val fields = arrayOf("", "", "", "")
        var pos = 0
        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val b = body[pos++].toInt() and 0xff
                result = result or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
        }
        while (pos < body.size) {
            val key = readVarint().toInt()
            val field = key ushr 3
            when (key and 7) {
                0 -> readVarint()
                2 -> {
                    val len = readVarint().toInt()
                    val value = String(body, pos, len, Charsets.UTF_8)
                    pos += len
                    when (field) {
                        2 -> fields[0] = value
                        3 -> fields[1] = value
                        4 -> fields[2] = value
                        6 -> fields[3] = value
                    }
                }
                else -> error("Unexpected Cast message encoding.")
            }
        }
        return fields.toList()
    }
}

/** One connection to a Google TV / Chromecast, playing a URL on its Default Media Receiver. */
class CastV2Session private constructor(private val socket: SSLSocket) : CastPlayer {
    private val out: OutputStream = socket.outputStream
    private val requestIds = AtomicInteger(1)
    private val waiters = ConcurrentHashMap<Int, (JSONObject) -> Unit>()
    @Volatile private var transportId: String? = null
    @Volatile private var sessionId: String? = null
    @Volatile private var mediaSessionId: Int? = null
    @Volatile private var last: CastPlayback? = null
    @Volatile private var closed = false
    /** Logs every message both ways (every cast, to see why one won't start). */
    @Volatile private var trace = true
    /** The player launched by [launchApp] is still up (false once the TV closes it). */
    @Volatile private var appRunning = false

    /** Connected, with the provider's player running on the TV and ready for a channel. */
    val liveReady: Boolean get() = !closed && appRunning && launchedApp == PROVIDER_RECEIVER
    @Volatile private var launchedApp: String? = null

    /**
     * Starts the provider's player on the TV right away (the TV shows the provider's name), as the provider's app does when
     * its Cast button connects; a channel played afterwards goes straight to it.
     */
    fun prepareLive() {
        trace = true
        launchApp(PROVIDER_RECEIVER)
        castLog("connected: the provider's player is running on the TV")
    }

    /** How a live LOAD is going: null (waiting), "playing", "rejected", "error" or "closed". */
    @Volatile private var liveOutcome: String? = null

    companion object {
        fun connect(host: String, port: Int = 8009, timeoutMs: Int = 8000): CastV2Session {
            // Cast devices present a self-signed certificate.
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            val ssl = SSLContext.getInstance("TLS").apply { init(null, trustAll, SecureRandom()) }
            // Tied to the Wi-Fi network: a VPN-like tunnel on the phone (some phones have one built
            // in) would otherwise carry the connection away from the home network, and the TV,
            // found fine on the Wi-Fi, couldn't be reached to play.
            val wifi = wifiNetwork()
            castLog("connecting to $host:$port" + (if (wifi != null) " over Wi-Fi" else ""))
            // A VPN in lockdown mode ("Block connections without VPN") doesn't let apps use the
            // Wi-Fi directly (EPERM): then a normal connection, which that VPN may block for the
            // home network.
            val raw = wifi?.let { n -> runCatching { n.socketFactory.createSocket() }.onFailure {
                castLog("can't use the Wi-Fi directly (${it.message}): a VPN on this phone in lockdown mode? Trying a normal connection")
            }.getOrNull() } ?: java.net.Socket()
            try {
                raw.connect(InetSocketAddress(host, port), timeoutMs)
            } catch (e: Exception) {
                runCatching { raw.close() }
                castLog("connecting to $host:$port failed: ${e.message}")
                throw e
            }
            castLog("connected to $host:$port from ${raw.localAddress?.hostAddress}:${raw.localPort}")
            val socket = ssl.socketFactory.createSocket(raw, host, port, true) as SSLSocket
            socket.startHandshake()
            castLog("secure session with the TV established")
            return CastV2Session(socket).also { it.begin() }
        }
    }

    private fun begin() {
        thread(isDaemon = true, name = "cast-reader") { readLoop() }
        send(NS_CONNECTION, "receiver-0", JSONObject().put("type", "CONNECT"))
        thread(isDaemon = true, name = "cast-heartbeat") {
            while (!closed) {
                Thread.sleep(5000)
                send(NS_HEARTBEAT, "receiver-0", JSONObject().put("type", "PING"))
            }
        }
    }

    @Synchronized
    private fun send(namespace: String, destination: String, payload: JSONObject) {
        if (closed) return
        runCatching { out.write(CastMessages.encode(SENDER, destination, namespace, payload.toString())); out.flush() }
            .onFailure { close() }
    }

    private fun request(namespace: String, destination: String, payload: JSONObject, timeoutMs: Long = 15_000): JSONObject {
        val id = requestIds.getAndIncrement()
        val latch = CountDownLatch(1)
        var reply: JSONObject? = null
        waiters[id] = { reply = it; latch.countDown() }
        send(namespace, destination, payload.put("requestId", id))
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            waiters.remove(id)
            throw IllegalStateException("The TV didn't answer.")
        }
        return reply!!
    }

    private fun readLoop() {
        val input = DataInputStream(socket.inputStream)
        try {
            while (!closed) {
                val len = input.readInt()
                val body = ByteArray(len)
                input.readFully(body)
                val (source, _, namespace, data) = CastMessages.decode(body)
                val payload = runCatching { JSONObject(data) }.getOrNull() ?: continue
                if (namespace == NS_HEARTBEAT && payload.optString("type") == "PING") {
                    send(NS_HEARTBEAT, source, JSONObject().put("type", "PONG"))
                    continue
                }
                // Everything the TV says (but the heartbeat), for diagnosing a channel that won't start.
                if (trace && namespace != NS_HEARTBEAT) castLog("← ${namespace.removePrefix("urn:x-cast:")}: ${redactForLog(payload)}")
                if (namespace == NS_MEDIA && payload.optString("type") in setOf("LOAD_FAILED", "LOAD_CANCELLED", "INVALID_REQUEST")) {
                    liveOutcome = "rejected"
                    last = CastPlayback("error", 0.0, last?.duration ?: 0.0)
                }
                if (namespace == NS_MEDIA && payload.optString("type") == "MEDIA_STATUS") {
                    val status = payload.optJSONArray("status")?.optJSONObject(0)
                    if (status != null) {
                        when (status.optString("playerState")) {
                            "PLAYING", "BUFFERING", "PAUSED" -> liveOutcome = "playing"
                            "IDLE" -> if (status.optString("idleReason") == "ERROR") liveOutcome = "error"
                        }
                        if (status.has("mediaSessionId")) mediaSessionId = status.getInt("mediaSessionId")
                        val duration = status.optJSONObject("media")?.optDouble("duration", Double.NaN)?.takeIf { !it.isNaN() }
                        last = CastPlayback(
                            when (status.optString("playerState")) {
                                "PLAYING" -> "playing"; "PAUSED" -> "paused"; "BUFFERING" -> "buffering"
                                // The TV gave up on the media (format it can't play, unreachable file…).
                                else -> if (status.optString("idleReason") == "ERROR") "error" else "stopped"
                            },
                            status.optDouble("currentTime", 0.0),
                            duration ?: last?.duration ?: 0.0
                        )
                    }
                }
                if (namespace == NS_CONNECTION && payload.optString("type") == "CLOSE" && source == transportId) {
                    appRunning = false
                    if (liveOutcome == null) liveOutcome = "closed"
                    last = CastPlayback("stopped", last?.position ?: 0.0, last?.duration ?: 0.0)
                }
                val id = payload.optInt("requestId", 0)
                if (id != 0) waiters.remove(id)?.invoke(payload)
            }
        } catch (_: Exception) {
            close()
        }
    }

    /** Launches [appId] on the TV (or joins it) and connects to its media transport. */
    private fun launchApp(appId: String) {
        launchedApp = appId
        castLog("→ LAUNCH $appId on the TV")
        val status = request(NS_RECEIVER, "receiver-0", JSONObject().put("type", "LAUNCH").put("appId", appId))
        if (status.optString("type") == "LAUNCH_ERROR") error("The TV couldn't start its player.")
        val apps: JSONArray = status.optJSONObject("status")?.optJSONArray("applications") ?: JSONArray()
        val app = (0 until apps.length()).map { apps.getJSONObject(it) }.firstOrNull { it.optString("appId") == appId }
            ?: error("The TV didn't start its player.")
        transportId = app.getString("transportId")
        sessionId = app.optString("sessionId")
        appRunning = true
        // Introduces this app the way Google's own Cast library does (some players look at it).
        send(
            NS_CONNECTION, transportId!!,
            JSONObject().put("type", "CONNECT").put("origin", JSONObject())
                .put("userAgent", "Android CastSDK,${android.os.Build.VERSION.RELEASE},${android.os.Build.MODEL}")
                .put("senderInfo", JSONObject().put("sdkType", 2).put("version", "21.4.0").put("platform", 1)
                    .put("systemVersion", android.os.Build.VERSION.RELEASE).put("connectionType", 1))
        )
    }

    private fun sendLoad(media: JSONObject, failMessage: String) {
        if (trace) castLog("→ LOAD: ${redactForLog(media)}")
        val reply = request(NS_MEDIA, transportId!!, JSONObject().put("type", "LOAD").put("autoplay", true).put("currentTime", 0).put("media", media))
        if (reply.optString("type") == "LOAD_FAILED" || reply.optString("type") == "INVALID_REQUEST") error(failMessage)
    }

    /** Starts the Default Media Receiver (or joins it) and plays [url]. */
    fun load(url: String, contentType: String, title: String) {
        castLog("file \"$title\" ($contentType): starting the TV's own player")
        launchApp(DEFAULT_MEDIA_RECEIVER)
        val media = JSONObject().put("contentId", url).put("contentType", contentType).put("streamType", "BUFFERED")
            .put("metadata", JSONObject().put("metadataType", 0).put("title", title))
        sendLoad(media, "The TV couldn't play this file (it may not support this format).")
    }

    /**
     * Casts a live channel. Launches the provider's own receiver (which does the Widevine playback on
     * the TV) and hands it the stream URL plus the DRM token/type/content-id in the media metadata —
     * the same keys the provider's app sends. A protected channel needs this receiver; the Default Media
     * Receiver can't do the Vualto Widevine licence.
     */
    /**
     * Plays a live channel the way the provider's app does (read from its cast code): first a
     * "config" message on the provider's own channel (language, parental settings, autoplay — the player
     * waits for it), then a LOAD whose metadata uses the provider's field names and number types, with
     * cast_session_id = the TV provider login session. No stream type is set (the provider's app leaves it).
     */
    fun loadLive(stream: CastLiveStream, title: String) {
        trace = true
        castLog("live \"$title\": format ${stream.mediaFormatId}, drm type ${stream.drmType}, token ${if (stream.drmToken != null) "yes" else "no"}, channel ${stream.channelId}, session ${if (stream.sessionId != null) "yes" else "no"}")
        // Field for field what the provider's own app sends for a live program (inspected on the TV).
        val now = System.currentTimeMillis() / 1000
        val start = stream.programStart?.takeIf { it <= now } ?: (now - 60)
        val end = stream.programEnd?.takeIf { it > now } ?: (now + 3600)
        val program = stream.programTitle ?: title
        val metadata = JSONObject().put("metadataType", 1)
            .put("content_type", 1)
            .put("key_title", program)
            .put("program_title", program)
            .put("channel_name", title)
            .put("resume_position", (now - start) * 1000)
            .put("favorite_state", 0)
            .put("advisory_type", 0)
            .put("tier_state", 0)
            .put("subtitles", 0)
            .put("restart_state", 0)
            .put("descriptive_audio_state", 0)
            .put("program_is_vcloud", 0)
            .put("live_state", 1)
            .put("show_time_state", 0)
            .put("restart_available_state", 0)
            .put("media_format_id", stream.mediaFormatId)
            .put("trick_mode", 1)
            .put("start_time", start)
            .put("end_time", end)
            .put("program_progress", (((now - start) * 100) / (end - start).coerceAtLeast(1)).toInt())
        stream.sessionId?.let { metadata.put("cast_session_id", it) }
        stream.channelId?.let { metadata.put("channel_id", it) }
        stream.scheduleId?.takeIf { it > 0 }?.let { metadata.put("schedule_id", it) }
        stream.programId?.takeIf { it > 0 }?.let { metadata.put("program_id", it) }
        stream.channelNumber?.let { metadata.put("channel_number", it) }
        stream.channelLogo?.let { metadata.put("channel_url", it) }
        stream.drmToken?.let { token ->
            metadata.put("drm_license_url", stream.drmLicenseUrl).put("drm_token", token).put("drm_type", stream.drmType)
            stream.drmContentId?.let { metadata.put("contentId", it) }
        }
        // As the provider's app builds it: no stream type ("NONE"), and the LOAD has no autoplay flag.
        val media = JSONObject().put("contentId", stream.url).put("contentUrl", stream.url)
            .put("contentType", "video/mp4").put("streamType", "NONE").put("metadata", metadata)
        val lang = if (java.util.Locale.getDefault().language == "fr") "fr" else "en"
        val config = JSONObject().put("command", "config").put(
            "config",
            JSONObject().put("lang", lang).put("advisory", 5).put("pin_unlock_time", 0).put("last_pin_unlock_time", 0L)
                .put("autoplay", 1).put("is_sender_active", 1).put("has_restriction_parental_control", 0)
        )
        var outcome = ""
        for (attempt in 1..2) {
            if (attempt > 1) runCatching { sessionId?.let { s -> request(NS_RECEIVER, "receiver-0", JSONObject().put("type", "STOP").put("sessionId", s), 3000) } }
            // Already running (started when the Chromecast was picked): straight to the channel.
            if (attempt > 1 || !liveReady) {
                launchApp(PROVIDER_RECEIVER)
                // The player says it's running a moment before it can take a stream.
                Thread.sleep(1500)
            }
            liveOutcome = null
            castLog("→ config: ${redactForLog(config)}")
            send(NS_PROVIDER, transportId!!, config)
            Thread.sleep(300)
            castLog("→ LOAD: ${redactForLog(media)}")
            send(NS_MEDIA, transportId!!, JSONObject().put("type", "LOAD").put("requestId", requestIds.getAndIncrement())
                .put("currentTime", 0).put("media", media))
            // Wait until it plays, or says no, or closes (up to 25 s).
            val until = System.currentTimeMillis() + 25_000
            while (liveOutcome == null && !closed && System.currentTimeMillis() < until) Thread.sleep(200)
            outcome = liveOutcome ?: if (closed) "closed" else "timeout"
            castLog("live \"$title\": attempt $attempt → $outcome")
            if (outcome == "playing" || outcome == "timeout") return // timeout: still loading, the status polling follows it
            Thread.sleep(2000)
        }
        error("The TV provider's player couldn't start this channel ($outcome).")
    }

    private fun media(type: String, extra: JSONObject = JSONObject()) {
        val transport = transportId ?: return
        val session = mediaSessionId ?: return
        thread(isDaemon = true) { runCatching { request(NS_MEDIA, transport, extra.put("type", type).put("mediaSessionId", session)) } }
    }

    override fun play() = media("PLAY")
    override fun pause() = media("PAUSE")
    override fun seek(seconds: Double) = media("SEEK", JSONObject().put("currentTime", seconds))

    override fun status(): CastPlayback? {
        transportId?.let { runCatching { request(NS_MEDIA, it, JSONObject().put("type", "GET_STATUS"), 5000) } }
        return if (closed) CastPlayback("stopped", last?.position ?: 0.0, last?.duration ?: 0.0) else last
    }

    /**
     * Diagnostic: looks at what another app (e.g. the TV provider's own app) is casting, without
     * touching it. Logs the TV's apps, the media as that app loaded it, and what the TV says for a while.
     */
    fun inspect(listenMs: Long = 20_000) {
        trace = true
        val status = request(NS_RECEIVER, "receiver-0", JSONObject().put("type", "GET_STATUS"))
        val apps = status.optJSONObject("status")?.optJSONArray("applications") ?: JSONArray()
        castLog("inspect: ${apps.length()} app(s) running")
        for (i in 0 until apps.length()) {
            val app = apps.getJSONObject(i)
            val transport = app.optString("transportId")
            if (transport.isEmpty()) continue
            castLog("inspect: app ${app.optString("appId")} \"${app.optString("displayName")}\"")
            if (app.optBoolean("isIdleScreen")) continue
            send(NS_CONNECTION, transport, JSONObject().put("type", "CONNECT"))
            val media = runCatching { request(NS_MEDIA, transport, JSONObject().put("type", "GET_STATUS"), 5000) }.getOrNull()
            if (media != null) {
                // In full (secrets still hidden), in pieces so nothing is cut.
                redactForLog(media, Int.MAX_VALUE).chunked(1500).forEachIndexed { n, part -> castLog("inspect media [${n + 1}]: $part") }
            }
            val namespaces = app.optJSONArray("namespaces")
            if (namespaces?.toString()?.contains(NS_PROVIDER) == true) {
                send(NS_PROVIDER, transport, JSONObject().put("command", "METADATA_STATUS"))
                send(NS_PROVIDER, transport, JSONObject().put("command", "STATE"))
            }
        }
        Thread.sleep(listenMs)
        castLog("inspect: done")
        close()
    }

    override fun stop() {
        sessionId?.let { s -> runCatching { request(NS_RECEIVER, "receiver-0", JSONObject().put("type", "STOP").put("sessionId", s), 3000) } }
        close()
    }

    private fun close() {
        if (closed) return
        closed = true
        runCatching { socket.close() }
    }
}

// ---------------------------------------------------------------- DLNA (UPnP AV)

data class DlnaDevice(val id: String, val name: String, val host: String, val controlUrl: String)

object Dlna {
    private const val AVTRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
    /** The protocolInfo DLNA flags TVs expect for a seekable HTTP stream. */
    const val FEATURES = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"

    private fun tag(xml: String, name: String): String? =
        Regex("<(?:\\w+:)?$name[^>]*>([\\s\\S]*?)</(?:\\w+:)?$name>", RegexOption.IGNORE_CASE).find(xml)?.groupValues?.get(1)?.trim()?.let(::unescape)

    fun unescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
    fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")

    /** Samsung TVs know Matroska as video/x-mkv. */
    fun mime(contentType: String) = if (contentType == "video/x-matroska") "video/x-mkv" else contentType

    fun describe(location: String): DlnaDevice? {
        val xml = httpGet(location) ?: return null
        val services = Regex("<service>[\\s\\S]*?</service>", RegexOption.IGNORE_CASE).findAll(xml).map { it.value }
        val av = services.firstOrNull { (tag(it, "serviceType") ?: "").startsWith("urn:schemas-upnp-org:service:AVTransport:") } ?: return null
        val control = tag(av, "controlURL") ?: return null
        val base = tag(xml, "URLBase")?.takeIf { it.isNotBlank() } ?: location
        val host = URI(location).host
        return DlnaDevice(tag(xml, "UDN") ?: location, tag(xml, "friendlyName") ?: host, host, URL(URL(base), control).toString())
    }

    /** Finds DLNA renderers (Samsung and most other smart TVs) with an SSDP search. */
    fun discover(timeoutMs: Int = 3000): List<DlnaDevice> {
        val locations = linkedSetOf<String>()
        MulticastSocket(null).use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(0))
            socket.soTimeout = 300
            val search = listOf(
                "M-SEARCH * HTTP/1.1", "HOST: 239.255.255.250:1900", "MAN: \"ssdp:discover\"", "MX: 2",
                "ST: urn:schemas-upnp-org:device:MediaRenderer:1", "", ""
            ).joinToString("\r\n").toByteArray()
            val group = InetAddress.getByName("239.255.255.250")
            val end = System.currentTimeMillis() + timeoutMs
            var sent = 0
            val buf = ByteArray(4096)
            while (System.currentTimeMillis() < end) {
                if (sent < 3) {
                    socket.send(DatagramPacket(search, search.size, group, 1900))
                    sent++
                }
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    Regex("^location:\\s*(.+)$", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
                        .find(String(packet.data, 0, packet.length))?.groupValues?.get(1)?.trim()?.let { locations += it }
                } catch (_: SocketTimeoutException) {
                }
            }
        }
        return locations.mapNotNull { runCatching { describe(it) }.getOrNull() }.distinctBy { it.id }
    }

    fun parseDuration(value: String?): Double {
        if (value == null || !Regex("^\\d+:\\d{2}:\\d{2}").containsMatchIn(value)) return 0.0
        val (h, m, s) = value.split(":")
        return h.toDouble() * 3600 + m.toDouble() * 60 + s.toDouble()
    }

    fun clock(seconds: Double): String {
        val s = seconds.toLong().coerceAtLeast(0)
        return "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
    }

    internal fun httpGet(url: String): String? {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 4000
        c.readTimeout = 4000
        return try {
            if (c.responseCode in 200..299) c.inputStream.bufferedReader().readText() else null
        } finally {
            c.disconnect()
        }
    }
}

class DlnaPlayer(private val device: DlnaDevice) : CastPlayer {
    private fun soap(action: String, args: String): String {
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body><u:$action xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"><InstanceID>0</InstanceID>$args</u:$action></s:Body></s:Envelope>"
        val c = URL(device.controlUrl).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 8000
        c.readTimeout = 8000
        c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        c.setRequestProperty("SOAPAction", "\"urn:schemas-upnp-org:service:AVTransport:1#$action\"")
        try {
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
            if (code !in 200..299) {
                val detail = Regex("<errorDescription>([^<]*)</errorDescription>").find(text)?.groupValues?.get(1) ?: "HTTP $code"
                error("The TV refused $action: $detail")
            }
            return text
        } finally {
            c.disconnect()
        }
    }

    fun load(url: String, contentType: String, title: String, kind: String) {
        val upnpClass = when (kind) {
            "audio" -> "object.item.audioItem.musicTrack"
            "image" -> "object.item.imageItem.photo"
            else -> "object.item.videoItem"
        }
        val didl = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
            "<item id=\"0\" parentID=\"-1\" restricted=\"1\"><dc:title>${Dlna.escape(title)}</dc:title><upnp:class>$upnpClass</upnp:class>" +
            "<res protocolInfo=\"http-get:*:${Dlna.mime(contentType)}:${Dlna.FEATURES}\">${Dlna.escape(url)}</res></item></DIDL-Lite>"
        runCatching { soap("Stop", "") }
        soap("SetAVTransportURI", "<CurrentURI>${Dlna.escape(url)}</CurrentURI><CurrentURIMetaData>${Dlna.escape(didl)}</CurrentURIMetaData>")
        soap("Play", "<Speed>1</Speed>")
    }

    override fun play() { soap("Play", "<Speed>1</Speed>") }
    override fun pause() { soap("Pause", "") }
    override fun seek(seconds: Double) { soap("Seek", "<Unit>REL_TIME</Unit><Target>${Dlna.clock(seconds)}</Target>") }
    override fun stop() { runCatching { soap("Stop", "") } }

    override fun status(): CastPlayback? = runCatching {
        val transport = soap("GetTransportInfo", "")
        val position = soap("GetPositionInfo", "")
        fun tag(xml: String, name: String) = Regex("<$name>([^<]*)</$name>").find(xml)?.groupValues?.get(1)
        CastPlayback(
            when (tag(transport, "CurrentTransportState")) {
                "PLAYING" -> "playing"; "PAUSED_PLAYBACK" -> "paused"; "TRANSITIONING" -> "buffering"; else -> "stopped"
            },
            Dlna.parseDuration(tag(position, "RelTime")),
            Dlna.parseDuration(tag(position, "TrackDuration"))
        )
    }.getOrNull()
}
