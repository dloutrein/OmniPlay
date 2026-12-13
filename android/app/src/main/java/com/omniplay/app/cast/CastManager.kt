package com.omniplay.app.cast

import android.content.Context
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.omniplay.app.data.SettingsRepository
import com.omniplay.app.model.MediaItem
import com.omniplay.app.model.MediaKind
import com.omniplay.app.model.MediaSourceType
import com.omniplay.app.network.SmbContextFactory
import jcifs.smb.SmbFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A TV the phone can cast to. */
data class CastTarget(
    val id: String,
    val name: String,
    /** "chromecast" (Google Cast) or "dlna" (e.g. a Samsung TV). */
    val kind: String,
    val host: String,
    val port: Int = 8009,
    val controlUrl: String = ""
)

data class CastUiState(
    val deviceName: String,
    val itemName: String,
    /** loading / playing / paused / buffering / stopped / error */
    val state: String,
    val position: Double,
    val duration: Double,
    val error: String? = null
)

/**
 * Casting from the phone: finds Google TV / Chromecast devices (mDNS via NsdManager) and DLNA TVs
 * such as Samsung (SSDP), and plays library items on them. The TV streams the file from a small
 * server in the app (MediaHttpServer); TransferService keeps the app running while that happens.
 */
class CastManager(private val context: Context, private val settingsRepo: SettingsRepository) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = MediaHttpServer()
    private var player: CastPlayer? = null
    private var token: String? = null
    /** For an AAC-audio copy: where the current stream starts in the file, and the item's title. */
    private var transcoded: Pair<Int, String>? = null
    /** True while a seek re-loads the copy (the TV reports the old one as stopped meanwhile). */
    @Volatile private var reloading = false
    private var poll: Job? = null

    private val _state = MutableStateFlow<CastUiState?>(null)
    val state: StateFlow<CastUiState?> = _state.asStateFlow()

    /** The TV picked with the Cast button: tapping an item plays it there. */
    private val _target = MutableStateFlow<CastTarget?>(null)
    val target: StateFlow<CastTarget?> = _target.asStateFlow()

    fun isActive() = _state.value.let { it != null && it.state != "error" && it.state != "stopped" }

    /**
     * Live channels and library files are cast separately: a channel uses its own connection to the
     * TV, running the TV provider's player ([liveSession], kept between channels), and a file always
     * gets a fresh connection running the TV's own player. Starting one closes the other first.
     */
    @Volatile private var liveSession: CastV2Session? = null

    private fun log(message: String) = com.omniplay.app.log.AppLog.log("cast", message)

    fun selectTarget(target: CastTarget?) {
        _target.value = target
        log(if (target == null) "TV unpicked" else "picked ${target.name} (${target.kind}) at ${target.host}:${target.port}")
        // Picking a TV starts nothing on it: each cast starts the player it needs.
        scope.launch {
            if (target == null) stop()
            closeLive()
        }
    }

    /** Diagnostic: logs what's casting on the picked TV right now (another app's cast included), for ~20 s. */
    fun inspectTarget(): String {
        val target = _target.value ?: return "Pick a TV with the cast button first."
        if (target.kind != "chromecast") return "Only a Chromecast / Google TV can be inspected."
        scope.launch(Dispatchers.IO) {
            log("inspect ${target.name} at ${target.host}")
            runCatching { CastV2Session.connect(target.host, target.port).inspect() }
                .onFailure { log("inspect failed: ${it.javaClass.simpleName}: ${it.message}") }
        }
        return "Inspecting ${target.name} for 20 seconds… then save the log."
    }

    /** Closes the live-channel connection (and the provider's player on the TV). */
    private fun closeLive() {
        val live = liveSession ?: return
        liveSession = null
        if (live !== player) runCatching { live.stop() }
    }

    /**
     * Connects to the picked Google TV. If its remembered address doesn't answer (it got a new
     * one after sleeping or a reboot), finds it on the Wi-Fi again by name and uses the new address.
     */
    private suspend fun connectCast(target: CastTarget): CastV2Session = try {
        CastV2Session.connect(target.host, target.port)
    } catch (first: Exception) {
        log("${target.name} didn't answer at ${target.host}: ${first.javaClass.simpleName}: ${first.message}; looking for it again")
        val again = runCatching { discover() }.getOrDefault(emptyList())
            .firstOrNull { it.kind == "chromecast" && (it.id == target.id || it.name == target.name) }
        when {
            again == null -> throw IllegalStateException(
                "Can't reach ${target.name}. If it's on and on the same Wi-Fi, a VPN on this phone (e.g. ZeroTier or Tailscale set to always-on / " +
                    "\"Block connections without VPN\") is blocking the home network: turn that option off in Settings → VPN.", first
            )
            again.host != target.host || again.port != target.port -> {
                com.omniplay.app.log.AppLog.log("cast", "${target.name} moved from ${target.host}:${target.port} to ${again.host}:${again.port}")
                if (_target.value == target) _target.value = again
                CastV2Session.connect(again.host, again.port)
            }
            else -> {
                // Still announced at the same address: it may be waking up. One more, longer try.
                log("${target.name} is still announced at ${target.host}:${target.port}; trying once more")
                try {
                    CastV2Session.connect(target.host, target.port, timeoutMs = 15_000)
                } catch (second: Exception) {
                    throw IllegalStateException(
                        "${target.name} shows up on the network but doesn't accept the cast connection. Wake the TV (or restart it), " +
                            "and check the router doesn't isolate it from this phone (guest network, \"AP/client isolation\", or a separate IoT network).",
                        second
                    )
                }
            }
        }
    }

    /** Google Cast and DLNA TVs on the Wi-Fi (takes ~3 s). */
    suspend fun discover(timeoutMs: Int = 3000): List<CastTarget> = withContext(Dispatchers.IO) {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        // Android drops multicast (SSDP / mDNS replies) unless an app holds this lock.
        val lock = wifi?.createMulticastLock("omniplay-cast")?.apply { setReferenceCounted(false); acquire() }
        try {
            val cast = async { discoverCast(timeoutMs) }
            val dlna = async { runCatching { Dlna.discover(timeoutMs) }.getOrDefault(emptyList()) }
            (cast.await() + dlna.await().map { CastTarget("dlna:${it.id}", it.name, "dlna", it.host, controlUrl = it.controlUrl) })
                .sortedBy { it.name.lowercase() }
                .also { list ->
                    log("found ${list.size} TV(s)" + list.joinToString("") { "\n  ${it.name} (${it.kind}) at ${it.host}:${it.port}" })
                }
        } finally {
            runCatching { lock?.release() }
        }
    }

    private fun discoverCast(timeoutMs: Int): List<CastTarget> {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return emptyList()
        val found = ConcurrentHashMap<String, NsdServiceInfo>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                found[serviceInfo.serviceName] = serviceInfo
            }
        }
        runCatching { nsd.discoverServices("_googlecast._tcp", NsdManager.PROTOCOL_DNS_SD, listener) }.onFailure { return emptyList() }
        Thread.sleep(timeoutMs.toLong())
        runCatching { nsd.stopServiceDiscovery(listener) }
        // One resolve at a time: NsdManager refuses parallel ones on older Android versions.
        return found.values.mapNotNull { info -> resolve(nsd, info) }
    }

    @Suppress("DEPRECATION")
    private fun resolve(nsd: NsdManager, info: NsdServiceInfo): CastTarget? {
        val latch = CountDownLatch(1)
        var resolved: NsdServiceInfo? = null
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = latch.countDown()
            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                resolved = serviceInfo
                latch.countDown()
            }
        })
        latch.await(3, TimeUnit.SECONDS)
        val r = resolved ?: return null
        val host = r.host?.hostAddress ?: return null
        val attrs = r.attributes
        val name = attrs["fn"]?.let { String(it) } ?: r.serviceName
        val id = attrs["id"]?.let { String(it) } ?: r.serviceName
        return CastTarget("cast:$id", name, "chromecast", host, r.port)
    }

    private fun sourceFor(item: MediaItem): () -> MediaSource {
        if (item.sourceType == MediaSourceType.NETWORK) {
            return {
                val share = kotlinx.coroutines.runBlocking { settingsRepo.shareById(item.shareId ?: "") }
                    ?: error("The network share for this item is no longer configured.")
                val url = SmbContextFactory.urlFor(share, item.path.removePrefix("smb://${share.id}/"))
                val ctx = SmbContextFactory.contextFor(share)
                val size = SmbFile(url, ctx).length()
                object : MediaSource {
                    override val size = size
                    override fun open(offset: Long): InputStream = SmbFile(url, ctx).openInputStream().also { skipFully(it, offset) }
                }
            }
        }
        return {
            val uri = Uri.parse(item.path)
            val size = runCatching { context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull()
                ?.takeIf { it > 0 } ?: item.sizeBytes
            object : MediaSource {
                override val size = size
                override fun open(offset: Long): InputStream =
                    (context.contentResolver.openInputStream(uri) ?: error("Can't open ${item.name}")).also { skipFully(it, offset) }
            }
        }
    }

    private fun skipFully(input: InputStream, n: Long) {
        var left = n
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped <= 0) {
                if (input.read() == -1) return
                left--
            } else {
                left -= skipped
            }
        }
    }

    fun cast(item: MediaItem) {
        val target = _target.value ?: return
        scope.launch {
            log("cast file \"${item.name}\" (${item.sourceType}, ${item.sizeBytes} bytes) to ${target.name} at ${target.host}")
            stop(keepTarget = true)
            // A file plays on the TV's own player: the provider's player (live channel) is closed first.
            closeLive()
            val title = item.title ?: item.name
            _state.value = CastUiState(target.name, title, "loading", 0.0, 0.0)
            try {
                val contentType = MediaHttpServer.contentTypeFor(item.extension)
                val published = server.publish(sourceFor(item), item.name, contentType, target.host)
                token = published.token
                var url = published.url
                var type = contentType
                if (target.kind == "chromecast" && contentType.startsWith("video/")) {
                    // A Chromecast can't play Dolby/DTS audio itself: it gets a copy with AAC audio.
                    val info = withContext(Dispatchers.IO) { AudioTranscoder.probe(server.localUrl(published.token)) }
                    log("\"${item.name}\": video ${info.video ?: "?"}, audio ${info.audio ?: "?"}, ${info.duration?.toInt() ?: "?"} s")
                    if (AudioTranscoder.needsTranscode(info)) {
                        server.enableTranscode(published.token, AudioTranscoder.transcoder(context, info.video))
                        url = server.transcodeUrl(published.token, 0)!!
                        type = "video/mp4"
                        transcoded = 0 to title
                        info.duration?.let { d -> _state.value = _state.value?.copy(duration = d) }
                    }
                }
                val p: CastPlayer = if (target.kind == "chromecast") {
                    connectCast(target).also { it.load(url, type, title) }
                } else {
                    val kind = when (item.kind) { MediaKind.AUDIO -> "audio"; MediaKind.IMAGE -> "image"; else -> "video" }
                    DlnaPlayer(DlnaDevice(target.id, target.name, target.host, target.controlUrl)).also { it.load(published.url, contentType, title, kind) }
                }
                player = p
                com.omniplay.app.transfer.TransferService.refresh(context)
                startPolling(p)
            } catch (e: Exception) {
                log("casting \"${item.name}\" failed:\n${com.omniplay.app.log.AppLog.stackTrace(e)}")
                release()
                _state.value = CastUiState(target.name, title, "error", 0.0, 0.0, e.message ?: "Couldn't start casting.")
            }
        }
    }

    /**
     * Casts a live channel to the selected Google TV / Chromecast, via the provider's own Cast receiver
     * (it does the Widevine playback). The TV plays the remote stream directly, so there's no local
     * server. DLNA TVs can't do the DRM, so this needs a Google Cast target.
     */
    fun castLive(stream: CastLiveStream, channelName: String) {
        val target = _target.value ?: return
        scope.launch {
            log("cast channel \"$channelName\" to ${target.name} at ${target.host}")
            // The last channel's connection is kept (the provider's player is still running); a
            // file cast in progress is stopped first.
            val ready = liveSession?.takeIf { it.liveReady }
            poll?.cancel()
            if (player != null && player !== ready) stop(keepTarget = true) else release()
            if (ready == null) closeLive()
            _state.value = CastUiState(target.name, channelName, "loading", 0.0, 0.0)
            if (target.kind != "chromecast") {
                _state.value = CastUiState(target.name, channelName, "error", 0.0, 0.0, "Live channels can only be cast to a Chromecast or Google TV.")
                return@launch
            }
            try {
                val p = (ready ?: connectCast(target)).also { it.loadLive(stream, channelName) }
                player = p
                liveSession = p
                com.omniplay.app.transfer.TransferService.refresh(context)
                startPolling(p)
            } catch (e: Exception) {
                log("casting channel \"$channelName\" failed:\n${com.omniplay.app.log.AppLog.stackTrace(e)}")
                release()
                _state.value = CastUiState(target.name, channelName, "error", 0.0, 0.0, e.message ?: "Couldn't start casting.")
            }
        }
    }

    /** Polls the TV once a second and mirrors its state into [_state]; stops when it reports stopped. */
    private fun startPolling(p: CastPlayer) {
        poll = scope.launch {
            while (isActive) {
                delay(1000)
                val s = p.status() ?: continue
                val current = _state.value ?: break
                if (reloading) {
                    if (s.state == "stopped" || s.state == "loading") continue
                    reloading = false
                }
                if (s.state == "stopped" && current.state == "loading") continue
                if (s.state != current.state) log("TV says: ${s.state} at ${s.position.toInt()} s")
                if (s.state == "error") {
                    _state.value = current.copy(
                        state = "error",
                        error = "${current.deviceName} couldn't play this. Its player may not support the file's format " +
                            "(e.g. 4K, HEVC or Dolby Vision on an older Chromecast)."
                    )
                    runCatching { player?.stop() }
                    release()
                    com.omniplay.app.transfer.TransferService.refresh(context)
                    break
                }
                val copy = transcoded
                _state.value = if (copy != null) {
                    // The TV only knows the copy, which starts at the seek point and has no fixed length.
                    current.copy(state = s.state, position = copy.first + s.position)
                } else {
                    current.copy(state = s.state, position = s.position, duration = if (s.duration > 0) s.duration else current.duration)
                }
                if (s.state == "stopped") {
                    release()
                    com.omniplay.app.transfer.TransferService.refresh(context)
                    break
                }
            }
        }
    }

    fun control(action: String, value: Double = 0.0) {
        val p = player ?: return
        scope.launch {
            runCatching {
                when (action) {
                    "play" -> p.play()
                    "pause" -> p.pause()
                    "seek" -> {
                        val copy = transcoded
                        val t = token
                        if (copy != null && t != null && p is CastV2Session) {
                            // The copy is made as it streams, so the TV can't jump in it: start a new one from there.
                            val start = value.coerceAtLeast(0.0).toInt()
                            val url = server.transcodeUrl(t, start)
                            if (url != null) {
                                transcoded = start to copy.second
                                reloading = true
                                withContext(Dispatchers.IO) { runCatching { p.load(url, "video/mp4", copy.second) }.onFailure { reloading = false } }
                            }
                        } else {
                            p.seek(value.coerceAtLeast(0.0))
                        }
                    }
                }
            }
            if (action == "seek") _state.value = _state.value?.copy(position = value.coerceAtLeast(0.0))
        }
    }

    fun stopCasting() {
        scope.launch { stop(keepTarget = true) }
    }

    private suspend fun stop(keepTarget: Boolean = false) = withContext(Dispatchers.IO) {
        if (player != null) log("stopping the cast")
        if (player === liveSession) liveSession = null
        poll?.cancel()
        poll = null
        player?.let { runCatching { it.stop() } }
        release()
        _state.value = null
        if (!keepTarget) _target.value = null
        com.omniplay.app.transfer.TransferService.refresh(context)
    }

    private fun release() {
        player = null
        token?.let(server::unpublish)
        token = null
        transcoded = null
        reloading = false
    }
}
