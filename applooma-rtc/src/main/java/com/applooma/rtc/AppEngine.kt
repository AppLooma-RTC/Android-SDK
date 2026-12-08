package com.applooma.rtc

import android.content.Context
import android.os.SystemClock
import android.media.AudioAttributes
import android.media.AudioManager
import org.webrtc.audio.JavaAudioDeviceModule
import android.media.MediaCodecList
import android.os.Build
import com.applooma.rtc.transport.AudioOptions
import com.applooma.rtc.transport.AudioType
import com.applooma.rtc.transport.ConnectOptions
import com.applooma.rtc.transport.Transport
import com.applooma.rtc.transport.audio.AudioProcessorInterface
import com.applooma.rtc.transport.audio.AudioProcessorOptions
import com.applooma.rtc.transport.room.participant.BackupVideoCodec
import com.applooma.rtc.transport.TransportOverrides
import com.applooma.rtc.transport.RoomOptions
import com.applooma.rtc.transport.audio.AudioBufferCallbackDispatcher
import com.applooma.rtc.transport.events.RoomEvent
import com.applooma.rtc.transport.events.collect
import com.applooma.rtc.transport.room.Room
import com.applooma.rtc.transport.room.participant.AudioTrackPublishDefaults
import com.applooma.rtc.transport.room.participant.ConnectionQuality
import com.applooma.rtc.transport.room.participant.RemoteParticipant
import com.applooma.rtc.transport.room.participant.VideoTrackPublishDefaults
import com.applooma.rtc.transport.room.track.LocalAudioTrackOptions
import com.applooma.rtc.transport.room.track.LocalVideoTrackOptions
import com.applooma.rtc.transport.room.track.RemoteAudioTrack
import com.applooma.rtc.transport.room.track.RemoteTrackPublication
import com.applooma.rtc.transport.room.track.Track
import com.applooma.rtc.transport.room.track.VideoEncoding
import com.applooma.rtc.transport.room.track.VideoCaptureParameter
import com.applooma.rtc.transport.room.track.VideoPreset169
import com.applooma.rtc.transport.room.track.VideoQuality
import com.applooma.rtc.transport.room.track.VideoTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Our own frames travel on the same channel as customer data, tagged so the two never mix. */
private const val MESSAGE_TYPE = "applooma.message"
private const val GIFT_TYPE = "applooma.gift"

private val messageCounter = AtomicLong(0)

private fun newMessageId(): String =
    "m_${System.currentTimeMillis().toString(36)}_${messageCounter.incrementAndGet().toString(36)}"

private fun isoInstant(date: Date): String =
    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(date)

private fun parseMessage(frame: JSONObject, from: AppRemoteUser?): AppMessage {
    val payload = frame.optJSONObject("data")
    return AppMessage(
        id = frame.optString("id").ifEmpty { newMessageId() },
        text = if (frame.has("text")) frame.optString("text") else null,
        data = payload?.let { obj -> obj.keys().asSequence().associateWith { obj.opt(it) } },
        from = from,
        sentAt = Date(),
        senderSentAt = parseIsoInstant(frame.optString("sentAt")),
    )
}

private fun parseIsoInstant(value: String?): Date? {
    if (value.isNullOrEmpty()) return null
    for (pattern in arrayOf("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'")) {
        try {
            return SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(value)
        } catch (_: Exception) {}
    }
    return null
}

/**
 * AppLooma RTC Android SDK — main entry point.
 * © AppLooma LLC
 *
 * Kotlin:
 * ```kotlin
 * val engine = AppEngine.create(context, "YOUR_APP_ID", eventHandler)
 * engine.joinChannel(token, wsUrl, AppJoinOptions(role = AppRole.HOST, camera = true))
 * ```
 *
 * Java:
 * ```java
 * AppEngine engine = AppEngine.create(context, "YOUR_APP_ID", handler);
 * engine.joinChannelAsync(token, wsUrl, options);
 * ```
 *
 * One engine is one connection to one channel. To be in two channels at once
 * (a PK battle, watching a second stream) create a second engine; instances
 * are independent and any number may coexist.
 */
class AppEngine private constructor(
    context: Context,
    val appId: String,
    private val eventHandler: AppEventHandler?,
    private val options: AppEngineOptions,
) {
    private val mixer = MusicMixer(object : MusicMixer.Listener {
        override fun onMusicStateChanged(state: AppMusicState) { onMain { eventHandler?.onMusicStateChanged(state) } }
        override fun onMusicFinished() { onMain { afterMusicEnded(); eventHandler?.onMusicFinished() } }
        override fun onMusicError(error: Throwable) { onMain { eventHandler?.onError(error) } }
    })

    // Post-processing chain: residual-noise gate, target-level AGC, gain, limiter
    // (see AppAudioOptions.micGain / noiseSuppressionLevel / agcTargetLevelDbfs).
    private val profileSettings = AudioProfileSettings.resolve(options.audio.profile, options.audio, options.audioScenario, MicCapture.style())
    private val micGain = MicProcessor(options.audio.micGain, options.audio.noiseSuppressionLevel.thresholdDbfs, options.audio.agcTargetLevelDbfs,
        profileSettings.fixedGain, profileSettings.limiterCeiling)
        .also { it.clearVoice = options.audio.effectiveNoiseSuppression == AppNoiseSuppression.CLEAR }

    /** In-ear monitoring; fed by [micGain], plays only on headphones. */
    private val earMonitor = EarMonitor(
        onHeadphones = { currentAudioRoute.let { it == AppAudioRoute.WIRED_HEADSET || it == AppAudioRoute.BLUETOOTH } },
        log = { debug(it) },
    ).also { micGain.ear = it }

    /**
     * The audio scenario this engine really runs with. An engine created while
     * another is in a channel (a PK battle's second connection) adopts the
     * scenario in force, so it does not move the first engine's audio.
     */
    private val audioScenario: AppAudioScenario = SharedAudio.activeScenario?.also {
        if (it != options.audioScenario) android.util.Log.w(TAG, "AppEngine.create: another engine is in a channel with audioScenario=$it; adopting it instead of ${options.audioScenario}")
    } ?: options.audioScenario

    /**
     * The SDK's own communication-mode keep-alive (see AudioKeepAlive). Built
     * before the room because the audio module's playout callbacks feed it.
     */
    private val keepAlive = AudioKeepAlive(
        communicationMode = !profileSettings.normalMode &&
            (audioScenario != AppAudioScenario.MEDIA || MicCapture.mediaMode() == AudioManager.MODE_IN_COMMUNICATION),
        log = { debug(it) },
    )

    private val room: Room = Transport.create(
        context.applicationContext,
        options = roomOptions(options),
        overrides = TransportOverrides(
            okHttpClient = signalHttpFor(options.connectTimeoutMs),
            // Our own encoder factory: hardware H.264/VP8/H.265 on MediaTek,
            // Unisoc, HiSilicon and Codec2-only Qualcomm phones too, not just
            // the two vendors the engine's stock factory accepts. It shares one
            // EGL context with the engine (decoders and renderers included), so
            // camera textures reach the encoder without a copy.
            videoEncoderFactory = AppLoomaVideoEncoderFactory(sharedEgl.eglBaseContext),
            eglBase = sharedEgl,
            audioOptions = AudioOptions(
                // MEDIA keeps media attributes (loudspeaker, media volume keys,
                // music-grade bandwidth) but runs in the communication audio
                // mode so the phone's echo canceller is engaged. Plain media
                // mode leaves the canceller off, and a loudspeaker session then
                // feeds itself back after a minute or two.
                // The MUSIC profile runs in plain media mode (no communication
                // mode, no platform voice processing); it is meant for headphones.
                audioOutputType = if (profileSettings.normalMode || audioScenario == AppAudioScenario.MEDIA) AudioType.CustomAudioType(
                    if (profileSettings.normalMode) AudioManager.MODE_NORMAL else MicCapture.mediaMode(),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(),
                    AudioManager.STREAM_MUSIC,
                ) else AudioType.CallAudioType(),
                // One device switcher shared by every engine in the process (see SharedAudio).
                audioHandler = SharedAudio.handlerFor(context, this, audioScenario, profileSettings),
                javaAudioDeviceModuleCustomizer = { builder ->
                    val hardware = (options.audio.preferHardwareEffects || profileSettings.hardwareAec || profileSettings.hardwareNs) && !options.softwareEchoCancellation
                    // The platform canceller references everything the phone
                    // plays (in-room music included); WebRTC's software AEC
                    // only knows its own render path. Use the phone's when it
                    // has one, with the software stages still behind it.
                    builder.setUseHardwareAcousticEchoCanceler(hardware && profileSettings.hardwareAec)
                    builder.setUseHardwareNoiseSuppressor(hardware && profileSettings.hardwareNs)
                    MicCapture.apply(builder, profileSettings)
                    // One hook serves music mixing and the (pre-processing) recording gain.
                    builder.setAudioBufferCallback(AudioBufferCallbackDispatcher().also { it.bufferCallback = mixer })
                    // Playout start/stop drives the SDK's keep-alive. This replaces
                    // the transport's callback, which only fed its own keep-alive
                    // (always disabled below) and a log line.
                    builder.setAudioTrackStateCallback(object : JavaAudioDeviceModule.AudioTrackStateCallback {
                        override fun onWebRtcAudioTrackStart() = keepAlive.onPlayoutStarted()
                        override fun onWebRtcAudioTrackStop() = keepAlive.onPlayoutStopped()
                    })
                },
                audioProcessorOptions = AudioProcessorOptions(capturePostProcessor = micGain),
                // The transport's own call-mode keep-alive is never used: it
                // crashed the app on phones that refuse its silent track. The
                // SDK runs its guarded AudioKeepAlive instead (see joinChannel).
                disableCommunicationModeWorkaround = true,
            ),
        ),
    ).also { mixer.playoutUsage = if (profileSettings.normalMode || audioScenario == AppAudioScenario.MEDIA) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_VOICE_COMMUNICATION }
    private val appContext: Context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    init { configureAudioRouting(); AudioDump.dir = context.applicationContext.filesDir }

    /** Numbers this engine in the log, so two engines (a PK battle) can be told apart. */
    private val engineNo: Int = nextEngineNo.incrementAndGet().also { synchronized(liveEngines) { liveEngines[this] = true } }

    /** A log line from this engine, tagged with its number. */
    private fun log(line: String) = debug("e$engineNo $line")

    /** Another joined engine in this process already publishing the camera, or null. */
    private fun cameraOwner(): AppEngine? = synchronized(liveEngines) { liveEngines.keys.toList() }
        .firstOrNull { it !== this && it.isJoined && it.localVideoTrack != null }

    /**
     * One camera, one encoder: a second engine (the other side of a PK battle)
     * must not open the camera again while the first publishes it; on low-end
     * phones that stops the first capture or doubles the encoder load.
     */
    private fun cameraAllowed(): Boolean {
        val owner = cameraOwner() ?: return true
        log("camera is already published by engine e${owner.engineNo}; this engine does not start a second capture")
        return false
    }

    /**
     * Tell the engine's device switcher what to pick when nothing was chosen by
     * hand: a Bluetooth headset first, then a wired one, then the loudspeaker
     * (MEDIA) or the earpiece (CALL). The switcher is built when the room
     * connects, so this must be set before joinChannel — it is, at create time.
     * Every device change (headset paired, unplugged, SCO dropped) re-evaluates
     * the list and is reported through [AppEventHandler.onAudioRouteChanged].
     */
    private fun configureAudioRouting() {
        // The preferred order is applied by SharedAudio when the first engine joins.
        SharedAudio.listen(this) { devices, selected ->
            val available = devices.map { it.toRoute() }.distinct()
            val route = selected?.toRoute()
            debug("audio route=$route available=$available")
            onMain { eventHandler?.onAudioRouteChanged(route, available) }
        }
    }

    private fun com.twilio.audioswitch.AudioDevice.toRoute(): AppAudioRoute = when (this) {
        is com.twilio.audioswitch.AudioDevice.BluetoothHeadset -> AppAudioRoute.BLUETOOTH
        is com.twilio.audioswitch.AudioDevice.WiredHeadset -> AppAudioRoute.WIRED_HEADSET
        is com.twilio.audioswitch.AudioDevice.Earpiece -> AppAudioRoute.EARPIECE
        else -> AppAudioRoute.SPEAKER
    }

    /**
     * Android 12+ hides Bluetooth SCO headsets from the device switcher unless
     * the app holds BLUETOOTH_CONNECT at runtime. Not fatal — the call still
     * works on the phone's own speaker/earpiece — but worth a loud log line,
     * because "my earbuds are silent" is the whole symptom.
     */
    private fun hasBluetoothPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            appContext.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED
    private var eventsJob: Job? = null
    private var statsJob: Job? = null
    private var lastDiagStatsAt = 0L
    private val users = LinkedHashMap<String, AppRemoteUser>()
    /** True between Reconnecting and Reconnected: remote "disconnects" in that window are the transport's, not the users'. */
    @Volatile private var rosterFrozen = false
    /** Remote users whose connection dropped and who are still inside remoteLeaveGraceMs. */
    private val pendingLeaves = HashMap<String, Job>()

    /** Your own connection as one state machine; see [AppEventHandler.onConnectionStateChanged]. */
    @Volatile var connectionState: AppConnectionState = AppConnectionState.DISCONNECTED
        private set

    private fun setConnectionState(state: AppConnectionState, reason: AppConnectionReason) {
        if (connectionState == state && state != AppConnectionState.CONNECTED) return
        connectionState = state
        debug("connection $state reason=$reason")
        eventHandler?.onConnectionStateChanged(state, reason)
    }

    /** The grace period ran out: the dropped user is gone for real. */
    private fun expireLeave(uid: String) {
        pendingLeaves.remove(uid)
        val u = users.remove(uid) ?: return
        debug("user left after grace uid=$uid")
        deliverUserLeft(u, AppLeaveReason.DROPPED)
        eventHandler?.onAudienceChanged(audience)
    }

    /** A dropped user came back on a new transport participant: same person, no leave, no join. */
    private fun resumeUser(u: AppRemoteUser, p: RemoteParticipant) {
        pendingLeaves.remove(u.uid)?.cancel()
        u.rebind(p)
        u.state = AppUserState.ACTIVE
        u.leaveReason = null
        debug("user back within grace uid=${u.uid}")
        eventHandler?.onUserStateChanged(u, AppUserState.ACTIVE)
        if (p.trackPublications.values.any { it.track != null }) eventHandler?.onTrackSubscribed(u)
    }

    private fun cancelPendingLeaves() {
        pendingLeaves.values.forEach { it.cancel() }
        pendingLeaves.clear()
    }
    private val pendingData = ArrayDeque<Pair<ByteArray, Boolean>>()
    private var lastRole: AppRole? = null
    private var lastCanPublish: Boolean? = null
    private var playbackVolume = 100
    private var videoConfig: AppVideoConfig = options.video
    private var noiseSuppression = profileSettings.noiseSuppression

    @Volatile
    var isJoined: Boolean = false
        private set

    companion object {
        internal const val TAG = "AppLoomaRTC"
        private const val JOIN_LOOP_WINDOW_MS = 60_000L
        private const val JOIN_LOOP_LIMIT = 10
        /** The engine that joined last in this process, to spot two engines joining at once. */
        private val liveEngine = java.util.concurrent.atomic.AtomicReference<AppEngine?>(null)

        /**
         * The video codecs this device can send and receive, with whether the
         * SDK would encode each on hardware. VP8, VP9 and AV1 always have a
         * software encoder and decoder in the engine; H.264 and H.265 are
         * sent only on a hardware encoder the SDK trusts, and received when
         * the phone has a decoder. Since 0.4.18.
         */
        @JvmStatic
        fun getSupportedVideoCodecs(context: android.content.Context): List<AppVideoCodecCapability> {
            val infos = try { android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.toList() } catch (_: Throwable) { emptyList() }
            fun hasDecoder(mime: String) = infos.any { !it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, true) } }
            return listOf(
                Triple("video/VP8", "video/x-vnd.on2.vp8", true),
                Triple("video/VP9", "video/x-vnd.on2.vp9", true),
                Triple("video/H264", "video/avc", false),
                Triple("video/H265", "video/hevc", false),
                Triple("video/AV1", "video/av01", true),
            ).map { (name, mime, software) ->
                val hw = AppLoomaVideoEncoderFactory.findHardwareEncoder(mime) != null
                AppVideoCodecCapability(mime = name, hardware = hw, encoder = hw || software, decoder = software || hasDecoder(mime))
            }
        }

        /**
         * HTTP client for the signalling connection. The transport's default
         * client has no overall deadline, so on a weak Wi-Fi a reconnect attempt
         * could hang on one dead connection for 40 s and more (realme RMX3941)
         * before the next attempt. With these deadlines each attempt gives up
         * within about 12 s and the reconnect policy tries again on a fresh
         * connection; a WebSocket ping every 10 s notices a dead link early.
         * Once connected the socket has no read deadline (OkHttp clears it for
         * WebSockets), so a quiet room is never dropped.
         */
        /** [signalHttp] with the app's [AppEngineOptions.connectTimeoutMs] (2-15 s; the whole call gets 7 s more). */
        internal fun signalHttpFor(connectTimeoutMs: Long): okhttp3.OkHttpClient {
            val ms = connectTimeoutMs.coerceIn(2_000, 15_000)
            if (ms == 5_000L) return signalHttp
            return signalHttp.newBuilder()
                .connectTimeout(ms, java.util.concurrent.TimeUnit.MILLISECONDS)
                .callTimeout(maxOf(12_000, ms + 7_000), java.util.concurrent.TimeUnit.MILLISECONDS)
                .build()
        }

        internal val signalHttp: okhttp3.OkHttpClient by lazy {
            okhttp3.OkHttpClient.Builder()
                .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
                .writeTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
                .callTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
                .pingInterval(10, java.util.concurrent.TimeUnit.SECONDS)
                .addInterceptor(NoInstantFailure)
                .build()
        }

        private val nextEngineNo = java.util.concurrent.atomic.AtomicInteger(0)
        private val liveEngines = java.util.WeakHashMap<AppEngine, Boolean>()

        /**
         * Weak phone (at most 4 cores, a low-RAM device, or a small app memory
         * class). Set on the first [create]. Such a phone on a software encoder
         * starts at 540p20 in STABLE_HD instead of 720p.
         */
        @Volatile internal var weakDevice = false
        @Volatile private var weakDeviceChecked = false

        private fun checkWeakDevice(context: Context) {
            if (weakDeviceChecked) return
            weakDeviceChecked = true
            try {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                val cores = Runtime.getRuntime().availableProcessors()
                val lowRam = am?.isLowRamDevice ?: false
                val memClass = am?.memoryClass ?: 0
                weakDevice = WeakDevice.isWeak(cores, lowRam, memClass)
                if (weakDevice) debug("weak device: cores=$cores lowRam=$lowRam memoryClass=${memClass}MB; software video starts at 540p20")
            } catch (_: Throwable) {}
        }

        @Volatile private var debugSink: ((String) -> Unit)? = null
        private var debugTree: timber.log.Timber.Tree? = null

        /**
         * Route the engine's own diagnostic log (signaling, ICE, reconnects,
         * track events) to [sink], one line per message, and turn its verbosity
         * up. Meant for a "report a problem" feature: keep the last few hundred
         * lines in memory and send them to your server when a room ends
         * unexpectedly. Pass null to turn it off again.
         */
        @JvmStatic fun enableDebugLogging(sink: ((String) -> Unit)?) {
            debugTree?.let { timber.log.Timber.uproot(it) }
            debugTree = null
            debugSink = sink
            if (sink == null) { Transport.loggingLevel = com.applooma.rtc.transport.util.LoggingLevel.WARN; return }
            Transport.loggingLevel = com.applooma.rtc.transport.util.LoggingLevel.VERBOSE
            val tree = object : timber.log.Timber.Tree() {
                override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                    val level = when (priority) { android.util.Log.ERROR -> "E"; android.util.Log.WARN -> "W"; android.util.Log.INFO -> "I"; android.util.Log.DEBUG -> "D"; else -> "V" }
                    sink(whiteLabel("$level/${tag ?: "engine"}: $message${t?.let { " — $it" } ?: ""}"))
                }
            }
            debugTree = tree
            timber.log.Timber.plant(tree)
        }

        /**
         * Transport log lines that mean a publisher renegotiation went wrong.
         * Seen when the camera is published with H.264 plus the VP8 backup
         * layer and the capture pipeline changes within the same second (a
         * texture processor installed right after publish): the offer/answer
         * order breaks and the camera track never reaches the server while
         * audio does. The transport logs it and carries on, so the engine
         * watches for it and republishes the camera.
         */
        private val NEGOTIATION_FAILURE = listOf("Failed to set local offer sdp", "Failed to set remote answer sdp", "order of m-lines", "error setting local description")
        @Volatile private var negotiationTree: timber.log.Timber.Tree? = null

        private fun plantNegotiationWatch() {
            if (negotiationTree != null) return
            val tree = object : timber.log.Timber.Tree() {
                override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                    if (priority < android.util.Log.WARN) return
                    if (NEGOTIATION_FAILURE.none { message.contains(it, ignoreCase = true) }) return
                    synchronized(liveEngines) { liveEngines.keys.toList() }.forEach { it.onNegotiationFailed(message) }
                }
            }
            negotiationTree = tree
            try { timber.log.Timber.plant(tree) } catch (_: Throwable) { negotiationTree = null }
        }

        // The transport's upstream name, kept out of the source text itself (white-label rule).
        private val ENGINE_NAME = Regex(String(byteArrayOf(40, 63, 105, 41, 108, 105, 118, 101, 91, 32, 95, 45, 93, 63, 107, 105, 116), Charsets.US_ASCII))

        /** Lines handed to the app never carry the transport's name (white-label rule). */
        internal fun whiteLabel(line: String): String = ENGINE_NAME.replace(line, "rtc")

        /** SDK log line: always kept in the diagnostics ring, and passed to the app's sink when debug logging is on. */
        internal fun debug(line: String) {
            Diagnostics.log(line)
            debugSink?.invoke(whiteLabel("I/$TAG: $line"))
        }

        /** Whether this phone has a hardware encoder for the given MIME type. */
        internal fun hasHardwareEncoder(mime: String): Boolean = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                    if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
                    else !(info.name.startsWith("OMX.google.", true) || info.name.startsWith("c2.android.", true))
            }
        } catch (_: Throwable) { false }

        /**
         * One EGL context for the whole process: the engine's decoders and
         * renderers, and our encoder factory, all share it (a texture from the
         * camera reaches the hardware encoder without a copy). Passed to every
         * room as an override, so the engine does not release it when a room
         * closes — it lives as long as the app.
         */
        private val sharedEgl: org.webrtc.EglBase by lazy { org.webrtc.EglBase.create() }

        /**
         * Whether this phone has an H.264 hardware encoder our factory can drive
         * ([AppLoomaVideoEncoderFactory]). There is no software H.264 encoder on
         * Android, so without one an H.264 track is published but never carries a
         * frame — viewers see black. The engine's stock factory only took
         * OMX.qcom./OMX.Exynos.; ours also takes MediaTek, Unisoc, HiSilicon,
         * Intel and the Codec2 names (realme RMX3941, Infinix X6532C, Snapdragon
         * phones exposing only c2.qti.).
         */
        internal fun hasUsableH264Encoder(): Boolean = AppLoomaVideoEncoderFactory.findHardwareEncoder("video/avc") != null

        /** The codec actually published for a config on this phone, after AUTO is resolved. */
        internal fun resolveCodec(c: AppVideoCodec): String = resolveCodecOnPhone(DeviceCaps.codec(c, DeviceTelemetry.current))

        /** [resolveCodec] without the server's per-device codec choice. */
        private fun resolveCodecOnPhone(c: AppVideoCodec): String = when (c) {
            AppVideoCodec.VP8 -> "vp8"
            // The engine has no H.265 publish path on Android yet (our factory
            // already exposes a hardware H.265 encoder for when it does).
            AppVideoCodec.H265 -> resolveCodecOnPhone(AppVideoCodec.AUTO).also { android.util.Log.w(TAG, "AppVideoCodec.H265 is not available on Android; publishing $it") }
            // AV1 only where the chipset encodes it; software AV1 at camera sizes would starve the CPU.
            AppVideoCodec.AV1 -> if (hasHardwareEncoder("video/av01") && !AppLoomaVideoEncoderFactory.isForcedSoftware("video/av01")) "av1" else resolveCodecOnPhone(AppVideoCodec.AUTO).also { android.util.Log.w(TAG, "No AV1 hardware encoder on this phone; publishing $it") }
            // An explicit H.264 request still cannot be honoured where no usable
            // encoder exists; VP8 (software if need be) beats a black stream.
            AppVideoCodec.H264 -> if (hasUsableH264Encoder()) "h264" else "vp8".also { android.util.Log.w(TAG, "No usable H.264 hardware encoder on this phone; publishing VP8") }
            // Hardware H.264 wherever our factory has an encoder for it (every
            // phone chipset made this decade), hardware VP8 where there is no
            // H.264 hardware, and VP8 on the CPU as the last resort. Anything
            // but VP8 keeps the VP8 backup layer (see roomOptions).
            AppVideoCodec.AUTO -> when {
                hasUsableH264Encoder() -> "h264"
                AppLoomaVideoEncoderFactory.findHardwareEncoder("video/x-vnd.on2.vp8") != null -> "vp8"
                else -> "vp8"
            }
        }

        private val HEIGHTS = intArrayOf(360, 540, 720, 1080, 1440, 2160)
        internal fun snapHeight(wanted: Int): Int = HEIGHTS.minByOrNull { kotlin.math.abs(it - wanted) } ?: 1080

        /** `AUTO` leaves the engine's per-source default (frame rate first for a camera). */
        private fun degradationOf(d: AppVideoDegradation): org.webrtc.RtpParameters.DegradationPreference? = when (d) {
            AppVideoDegradation.KEEP_RESOLUTION -> org.webrtc.RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            AppVideoDegradation.KEEP_FRAMERATE -> org.webrtc.RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            AppVideoDegradation.BALANCED -> org.webrtc.RtpParameters.DegradationPreference.BALANCED
            AppVideoDegradation.AUTO -> null
        }

        private const val VP8_MIME = "video/x-vnd.on2.vp8"

        private fun mimeOfCodec(codec: String): String = when (codec) {
            "h264" -> "video/avc"; "av1" -> "video/av01"; else -> "video/x-vnd.on2.vp8"
        }

        /**
         * STABLE_HD tier, probed once per process: whether the codec AUTO
         * resolves to has a hardware encoder on this phone. Hardware holds
         * 1080p30 steadily; a CPU encoder (VP8 on MediaTek, for one) does not,
         * so those phones get 720p30.
         */
        // Re-probed when automatic codec recovery forces a codec onto software,
        // so the recovered stream gets the software tier (720p20 in STABLE_HD).
        private var hardwareTierCache: Pair<String, Boolean>? = null
        private val hardwareTier: Boolean
            @Synchronized get() {
                val key = AppLoomaVideoEncoderFactory.forcedSoftwareKey()
                hardwareTierCache?.let { if (it.first == key) return it.second }
                val v = AppLoomaVideoEncoderFactory.findHardwareEncoder(mimeOfCodec(resolveCodec(AppVideoCodec.AUTO))) != null
                hardwareTierCache = key to v
                return v
            }

        private val ultraHdGate: Boolean by lazy {
            try {
                val mime = mimeOfCodec(resolveCodec(AppVideoCodec.AUTO))
                val hw = AppLoomaVideoEncoderFactory.findHardwareEncoder(mime)
                val caps = hw?.getCapabilitiesForType(mime)?.videoCapabilities
                caps != null && (caps.isSizeSupported(3840, 2160) || caps.isSizeSupported(2160, 3840))
            } catch (_: Throwable) { false }
        }

        /**
         * Whether this phone can publish [AppVideoMode.ULTRA_HD_4K]: the
         * hardware encoder for the codec the SDK would pick accepts 3840x2160.
         * When false, ULTRA_HD_4K falls back to STABLE_HD. Since 0.4.11.
         */
        @JvmStatic fun isUltraHdSupported(): Boolean = ultraHdGate

        /** What a config resolves to on this phone once the mode fills in the blanks. */
        internal data class ResolvedVideo(
            val mode: AppVideoMode,
            val height: Int,
            val fps: Int,
            val maxBitrate: Int,
            val simulcast: Boolean,
            val degradation: AppVideoDegradation,
        )

        internal fun resolveVideo(c: AppVideoConfig): ResolvedVideo {
            var mode = c.mode
            if (mode == AppVideoMode.ULTRA_HD_4K && !ultraHdGate) {
                android.util.Log.w(TAG, "AppVideoMode.ULTRA_HD_4K: no hardware encoder for 3840x2160 on this phone; using STABLE_HD")
                mode = AppVideoMode.STABLE_HD
            }
            val tierHeight = when (mode) {
                AppVideoMode.ULTRA_HD_4K -> 2160
                AppVideoMode.STABLE_HD -> if (hardwareTier) 1080 else 720
                AppVideoMode.ADAPTIVE -> 1080
            }
            var height = if (c.height > 0) snapHeight(c.height) else tierHeight
            if (c.height > 0 && height != c.height) android.util.Log.w(TAG, "AppVideoConfig.height=${c.height} is not a preset; using ${height}p")
            val maxBitrate = when {
                c.maxBitrate > 0 -> c.maxBitrate
                height == 2160 -> 25_000_000
                mode == AppVideoMode.STABLE_HD -> when (height) { 1440 -> 5_000_000; 1080 -> 3_500_000; 720 -> 1_800_000; else -> presetOf(height).encoding.maxBitrate }
                else -> when (height) { 1440 -> 5_000_000; 1080 -> 4_000_000; 720 -> 2_200_000; else -> presetOf(height).encoding.maxBitrate }
            }
            val simulcast = c.simulcast ?: (mode == AppVideoMode.ADAPTIVE)
            // STABLE_HD gives up a little resolution and a little frame rate while the
            // bandwidth estimate ramps up: holding 720p from the first second left
            // live streams at 6-13 fps for their first 10-20 s (realme RMX3941).
            val degradation = if (c.degradation != AppVideoDegradation.AUTO) c.degradation else when (mode) {
                AppVideoMode.ULTRA_HD_4K -> AppVideoDegradation.KEEP_RESOLUTION
                AppVideoMode.STABLE_HD -> AppVideoDegradation.BALANCED
                AppVideoMode.ADAPTIVE -> AppVideoDegradation.AUTO
            }
            // Software-encoder phones (no usable hardware encoder, e.g. MediaTek
            // today) cannot hold 720p at 30 fps while also decoding the other
            // side: measured on realme RMX3941 the frame rate swung 2-28 fps
            // under CPU limit. A steady 20 fps looks far smoother. Only the
            // default fps is capped; an app that asks for another value keeps it.
            var fps = if (mode == AppVideoMode.STABLE_HD && !hardwareTier && c.height <= 0 && c.fps == 30) 20 else c.fps
            // A weak phone on a software encoder: 540p20 unless the app chose a size.
            if (weakDevice && !hardwareTier && c.height <= 0 && mode != AppVideoMode.ULTRA_HD_4K && height > 540) {
                height = 540
                fps = minOf(fps, 20)
            }
            // Per-device caps from the server (DeviceTelemetry): only ever lower.
            val capped = DeviceCaps.apply(DeviceCaps.Caps(height, fps, maxBitrate, simulcast), DeviceTelemetry.current)
            return ResolvedVideo(mode, capped.height, capped.fps, capped.maxBitrate, capped.simulcast, degradation)
        }

        private fun presetOf(height: Int): VideoPreset169 = when (height) {
            360 -> VideoPreset169.H360
            540 -> VideoPreset169.H540
            720 -> VideoPreset169.H720
            1440 -> VideoPreset169.H1440
            else -> VideoPreset169.H1080
        }

        private fun roomOptions(o: AppEngineOptions): RoomOptions {
            val ap = AudioProfileSettings.resolve(o.audio.profile, o.audio, o.audioScenario, MicCapture.style())
            val v = resolveVideo(o.video)
            // 2160p has no engine preset; capture at 3840x2160 directly.
            // Capture at the resolved frame rate too, so a 20 fps tier does not pay
            // for 30 captured frames it throws away.
            val capture = if (v.height == 2160) VideoCaptureParameter(3840, 2160, v.fps) else presetOf(v.height).capture.let { VideoCaptureParameter(it.width, it.height, v.fps) }
            if (o.video.maxBitrate in 1 until 10_000)
                android.util.Log.w(TAG, "AppVideoConfig.maxBitrate=${o.video.maxBitrate} is in bits per second - did you mean ${o.video.maxBitrate}_000 (kbps)?")
            // minBitrate: the engine's encoding carries no floor on Android, so
            // AppVideoConfig.minBitrate is not applied here. There is no start
            // bitrate / initial bandwidth estimate hook for a publisher either,
            // so the encoder ramps up to the tier cap on its own.
            val encoding = VideoEncoding(maxBitrate = v.maxBitrate, maxFps = v.fps)
            val codec = resolveCodec(o.video.codec)
            debug("video mode ${v.mode} ${v.height}p${v.fps} max=${v.maxBitrate / 1000}kbps simulcast=${v.simulcast} degradation=${v.degradation} codec=$codec")
            return RoomOptions(
                // ADAPTIVE: adaptive stream down-shifts a remote layer for a small
                // or hidden view (good on weak links). STABLE_HD / ULTRA_HD_4K
                // turn it off so a receiver keeps the full picture. Dynacast is
                // OFF: with it on, a publisher withholds a video layer until a
                // subscriber's "viewing" signal arrives, which on flaky links left
                // co-hosts staring at a black frame. Off, every publisher always
                // sends - video just works.
                // AppEngineOptions.adaptiveStream, when set, overrides the mode.
                adaptiveStream = o.adaptiveStream ?: (v.mode == AppVideoMode.ADAPTIVE),
                dynacast = false,
                videoTrackCaptureDefaults = LocalVideoTrackOptions(captureParams = capture),
                videoTrackPublishDefaults = VideoTrackPublishDefaults(
                    videoEncoding = encoding,
                    simulcast = v.simulcast,
                    videoCodec = codec,
                    // Anything but VP8 rides with a VP8 backup layer: a viewer
                    // whose phone cannot decode the main stream (or a hardware
                    // encoder that emits something only it can read) is served
                    // VP8 by the server instead of a black frame.
                    backupCodec = if (codec != "vp8") BackupVideoCodec(codec = "vp8", encoding = encoding, simulcast = v.simulcast) else null,
                    degradationPreference = degradationOf(v.degradation),
                ),
                audioTrackCaptureDefaults = LocalAudioTrackOptions(
                    noiseSuppression = MicCapture.flag("ns", ap.noiseSuppression),
                    echoCancellation = MicCapture.flag("aec", ap.echoCancellation),
                    autoGainControl = MicCapture.flag("agc", ap.autoGainControl),
                    highPassFilter = MicCapture.flag("hpf", ap.highPassFilter),
                    typingNoiseDetection = false,
                ),
                audioTrackPublishDefaults = AudioTrackPublishDefaults(audioBitrate = MicCapture.prop("debug.applooma.abitrate")?.toIntOrNull()?.takeIf { it in 16_000..256_000 } ?: ap.bitrate, dtx = ap.dtx, red = ap.red),
            )
        }

        /** Create an engine instance with your AppLooma RTC App ID (applooma.dev/dashboard). */
        @JvmStatic
        @JvmOverloads
        fun create(context: Context, appId: String, eventHandler: AppEventHandler? = null, options: AppEngineOptions = AppEngineOptions()): AppEngine {
            require(appId.isNotBlank()) { "AppEngine.create: appId is required" }
            CodecMemory.apply(context)
            plantNegotiationWatch()
            checkWeakDevice(context.applicationContext)
            DeviceTelemetry.region = options.region.code
            DeviceTelemetry.load(context)
            if (options.experimentalH264Codec2) AppLoomaVideoEncoderFactory.experimentalH264Codec2 = true
            Diagnostics.configure(context, options.remoteDiagnostics)
            val engine = AppEngine(context, appId, eventHandler, options)
            // Once per install and SDK version, in the background; never the camera.
            EncoderSelfTest.runOnceIfDue(context, options.encoderSelfTest)
            return engine
        }

        /**
         * Encode about 30 synthetic 720p frames through the hardware H.264
         * encoder the SDK would use, and check that it produces parameter sets
         * or a key frame and real output within 2 s. Never touches the camera;
         * runs on a background thread and gives up after 3 s. A failing encoder
         * is remembered on this phone (like one found bad during a call), so
         * later publishes use the software path, and an anonymous device report
         * is sent with the next join. [callback] runs on the main thread.
         *
         * Runs by itself once per install and SDK version after the first
         * [create] unless [AppEngineOptions.encoderSelfTest] is false; call it
         * yourself for a support screen. Since 0.4.16.
         */
        @JvmStatic
        fun runEncoderSelfTest(context: Context, callback: (AppEncoderSelfTestResult) -> Unit) {
            EncoderSelfTest.run(context, callback)
        }
    }

    /* ------------------------------------------------------------------ */
    /* Join / leave                                                        */
    /* ------------------------------------------------------------------ */

    /**
     * Join a channel with a token from your server
     * (POST https://api.applooma.dev/v1/token → { token, wsUrl }).
     * Returns once you are in; [AppEventHandler.onJoined] fires at the same moment.
     */
    suspend fun joinChannel(token: String, wsUrl: String, options: AppJoinOptions = AppJoinOptions()) {
        if (destroyed) {
            // A join on an engine that was already destroyed can only fail, and a
            // retry of it would push this user's live session out of the room.
            android.util.Log.w(TAG, "joinChannel() on a destroyed AppEngine is ignored: keep one engine for the app's lifetime")
            throw JoinAbandonedException(IllegalStateException("engine destroyed"))
        }
        if (!joining.compareAndSet(false, true)) {
            // Each extra join with the same token replaces the session already in the room.
            android.util.Log.w(TAG, "joinChannel() while a join is already in progress is ignored")
            throw JoinAbandonedException(IllegalStateException("a join is already in progress"))
        }
        warnOnJoinLoop()
        try { joinChannelOnce(token, wsUrl, options) } finally { joining.set(false) }
    }

    /** True from the start of joinChannel() until it returns or throws. */
    private val joining = AtomicBoolean()
    @Volatile private var destroyed = false
    private val recentJoins = ArrayDeque<Long>()

    /** Many joins in a short time mean the app rejoins in a loop, each one replacing the last. */
    private fun warnOnJoinLoop() {
        val now = System.currentTimeMillis()
        val count = synchronized(recentJoins) {
            recentJoins.addLast(now)
            while (recentJoins.isNotEmpty() && now - recentJoins.first() > JOIN_LOOP_WINDOW_MS) recentJoins.removeFirst()
            recentJoins.size
        }
        val other = liveEngine.getAndSet(this)
        if (other != null && other !== this && !other.destroyed && (other.isJoined || other.joining.get())) {
            android.util.Log.w(TAG, "Another AppEngine is still in a channel: two engines joining with the same user replace each other. Destroy the old engine first.")
            debug("warning: another engine instance is still joined")
        }
        if (count >= JOIN_LOOP_LIMIT) {
            android.util.Log.w(TAG, "$count joins in ${JOIN_LOOP_WINDOW_MS / 1000} s: rejoining in a loop pushes the live session out of the room. Wait before retrying after onError.")
            debug("warning: join loop, $count joins in ${JOIN_LOOP_WINDOW_MS / 1000} s")
        }
    }

    private suspend fun joinChannelOnce(token: String, wsUrl: String, options: AppJoinOptions) {
        if (previewTrack != null) withContext(Dispatchers.Main) { endPreview() }
        check(!isJoined) { "Already in a channel — call leaveChannel() first" }
        // Smart routing: pick the media server for this device / room (our own URLs only).
        @Suppress("NAME_SHADOWING") val wsUrl = if (options.smartRouting) SmartRoute.resolve(token, wsUrl) else wsUrl
        joinStartedAt = System.currentTimeMillis()
        joinConnectedMs = -1L
        selfDuplicate.reset()
        bitratesAppliedFor = null
        startBitrateSet = false
        firstFrameSeen.clear()
        resetCodecRecovery()
        joinToken = token
        joinWsUrl = wsUrl
        joinSmartRouting = options.smartRouting
        publisherRelayTried = false
        val epoch = joinEpoch.get()
        Diagnostics.beginSession(appContext, token)
        // App option, per-model server rule, and the test switch
        // (adb shell setprop debug.applooma.commkeepalive 0) must all allow it.
        keepAlive.forceFailure = MicCapture.flag("keepalivefail", false)
        // Test switches for voice effects (no app UI needed):
        //   adb shell setprop debug.applooma.voicechanger baby   (any AppVoiceChanger key)
        //   adb shell setprop debug.applooma.earmonitor 1
        MicCapture.prop("debug.applooma.voicechanger")?.takeIf { it.isNotBlank() }?.let { setVoiceChangerPreset(AppVoiceChanger.fromKey(it)); debug("voice changer (test switch): ${voiceChangerPreset.key}") }
        if (MicCapture.flag("earmonitor", false)) { enableInEarMonitoring(true); debug("in-ear monitoring (test switch): on") }
        keepAlive.start(keepAliveAllowed())
        armTokenTimer(token)
        // Device tuning: this join uses the cached answer (already in the room
        // options); a fresh one is fetched in the background and applies to
        // the next publish. The one exception is the first run on this SDK
        // version, when nothing is cached: then the join waits up to 1.5 s for
        // the server's per-phone rules, otherwise a phone whose hardware H.264
        // the server has denied would publish it once more (realme RMX5555 on
        // the first 0.9.1 session, 2026-11-11) before the rule took effect.
        val firstConfig = !DeviceTelemetry.hasConfig(appContext)
        val configReady = DeviceTelemetry.refresh(appContext, token) { onMain { refreshPublishDefaults() } }
        if (firstConfig) {
            val got = withContext(Dispatchers.IO) { configReady.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS) }
            debug("device tuning: first run on this SDK version, ${if (got) "rules received" else "no answer within 1.5 s, continuing"}")
            refreshPublishDefaults()
        }
        subscribeEvents()
        // Auto-subscribe so an audience member (and every co-host) receives all
        // published tracks the moment they join — no manual per-track subscribe.
        log(profileSettings.logLine())
        debug("joinChannel region=${this.options.region.code} role=${options.role} camera=${options.camera} mic=${options.microphone} sdk=${BuildConfig.SDK_VERSION} device=${Build.MANUFACTURER} ${Build.MODEL} api=${Build.VERSION.SDK_INT}")
        if (options.microphone) CaptureProbes.start()
        publishedCodec.let { debug("video codec=$it ${AppLoomaVideoEncoderFactory.describe(it)}") }
        if (!hasBluetoothPermission()) {
            android.util.Log.w(TAG, "BLUETOOTH_CONNECT is not granted: Bluetooth headsets will not be offered as an audio route on this phone. Request it at runtime next to RECORD_AUDIO.")
        }
        onMain { setConnectionState(AppConnectionState.CONNECTING, AppConnectionReason.JOIN_SUCCESS) }
        try {
            connectWithProxy(wsUrl, token, epoch)
        } catch (t: Throwable) {
            if (epoch != joinEpoch.get() || destroyed) {
                // leaveChannel() or destroy() was called before the join finished
                // (the user left the room within seconds). Not a failure.
                debug("join abandoned: left before connected (${t.javaClass.simpleName})")
                throw JoinAbandonedException(t)
            }
            debug("join failed: ${t.javaClass.simpleName}: ${t.message}")
            Diagnostics.problem(DiagPolicy.PROBLEM_JOIN)
            Diagnostics.endSession("join failed")
            onMain { setConnectionState(AppConnectionState.FAILED, AppConnectionReason.JOIN_FAILED) }
            throw t
        }
        if (epoch != joinEpoch.get()) {
            // Left while the connect was finishing: do not stay in the room as a
            // second copy of this user (it would push the real session out).
            debug("join abandoned: left while connecting; disconnecting")
            try { room.disconnect() } catch (_: Throwable) {}
            throw JoinAbandonedException(IllegalStateException("left during join"))
        }
        isJoined = true
        debug("connected localUid=$localUid")
        onMain { setConnectionState(AppConnectionState.CONNECTED, AppConnectionReason.JOIN_SUCCESS) }
        joinConnectedMs = elapsedSinceJoin()
        updateListeningMode()
        eventHandler?.onConnectionStage(AppConnectionStage.CONNECTED, null, joinConnectedMs)

        // Participants already in the room when we join never produce a
        // ParticipantConnected event; without this an audience member joining a
        // live stream sees nobody and never receives the host's video.
        seedExistingParticipants()
        lastRole = currentRole
        lastCanPublish = room.localParticipant.permissions?.canPublish ?: (lastRole != AppRole.AUDIENCE)
        eventHandler?.onJoined(localUid)
        flushPending()
        startStats()

        applyAudienceLatency(lastRole == AppRole.AUDIENCE || lastCanPublish == false)
        if (options.role != AppRole.AUDIENCE) {
            // What the app asked for while the join was in flight wins over the join options.
            val micOn = preJoinMic ?: options.microphone
            val camOn = preJoinCamera ?: options.camera
            if (preJoinMic != null || preJoinCamera != null) debug("join: applying pre-join state mic=$micOn camera=$camOn")
            preJoinMic = null; preJoinCamera = null
            if (micOn) room.localParticipant.setMicrophoneEnabled(true) else micWanted = false
            if (camOn && cameraAllowed()) { room.localParticipant.setCameraEnabled(true); applyPublishBitrates() }
            probePublisher()
        } else { preJoinMic = null; preJoinCamera = null }
    }

    /* ------------------------------------------------------------------ */
    /* Cloud proxy                                                         */
    /* ------------------------------------------------------------------ */

    /** Current cloud proxy state, see [AppEngineOptions.cloudProxy]. Since 0.4.17. */
    var proxyState: AppProxyState = AppProxyState.DIRECT
        private set

    private fun setProxyState(state: AppProxyState, autoRetry: Boolean) {
        if (state == proxyState) return
        proxyState = state
        debug("cloud proxy $state${if (autoRetry) " (auto retry)" else ""}")
        eventHandler?.onProxyStateChanged(state, autoRetry)
    }

    /** Relay-only transport: media goes through the TURN relay the server hands out (TLS on 443). */
    private fun relayConnectOptions() = ConnectOptions(
        autoSubscribe = true,
        rtcConfig = org.webrtc.PeerConnection.RTCConfiguration(emptyList()).apply {
            iceTransportsType = org.webrtc.PeerConnection.IceTransportsType.RELAY
        },
    )

    /** True only while the failed direct attempt is torn down before a proxy retry. */
    @Volatile private var proxyRetrying = false

    @Volatile private var joinWsUrl: String? = null
    @Volatile private var joinSmartRouting = false
    /** The once-per-join relay retry after a failed publisher connection has been used. */
    @Volatile private var publisherRelayTried = false

    /**
     * The upstream (publish) connection is set up lazily and can fail on its own
     * after the join succeeded, e.g. a network that lets the join through but
     * blocks our media ports. Sending one internal reliable packet addressed to
     * ourselves (the server delivers it to nobody) forces that connection now,
     * so a failure shows up at join time and AUTO can move to the relay.
     */
    private fun probePublisher() {
        if (options.cloudProxy != AppCloudProxy.AUTO || proxyState != AppProxyState.DIRECT) return
        val self = localUid.takeIf { it.isNotEmpty() } ?: return
        scope.launch {
            try {
                room.localParticipant.publishData(
                    "{}".toByteArray(Charsets.UTF_8),
                    com.applooma.rtc.transport.room.track.DataPublishReliability.RELIABLE,
                    CodecHealth.INTERNAL_TOPIC_PREFIX + "probe",
                    listOf(com.applooma.rtc.transport.room.participant.Participant.Identity(self)),
                )
                debug("publisher connection ok")
            } catch (t: Throwable) {
                // Internal probe: never surfaces to the app unless the relay retry fails.
                debug("publisher probe failed: ${t.javaClass.simpleName}: ${t.message}")
                maybeRelayAfterPublisherFailure(t)
            }
        }
    }

    /** The engine's "could not establish publisher connection" (a ConnectException from a reliable send). */
    private fun isPublisherUnreachable(error: Throwable): Boolean {
        var t: Throwable? = error
        while (t != null) {
            if (t is java.net.ConnectException && t.message?.contains("publisher connection", ignoreCase = true) == true) return true
            t = t.cause.takeIf { it !== t }
        }
        return false
    }

    /**
     * Joined directly, but the publish connection failed: with cloudProxy AUTO,
     * rejoin once through the relay (TLS 443) and restore the microphone and
     * camera. Returns true when the retry was started (the error is handled).
     */
    private fun maybeRelayAfterPublisherFailure(error: Throwable): Boolean {
        if (!isPublisherUnreachable(error)) return false
        if (selfRejoining || publisherRelayTried || !isJoined || options.cloudProxy != AppCloudProxy.AUTO || proxyState != AppProxyState.DIRECT) return false
        val url = joinWsUrl ?: return false
        val token = joinToken ?: return false
        val sinceJoin = System.currentTimeMillis() - joinStartedAt
        if (!ProxyPolicy.publisherFailureIsAboutJoin(sinceJoin, hasNetwork(), connectionState == AppConnectionState.RECONNECTING)) {
            debug("publisher connection failed ${sinceJoin / 1000} s into the session (network=${hasNetwork()} state=$connectionState); left to the reconnect, not the relay")
            return false
        }
        publisherRelayTried = true
        scope.launch {
            val lp = room.localParticipant
            val hadMic = lp.isMicrophoneEnabled()
            val hadCam = lp.isCameraEnabled()
            debug("publisher connection failed after join; rejoining once through the cloud proxy on TLS 443 (mic=$hadMic camera=$hadCam)")
            android.util.Log.w(TAG, "Upstream connection failed; rejoining through the AppLooma cloud proxy (TLS 443)")
            proxyRetrying = true
            try {
                try { room.disconnect() } catch (_: Throwable) {}
                kotlinx.coroutines.delay(300)
            } finally { proxyRetrying = false }
            setProxyState(AppProxyState.CONNECTING, true)
            try {
                room.connect(url, token, relayConnectOptions())
            } catch (t: Throwable) {
                setProxyState(AppProxyState.DIRECT, true)
                debug("relay rejoin failed: ${t.javaClass.simpleName}: ${t.message}")
                Diagnostics.endSession("relay rejoin failed")
                isJoined = false
                users.clear()
                eventHandler?.onError(t)
                eventHandler?.onDisconnected(null)
                return@launch
            }
            setProxyState(AppProxyState.CONNECTED, true)
            debug("rejoined through the cloud proxy localUid=$localUid")
            users.clear()
            seedExistingParticipants()
            try {
                if (hadMic) lp.setMicrophoneEnabled(true)
                if (hadCam && cameraAllowed()) { lp.setCameraEnabled(true); applyPublishBitrates() }
                notifyLocalVideoChanged()
            } catch (t: Throwable) { debug("error: republish after relay rejoin ${t.javaClass.simpleName}: ${t.message}"); eventHandler?.onError(t) }
        }
        return true
    }

    private val selfDuplicate = SelfDuplicate()
    @Volatile private var selfRejoining = false
    private var rejoinJob: Job? = null
    /** When the connection was lost, for [AppEngineOptions.reconnectTimeoutMs]. */
    @Volatile private var lostAt = 0L
    /** What this user was sending when the connection was lost; null while connected. */
    private var sending: Sending? = null
    private class Sending(var mic: Boolean, var camera: Boolean)

    /** Remember what to bring back: the transport forgets its tracks when it gives up. */
    private fun rememberSending() {
        if (sending != null) return
        val lp = room.localParticipant
        sending = Sending(
            mic = try { lp.getTrackPublication(Track.Source.MICROPHONE) != null } catch (_: Throwable) { false },
            camera = try { lp.isCameraEnabled() } catch (_: Throwable) { false },
        )
    }

    private fun hasNetwork(): Boolean = try {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (_: Throwable) { true }

    /**
     * Join again with the same token instead of telling the app it is out of
     * the channel. Two cases: the server closed this session as
     * DUPLICATE_IDENTITY right after our own reconnect (see SelfDuplicate),
     * or the transport gave up reconnecting (see RejoinPolicy). The app sees
     * RECONNECTING, then CONNECTED with onReconnected, like any reconnect.
     */
    private fun rejoin(why: String) {
        val epoch = joinEpoch.get()
        if (connectionState != AppConnectionState.RECONNECTING) lostAt = SystemClock.elapsedRealtime()
        rememberSending()
        selfRejoining = true
        rosterFrozen = true
        debug("disconnected ($why); joining again by itself (mic=${sending?.mic == true && micWanted} camera=${sending?.camera})")
        if (connectionState != AppConnectionState.RECONNECTING) {
            setConnectionState(AppConnectionState.RECONNECTING, AppConnectionReason.NETWORK_LOST)
            eventHandler?.onReconnecting()
        }
        rejoinJob = scope.launch {
            var attempt = 0
            var refused = false
            var connected = false
            while (!connected && !refused) {
                attempt++
                try { room.disconnect() } catch (_: Throwable) {}
                delay(RejoinPolicy.delayMs(attempt))
                var waited = false
                while (!hasNetwork() && timeToComeBack() > 0) {
                    if (!waited) { waited = true; debug("no network on this phone; waiting for it") }
                    delay(RejoinPolicy.NETWORK_POLL_MS)
                }
                // The first try is always made: a session the server replaced needs one even with the waiting off.
                if (timeToComeBack() <= 0 && attempt > 1) break
                val token = joinToken ?: break
                val url = joinWsUrl ?: break
                try {
                    // After a longer absence the channel may be running on another server.
                    val target = if (joinSmartRouting && SystemClock.elapsedRealtime() - lostAt > 30_000) SmartRoute.resolve(token, url) else url
                    connectWithProxy(target, token, epoch)
                    joinWsUrl = target
                    // Right after a network change the join can get through on a network that is
                    // already going away; only a working media connection counts as being back.
                    connected = mediaUp(RejoinPolicy.MEDIA_WAIT_MS)
                    if (!connected) debug("rejoin attempt $attempt: joined, but no media connection")
                } catch (t: kotlinx.coroutines.CancellationException) {
                    // Ours when leaveChannel() cancelled this job; otherwise the transport's own.
                    if (!isActive) throw t
                    debug("rejoin attempt $attempt failed: ${t.javaClass.simpleName}: ${t.message}")
                } catch (t: Throwable) {
                    refused = RejoinPolicy.isRefused(t)
                    debug("rejoin attempt $attempt failed: ${t.javaClass.simpleName}: ${t.message}")
                }
                if (epoch != joinEpoch.get() || destroyed) {
                    if (connected) try { room.disconnect() } catch (_: Throwable) {}
                    return@launch
                }
            }
            if (!connected) {
                // Let the last attempt's own disconnect event drain while it is still hidden.
                delay(300)
                selfRejoining = false
                val expired = refused && (TokenExpiry.expiresAtMs(joinToken) ?: Long.MAX_VALUE) <= System.currentTimeMillis()
                endedByItself(
                    when { expired -> "TOKEN_EXPIRED"; refused -> "JOIN_FAILURE"; else -> "NETWORK_LOST" },
                    when { expired -> AppConnectionReason.TOKEN_EXPIRED; refused -> AppConnectionReason.JOIN_FAILED; else -> AppConnectionReason.NETWORK_LOST },
                )
                return@launch
            }
            selfRejoining = false
            debug("rejoined after $attempt attempt(s), ${(SystemClock.elapsedRealtime() - lostAt) / 1000} s, localUid=$localUid")
            selfDuplicate.onReconnectActivity()
            rosterFrozen = false
            resyncAfterReconnect()
            val back = sending
            sending = null
            val lp = room.localParticipant
            try {
                // Music goes out over the microphone's track, also while the user is muted.
                if (back?.mic == true && (micWanted || mixer.currentState != AppMusicState.STOPPED)) lp.setMicrophoneEnabled(true)
                if (back?.camera == true && cameraAllowed()) { lp.setCameraEnabled(true); applyPublishBitrates() }
                notifyLocalVideoChanged()
            } catch (t: Throwable) { debug("error: republish after rejoin ${t.javaClass.simpleName}: ${t.message}"); eventHandler?.onError(t) }
            setConnectionState(AppConnectionState.CONNECTED, AppConnectionReason.NETWORK_RESTORED)
            eventHandler?.onReconnected()
            eventHandler?.onUsersResynced(users.values.toList())
        }
    }

    private suspend fun mediaUp(withinMs: Long): Boolean = withTimeoutOrNull(withinMs) {
        while (true) {
            val report = withTimeoutOrNull(1_000) { rtcStats(publisher = false) }
            if (report?.statsMap?.values?.any { it.type == "candidate-pair" && it.members["state"] == "succeeded" } == true) break
            delay(200)
        }
        true
    } ?: false

    /** Takes over from a reconnect of the transport that gets nowhere although the phone has a network. */
    private fun watchReconnect() {
        reconnectWatch?.cancel()
        val epoch = joinEpoch.get()
        reconnectWatch = scope.launch {
            var withNetwork = 0L
            var wasWithout = false
            while (isActive && epoch == joinEpoch.get() && !selfRejoining && connectionState == AppConnectionState.RECONNECTING) {
                if (withNetwork >= RejoinPolicy.stuckAfterMs(wasWithout) && timeToComeBack() > 0) { rejoin("the reconnect is stuck"); break }
                delay(1_000)
                if (hasNetwork()) withNetwork += 1_000 else { withNetwork = 0L; wasWithout = true }
            }
        }
    }
    private var reconnectWatch: Job? = null

    private fun timeToComeBack(): Long = RejoinPolicy.timeLeftMs(lostAt, SystemClock.elapsedRealtime(), options.reconnectTimeoutMs)

    /** Our connection is over and the app did not ask for it. */
    private fun endedByItself(reason: String?, why: AppConnectionReason) {
        Diagnostics.endSession("disconnected")
        keepAlive.stop()
        isJoined = false
        tokenTimer?.cancel(); tokenTimer = null
        resetFallbacks()
        mixer.stop()
        statsJob?.cancel()
        // The others are most likely still in the channel, so nobody is
        // reported as left. The roster is cleared so remoteUsers is not stale.
        rosterFrozen = false
        sending = null
        cancelPendingLeaves()
        users.clear()
        setConnectionState(AppConnectionState.DISCONNECTED, why)
        eventHandler?.onDisconnected(reason)
    }

    private suspend fun connectWithProxy(wsUrl: String, token: String, epoch: Long = joinEpoch.get()) {
        val mode = options.cloudProxy
        if (mode == AppCloudProxy.FORCE_TLS_443) {
            setProxyState(AppProxyState.CONNECTING, false)
            try { room.connect(wsUrl, token, relayConnectOptions()) } catch (t: Throwable) { setProxyState(AppProxyState.DIRECT, false); throw t }
            setProxyState(AppProxyState.CONNECTED, false)
            return
        }
        var startedAt = SystemClock.elapsedRealtime()
        try {
            room.connect(wsUrl, token, ConnectOptions(autoSubscribe = true))
        } catch (first: Throwable) {
            var t = first
            if (t is kotlinx.coroutines.CancellationException || epoch != joinEpoch.get() || destroyed || !ProxyPolicy.shouldRetry(mode, t)) throw t
            if (!ProxyPolicy.relayMayHelp(SystemClock.elapsedRealtime() - startedAt, hasNetwork())) {
                // The phone lost its network during the join (or the join failed at
                // once): that says nothing about UDP being blocked. Try directly again
                // when there is a network, instead of putting the session on the relay.
                debug("direct join failed (${t.javaClass.simpleName}: ${t.message}) after ${SystemClock.elapsedRealtime() - startedAt}ms network=${hasNetwork()}; trying directly once more")
                proxyRetrying = true
                try {
                    try { room.disconnect() } catch (_: Throwable) {}
                    kotlinx.coroutines.delay(300)
                } finally { proxyRetrying = false }
                withTimeoutOrNull(ProxyPolicy.WAIT_FOR_NETWORK_MS) { while (!hasNetwork()) kotlinx.coroutines.delay(250) }
                if (epoch != joinEpoch.get() || destroyed) throw t
                startedAt = SystemClock.elapsedRealtime()
                try {
                    room.connect(wsUrl, token, ConnectOptions(autoSubscribe = true))
                    return
                } catch (second: Throwable) {
                    if (second is kotlinx.coroutines.CancellationException || epoch != joinEpoch.get() || destroyed || !ProxyPolicy.shouldRetry(mode, second)) throw second
                    t = second
                }
            }
            debug("direct join failed (${t.javaClass.simpleName}: ${t.message}); retrying once through the cloud proxy on TLS 443")
            android.util.Log.w(TAG, "Direct connection failed; retrying through the AppLooma cloud proxy (TLS 443)")
            proxyRetrying = true
            try {
                try { room.disconnect() } catch (_: Throwable) {}
                // The disconnect event is delivered asynchronously; let it drain
                // while the flag still hides it from the app.
                kotlinx.coroutines.delay(300)
            } finally { proxyRetrying = false }
            setProxyState(AppProxyState.CONNECTING, true)
            try { room.connect(wsUrl, token, relayConnectOptions()) } catch (t2: Throwable) { setProxyState(AppProxyState.DIRECT, true); throw t2 }
            setProxyState(AppProxyState.CONNECTED, true)
        }
    }

    /** Java-friendly fire-and-forget variant. Success arrives as [AppEventHandler.onJoined]. */
    fun joinChannelAsync(token: String, wsUrl: String, options: AppJoinOptions = AppJoinOptions()) {
        scope.launch {
            try { joinChannel(token, wsUrl, options) }
            catch (_: JoinAbandonedException) {}
            catch (t: Throwable) { debug("error: joinChannelAsync ${t.javaClass.simpleName}: ${t.message}"); eventHandler?.onError(t) }
        }
    }

    fun leaveChannel() {
        joinEpoch.incrementAndGet()
        rejoinJob?.cancel(); rejoinJob = null
        reconnectWatch?.cancel(); reconnectWatch = null
        selfRejoining = false; rosterFrozen = false; sending = null
        if (previewTrack != null) onMain { endPreview() }
        if (isJoined) debug("leaveChannel")
        Diagnostics.endSession("leave")
        tokenTimer?.cancel(); tokenTimer = null
        resetFallbacks()
        mixer.stop()
        keepAlive.stop()
        statsJob?.cancel(); statsJob = null
        room.disconnect()
        isJoined = false
        preJoinMic = null; preJoinCamera = null
        cancelPendingLeaves()
        users.clear()
        setConnectionState(AppConnectionState.DISCONNECTED, AppConnectionReason.LEAVE_CHANNEL)
        setProxyState(AppProxyState.DIRECT, false)
        pendingData.clear()
        eventsJob?.cancel()
    }

    private fun deliverUserLeft(u: AppRemoteUser, reason: AppLeaveReason) {
        u.leaveReason = reason
        eventHandler?.onUserLeft(u)
        eventHandler?.onUserLeft(u, reason)
    }

    /**
     * After a reconnect: report who left while we were away (DROPPED) and who
     * is new, without announcing again the people who stayed.
     */
    private fun resyncAfterReconnect() {
        val present = room.remoteParticipants.values.associateBy { it.identity?.value ?: "" }
        // Everyone the transport re-created on our side is a new participant object.
        users.values.forEach { u -> present[u.uid]?.let { p -> if (u.p !== p) u.rebind(p) } }
        pendingLeaves.keys.toList().forEach { uid ->
            val u = users[uid]; val p = present[uid]
            if (u != null && p != null) resumeUser(u, p) else pendingLeaves.remove(uid)?.cancel()
        }
        val diff = RosterDiff.of(users.keys, present.keys)
        diff.gone.forEach { uid -> users.remove(uid)?.let { deliverUserLeft(it, AppLeaveReason.DROPPED) } }
        diff.added.forEach { uid ->
            val p = present[uid] ?: return@forEach
            val user = userFor(p)
            eventHandler?.onUserJoined(user)
            if (p.trackPublications.values.any { it.track != null }) eventHandler?.onTrackSubscribed(user)
        }
        if (diff.gone.isNotEmpty() || diff.added.isNotEmpty()) {
            debug("resync after reconnect: gone=${diff.gone.size} added=${diff.added.size}")
            eventHandler?.onAudienceChanged(audience)
        }
    }

    /** Announces everyone already present, and their already-published tracks. */
    private fun seedExistingParticipants() {
        room.remoteParticipants.values.forEach { p ->
            val user = userFor(p)
            eventHandler?.onUserJoined(user)
            if (p.trackPublications.values.any { it.track != null }) eventHandler?.onTrackSubscribed(user)
        }
    }

    /* ------------------------------------------------------------------ */
    /* Local media                                                         */
    /* ------------------------------------------------------------------ */

    // Fire-and-forget for Java callers, so a failure (missing CAMERA
    // permission, publish rejected) is reported rather than thrown from a
    // coroutine, where it would crash the host application.
    fun enableCamera(on: Boolean) = launchSafely {
        if (!isJoined) preJoinCamera = on
        endPreview()
        if (on && localVideoTrack == null && !cameraAllowed()) return@launchSafely
        sending?.camera = on
        if (selfRejoining) return@launchSafely
        localFallbackMuted = false; room.localParticipant.setCameraEnabled(on); notifyLocalVideoChanged()
    }
    /**
     * Turn your microphone on or off. Music is independent of it: while a
     * song is playing, muting sends silence in place of your voice but keeps
     * the music going, so a host can mute themselves without the room going
     * quiet. Once the music stops, a muted microphone becomes a real mute
     * (nothing is sent). [isMicrophoneEnabled] reports what you asked for.
     */
    fun enableMicrophone(on: Boolean) = launchSafely {
        micWanted = on
        if (!isJoined) preJoinMic = on
        // Between two connections: applied when we are back.
        if (on) sending?.mic = true
        if (selfRejoining) { mixer.micMuted = !on && mixer.currentState != AppMusicState.STOPPED; return@launchSafely }
        if (on) {
            mixer.micMuted = false
            // Call mode before the recorder opens, so echo cancellation is engaged.
            updateListeningMode()
            room.localParticipant.setMicrophoneEnabled(true)
        } else if (mixer.currentState != AppMusicState.STOPPED) {
            // Music is playing: keep the capture track alive and silence the voice.
            mixer.micMuted = true
            if (!room.localParticipant.isMicrophoneEnabled()) room.localParticipant.setMicrophoneEnabled(true)
        } else {
            mixer.micMuted = false
            muteMicrophoneTrack()
        }
        updateListeningMode()
    }

    private fun keepAliveAllowed() = options.audio.audioKeepAlive && DeviceTelemetry.current.audioKeepAlive && MicCapture.flag("commkeepalive", true)

    /**
     * AppAudioOptions.mediaModeWhileListening: normal media mode while the
     * microphone is off and no music is playing, call mode otherwise.
     */
    private fun updateListeningMode() {
        if (!options.audio.mediaModeWhileListening || audioScenario != AppAudioScenario.MEDIA || !isJoined) return
        val listening = !micWanted && mixer.currentState == AppMusicState.STOPPED
        SharedAudio.setListeningMedia(appContext, listening)
        if (SharedAudio.listeningMedia) keepAlive.stop() else keepAlive.start(keepAliveAllowed())
    }

    /** Whether you asked for the microphone to be on (what a mic button should show). */
    val isMicrophoneEnabled: Boolean get() = micWanted
    private var micWanted = true

    /**
     * `enableMicrophone` / `enableCamera` called before the join completes:
     * remembered and applied when it does, in place of the join options. An
     * app that re-enters a room muted calls `enableMicrophone(false)` right
     * after `joinChannel`; before 0.9.2 the join then turned the microphone on
     * regardless and the user was heard while their button showed muted.
     */
    @Volatile private var preJoinMic: Boolean? = null
    @Volatile private var preJoinCamera: Boolean? = null

    /** Music ended or was stopped: a logically muted microphone now really mutes. */
    private fun afterMusicEnded() {
        if (!micWanted) launchSafely { mixer.micMuted = false; muteMicrophoneTrack() }
    }

    /**
     * A real mute. By default the microphone track is muted and the capture
     * stays open, so unmuting is instant. With
     * [AppAudioOptions.releaseMicrophoneOnMute] the track is unpublished and
     * stopped instead, which closes the recorder: the phone's microphone
     * indicator goes off and other apps can record. Unmuting then republishes
     * (a few hundred milliseconds).
     */
    private suspend fun muteMicrophoneTrack() {
        val lp = room.localParticipant
        if (!options.audio.releaseMicrophoneOnMute) { lp.setMicrophoneEnabled(false); return }
        val track = lp.audioTrackPublications.firstNotNullOfOrNull { (pub, t) ->
            (t as? com.applooma.rtc.transport.room.track.LocalAudioTrack)?.takeIf { pub.source == com.applooma.rtc.transport.room.track.Track.Source.MICROPHONE }
        }
        if (track == null) { lp.setMicrophoneEnabled(false); return }
        lp.unpublishTrack(track, stopOnUnpublish = true)
        debug("microphone released (releaseMicrophoneOnMute)")
    }

    /** Flip between the front and back cameras. Does nothing until the camera is on. */
    fun switchCamera() = launchSafely {
        val track = localVideoTrack as? com.applooma.rtc.transport.room.track.LocalVideoTrack ?: return@launchSafely
        val wasFront = localCameraIsFront
        track.switchCamera()
        // The switch finishes asynchronously; the self-view mirror follows the
        // camera's facing, so re-apply it as soon as the new facing is known
        // instead of showing the back camera mirrored until the next refresh.
        for (i in 0 until 30) {
            if (localCameraIsFront != wasFront) break
            kotlinx.coroutines.delay(50)
        }
        notifyLocalVideoChanged()
    }

    /**
     * Route audio to the loudspeaker (true) or the earpiece (false).
     * A wired or Bluetooth headset, when present, keeps priority either way:
     * this only decides which of the phone's own outputs to use when no
     * headset is connected. To force a specific output use [setAudioRoute].
     */
    fun setSpeakerphone(on: Boolean) {
        // Remember it first: before the first join there is no route yet, and
        // the choice must survive until the connection opens the audio device.
        SharedAudio.preferSpeaker = on
        debug("speakerphone=$on (active=${SharedAudio.activeScenario != null})")
        if (SharedAudio.activeScenario != null) SharedAudio.reapply(appContext)
        // The earpiece needs call mode; the loudspeaker may go back to listening mode.
        updateListeningMode()
    }

    /** Whether the loudspeaker is the chosen phone output (a headset still wins when connected). */
    val isSpeakerphoneOn: Boolean
        get() = currentAudioRoute?.let { it == AppAudioRoute.SPEAKER } ?: (SharedAudio.preferSpeaker ?: (options.audioScenario == AppAudioScenario.MEDIA))

    /**
     * The outputs that can be selected right now, best first: a Bluetooth
     * headset (when paired and, on Android 12+, `BLUETOOTH_CONNECT` is granted),
     * a wired headset, then the speaker and earpiece. Empty before the first
     * join — the switcher starts with the connection.
     */
    fun getAudioRoutes(): List<AppAudioRoute> {
        if (SharedAudio.activeScenario == null) return emptyList()
        val handler = SharedAudio.switcher(appContext)
        return handler.availableAudioDevices.map { it.toRoute() }.distinct()
    }

    /** The output audio is going to right now, or null before the first join. */
    val currentAudioRoute: AppAudioRoute?
        get() = if (SharedAudio.activeScenario == null) null else SharedAudio.switcher(appContext).selectedAudioDevice?.toRoute()

    /**
     * Send audio to one specific output — for an in-call route picker
     * ("Phone / Speaker / AirPods"). Returns false when that output is not in
     * [getAudioRoutes] (nothing changes). A manual choice sticks until the
     * device disappears, after which the automatic order applies again;
     * [AppEventHandler.onAudioRouteChanged] reports every change.
     */
    fun setAudioRoute(route: AppAudioRoute): Boolean {
        if (SharedAudio.activeScenario == null) return false
        val handler = SharedAudio.switcher(appContext)
        val wanted = handler.availableAudioDevices.firstOrNull { it.toRoute() == route } ?: return false
        SharedAudio.select(appContext, handler, wanted)
        return true
    }

    /**
     * Your own role, as your server set it in the token. Changes when your
     * server promotes or demotes you (see the REST call in the docs); the
     * engine reports it through [AppEventHandler.onRoleChanged] and turns the
     * microphone on or off to match, with no rejoin and no gap in audio.
     */
    val currentRole: AppRole
        get() {
            val meta = try { JSONObject(room.localParticipant.metadata ?: "{}") } catch (_: Exception) { JSONObject() }
            return when (meta.optString("role")) { "host" -> AppRole.HOST; "cohost" -> AppRole.COHOST; else -> AppRole.AUDIENCE }
        }

    /**
     * Change camera resolution, frame rate or bitrate while publishing — the
     * hook for a thermal throttle (drop to 720p/15 fps when the phone is hot)
     * or a crowd rule (lower the host's bitrate when the room passes N viewers).
     *
     * Resolution and fps change in place (the camera restarts, the
     * publication stays). Bitrate and degradation change on the live encoder,
     * with no interruption. Only a codec or simulcast change republishes the
     * camera, which costs about half a second of video for viewers and nothing
     * for audio. None of these touch what you receive from others.
     */
    fun setVideoConfig(config: AppVideoConfig) = launchSafely {
        val previous = videoConfig
        videoConfig = config
        bitratesAppliedFor = null
        val ro = roomOptions(options.copy(video = config))
        val lp = room.localParticipant
        lp.videoTrackCaptureDefaults = ro.videoTrackCaptureDefaults ?: lp.videoTrackCaptureDefaults
        lp.videoTrackPublishDefaults = ro.videoTrackPublishDefaults ?: lp.videoTrackPublishDefaults
        val track = localVideoTrack as? com.applooma.rtc.transport.room.track.LocalVideoTrack ?: return@launchSafely
        val was = resolveVideo(previous)
        val now = resolveVideo(config)
        val republish = now.simulcast != was.simulcast || resolveCodec(config.codec) != resolveCodec(previous.codec)
        val resize = now.height != was.height || now.fps != was.fps
        val encoderOnly = now.maxBitrate != was.maxBitrate || now.degradation != was.degradation
        videoLoadReset()
        val lowered = localFallbackBitrate != null
        restorePublishBitrate()
        log("setVideoConfig ${was.height}p${was.fps}/${was.maxBitrate / 1000}kbps -> ${now.height}p${now.fps}/${now.maxBitrate / 1000}kbps republish=$republish resize=$resize encoder=$encoderOnly")
        if (republish) {
            republishCamera(track)
        } else {
            if (resize) track.restartTrack(track.options.copy(captureParams = ro.videoTrackCaptureDefaults!!.captureParams))
            if (encoderOnly && !applyEncoderParams(track, was.maxBitrate, now.maxBitrate, now.degradation)) {
                log("encoder parameters not reachable; bitrate applies at the next publish")
            }
            if (lowered) lowerPublishBitrate()
        }
        notifyLocalVideoChanged()
    }

    /**
     * setCameraEnabled(false/true) only mutes and unmutes the same track, so a
     * new codec/simulcast never took effect; unpublish for real and publish a
     * new track with the current defaults. Only the publisher connection
     * renegotiates; subscriptions are untouched.
     */
    private suspend fun republishCamera(track: com.applooma.rtc.transport.room.track.LocalVideoTrack) {
        val lp = room.localParticipant
        val pub = lp.videoTrackPublications.firstOrNull { it.second === track }?.first
        val wasOn = pub?.muted != true
        lp.videoTrackCaptureDefaults = lp.videoTrackCaptureDefaults.copy(position = track.options.position ?: lp.videoTrackCaptureDefaults.position)
        debug("republish camera: unpublish")
        lp.unpublishTrack(track)
        if (!wasOn) { debug("republish camera: camera was off, left off"); return }
        lp.setCameraEnabled(true)
        applyPublishBitrates()
        // The publication list updates a moment after setCameraEnabled returns.
        var published = false
        for (i in 0 until 20) {
            if (lp.videoTrackPublications.any { it.second != null && it.second !== track }) { published = true; break }
            kotlinx.coroutines.delay(100)
        }
        debug("republish camera: ${if (published) "published" else "not published after 2 s"}")
    }

    /* ------------------------------------------------------------------ */
    /* Automatic codec recovery                                            */
    /* ------------------------------------------------------------------ */

    private val encoderWatchdog = EncoderWatchdog()
    private val viewerReports = ViewerReports()
    /** Stall reports while our encoder is producing: two in three minutes make them persistent (0.9.1 needed three; viewers report every ~20 s, so the fallback took a minute). */
    internal val stallReports = ViewerReports(windowMs = 180_000, needed = 2)
    private val fallbackGate = FallbackGate()
    private val cameraRestarts = CameraRestartBudget()
    private var watchedRtc: Any? = null
    private val noFrameSince = HashMap<String, Long>()
    private val lastReportSent = HashMap<String, Long>()
    private val remoteCodec = HashMap<String, String>()
    @Volatile private var lastEncoderFailureAt = 0L
    private val encoderFailureListener: (String, String) -> Unit = { codec, detail ->
        val now = System.currentTimeMillis()
        if (now - lastEncoderFailureAt > 5_000) {
            lastEncoderFailureAt = now
            onMain { onEncoderFailure(codec, detail) }
        }
    }

    init { AppLoomaVideoEncoderFactory.addFailureListener(encoderFailureListener) }

    private fun resetCodecRecovery() {
        fallbackGate.reset(); cameraRestarts.reset(); viewerReports.clear(); stallReports.clear(); encoderWatchdog.pause(); watchedRtc = null
        noFrameSince.clear(); lastReportSent.clear(); remoteCodec.clear()
        stallSince.clear(); stallRecovery.clear()
        reportedOutcomes.clear(); healthySince = -1L
        videoLoadReset()
    }

    /* Anonymous device reports (DeviceTelemetry): at most one per outcome and codec per join. */
    @Volatile private var joinToken: String? = null
    /** Bumped by leaveChannel(); a join that sees it change was abandoned, not failed. */
    private val joinEpoch = AtomicLong()
    private val reportedOutcomes = HashSet<String>()
    private var healthySince = -1L

    private fun reportDevice(outcome: String, codec: String, encoderName: String?, fromCodec: String? = null, toCodec: String? = null) {
        if (!reportedOutcomes.add("$outcome:$codec")) return
        DeviceTelemetry.report(joinToken, outcome, codec, encoderName, fromCodec, toCodec)
    }

    private fun encoderNameFor(codec: String): String? = AppLoomaVideoEncoderFactory.findHardwareEncoder(mimeOfCodec(codec))?.name

    /** Re-reads the publish defaults so a new device tuning applies to the next publish. */
    private fun refreshPublishDefaults() {
        try {
            val ro = roomOptions(options.copy(video = videoConfig))
            val lp = room.localParticipant
            lp.videoTrackCaptureDefaults = ro.videoTrackCaptureDefaults ?: lp.videoTrackCaptureDefaults
            lp.videoTrackPublishDefaults = ro.videoTrackPublishDefaults ?: lp.videoTrackPublishDefaults
        } catch (_: Throwable) {}
    }

    /** The codec the camera publishes with right now ("h264", "vp8", "av1"). */
    private val currentCodec: String get() = resolveCodec(videoConfig.codec)

    private fun onEncoderFailure(codec: String, detail: String) {
        if (localVideoTrack == null || !codec.equals(currentCodec, ignoreCase = true)) return
        debug("video encoder failure codec=$codec $detail")
        Diagnostics.problem(DiagPolicy.PROBLEM_ENCODER)
        fallBack(CodecHealth.REASON_ENCODER_ERROR)
    }

    /** Each stats tick: is our camera encoder producing frames and key frames? */
    private fun watchLocalEncoder(report: org.webrtc.RTCStatsReport?) {
        val lp = room.localParticipant
        val track = localVideoTrack as? com.applooma.rtc.transport.room.track.LocalVideoTrack
        val pub = track?.let { t -> lp.videoTrackPublications.firstOrNull { it.second === t }?.first }
        if (track == null || pub == null || pub.muted) { encoderWatchdog.pause(); watchedRtc = null; healthySince = -1L; return }
        val now = System.currentTimeMillis()
        val rtc = try { track.rtcTrack } catch (_: Throwable) { null }
        if (rtc !== watchedRtc) { watchedRtc = rtc; encoderWatchdog.reset(now); healthySince = -1L }
        val video = report?.statsMap?.values
            ?.filter { it.type == "outbound-rtp" && (it.members["kind"] ?: it.members["mediaType"]) == "video" }
            ?: return
        if (video.isEmpty()) return
        fun sum(key: String) = video.sumOf { (it.members[key] as? Number)?.toLong() ?: 0L }
        val sample = EncoderSample(now, sum("framesEncoded"), sum("keyFramesEncoded"), sum("framesSent"))
        val reason = encoderWatchdog.onSample(sample)
        if (reason == null) {
            // One "ok" per join once the camera has been encoding for 20 s.
            if (sample.keyFramesEncoded > 0 && sample.framesEncoded > 0) {
                if (healthySince < 0) healthySince = now
                if (now - healthySince >= 20_000) currentCodec.let { reportDevice("ok", it, encoderNameFor(it)) }
            }
            return
        }
        healthySince = -1L
        log("video encoder unhealthy: frames=${sample.framesEncoded} keyFrames=${sample.keyFramesEncoded} sent=${sample.framesSent}")
        fallBack(reason)
    }

    @Volatile private var lastNegotiationRecovery = 0L

    /**
     * The transport reported a failed publisher offer/answer (see
     * NEGOTIATION_FAILURE). If the camera is on, republish it after a moment
     * so the track reaches the server; the camera restart budget (3 per
     * session, 30 s apart) keeps a phone that cannot negotiate from looping.
     */
    internal fun onNegotiationFailed(message: String) {
        if (!isJoined) return
        val track = localVideoTrack as? com.applooma.rtc.transport.room.track.LocalVideoTrack ?: return
        val now = System.currentTimeMillis()
        if (now - lastNegotiationRecovery < 10_000) return
        lastNegotiationRecovery = now
        log("publisher negotiation failed: ${message.take(160)}")
        Diagnostics.problem(DiagPolicy.PROBLEM_FALLBACK)
        launchSafely {
            kotlinx.coroutines.delay(1500)
            if (!isJoined || localVideoTrack !== track) return@launchSafely
            if (!cameraRestarts.tryAcquire(System.currentTimeMillis())) { log("negotiation recovery: camera restart budget spent"); return@launchSafely }
            log("negotiation recovery: republishing the camera (${cameraRestarts.count}/3)")
            republishCamera(track)
            notifyLocalVideoChanged()
        }
    }

    /**
     * Move the camera to the safe encoding path: software VP8 when a hardware
     * encoder was in use (remembered for this phone), otherwise one republish
     * as a single layer. At most once per join.
     */
    private fun fallBack(reason: String) = launchSafely {
        val track = localVideoTrack as? com.applooma.rtc.transport.room.track.LocalVideoTrack ?: return@launchSafely
        if (!fallbackGate.tryAcquire()) {
            // The codec switch is spent; viewers would otherwise see black for the
            // rest of the live. Republish the camera on the same safe encoder.
            if (reason == CodecHealth.REASON_VIEWERS || !cameraRestarts.tryAcquire(System.currentTimeMillis())) {
                log("codec recovery already used in this session; $reason ignored")
                return@launchSafely
            }
            log("camera restart ${cameraRestarts.count}/3 reason=$reason")
            Diagnostics.problem(DiagPolicy.PROBLEM_FALLBACK)
            republishCamera(track)
            notifyLocalVideoChanged()
            return@launchSafely
        }
        val codec = currentCodec
        val mime = mimeOfCodec(codec)
        val hw = AppLoomaVideoEncoderFactory.findHardwareEncoder(mime)
        val from = "$codec:${if (hw != null) "hw" else "sw"}"
        if (hw == null && !resolveVideo(videoConfig).simulcast && reason == CodecHealth.REASON_VIEWERS) {
            // Already software and one layer: a republish would only black out every viewer.
            fallbackGate.reset()
            log("codec recovery: $from single layer is already the safe path; $reason does not republish")
            return@launchSafely
        }
        val to: String
        if (hw != null) {
            CodecMemory.rememberBad(appContext, mime, hw.name)
            AppLoomaVideoEncoderFactory.forceSoftware(mime)
            AppLoomaVideoEncoderFactory.forceSoftware(VP8_MIME)
            to = "vp8:sw"
        } else {
            videoConfig = videoConfig.copy(simulcast = false)
            to = "$from:single"
        }
        log("codec recovery: $from -> $to reason=$reason")
        Diagnostics.problem(DiagPolicy.PROBLEM_FALLBACK)
        reportDevice("fallback", codec, hw?.name, fromCodec = codec, toCodec = if (hw != null) "vp8" else codec)
        val ro = roomOptions(options.copy(video = videoConfig))
        val lp = room.localParticipant
        lp.videoTrackCaptureDefaults = ro.videoTrackCaptureDefaults ?: lp.videoTrackCaptureDefaults
        lp.videoTrackPublishDefaults = ro.videoTrackPublishDefaults ?: lp.videoTrackPublishDefaults
        republishCamera(track)
        notifyLocalVideoChanged()
        eventHandler?.onVideoCodecFallback(from, to, reason)
    }

    /**
     * Viewer side: a remote camera shown in a visible view, whose sender is
     * publishing, decoded at 0 fps for more than 6 s. Tell that publisher (and
     * only them) on the internal report topic; at most once per 20 s each.
     */
    private fun reportUndecodableVideo(remote: List<AppRemoteStats>) {
        val now = System.currentTimeMillis()
        val shown = remoteViews.filter { it.isShown }.mapNotNull { it.boundUid }.toSet()
        for (u in users.values) {
            val uid = u.uid
            val pub = u.raw.videoTrackPublications.firstOrNull()?.first as? RemoteTrackPublication
            val live = pub != null && pub.subscribed && !pub.muted && uid in shown && uid !in videoDisabled
            val fps = remote.firstOrNull { it.uid == uid }?.videoFps ?: 0
            if (!live || fps > 0) { noFrameSince.remove(uid); continue }
            val since = noFrameSince.getOrPut(uid) { now }
            if (now - since <= 6_000) continue
            if (now - (lastReportSent[uid] ?: 0L) < 20_000) continue
            lastReportSent[uid] = now
            val payload = JSONObject().apply { put("v", 1); put("t", CodecHealth.REASON_NO_FRAMES); put("codec", remoteCodec[uid] ?: "") }
            debug("video from uid=$uid has no picture for ${(now - since) / 1000}s; reporting to the sender")
            launchSafely {
                room.localParticipant.publishData(
                    payload.toString().toByteArray(Charsets.UTF_8),
                    com.applooma.rtc.transport.room.track.DataPublishReliability.RELIABLE,
                    CodecHealth.REPORT_TOPIC,
                    listOf(com.applooma.rtc.transport.room.participant.Participant.Identity(uid)),
                )
            }
        }
    }

    /** An SDK-internal data message; never reaches the app. */
    private fun onInternalData(topic: String?, data: ByteArray, from: RemoteParticipant?) {
        if (topic != CodecHealth.REPORT_TOPIC || from == null) return
        val msg = try { JSONObject(String(data, Charsets.UTF_8)) } catch (_: Exception) { return }
        if (msg.optString("t") != CodecHealth.REASON_NO_FRAMES) return
        if (localVideoTrack == null) return
        val viewer = from.identity?.value ?: return
        val now = System.currentTimeMillis()
        val codec = currentCodec
        val software = AppLoomaVideoEncoderFactory.findHardwareEncoder(mimeOfCodec(codec)) == null
        val single = !resolveVideo(videoConfig).simulcast
        val producing = encoderWatchdog.producedRecently(now)
        // Two stall reports within three minutes (never the 1:1 shortcut) count as persistent.
        val persistent = producing && stallReports.onReport(now, viewer, 2)
        val action = ViewerReportRule.decide(software, single, producing, persistent)
        log("viewer uid=$viewer reports no picture (codec=${msg.optString("codec")}) encoder=${if (software) "sw" else "hw"} single=$single producing=$producing persistent=$persistent -> $action")
        Diagnostics.problem(DiagPolicy.PROBLEM_NO_FRAMES)
        if (action != ViewerReportAction.COUNT) {
            // Our encoder is fine, or already on the safest path: network or viewer side. No republish.
            reportDevice(CodecHealth.OUTCOME_VIEWER_STALL, codec, encoderNameFor(codec))
            return
        }
        reportDevice(CodecHealth.REASON_VIEWERS, codec, encoderNameFor(codec))
        if (viewerReports.onReport(now, viewer, room.remoteParticipants.size)) {
            fallBack(CodecHealth.REASON_VIEWERS)
        }
    }

    @Volatile private var bitratesAppliedFor: String? = null
    @Volatile private var startBitrateSet = false
    @Volatile private var lastEstimateSavedAt = 0L

    /**
     * AppVideoConfig.minBitrate on the camera's sender and, once per join,
     * the start of the bandwidth estimate (startBitrate, else the last
     * estimate this phone measured). Runs after each camera publish and on
     * every stats tick until it has gone through for the current track.
     */
    private fun applyPublishBitrates() {
        val track = localVideoTrack as? com.applooma.rtc.transport.room.track.LocalVideoTrack ?: return
        val id = try { track.rtcTrack.id() } catch (_: Throwable) { return }
        if (id == bitratesAppliedFor) return
        val cfg = videoConfig
        val v = resolveVideo(cfg)
        val floor = PublishBitrate.floor(cfg.minBitrate, v.maxBitrate)
        if (floor != null) {
            val sender = TrackAccess.sender(track, room) ?: return
            try {
                val params = sender.parameters
                if (params.encodings.isEmpty()) return
                val top = params.encodings.maxByOrNull { it.maxBitrateBps ?: Int.MAX_VALUE }
                params.encodings.forEach { e -> if (params.encodings.size == 1 || e === top) e.minBitrateBps = floor }
                val ok = sender.setParameters(params)
                log("encoder params min=${floor / 1000}kbps layers=${params.encodings.size} ok=$ok")
                if (!ok) return
            } catch (t: Throwable) { log("encoder min bitrate failed: $t"); return }
        }
        if (!startBitrateSet) {
            val pc = TrackAccess.publisherConnection(room) ?: return
            val net = PublishBitrate.networkKind(appContext)
            val (kbps, at) = PublishBitrate.remembered(appContext, net)
            val start = PublishBitrate.start(cfg.startBitrate, kbps, at, System.currentTimeMillis(), floor ?: 0, v.maxBitrate)
            val ok = try { pc.setBitrate(null, start, null) } catch (t: Throwable) { log("start bitrate failed: $t"); false }
            log("start bitrate ${start / 1000}kbps (${if (cfg.startBitrate > 0) "app" else if (kbps > 0) "remembered ${kbps}kbps on $net" else "default"}) ok=$ok")
            startBitrateSet = true
        }
        bitratesAppliedFor = id
    }

    /** Bitrate / degradation straight on the sender: no republish, no renegotiation. */
    private fun applyEncoderParams(track: com.applooma.rtc.transport.room.track.LocalVideoTrack, oldMax: Int, newMax: Int, degradation: AppVideoDegradation): Boolean {
        val (sender, route) = TrackAccess.senderWithRoute(track, room) ?: return false
        return try {
            val params = sender.parameters
            val single = params.encodings.size <= 1
            params.encodings.forEach { e ->
                val cur = e.maxBitrateBps
                e.maxBitrateBps = if (single || cur == null || oldMax <= 0) newMax else (cur.toLong() * newMax / oldMax).toInt()
            }
            // The floor follows, or the engine refuses a maximum below it.
            val topMax = params.encodings.maxOfOrNull { it.maxBitrateBps ?: 0 } ?: 0
            params.encodings.forEach { e ->
                if (single || e.maxBitrateBps == topMax) e.minBitrateBps = PublishBitrate.floor(videoConfig.minBitrate, topMax)
            }
            degradationOf(degradation)?.let { params.degradationPreference = it }
            val ok = sender.setParameters(params)
            log("encoder params max=${newMax / 1000}kbps layers=${params.encodings.size} degradation=$degradation via=$route ok=$ok")
            ok
        } catch (t: Throwable) { log("encoder params failed: $t"); false }
    }

    /* ------------------------------------------------------------------ */
    /* Encode load: resolution cap and CPU tier                            */
    /* ------------------------------------------------------------------ */

    private var cpuTier: CpuTierController? = null
    private var cpuTierBase = -1
    private var loadCooldownUntil = 0L
    private var loadFpsCap: Int? = null

    private fun videoLoadReset() { cpuTier = null; cpuTierBase = -1; loadCooldownUntil = 0L; loadFpsCap = null }

    /**
     * Each stats tick while the camera publishes. Keeps the encoded top layer
     * at or below the tier (the camera may deliver a larger frame than asked
     * for; it is scaled down on the sender), and steps a software encoder that
     * cannot hold 12 fps down to a smaller tier. No camera restart, no republish.
     */
    private fun manageVideoLoad(report: org.webrtc.RTCStatsReport?) {
        val track = localVideoTrack as? com.applooma.rtc.transport.room.track.LocalVideoTrack ?: return
        val video = report?.statsMap?.values
            ?.filter { it.type == "outbound-rtp" && (it.members["kind"] ?: it.members["mediaType"]) == "video" }
            ?: return
        val top = video.filter { ((it.members["framesPerSecond"] as? Number)?.toDouble() ?: 0.0) > 0 && ((it.members["frameHeight"] as? Number)?.toInt() ?: 0) > 0 }
            .maxByOrNull { (it.members["frameHeight"] as? Number)?.toInt() ?: 0 } ?: return
        val m = top.members
        val w = (m["frameWidth"] as? Number)?.toInt() ?: 0
        val h = (m["frameHeight"] as? Number)?.toInt() ?: 0
        val fps = ((m["framesPerSecond"] as? Number)?.toDouble() ?: 0.0).toInt()
        val limitation = m["qualityLimitationReason"] as? String ?: "none"
        val now = System.currentTimeMillis()
        val v = resolveVideo(videoConfig)
        if (cpuTier == null || cpuTierBase != v.height) { cpuTier = CpuTierController(CpuTierController.ladderFrom(v.height)); cpuTierBase = v.height }
        val tier = cpuTier!!
        val software = AppLoomaVideoEncoderFactory.findHardwareEncoder(mimeOfCodec(currentCodec)) == null
        if (software) {
            val oldHeight = tier.height
            val changed = tier.onSample(now, fps, limitation == "cpu")
            if (changed != null) {
                val newFps = if (changed > 0) minOf(v.fps, 20) else v.fps
                loadFpsCap = if (changed > 0) newFps else null
                log("video load: software encoder ${fps}fps limit=$limitation; tier ${oldHeight}p -> ${tier.height}p$newFps")
                loadCooldownUntil = 0L
                val short = tier.height
                val (qw, qh) = if (w <= h) short to (h.toLong() * short / maxOf(1, w)).toInt() else (w.toLong() * short / maxOf(1, h)).toInt() to short
                eventHandler?.onVideoQualityChanged(AppVideoQualityInfo(qw, qh, newFps, lastQuality?.bitrateKbps ?: 0, AppVideoLayer.HIGH, AppVideoQualityReason.CPU))
            }
        }
        if (now < loadCooldownUntil) return
        val (sender, route) = TrackAccess.senderWithRoute(track, room) ?: return
        try {
            val params = sender.parameters
            val encodings = params.encodings
            if (encodings.isEmpty()) return
            val rid = m["rid"] as? String
            val enc = encodings.firstOrNull { rid != null && it.rid == rid } ?: encodings.takeIf { it.size == 1 }?.first() ?: return
            val topScale = encodings.minOf { it.scaleResolutionDownBy ?: 1.0 }
            val encScale = enc.scaleResolutionDownBy ?: 1.0
            if (kotlin.math.abs(encScale - topScale) > 0.01) return // only the top layer is judged
            val target = tier.height
            val newScale = ResolutionCap.scaleFor(minOf(w, h), encScale, target, limited = limitation != "none")
            val wantFps = loadFpsCap ?: v.fps
            val fpsChange = encodings.any { it.maxFramerate != wantFps }
            if (newScale == null && !fpsChange) return
            val factor = (newScale ?: encScale) / encScale
            encodings.forEach { e ->
                e.scaleResolutionDownBy = (e.scaleResolutionDownBy ?: 1.0) * factor
                e.maxFramerate = wantFps
            }
            val ok = sender.setParameters(params)
            loadCooldownUntil = now + 6_000
            log("video cap: encoded ${w}x$h tier=${target}p scale=${"%.2f".format(encScale)}->${"%.2f".format(newScale ?: encScale)} fps=$wantFps via=$route ok=$ok")
        } catch (t: Throwable) { log("video cap failed: $t"); loadCooldownUntil = now + 30_000 }
    }

    /**
     * A hook on every captured camera frame, before it is encoded and shown
     * in your preview: brightness, beauty, filters. Pass null to remove it.
     * Survives camera restarts, camera switches and republishes. Each frame is
     * copied to CPU memory for the processor, which costs CPU; keep it off
     * when not needed.
     */
    fun setVideoProcessor(processor: AppVideoProcessor?) {
        videoProcessor = processor
        appliedProcessorTrack = null
        onMain { applyVideoProcessor() }
    }

    private var videoProcessor: AppVideoProcessor? = null
    private var enhanceFilter: AppVideoFilters? = null
    private var textureProcessor: AppTextureProcessor? = null
    private var installedAdapter: ProcessorAdapter? = null

    /**
     * Install a GPU frame hook (beauty, filters, effects); null removes it.
     * Runs before [setVideoEnhance] and [setVideoProcessor]. See
     * [AppTextureProcessor]. Since 0.4.23.
     */
    fun setTextureProcessor(processor: AppTextureProcessor?) {
        textureProcessor = processor
        appliedProcessorTrack = null
        onMain { applyVideoProcessor() }
    }

    /**
     * Built-in camera enhancement: skin smoothing, low-light boost, sharpening
     * and warmth. Runs before any processor set with [setVideoProcessor].
     * Pass null (or neutral options) to turn it off. Changing options while
     * on takes effect on the next frame.
     */
    fun setVideoEnhance(options: AppVideoEnhance?) {
        val on = options != null && !options.isNeutral
        val existing = enhanceFilter
        if (on && existing != null) { existing.options = options!!; return }
        if (!on && existing == null) return
        enhanceFilter = if (on) AppVideoFilters(options!!) else null
        appliedProcessorTrack = null
        onMain { applyVideoProcessor() }
    }

    /** The enhancement in force, or null when off. */
    val videoEnhance: AppVideoEnhance? get() = enhanceFilter?.options
    private var appliedProcessorTrack: VideoTrack? = null
    private var appliedSource: org.webrtc.VideoSource? = null

    private fun applyVideoProcessor() {
        val track = localVideoTrack as? com.applooma.rtc.transport.room.track.LocalVideoTrack
        val source = track?.let { TrackAccess.source(it) }
        if (track === appliedProcessorTrack && source === appliedSource) return
        appliedProcessorTrack = track
        appliedSource = source
        if (source == null) { if (track != null && videoProcessor != null) debug("video processor: capture source not reachable"); return }
        try {
            val effective = AppVideoFilters.chain(enhanceFilter, videoProcessor)
            val gpu = textureProcessor
            installedAdapter?.releaseGpu()
            val adapter = if (effective != null || gpu != null) ProcessorAdapter(effective, gpu) else null
            installedAdapter = adapter
            source.setVideoProcessor(adapter)
            debug("video processor ${if (adapter != null) "installed" else "removed"}${if (gpu != null) " (gpu)" else ""}")
        } catch (t: Throwable) { debug("video processor failed: $t") }
    }

    /** The camera settings in force right now. */
    val currentVideoConfig: AppVideoConfig get() = videoConfig

    /**
     * Turn noise suppression on or off at runtime. It costs CPU per published
     * stream, so a crowded voice room can switch it off above a headcount and
     * back on when the room thins out. Re-captures the microphone; a few tens
     * of milliseconds of audio are lost while it restarts.
     */
    fun setNoiseSuppression(on: Boolean) = launchSafely {
        if (noiseSuppression == on) return@launchSafely
        noiseSuppression = on
        val lp = room.localParticipant
        lp.audioTrackCaptureDefaults = lp.audioTrackCaptureDefaults.copy(noiseSuppression = MicCapture.flag("ns", on))
        if (lp.isMicrophoneEnabled()) {
            lp.setMicrophoneEnabled(false)
            lp.setMicrophoneEnabled(true)
        }
    }

    val isNoiseSuppressionEnabled: Boolean get() = noiseSuppression

    /**
     * Switch between STANDARD, CLEAR (Clear Voice) and OFF at runtime. See
     * [AppNoiseSuppression]. Moving between STANDARD and CLEAR is instant;
     * to or from OFF re-captures the microphone like [setNoiseSuppression].
     * Since 0.4.18.
     */
    fun setNoiseSuppressionMode(mode: AppNoiseSuppression) {
        micGain.clearVoice = mode == AppNoiseSuppression.CLEAR
        // Outside SPEECH, Clear Voice runs without the engine suppressor (as at create time).
        setNoiseSuppression(mode == AppNoiseSuppression.STANDARD || (mode == AppNoiseSuppression.CLEAR && profileSettings.profile == AppAudioProfile.SPEECH))
    }

    /** The noise suppression mode in force. Since 0.4.18. */
    val noiseSuppressionMode: AppNoiseSuppression
        get() = when { micGain.clearVoice -> AppNoiseSuppression.CLEAR; !noiseSuppression -> AppNoiseSuppression.OFF; else -> AppNoiseSuppression.STANDARD }

    /**
     * Grab one frame of your own camera as a Bitmap, on this device only.
     * Nothing is uploaded. Use it for a host presence check or a thumbnail.
     * Returns null through the callback if the camera is off.
     *
     * @param maxEdge longest side of the returned bitmap; 0 = full size.
     */
    @JvmOverloads
    fun captureLocalFrame(maxEdge: Int = 480, callback: (android.graphics.Bitmap?) -> Unit) {
        val track = localVideoTrack ?: return callback(null)
        FrameGrab(track, maxEdge) { bmp -> onMain { callback(bmp) } }.start()
    }

    /** Microphone gain, 0..400 (100 = as captured). Applied before sending. */
    fun setRecordingVolume(volume: Int) { mixer.recordingVolume = volume.coerceIn(0, 400) }

    /** Volume of everyone you hear, 0..400 (100 = as sent). Per-user mutes stay in force. */
    fun setPlaybackVolume(volume: Int) {
        playbackVolume = volume.coerceIn(0, 400)
        users.values.forEach { if (!it.isMutedLocally) applyVolume(it, playbackVolume) }
    }

    /* ------------------------------------------------------------------ */
    /* Remote media                                                        */
    /* ------------------------------------------------------------------ */

    /**
     * Stop (or resume) hearing one user, on this device only. Everyone else
     * still hears them, and they are not told.
     */
    fun muteRemoteUser(uid: String, muted: Boolean) {
        val u = users[uid] ?: return
        u.isMutedLocally = muted
        applyVolume(u, if (muted) 0 else playbackVolume)
    }

    /** Volume for one user, 0..400. A muted user stays muted until unmuted. */
    fun setRemoteVolume(uid: String, volume: Int) {
        val u = users[uid] ?: return
        if (!u.isMutedLocally) applyVolume(u, volume.coerceIn(0, 400))
    }

    private fun applyVolume(u: AppRemoteUser, volume: Int) {
        u.raw.audioTrackPublications.forEach { (pub, track) ->
            (track as? RemoteAudioTrack)?.setVolume(volume / 100.0)
            // No track yet: remember the wish on the publication so it applies on arrival.
            if (track == null && volume == 0) (pub as? RemoteTrackPublication)?.setEnabled(false)
            else if (track == null) (pub as? RemoteTrackPublication)?.setEnabled(true)
        }
    }

    /**
     * Which simulcast layer to receive from one user's camera. Use LOW for a
     * small tile or a weak link, HIGH for the spotlight. Only matters when the
     * sender publishes several layers (simulcast, i.e. [AppVideoMode.ADAPTIVE]).
     *
     * With adaptive stream on (ADAPTIVE mode, unless
     * [AppEngineOptions.adaptiveStream] is false) the layer follows the size of
     * the view showing the video and this call has no effect; it is logged
     * through the debug log. Turn adaptive stream off to choose layers by hand.
     */
    fun setRemoteVideoQuality(uid: String, quality: AppRemoteQuality) {
        val u = users[uid] ?: return
        val q = when (quality) { AppRemoteQuality.LOW -> VideoQuality.LOW; AppRemoteQuality.MEDIUM -> VideoQuality.MEDIUM; AppRemoteQuality.HIGH -> VideoQuality.HIGH }
        u.raw.videoTrackPublications.forEach { (pub, _) ->
            val rp = pub as? RemoteTrackPublication ?: return@forEach
            if (rp.isAutoManaged) debug("setRemoteVideoQuality uid=$uid ignored: adaptive stream picks the layer from the view size")
            else rp.setVideoQuality(q)
        }
    }

    /**
     * Stop receiving one user's video while keeping their audio: the manual
     * audio-only fallback for a weak network or a tile scrolled off screen.
     *
     * With adaptive stream on, the engine ignores a pause request, so the SDK
     * unsubscribes the video instead (and subscribes again on `true`, about a
     * second until the first frame). Views attached to the user pick the video
     * up again by themselves.
     */
    fun setRemoteVideoEnabled(uid: String, enabled: Boolean) {
        val u = users[uid] ?: return
        if (enabled) videoDisabled.remove(uid) else videoDisabled.add(uid)
        u.raw.videoTrackPublications.forEach { (pub, _) ->
            val rp = pub as? RemoteTrackPublication ?: return@forEach
            if (rp.isAutoManaged) {
                debug("setRemoteVideoEnabled uid=$uid enabled=$enabled via subscription (adaptive stream on)")
                rp.setSubscribed(enabled)
            } else {
                if (enabled && !rp.subscribed) rp.setSubscribed(true)
                rp.setEnabled(enabled)
            }
        }
    }

    // Users whose video the app turned off; the stall watchdog leaves them alone.
    private val videoDisabled = HashSet<String>()
    private val stallSince = HashMap<String, Long>()
    private val stallRecovery = StallRecovery()

    /**
     * Bring back one user's camera picture stuck at 0 fps while the sender
     * is sending. The stream is switched off and on again, which asks the
     * sender for a fresh key frame without renegotiating the connection; the
     * first frame is usually back within about a second. Only when that did
     * not help twice is the subscription dropped and taken again. Their
     * microphone is subscribed when [includeAudio] is true, or when it is
     * published but not being received.
     *
     * The stalled-video watchdog (`autoRecoverStalledVideo`, on by default)
     * already does this by itself, so an app rarely needs to call it. Calls
     * are safe to repeat: at most one recovery per user in 15 s and one at a
     * time for the room, and nothing happens while the server has paused the
     * video for a weak downlink (it resumes it itself). Does nothing for an
     * unknown uid. Views attached to the user keep working.
     */
    @JvmOverloads
    fun resubscribe(uid: String, includeAudio: Boolean = false) { recoverVideo(uid, includeAudio, "app") }

    private fun recoverVideo(uid: String, includeAudio: Boolean, from: String) {
        val u = users[uid] ?: return
        val video = u.raw.videoTrackPublications.mapNotNull { it.first as? RemoteTrackPublication }
        val audio = u.raw.audioTrackPublications.mapNotNull { it.first as? RemoteTrackPublication }
        // A microphone that is not subscribed is only added: nothing is removed, so it needs no limit.
        audio.filter { !it.subscribed }.forEach { it.setSubscribed(true) }
        if (video.isEmpty() || uid in videoDisabled || uid in fallbackHidden) return
        val paused = video.any { it.subscribed && it.track?.streamState == Track.StreamState.PAUSED }
        val canRefresh = video.all { it.subscribed && !it.isAutoManaged }
        val action = stallRecovery.next(uid, System.currentTimeMillis(), paused, canRefresh)
        if (action == StallRecovery.Action.NONE) {
            debug("video recovery uid=$uid skipped (from=$from serverPaused=$paused)")
            return
        }
        debug("video recovery uid=$uid ${action.name.lowercase()} (from=$from)")
        scope.launch {
            try {
                if (action == StallRecovery.Action.REFRESH) {
                    video.forEach { it.setEnabled(false) }
                    delay(300)
                    if (uid !in videoDisabled) video.forEach { it.setEnabled(true) }
                } else {
                    val tracks = if (includeAudio) video + audio else video
                    tracks.forEach { it.setSubscribed(false) }
                    delay(1_000)
                    if (uid !in fallbackHidden) tracks.forEach { it.setSubscribed(true) }
                }
            } catch (t: Throwable) {
                debug("error: video recovery ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                stallRecovery.finished()
                stallSince.remove(uid)
            }
        }
    }

    /**
     * Stall watchdog, run on each stats tick. A remote camera shown in a
     * visible view whose sender is publishing, received at 0 fps for more
     * than 4 s, is recovered (see [resubscribe]).
     */
    private fun watchStalls(remote: List<AppRemoteStats>) {
        if (!options.autoRecoverStalledVideo) return
        val now = System.currentTimeMillis()
        val shown = remoteViews.filter { it.isShown }.mapNotNull { it.boundUid }.toSet()
        for (u in users.values) {
            val uid = u.uid
            val pub = u.raw.videoTrackPublications.firstOrNull()?.first as? RemoteTrackPublication
            val live = pub != null && !pub.muted && uid in shown && uid !in videoDisabled && uid !in fallbackHidden
            val fps = remote.firstOrNull { it.uid == uid }?.videoFps ?: 0
            if (fps > 0) stallRecovery.recovered(uid)
            if (!live || fps > 0) { stallSince.remove(uid); continue }
            val since = stallSince.getOrPut(uid) { now }
            if (now - since <= 4_000) continue
            recoverVideo(uid, false, "watchdog ${(now - since) / 1000}s")
        }
    }

    /* ------------------------------------------------------------------ */
    /* Music                                                               */
    /* ------------------------------------------------------------------ */

    /**
     * Play a music file into the room. Everyone hears it mixed with your
     * microphone; you hear it on this device. Any audio format the phone can
     * decode (mp3, aac/m4a, ogg, wav, flac). `path` is a local file path.
     *
     * The music does not need your microphone: with the mic muted, the room
     * hears the song and not you (since 0.4.5). Only a publisher can play —
     * an audience member's call is ignored.
     *
     * @param loops how many times to play; 0 = forever.
     * @param startMs where in the file to begin.
     */
    @JvmOverloads
    fun playMusic(path: String, loops: Int = 1, startMs: Int = 0) {
        if (!micWanted) launchSafely {
            // Music rides on the capture track; bring it up silently.
            mixer.micMuted = true
            if (!room.localParticipant.isMicrophoneEnabled()) room.localParticipant.setMicrophoneEnabled(true)
        }
        mixer.play(path, loops, startMs)
    }
    fun pauseMusic() = mixer.pause()
    fun resumeMusic() = mixer.resume()
    fun stopMusic() { mixer.stop(); afterMusicEnded() }
    fun seekMusic(ms: Int) = mixer.seek(ms)
    /** Current position in milliseconds. */
    val musicPosition: Int get() = mixer.position
    /** Length of the file in milliseconds, once known. */
    val musicDuration: Int get() = mixer.duration
    val musicState: AppMusicState get() = mixer.currentState

    /**
     * Two independent volumes, 0..400 each: how loud the music is in your own
     * ear (playout) and how loud it goes to the room (publish). 100 = as
     * decoded. A host can crank playout without shouting into the audience.
     */
    fun setMusicVolume(playout: Int, publish: Int) {
        mixer.playoutVolume = playout.coerceIn(0, 400)
        mixer.publishVolume = publish.coerceIn(0, 400)
    }

    /* ------------------------------------------------------------------ */
    /* Messaging                                                           */
    /* ------------------------------------------------------------------ */

    /**
     * Send a message to everyone in the channel.
     *
     * An audience member can call this even though they cannot publish video —
     * which is what makes live comments on a broadcast work.
     *
     * Safe to call before the join completes: the message waits and goes out
     * the moment you are in (up to 50 queued). Nothing is stored server-side,
     * so a message reaches whoever is present when it is sent.
     */
    @JvmOverloads
    fun sendMessage(text: String? = null, data: Map<String, Any?>? = null, reliable: Boolean = true): AppMessage {
        require(text != null || data != null) { "sendMessage needs text or data" }
        val message = AppMessage(id = newMessageId(), text = text, data = data)
        val frame = JSONObject().apply {
            put("type", MESSAGE_TYPE)
            put("id", message.id)
            text?.let { put("text", it) }
            data?.let { put("data", JSONObject(it)) }
            put("sentAt", isoInstant(message.sentAt))
        }
        sendData(frame.toString().toByteArray(Charsets.UTF_8), reliable)
        return message
    }

    /**
     * Read stored chat for the channel you joined, newest first. Only messages
     * your server stored through the chat API are returned; [sendMessage] is not
     * stored. Uses the token you joined with, so no server of yours is involved.
     *
     * Call it after [joinChannel]. For the next older page pass the returned
     * `nextBefore`. Throws [AppException] if the plan has no stored chat
     * (code `CHAT_NOT_IN_PLAN`) or the request fails.
     */
    @JvmOverloads
    suspend fun loadHistory(limit: Int? = null, before: Date? = null): AppHistoryPage {
        val token = joinToken ?: throw IllegalStateException("Join a channel before loading its history")
        return withContext(Dispatchers.IO) {
            val query = buildList {
                limit?.let { add("limit=$it") }
                before?.let { add("before=" + java.net.URLEncoder.encode(isoInstant(it), "UTF-8")) }
            }.joinToString("&")
            val conn = java.net.URL("${DeviceTelemetry.API_BASE}/chat/history?$query").openConnection() as java.net.HttpURLConnection
            try {
                conn.connectTimeout = 10_000
                conn.readTimeout = 15_000
                conn.setRequestProperty("Authorization", "Bearer $token")
                val status = conn.responseCode
                val body = (if (status in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
                val json = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                if (status !in 200..299) {
                    throw AppException(
                        json.optString("code").ifEmpty { "HISTORY_FAILED" },
                        json.optString("error").ifEmpty { "Could not load history ($status)" },
                    )
                }
                val list = json.optJSONArray("messages")
                val messages = (0 until (list?.length() ?: 0)).map { i ->
                    val m = list!!.getJSONObject(i)
                    val payload = m.optJSONObject("data")
                    AppStoredMessage(
                        id = m.optString("id"),
                        sender = m.optString("sender"),
                        senderName = if (m.isNull("senderName")) null else m.optString("senderName"),
                        text = if (m.isNull("text")) null else m.optString("text"),
                        data = payload?.let { o -> o.keys().asSequence().associateWith { o.opt(it) } },
                        kind = m.optString("kind"),
                        deleted = m.optBoolean("deleted"),
                        createdAt = parseIsoInstant(m.optString("createdAt")) ?: Date(0),
                    )
                }
                AppHistoryPage(messages, if (json.isNull("nextBefore")) null else parseIsoInstant(json.optString("nextBefore")))
            } finally {
                conn.disconnect()
            }
        }
    }

    /**
     * Java-friendly [loadHistory]: the result (or the error) arrives on the main
     * thread. `limit` and `before` may be null. Since 0.6.5.
     */
    fun loadHistoryAsync(limit: Int?, before: Date?, callback: AppHistoryCallback) {
        scope.launch {
            val result = try { Result.success(loadHistory(limit, before)) } catch (t: Throwable) { Result.failure(t) }
            withContext(Dispatchers.Main) { callback.onResult(result.getOrNull(), result.exceptionOrNull()) }
        }
    }

    /** Broadcast raw bytes. Prefer sendMessage() unless you need your own format. Queued until joined. */
    @JvmOverloads
    fun sendData(data: ByteArray, reliable: Boolean = true) {
        if (!isJoined) {
            synchronized(pendingData) {
                if (pendingData.size >= 50) pendingData.removeFirst()
                pendingData.addLast(data to reliable)
            }
            return
        }
        launchSafely { publish(data, reliable) }
    }

    private suspend fun publish(data: ByteArray, reliable: Boolean) {
        room.localParticipant.publishData(
            data,
            if (reliable) com.applooma.rtc.transport.room.track.DataPublishReliability.RELIABLE
            else com.applooma.rtc.transport.room.track.DataPublishReliability.LOSSY,
        )
    }

    private fun flushPending() {
        val queued = synchronized(pendingData) { pendingData.toList().also { pendingData.clear() } }
        queued.forEach { (d, r) -> launchSafely { publish(d, r) } }
    }

    private fun launchSafely(block: suspend () -> Unit) {
        scope.launch {
            try { block() } catch (t: Throwable) {
                debug("error: ${t.javaClass.simpleName}: ${t.message}")
                if (!maybeRelayAfterPublisherFailure(t)) eventHandler?.onError(t)
            }
        }
    }

    private fun onMain(block: () -> Unit) { scope.launch { block() } }

    /* ------------------------------------------------------------------ */
    /* State                                                               */
    /* ------------------------------------------------------------------ */

    val localUid: String get() = room.localParticipant.identity?.value ?: ""
    val channelName: String get() = room.name ?: ""
    val remoteUsers: List<AppRemoteUser> get() = users.values.toList()

    /** Everyone watching without publishing. The live audience of a broadcast. */
    val audience: List<AppRemoteUser> get() = users.values.filter { !it.isPublisher }

    /** How many people are watching. */
    val audienceCount: Int get() = users.values.count { !it.isPublisher }

    /** Everyone on stage: the host and any co-hosts, excluding you. */
    val hosts: List<AppRemoteUser> get() = users.values.filter { it.isPublisher }

    /** Whether your own camera is publishing right now — what a self-view tile should key on. */
    val hasLocalVideo: Boolean get() = localVideoTrack != null

    /** Look a user up by uid. */
    fun getUser(uid: String): AppRemoteUser? = users[uid]

    // Internal: AppVideoView needs the room to initialise a renderer, and the
    // local camera track to draw a preview. Neither belongs in the public API.
    internal val raw: Room get() = room

    internal val localVideoTrack: VideoTrack?
        get() = room.localParticipant.videoTrackPublications.firstNotNullOfOrNull { it.second as? VideoTrack } ?: previewTrack

    private var previewTrack: com.applooma.rtc.transport.room.track.LocalVideoTrack? = null

    /**
     * Open the camera without joining: a "go live" screen shows the host with
     * beauty and filters before anything is published. Show it in an
     * [AppVideoView] attached to the local user. Joining, [enableCamera],
     * [leaveChannel] and [destroy] end the preview. Since 0.4.23.
     */
    fun startPreview() = launchSafely {
        if (previewTrack != null || !cameraAllowed()) return@launchSafely
        val t = room.localParticipant.createVideoTrack()
        t.startCapture()
        previewTrack = t
        notifyLocalVideoChanged()
    }

    /** Close the camera opened by [startPreview]. */
    fun stopPreview() = launchSafely { endPreview() }

    private fun endPreview() {
        val t = previewTrack ?: return
        previewTrack = null
        try { t.stopCapture() } catch (_: Throwable) {}
        try { t.dispose() } catch (_: Throwable) {}
        notifyLocalVideoChanged()
    }

    /** Whether the local camera faces the user (drives the default self-view mirror). */
    internal val localCameraIsFront: Boolean
        get() = (localVideoTrack as? com.applooma.rtc.transport.room.track.LocalVideoTrack)?.options?.position != com.applooma.rtc.transport.room.track.CameraPosition.BACK

    /** Prepares a renderer view to receive frames. Used by [AppVideoView]. */
    internal fun initRenderer(view: com.applooma.rtc.transport.renderer.TextureViewRenderer) { room.initVideoRenderer(view) }

    // Views waiting for a track that has not arrived yet (see AppVideoView.attach).
    internal val trackWaiters = LinkedHashSet<AppVideoView>()
    // Views showing the local camera; re-bound on every local track change.
    internal val localViews = LinkedHashSet<AppVideoView>()
    // Views showing a remote camera; re-bound when that user's track is replaced.
    internal val remoteViews = LinkedHashSet<AppVideoView>()
    private var lastLocalTrack: VideoTrack? = null
    private var lastLocalRtc: org.webrtc.VideoTrack? = null
    private var joinStartedAt = 0L
    @Volatile private var joinConnectedMs = -1L
    private val firstFrameSeen = HashSet<String>()
    private fun elapsedSinceJoin() = if (joinStartedAt == 0L) 0L else System.currentTimeMillis() - joinStartedAt

    /**
     * The local camera track was replaced (on/off, switch, config). Re-bind
     * every self-view and tell the app. Safe to call when nothing changed.
     */
    internal fun notifyLocalVideoChanged() {
        val now = localVideoTrack
        // A restart (resolution change) keeps the track object and swaps the
        // native track inside it, so compare both.
        val rtc = try { now?.rtcTrack } catch (_: Throwable) { null }
        val changed = now !== lastLocalTrack || rtc !== lastLocalRtc
        lastLocalTrack = now
        lastLocalRtc = rtc
        applyVideoProcessor()
        localViews.toList().forEach { it.refreshLocal(this) }
        trackWaiters.toList().forEach { it.localTrackArrived(this) }
        if (changed) onMain { eventHandler?.onLocalVideoChanged() }
    }

    /**
     * Microphone gain applied after echo cancellation, noise suppression and
     * AGC, with a soft limiter — so a distant voice gets louder without the
     * clipping a pre-processing gain causes. 100 = unity, 200 = twice as loud.
     * Prefer this over [setRecordingVolume], which sits before processing.
     */
    fun setMicGain(percent: Int) { micGain.gainPercent = percent.coerceIn(0, 400) }

    /**
     * Changes the voice everyone in the room hears from this device: BABY,
     * FEMALE, ROBOT and so on (see [AppVoiceChanger]); OFF restores the natural
     * voice. Works before or after joining, takes effect within 10 ms without
     * re-joining, and stays on through role changes. Adds about 16 ms of
     * delay while a pitch-changing preset is on. Since 0.5.0.
     */
    fun setVoiceChangerPreset(preset: AppVoiceChanger) { micGain.voicePreset = preset }
    val voiceChangerPreset: AppVoiceChanger get() = micGain.voicePreset

    /**
     * Places the voice in a room — KTV, CONCERT, STUDIO and so on (see
     * [AppAudioEffect]) — with a reverb everyone in the room hears. OFF removes
     * it. Combines with the voice changer and voice style. Works before or
     * after joining and takes effect within 10 ms. No added delay. Since 0.6.0.
     */
    fun setAudioEffectPreset(effect: AppAudioEffect) { micGain.roomPreset = effect }
    val audioEffectPreset: AppAudioEffect get() = micGain.roomPreset

    /**
     * Styles the voice — MAGNETIC, CLEAR, POP and so on, or AUTOTUNE (see
     * [AppVoiceStyle]). OFF removes it. Combines with the voice changer and
     * room acoustics. No added delay, except AUTOTUNE (about 27 ms). Since 0.6.0.
     */
    fun setVoiceStylePreset(style: AppVoiceStyle) { micGain.stylePreset = style }
    val voiceStylePreset: AppVoiceStyle get() = micGain.stylePreset

    /**
     * Lets the speaker hear their own voice, with the voice changer and every
     * other microphone effect applied, while they talk. Only plays while the
     * call is on headphones (wired or Bluetooth): on the loudspeaker it would
     * come back through the microphone as an echo, so it stays silent there and
     * starts by itself when headphones are connected. Only while this device is
     * sending its microphone. Since 0.5.0.
     */
    fun enableInEarMonitoring(enabled: Boolean) { earMonitor.enabled = enabled }
    val isInEarMonitoringEnabled: Boolean get() = earMonitor.enabled

    /** In-ear monitoring volume, 0..100 (100 = as sent). Since 0.5.0. */
    fun setInEarMonitoringVolume(volume: Int) { earMonitor.volume = volume.coerceIn(0, 100) / 100f }
    val micGainPercent: Int get() = micGain.gainPercent

    /**
     * How hard residual noise between words is pushed down (after the
     * suppressor). Takes effect immediately, mid-call. See [AppNoiseSuppressionLevel].
     */
    fun setNoiseSuppressionLevel(level: AppNoiseSuppressionLevel) { micGain.gateThresholdDbfs = level.thresholdDbfs; noiseLevel = level }
    val noiseSuppressionLevel: AppNoiseSuppressionLevel get() = noiseLevel
    private var noiseLevel = options.audio.noiseSuppressionLevel

    /**
     * Level the microphone is steered towards while someone talks, in dBFS
     * (-18 is a good broadcast target; 0 turns it off). Immediate, mid-call.
     */
    fun setAgcTargetLevel(dbfs: Int) { micGain.agcTargetDbfs = dbfs.coerceIn(-40, 0) }
    val agcTargetLevelDbfs: Int get() = micGain.agcTargetDbfs

    /** The codec this phone publishes with, after AUTO (or an unavailable choice) is resolved: "vp8", "h264" or "av1". */
    val publishedCodec: String get() = resolveCodec(options.video.codec)

    /** Fires onFirstRemoteVideoFrame once per remote user per join, then detaches. */
    private inner class FirstFrameSink(private val uid: String, private val track: VideoTrack, private val subscribedMs: Long = elapsedSinceJoin()) : org.webrtc.VideoSink {
        private val done = java.util.concurrent.atomic.AtomicBoolean(false)
        fun start() { try { track.addRenderer(this) } catch (_: Throwable) {} }
        override fun onFrame(frame: org.webrtc.VideoFrame) {
            if (!done.compareAndSet(false, true)) return
            val ms = elapsedSinceJoin()
            Thread { try { track.removeRenderer(this) } catch (_: Throwable) {} }.start()
            val timings = AppFirstFrameTimings(joinConnectedMs, subscribedMs, ms)
            debug("first frame uid=$uid connected=${timings.connectedMs}ms subscribed=${timings.videoSubscribedMs}ms frame=${timings.firstFrameMs}ms")
            onMain {
                eventHandler?.onFirstRemoteVideoFrame(uid, ms)
                eventHandler?.onFirstRemoteVideoFrameTimings(uid, timings)
                eventHandler?.onConnectionStage(AppConnectionStage.FIRST_REMOTE_VIDEO_FRAME, uid, ms)
            }
        }
    }

    private fun userFor(p: RemoteParticipant): AppRemoteUser = users.getOrPut(p.identity?.value ?: "") { AppRemoteUser(p) }

    /* ------------------------------------------------------------------ */
    /* Stats                                                               */
    /* ------------------------------------------------------------------ */

    private fun startStats() {
        statsJob?.cancel()
        statsJob = scope.launch {
            var prevOutLost = 0L; var prevOutSent = 0L; var prevInLost = 0L; var prevInRecv = 0L
            var prevBytesOut = 0L; var prevBytesIn = 0L; var prevAt = System.currentTimeMillis()
            while (isActive && isJoined) {
                delay(2000)
                applyPublishBitrates()
                try {
                    val reports = listOf(rtcStats(publisher = true), rtcStats(publisher = false))
                    var rttResponses = 0L
                    var rtt = -1; var outLost = 0L; var outSent = 0L; var inLost = 0L; var inRecv = 0L; var bytesOut = 0L; var bytesIn = 0L
                    reports.flatMap { it?.statsMap?.values ?: emptyList() }.forEach { s ->
                        val m = s.members
                        when (s.type) {
                            "candidate-pair" -> if (m["state"] == "succeeded" && m["currentRoundTripTime"] != null) {
                                rtt = ((m["currentRoundTripTime"] as Double) * 1000).toInt()
                                rttResponses += (m["responsesReceived"] as? Number)?.toLong() ?: 0
                            }
                            "outbound-rtp" -> { bytesOut += (m["bytesSent"] as? Number)?.toLong() ?: 0; outSent += (m["packetsSent"] as? Number)?.toLong() ?: 0 }
                            "remote-inbound-rtp" -> outLost += (m["packetsLost"] as? Number)?.toLong() ?: 0
                            "inbound-rtp" -> { bytesIn += (m["bytesReceived"] as? Number)?.toLong() ?: 0; inRecv += (m["packetsReceived"] as? Number)?.toLong() ?: 0; inLost += (m["packetsLost"] as? Number)?.toLong() ?: 0 }
                        }
                    }
                    val now = System.currentTimeMillis()
                    val secs = ((now - prevAt) / 1000.0).coerceAtLeast(0.5)
                    val dOutSent = (outSent - prevOutSent).coerceAtLeast(0); val dOutLost = (outLost - prevOutLost).coerceAtLeast(0)
                    val dInRecv = (inRecv - prevInRecv).coerceAtLeast(0); val dInLost = (inLost - prevInLost).coerceAtLeast(0)
                    val measured = AppStats(
                        rttMs = rtt,
                        uploadLoss = if (dOutSent + dOutLost > 0) dOutLost.toFloat() / (dOutSent + dOutLost) else 0f,
                        downloadLoss = if (dInRecv + dInLost > 0) dInLost.toFloat() / (dInRecv + dInLost) else 0f,
                        uploadBitrate = (((bytesOut - prevBytesOut).coerceAtLeast(0) * 8) / secs).toInt(),
                        downloadBitrate = (((bytesIn - prevBytesIn).coerceAtLeast(0) * 8) / secs).toInt(),
                        quality = AppNetworkQuality.UNKNOWN,
                    )
                    val voices = concealment.onSample(heardVoices(reports[1]))
                    val heard = ConcealmentMeter.typical(voices)
                    val serverQuality = qualityOf(room.localParticipant.connectionQuality)
                    // The fallbacks judge each direction by itself and keep using the server's label.
                    val stats = measured.copy(quality = HonestQuality.of(serverQuality, maxOf(measured.uploadLoss, measured.downloadLoss), rtt, heard, connectionState == AppConnectionState.RECONNECTING))
                    prevOutSent = outSent; prevOutLost = outLost; prevInRecv = inRecv; prevInLost = inLost; prevBytesOut = bytesOut; prevBytesIn = bytesIn; prevAt = now
                    eventHandler?.onStats(stats)
                    if (now - lastDiagStatsAt >= 10_000) {
                        lastDiagStatsAt = now
                        log("stats rtt=${stats.rttMs}ms up=${stats.uploadBitrate / 1000}kbps down=${stats.downloadBitrate / 1000}kbps lossUp=${(stats.uploadLoss * 100).toInt()}% lossDown=${(stats.downloadLoss * 100).toInt()}% quality=${stats.quality} server=$serverQuality voice=${voiceKbps()}kbps heardBroken=${heard?.let { (it * 100).toInt() } ?: -1}% remotes=${room.remoteParticipants.size}")
                    }
                    applyFallbacks(measured.copy(quality = serverQuality))
                    val rttFresh = rtt > 0 && rttResponses != lastRttResponses
                    if (rttFresh) { lastRtt = rtt; lastRttAt = now; lastRttResponses = rttResponses }
                    // A drowning link often misses a measurement; the last one still holds for a few seconds.
                    protectVoice(reports[0], voices, if (rtt <= 0 && now - lastRttAt < 8_000) lastRtt else rtt, rttFresh, measured.downloadLoss, serverQuality)
                    // What our own camera is sending: the top simulcast layer
                    // that carries frames, reported only when it changes.
                    if (localVideoTrack != null) reportLocalQuality(reports[0], secs) else { lastQuality = null; lastVideoBytes = 0L }
                    // Belt and braces for self-views: if the local track was swapped
                    // by a path that raised no event, the next tick re-binds it.
                    if (localVideoTrack !== lastLocalTrack || localVideoTrack?.rtcTrack !== lastLocalRtc) notifyLocalVideoChanged()
                    // Per-remote-user health — which picture is stuck, whose audio is dropping.
                    val remote = users.values.mapNotNull { u -> remoteStatsFor(u) }
                    if (remote.isNotEmpty()) eventHandler?.onRemoteStats(remote)
                    watchStalls(remote)
                    reportUndecodableVideo(remote)
                    watchLocalEncoder(reports[0])
                    if (localVideoTrack != null) manageVideoLoad(reports[0])
                } catch (_: Throwable) { /* stats are best effort */ }
            }
        }
    }

    private var lastQuality: AppVideoQualityInfo? = null
    private var lastAvailableOutKbps = -1
    private var lastVideoBytes = 0L

    private fun reportLocalQuality(report: org.webrtc.RTCStatsReport?, secs: Double) {
        val video = report?.statsMap?.values
            ?.filter { it.type == "outbound-rtp" && (it.members["kind"] ?: it.members["mediaType"]) == "video" }
            ?: return
        if (video.isEmpty()) return
        lastAvailableOutKbps = report.statsMap.values
            .filter { it.type == "candidate-pair" && (it.members["nominated"] as? Boolean) == true }
            .mapNotNull { (it.members["availableOutgoingBitrate"] as? Number)?.toInt() }
            .maxOrNull()?.div(1000) ?: -1
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastEstimateSavedAt > 10_000 && PublishBitrate.worthRemembering(lastAvailableOutKbps, video.isNotEmpty())) {
            lastEstimateSavedAt = nowMs
            PublishBitrate.remember(appContext, PublishBitrate.networkKind(appContext), lastAvailableOutKbps, nowMs)
        }
        val bytes = video.sumOf { (it.members["bytesSent"] as? Number)?.toLong() ?: 0L }
        val kbps = if (lastVideoBytes > 0) (((bytes - lastVideoBytes).coerceAtLeast(0) * 8) / secs / 1000).toInt() else 0
        lastVideoBytes = bytes
        val active = video.filter { ((it.members["framesPerSecond"] as? Number)?.toDouble() ?: 0.0) > 0 && ((it.members["frameHeight"] as? Number)?.toInt() ?: 0) > 0 }
        val top = active.maxByOrNull { (it.members["frameHeight"] as? Number)?.toInt() ?: 0 } ?: return
        val m = top.members
        val h = (m["frameHeight"] as? Number)?.toInt() ?: 0
        val configured = resolveVideo(videoConfig).height
        val layer = when (m["rid"] as? String) {
            "f" -> AppVideoLayer.HIGH
            "h" -> AppVideoLayer.MEDIUM
            "q" -> AppVideoLayer.LOW
            else -> if (h >= configured * 0.75) AppVideoLayer.HIGH else if (h >= configured * 0.4) AppVideoLayer.MEDIUM else AppVideoLayer.LOW
        }
        val q = AppVideoQualityInfo(
            width = (m["frameWidth"] as? Number)?.toInt() ?: 0,
            height = h,
            fps = ((m["framesPerSecond"] as? Number)?.toDouble() ?: 0.0).toInt(),
            bitrateKbps = kbps,
            layer = layer,
            reason = when (m["qualityLimitationReason"] as? String) { "bandwidth" -> AppVideoQualityReason.BANDWIDTH; "cpu" -> AppVideoQualityReason.CPU; else -> AppVideoQualityReason.NONE },
        )
        val prev = lastQuality
        lastQuality = q
        if (prev == null) return // the first sample is the baseline, not a change
        val same = prev.width == q.width && prev.height == q.height && prev.layer == q.layer && prev.reason == q.reason && kotlin.math.abs(prev.fps - q.fps) < 5
        if (!same) {
            log("video out ${q.width}x${q.height} ${q.fps}fps ${q.bitrateKbps}kbps layer=${q.layer} limit=${q.reason} uplinkEstimate=${lastAvailableOutKbps}kbps")
            eventHandler?.onVideoQualityChanged(q)
        }
    }

    /* Voice protection: adaptive microphone bitrate and voice before video (VoiceProtection.kt). */

    private val concealment = ConcealmentMeter()
    private var voiceControl = VoiceBitrateController(profileSettings.bitrate, profileSettings.profile == AppAudioProfile.MUSIC)
    /** Bitrate on the microphone's sender as last seen, for the log. */
    private var voiceApplied = 0
    private var micSent = 0L; private var micLost = 0L; private var micReports = -1L; private var micStatsId: String? = null
    private val heardGuard = VoiceGuard()
    private val sentGuard = VoiceGuard()
    private var minRttSeen = Int.MAX_VALUE
    private var lastRtt = -1
    private var lastRttAt = 0L
    private var lastRttResponses = -1L
    private var cameraSince = 0L
    /** The app chose a fallback itself for that direction; [AppEngineOptions.voiceFirst] stays out of it. */
    private var appChoseSubscribe = false
    private var appChosePublish = false

    private fun voiceKbps(): Int = (if (voiceApplied > 0) voiceApplied else profileSettings.bitrate) / 1000

    private fun resetVoiceProtection() {
        concealment.reset(); heardGuard.reset(); sentGuard.reset()
        voiceControl = VoiceBitrateController(profileSettings.bitrate, profileSettings.profile == AppAudioProfile.MUSIC)
        voiceApplied = 0; micSent = 0L; micLost = 0L; micReports = -1L; micStatsId = null; minRttSeen = Int.MAX_VALUE; lastRtt = -1; lastRttAt = 0L; lastRttResponses = -1L; cameraSince = 0L
    }

    private fun heardVoices(report: org.webrtc.RTCStatsReport?): Map<String, HeardVoice> {
        val out = HashMap<String, HeardVoice>()
        report?.statsMap?.values?.forEach { st ->
            val m = st.members
            if (st.type != "inbound-rtp" || (m["kind"] ?: m["mediaType"]) != "audio") return@forEach
            val total = (m["totalSamplesReceived"] as? Number)?.toLong() ?: return@forEach
            val silent = (m["silentConcealedSamples"] as? Number)?.toLong() ?: 0L
            val concealed = ((m["concealedSamples"] as? Number)?.toLong() ?: 0L) - silent
            out[st.id] = HeardVoice(total, concealed.coerceAtLeast(0), (m["packetsReceived"] as? Number)?.toLong() ?: 0L)
        }
        return out
    }

    private fun localMic(): com.applooma.rtc.transport.room.track.LocalAudioTrack? = room.localParticipant.audioTrackPublications.firstNotNullOfOrNull { (pub, t) ->
        (t as? com.applooma.rtc.transport.room.track.LocalAudioTrack)?.takeIf { pub.source == Track.Source.MICROPHONE }
    }

    /** Share of our voice packets lost since the last server report, or null when there is no new one. */
    private fun micLoss(report: org.webrtc.RTCStatsReport?): Float? {
        val stats = report?.statsMap?.values ?: return null
        fun audio(type: String) = stats.firstOrNull { it.type == type && (it.members["kind"] ?: it.members["mediaType"]) == "audio" }
        val out = audio("outbound-rtp") ?: return null
        val back = audio("remote-inbound-rtp") ?: return null
        val sent = (out.members["packetsSent"] as? Number)?.toLong() ?: return null
        val lost = (back.members["packetsLost"] as? Number)?.toLong() ?: return null
        val reports = (back.members["roundTripTimeMeasurements"] as? Number)?.toLong() ?: -1L
        val first = micStatsId != out.id
        val dSent = sent - micSent; val dLost = lost - micLost
        if (!first && ((reports >= 0 && reports == micReports) || dSent < 40)) return null
        micStatsId = out.id; micSent = sent; micLost = lost; micReports = reports
        return if (first) null else (dLost.coerceAtLeast(0).toFloat() / dSent).coerceIn(0f, 1f)
    }

    private fun protectVoice(publisher: org.webrtc.RTCStatsReport?, voices: List<Float>, rtt: Int, rttFresh: Boolean, downloadLoss: Float, server: AppNetworkQuality) {
        if (rtt > 0) minRttSeen = minOf(minRttSeen, rtt)
        val allowed = DeviceTelemetry.current.voiceProtection
        val now = System.currentTimeMillis()
        val loss = micLoss(publisher)
        val mic = localMic()
        if (mic != null && options.audio.adaptiveBitrate && allowed && MicCapture.prop("debug.applooma.abitrate") == null) {
            if (localVideoTrack == null) cameraSince = 0L else if (cameraSince == 0L) cameraSince = now
            // Every camera starts bandwidth-limited while the estimate ramps up; that says nothing about the link.
            val limited = if (cameraSince > 0 && now - cameraSince >= 20_000 && lastQuality?.reason == AppVideoQualityReason.BANDWIDTH) lastAvailableOutKbps.coerceAtLeast(0) else 0
            applyVoiceBitrate(mic, voiceControl.onSample(now, VoiceSample(loss, rtt, limited, rttFresh)), loss, rtt)
        }
        if (!options.voiceFirst || !allowed) return
        if (!appChoseSubscribe) {
            val queueing = rtt >= VoiceBitrateController.HIGH_RTT_MS && rtt >= minRttSeen.toLong() * 2
            val ownLinkPoor = queueing || server == AppNetworkQuality.POOR || server == AppNetworkQuality.LOST
            val typical = ConcealmentMeter.typical(voices)
            val watching = heardGuard.active || users.values.any { u -> u.uid !in videoDisabled && u.raw.videoTrackPublications.any { (it.first as? RemoteTrackPublication)?.subscribed == true } }
            val change = if (watching) heardGuard.onSample(now, ConcealmentMeter.ours(voices, ownLinkPoor, downloadLoss), !queueing && (typical ?: 0f) <= VoiceGuard.CLEAN) else null
            when (change) {
                true -> { log("voice first: voices breaking up (${((typical ?: 0f) * 100).toInt()}%), remote video off"); eventHandler?.onFallbackStateChanged(false, AppFallbackOption.AUDIO_ONLY) }
                false -> { restoreSubscribe(); log("voice first: remote video back"); eventHandler?.onFallbackStateChanged(false, subscribeState()) }
                null -> {}
            }
            if (heardGuard.active) applySubscribeFallback(AppFallbackOption.AUDIO_ONLY)
        }
        if (!appChosePublish && (localVideoTrack != null || sentGuard.active)) {
            when (sentGuard.onSample(now, (loss ?: 0f) >= VoiceGuard.BROKEN, loss != null && loss <= VoiceGuard.CLEAN)) {
                true -> { log("voice first: our voice is losing ${((loss ?: 0f) * 100).toInt()}%, camera bitrate lowered"); eventHandler?.onFallbackStateChanged(true, AppFallbackOption.VIDEO_LOW_QUALITY) }
                false -> { restorePublishBitrate(); log("voice first: camera bitrate back"); eventHandler?.onFallbackStateChanged(true, AppFallbackOption.NONE) }
                null -> {}
            }
            // Re-applied when the camera was republished meanwhile.
            if (sentGuard.active) lowerPublishBitrate()
        }
    }

    private fun applyVoiceBitrate(mic: com.applooma.rtc.transport.room.track.LocalAudioTrack, adaptive: Int, loss: Float?, rtt: Int) {
        var target = adaptive
        if (profileSettings.profile == AppAudioProfile.HD_VOICE) {
            val open = 1 + room.remoteParticipants.values.count { p -> p.audioTrackPublications.any { !it.first.muted } }
            var cap = VoiceBitrateController.roomCap(open)
            if (cap > 0 && mixer.currentState == AppMusicState.PLAYING) cap = maxOf(cap, 64_000)
            if (cap > 0) target = minOf(target, cap)
        }
        try {
            val sender = MicSender.of(mic, room) ?: return
            val params = sender.parameters
            if (params.encodings.isEmpty()) return
            // Read from the sender, not remembered: a reconnect publishes the same track on a new sender at full bitrate.
            val was = params.encodings.first().maxBitrateBps ?: profileSettings.bitrate
            voiceApplied = was
            if (target == was) return
            params.encodings.forEach { it.maxBitrateBps = target }
            val ok = sender.setParameters(params)
            log("voice bitrate ${was / 1000} -> ${target / 1000}kbps loss=${loss?.let { (it * 100).toInt() } ?: -1}% rtt=${rtt}ms ok=$ok")
            if (ok) voiceApplied = target
        } catch (t: Throwable) { log("voice bitrate failed: $t") }
    }

    private suspend fun trackStats(track: Track?): org.webrtc.RTCStatsReport? {
        if (track == null) return null
        return kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            try { track.getRTCStats { cont.resume(it) {} } } catch (_: Throwable) { cont.resume(null) {} }
        }
    }

    private suspend fun remoteStatsFor(u: AppRemoteUser): AppRemoteStats? {
        val video = u.raw.videoTrackPublications.firstNotNullOfOrNull { it.second }
        val audio = u.raw.audioTrackPublications.firstNotNullOfOrNull { it.second }
        if (video == null && audio == null) return null
        var fps = 0; var w = 0; var h = 0; var freezes = 0; var vLost = 0L; var aLost = 0L; var jitterMs = 0
        val videoReport = trackStats(video)
        videoReport?.statsMap?.values?.filter { it.type == "inbound-rtp" }?.forEach { s ->
            val m = s.members
            (m["codecId"] as? String)?.let { id -> (videoReport.statsMap[id]?.members?.get("mimeType") as? String)?.let { remoteCodec[u.uid] = it } }
            fps = (m["framesPerSecond"] as? Number)?.toInt() ?: fps
            w = (m["frameWidth"] as? Number)?.toInt() ?: w
            h = (m["frameHeight"] as? Number)?.toInt() ?: h
            freezes = (m["freezeCount"] as? Number)?.toInt() ?: freezes
            vLost = (m["packetsLost"] as? Number)?.toLong() ?: vLost
        }
        trackStats(audio)?.statsMap?.values?.filter { it.type == "inbound-rtp" }?.forEach { s ->
            val m = s.members
            aLost = (m["packetsLost"] as? Number)?.toLong() ?: aLost
            val jbDelay = (m["jitterBufferDelay"] as? Number)?.toDouble() ?: 0.0
            val jbEmitted = (m["jitterBufferEmittedCount"] as? Number)?.toDouble() ?: 0.0
            if (jbEmitted > 0) jitterMs = (jbDelay / jbEmitted * 1000).toInt()
        }
        return AppRemoteStats(uid = u.uid, videoFps = fps, videoWidth = w, videoHeight = h, videoFreezeCount = freezes, videoPacketsLost = vLost, audioPacketsLost = aLost, audioJitterMs = jitterMs)
    }

    private suspend fun rtcStats(publisher: Boolean): org.webrtc.RTCStatsReport? =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            try {
                if (publisher) room.getPublisherRTCStats { cont.resume(it) {} } else room.getSubscriberRTCStats { cont.resume(it) {} }
            } catch (_: Throwable) { cont.resume(null) {} }
        }

    private fun qualityOf(q: ConnectionQuality): AppNetworkQuality = when (q) {
        ConnectionQuality.EXCELLENT -> AppNetworkQuality.EXCELLENT
        ConnectionQuality.GOOD -> AppNetworkQuality.GOOD
        ConnectionQuality.POOR -> AppNetworkQuality.POOR
        ConnectionQuality.LOST -> AppNetworkQuality.LOST
        else -> AppNetworkQuality.UNKNOWN
    }

    /* ------------------------------------------------------------------ */
    /* Events                                                              */
    /* ------------------------------------------------------------------ */

    private fun subscribeEvents() {
        eventsJob?.cancel()
        eventsJob = scope.launch {
            var lastSpeakersAt = 0L
            room.events.collect { event ->
                when (event) {
                    is RoomEvent.ParticipantConnected -> {
                        val uid = event.participant.identity?.value ?: ""
                        val pending = if (pendingLeaves.containsKey(uid)) users[uid] else null
                        if (pending != null) resumeUser(pending, event.participant)
                        else { debug("user joined uid=$uid"); eventHandler?.onUserJoined(userFor(event.participant)) }
                        eventHandler?.onAudienceChanged(audience)
                    }
                    is RoomEvent.ParticipantDisconnected -> if (rosterFrozen) {
                        // While *we* are reconnecting the transport drops every remote
                        // participant and re-adds them on return. Nobody actually left;
                        // the diff in resyncAfterReconnect reports whoever really did.
                        debug("user disconnect during our reconnect held: uid=${event.participant.identity?.value}")
                    } else {
                        val uid = event.participant.identity?.value ?: ""
                        val u = users[uid]
                        if (u != null && u.p !== event.participant) debug("user disconnect for a stale participant object ignored uid=$uid")
                        if (u == null) debug("user disconnect for unknown uid=$uid")
                        if (u != null && u.p === event.participant) {
                            // Via reflection: the protobuf types are not on our compile classpath.
                            val name = try {
                                val info = event.participant.participantInfo
                                info?.javaClass?.getMethod("getDisconnectReason")?.invoke(info)?.toString()
                            } catch (_: Throwable) { null }
                            val reason = LeaveReasons.fromEngineName(name)
                            val grace = this@AppEngine.options.remoteLeaveGraceMs
                            if (grace > 0 && LeaveReasons.holdsForReturn(reason) && !pendingLeaves.containsKey(uid)) {
                                // Maybe a drop they come back from: hold the leave, tell the app the state.
                                debug("user dropped uid=$uid reason=$name; holding ${grace / 1000} s")
                                u.state = AppUserState.RECONNECTING
                                pendingLeaves[uid] = scope.launch { delay(grace); expireLeave(uid) }
                                eventHandler?.onUserStateChanged(u, AppUserState.RECONNECTING)
                            } else {
                                pendingLeaves.remove(uid)?.cancel()
                                users.remove(uid)
                                debug("user left uid=$uid reason=$name -> $reason")
                                deliverUserLeft(u, reason)
                            }
                        }
                        eventHandler?.onAudienceChanged(audience)
                    }
                    // A promotion or demotion rewrites the metadata; for the
                    // local participant that is a role change without rejoin,
                    // for a remote one it is onUserRoleChanged.
                    is RoomEvent.ParticipantMetadataChanged -> {
                        if (event.participant === room.localParticipant) handleRoleChange()
                        else (event.participant as? RemoteParticipant)?.let { p ->
                            val u = userFor(p)
                            val old = u.lastKnownRole
                            val now = u.role
                            if (old != now) { u.lastKnownRole = now; eventHandler?.onUserRoleChanged(u, old, now) }
                        }
                        eventHandler?.onAudienceChanged(audience)
                    }
                    is RoomEvent.ParticipantPermissionsChanged -> {
                        if (event.participant === room.localParticipant) handleRoleChange()
                    }
                    is RoomEvent.TrackSubscribed -> (event.participant as? RemoteParticipant)?.let { p ->
                        val u = userFor(p)
                        if (u.isMutedLocally) (event.track as? RemoteAudioTrack)?.setVolume(0.0)
                        else if (playbackVolume != 100) (event.track as? RemoteAudioTrack)?.setVolume(playbackVolume / 100.0)
                        eventHandler?.onTrackSubscribed(u)
                        if (event.track is VideoTrack) {
                            trackWaiters.toList().forEach { it.trackArrived(this@AppEngine, u) }
                            remoteViews.toList().forEach { it.remoteTrackChanged(this@AppEngine, u) }
                            // Time-to-first-frame, once per user per join.
                            if (firstFrameSeen.add(u.uid)) FirstFrameSink(u.uid, event.track as VideoTrack).start()
                        }
                    }
                    is RoomEvent.TrackPublished ->
                        if (event.participant === room.localParticipant) notifyLocalVideoChanged()
                        else (event.participant as? RemoteParticipant)?.let { p -> eventHandler?.onUserMediaChanged(userFor(p), p.isCameraEnabled(), p.isMicrophoneEnabled()) }
                    is RoomEvent.TrackUnsubscribed -> (event.participant as? RemoteParticipant)?.let { p ->
                        if (event.track is VideoTrack) users[p.identity?.value]?.let { u -> remoteViews.toList().forEach { it.remoteTrackChanged(this@AppEngine, u) } }
                    }
                    is RoomEvent.TrackUnpublished -> (event.participant as? RemoteParticipant)?.let { p -> eventHandler?.onUserMediaChanged(userFor(p), p.isCameraEnabled(), p.isMicrophoneEnabled()) }
                    is RoomEvent.TrackMuted -> (event.participant as? RemoteParticipant)?.let { p -> eventHandler?.onUserMediaChanged(userFor(p), p.isCameraEnabled(), p.isMicrophoneEnabled()) }
                    // Camera off→on keeps the publication and swaps the track underneath:
                    // the unmute is the moment self-views must re-bind.
                    is RoomEvent.TrackUnmuted ->
                        if (event.participant === room.localParticipant) notifyLocalVideoChanged()
                        else (event.participant as? RemoteParticipant)?.let { p -> eventHandler?.onUserMediaChanged(userFor(p), p.isCameraEnabled(), p.isMicrophoneEnabled()) }
                    is RoomEvent.LocalTrackSubscribed -> if (event.publication.track is VideoTrack) notifyLocalVideoChanged()
                    is RoomEvent.Reconnecting -> if (selfRejoining) debug("transport reconnecting during our own rejoin") else {
                        debug("reconnecting"); rosterFrozen = true; Diagnostics.reconnecting(); selfDuplicate.onReconnectActivity()
                        if (connectionState != AppConnectionState.RECONNECTING) lostAt = SystemClock.elapsedRealtime()
                        rememberSending()
                        setConnectionState(AppConnectionState.RECONNECTING, AppConnectionReason.NETWORK_LOST)
                        eventHandler?.onReconnecting()
                        watchReconnect()
                    }
                    is RoomEvent.Reconnected -> if (selfRejoining) debug("transport reconnected during our own rejoin") else {
                        debug("reconnected")
                        selfDuplicate.onReconnectActivity()
                        sending = null
                        rosterFrozen = false
                        resyncAfterReconnect()
                        setConnectionState(AppConnectionState.CONNECTED, AppConnectionReason.NETWORK_RESTORED)
                        eventHandler?.onReconnected()
                        eventHandler?.onUsersResynced(users.values.toList())
                    }
                    is RoomEvent.Disconnected -> if (proxyRetrying) {
                        // Our own teardown of the failed direct attempt before the
                        // cloud-proxy retry; the app must not see a disconnect.
                        debug("disconnect of the failed direct attempt ignored (retrying through the cloud proxy)")
                    } else if (selfRejoining) {
                        debug("disconnect during the silent rejoin ignored")
                    } else if (event.reason?.name == "DUPLICATE_IDENTITY" && isJoined && selfDuplicate.shouldRejoin()) {
                        rejoin("DUPLICATE_IDENTITY right after our own reconnect")
                    } else {
                        val reconnecting = connectionState == AppConnectionState.RECONNECTING
                        val mapped = ConnectionReasons.fromEngineName(event.reason?.name)
                        debug("disconnected reason=${event.reason?.name} error=${event.error}")
                        if (isJoined && RejoinPolicy.gaveUp(reconnecting, mapped) && timeToComeBack() > 0) {
                            rejoin("the reconnect gave up")
                        } else {
                            // A reconnect that gave up ends with no transport reason: it was the network.
                            val gaveUp = RejoinPolicy.gaveUp(reconnecting, mapped)
                            endedByItself(if (gaveUp) "NETWORK_LOST" else event.reason?.name, if (gaveUp) AppConnectionReason.NETWORK_LOST else mapped)
                        }
                    }
                    is RoomEvent.DataReceived -> if (CodecHealth.isInternalTopic(event.topic)) {
                        // SDK-internal traffic (codec recovery reports) never reaches the app.
                        onInternalData(event.topic, event.data, event.participant)
                    } else {
                        val from = (event.participant as? RemoteParticipant)?.let { userFor(it) }
                        // Each frame is either ours or the customer's, never both.
                        val frame = try { JSONObject(String(event.data, Charsets.UTF_8)) } catch (_: Exception) { null }
                        when (frame?.optString("type")) {
                            MESSAGE_TYPE -> eventHandler?.onMessage(parseMessage(frame, from))
                            // Gifts are sent by the AppLooma server (POST /v1/gifts/send),
                            // which arrives with no participant. A frame of this type from a
                            // participant is a forgery (anyone in the room may publish data)
                            // and is dropped.
                            GIFT_TYPE -> if (event.participant != null) {
                                debug("dropped a gift frame sent by a participant")
                            } else AppGiftEvent.tryParse(event.data)?.let { eventHandler?.onGiftReceived(it) }
                            else -> eventHandler?.onDataReceived(event.data, from)
                        }
                    }
                    is RoomEvent.ActiveSpeakersChanged -> {
                        eventHandler?.onActiveSpeakersChanged(event.speakers.mapNotNull { it.identity?.value })
                        val now = System.currentTimeMillis()
                        if (now - lastSpeakersAt >= 300) {
                            lastSpeakersAt = now
                            eventHandler?.onSpeakerLevels(event.speakers.mapNotNull { s -> s.identity?.value?.let { AppSpeaker(it, s.audioLevel.coerceIn(0f, 1f)) } })
                        }
                    }
                    is RoomEvent.ConnectionQualityChanged -> {
                        val id = event.participant.identity?.value
                        if (id != null && event.participant !== room.localParticipant) eventHandler?.onNetworkQuality(id, qualityOf(event.quality))
                    }
                    else -> {}
                }
            }
        }
    }

    private suspend fun handleRoleChange() {
        val role = currentRole
        val canPublish = room.localParticipant.permissions?.canPublish ?: (role != AppRole.AUDIENCE)
        // A seat change arrives as two separate events: the role (metadata) and
        // the publish permission. They can land in either order. Reacting to the
        // role alone published the microphone before the permission existed
        // ("no permission to publish"), and when the permission then arrived the
        // role had not changed, so the microphone was never published again and
        // the speaker could not be heard (seen in a customer voice room). Act on
        // the pair instead.
        if (role == lastRole && canPublish == lastCanPublish) return
        val roleChanged = role != lastRole
        lastRole = role
        lastCanPublish = canPublish
        if (role == AppRole.AUDIENCE || !canPublish) {
            // Sent back to the audience: nothing of ours may play, music included.
            mixer.stop(); mixer.micMuted = false; micWanted = false
            try { room.localParticipant.setMicrophoneEnabled(false); room.localParticipant.setCameraEnabled(false) } catch (_: Throwable) {}
        } else {
            micWanted = true; mixer.micMuted = false
            try { room.localParticipant.setMicrophoneEnabled(true) } catch (t: Throwable) { eventHandler?.onError(t) }
        }
        applyAudienceLatency(role == AppRole.AUDIENCE || !canPublish)
        debug("seat role=$role canPublish=$canPublish")
        if (roleChanged) eventHandler?.onRoleChanged(role)
    }

    /* ------------------------------------------------------------------ */
    /* Token renewal                                                       */
    /* ------------------------------------------------------------------ */

    private var tokenTimer: Job? = null

    private fun armTokenTimer(token: String) {
        tokenTimer?.cancel()
        val wait = TokenExpiry.warnDelayMs(token, System.currentTimeMillis()) ?: return
        tokenTimer = scope.launch {
            delay(wait)
            if (joinToken == token) {
                debug("join token expires in about ${TokenExpiry.WARN_BEFORE_MS / 1000} s")
                eventHandler?.onTokenWillExpire(token)
            }
        }
    }

    /**
     * Replace the join token after [AppEventHandler.onTokenWillExpire]. The
     * SDK uses it from now on for its own requests and for a later join, and
     * warns again 30 s before the new one expires. While you are connected
     * the media server keeps the live connection's credential fresh by
     * itself, so the call is not interrupted. Since 0.4.16.
     */
    fun renewToken(token: String) {
        if (token.isBlank()) return
        joinToken = token
        Diagnostics.updateToken(token)
        if (isJoined) armTokenTimer(token)
        debug("join token renewed")
    }

    /* ------------------------------------------------------------------ */
    /* Network fallback                                                    */
    /* ------------------------------------------------------------------ */

    private var subscribeFallback = AppFallbackOption.NONE
    private var publishFallback = AppFallbackOption.NONE
    private val downlinkPolicy = FallbackPolicy()
    private val uplinkPolicy = FallbackPolicy()
    /** Users whose video the subscribe fallback turned off (to turn back on). */
    private val fallbackHidden = HashSet<String>()
    /** The publish fallback muted the camera and will unmute it. */
    private var localFallbackMuted = false
    private var localFallbackBitrate: Pair<Int, Int>? = null
    private var localFallbackTrack: String? = null

    /**
     * What to give up on the video you receive when your downlink is poor for
     * about 4 s: VIDEO_LOW_QUALITY asks for every remote camera's low layer
     * (only where the sender publishes layers and adaptive stream is off),
     * AUDIO_ONLY stops receiving remote video. Everything comes back after
     * about 10 s of good network; video you turned off yourself stays off.
     * Reported by [AppEventHandler.onFallbackStateChanged] with isLocal false.
     * Default NONE; until you call this, [AppEngineOptions.voiceFirst] decides.
     * Since 0.4.16.
     */
    fun setRemoteSubscribeFallback(option: AppFallbackOption) {
        latencyFallback = false
        appChoseSubscribe = true
        if (heardGuard.active) {
            heardGuard.reset()
            restoreSubscribe()
            eventHandler?.onFallbackStateChanged(false, AppFallbackOption.NONE)
        }
        setSubscribeFallback(option)
    }

    private fun subscribeState() = if (downlinkPolicy.active) subscribeFallback else AppFallbackOption.NONE

    /** True while [AppAudienceLatency.STANDARD] (not the app) chose the subscribe fallback. */
    private var latencyFallback = false

    /**
     * [AppEngineOptions.audienceLatency] while the local user only watches.
     * The engine has no receive-side jitter-buffer control on Android, so
     * only STANDARD does something: prefer lower video layers under
     * congestion, unless the app set a fallback itself.
     */
    private fun applyAudienceLatency(isAudience: Boolean) {
        val want = isAudience && options.audienceLatency == AppAudienceLatency.STANDARD
        if (want && subscribeFallback == AppFallbackOption.NONE) {
            setSubscribeFallback(AppFallbackOption.VIDEO_LOW_QUALITY); latencyFallback = true
        } else if (!want && latencyFallback) {
            setSubscribeFallback(AppFallbackOption.NONE); latencyFallback = false
        }
    }

    private fun setSubscribeFallback(option: AppFallbackOption) {
        if (option == subscribeFallback) return
        if (downlinkPolicy.active) restoreSubscribe()
        downlinkPolicy.reset()
        subscribeFallback = option
    }

    /**
     * What to give up on the video you send when your uplink is poor for
     * about 4 s: VIDEO_LOW_QUALITY lowers the camera bitrate to 30 % (at
     * least 300 kbps), AUDIO_ONLY pauses the camera. Restored after about
     * 10 s of good network. Reported by [AppEventHandler.onFallbackStateChanged]
     * with isLocal true. Default NONE; until you call this,
     * [AppEngineOptions.voiceFirst] decides. Since 0.4.16.
     */
    fun setLocalPublishFallback(option: AppFallbackOption) {
        appChosePublish = true
        if (sentGuard.active) {
            sentGuard.reset()
            restorePublishBitrate()
            eventHandler?.onFallbackStateChanged(true, AppFallbackOption.NONE)
        }
        if (option == publishFallback) return
        if (uplinkPolicy.active) launchSafely { restorePublish() }
        uplinkPolicy.reset()
        publishFallback = option
    }

    private fun applyFallbacks(stats: AppStats) {
        val now = System.currentTimeMillis()
        if (subscribeFallback != AppFallbackOption.NONE) {
            when (downlinkPolicy.onSample(now, FallbackPolicy.isPoor(stats.quality, stats.downloadLoss), FallbackPolicy.isGood(stats.quality, stats.downloadLoss))) {
                true -> { debug("fallback subscribe -> $subscribeFallback"); eventHandler?.onFallbackStateChanged(false, subscribeFallback) }
                false -> { restoreSubscribe(); debug("fallback subscribe restored"); eventHandler?.onFallbackStateChanged(false, AppFallbackOption.NONE) }
                null -> {}
            }
            // Re-applied each tick so users who join during a fallback are covered too.
            if (downlinkPolicy.active) applySubscribeFallback(subscribeFallback)
        }
        if (publishFallback != AppFallbackOption.NONE) {
            when (uplinkPolicy.onSample(now, FallbackPolicy.isPoor(stats.quality, stats.uploadLoss), FallbackPolicy.isGood(stats.quality, stats.uploadLoss))) {
                true -> launchSafely { applyPublishFallback(); debug("fallback publish -> $publishFallback"); eventHandler?.onFallbackStateChanged(true, publishFallback) }
                false -> launchSafely { restorePublish(); debug("fallback publish restored"); eventHandler?.onFallbackStateChanged(true, AppFallbackOption.NONE) }
                null -> {}
            }
        }
    }

    private fun applySubscribeFallback(option: AppFallbackOption) {
        users.values.forEach { u ->
            if (u.uid in videoDisabled) return@forEach
            u.raw.videoTrackPublications.forEach { (pub, _) ->
                val rp = pub as? RemoteTrackPublication ?: return@forEach
                when (option) {
                    AppFallbackOption.AUDIO_ONLY -> if (rp.subscribed) { rp.setSubscribed(false); fallbackHidden.add(u.uid) }
                    AppFallbackOption.VIDEO_LOW_QUALITY -> if (!rp.isAutoManaged) rp.setVideoQuality(VideoQuality.LOW)
                    AppFallbackOption.NONE -> {}
                }
            }
        }
    }

    private fun restoreSubscribe() {
        users.values.forEach { u ->
            if (u.uid in videoDisabled) return@forEach
            u.raw.videoTrackPublications.forEach { (pub, _) ->
                val rp = pub as? RemoteTrackPublication ?: return@forEach
                if (u.uid in fallbackHidden && !rp.subscribed) rp.setSubscribed(true)
                if (subscribeFallback == AppFallbackOption.VIDEO_LOW_QUALITY && !rp.isAutoManaged) rp.setVideoQuality(VideoQuality.HIGH)
            }
        }
        fallbackHidden.clear()
    }

    private suspend fun applyPublishFallback() {
        val track = localVideoTrack as? com.applooma.rtc.transport.room.track.LocalVideoTrack ?: return
        when (publishFallback) {
            AppFallbackOption.AUDIO_ONLY -> {
                if (room.localParticipant.isCameraEnabled()) { room.localParticipant.setCameraEnabled(false); localFallbackMuted = true; notifyLocalVideoChanged() }
            }
            AppFallbackOption.VIDEO_LOW_QUALITY -> lowerPublishBitrate()
            AppFallbackOption.NONE -> {}
        }
    }

    private suspend fun restorePublish() {
        if (localFallbackMuted && isJoined) { localFallbackMuted = false; room.localParticipant.setCameraEnabled(true); notifyLocalVideoChanged() }
        localFallbackMuted = false
        restorePublishBitrate()
    }

    /** The camera down to 30 % of its bitrate (at least 300 kbps), once per published track. */
    private fun lowerPublishBitrate() {
        val track = localVideoTrack as? com.applooma.rtc.transport.room.track.LocalVideoTrack ?: return
        val id = try { track.rtcTrack.id() } catch (_: Throwable) { return }
        if (stillLowered(track)) return
        val v = resolveVideo(videoConfig)
        val low = maxOf(300_000, v.maxBitrate * 3 / 10)
        if (low < v.maxBitrate && applyEncoderParams(track, v.maxBitrate, low, v.degradation)) { localFallbackBitrate = v.maxBitrate to low; localFallbackTrack = id }
    }

    /** False once the camera is on a new track or sender (republish, reconnect), which starts at full bitrate. */
    private fun stillLowered(track: com.applooma.rtc.transport.room.track.LocalVideoTrack): Boolean {
        val low = localFallbackBitrate?.second ?: return false
        return try {
            val top = TrackAccess.sender(track, room)?.parameters?.encodings?.maxOfOrNull { it.maxBitrateBps ?: Int.MAX_VALUE } ?: return false
            track.rtcTrack.id() == localFallbackTrack && top <= low.toLong() * 11 / 10
        } catch (_: Throwable) { false }
    }

    /** Undoes [lowerPublishBitrate], unless the camera was republished since (a new track starts at full bitrate). */
    private fun restorePublishBitrate() {
        val track = localVideoTrack as? com.applooma.rtc.transport.room.track.LocalVideoTrack
        val same = track != null && stillLowered(track)
        localFallbackBitrate?.let { (full, low) -> if (track != null && same) applyEncoderParams(track, low, full, resolveVideo(videoConfig).degradation) }
        localFallbackBitrate = null; localFallbackTrack = null
    }

    private fun resetFallbacks() {
        downlinkPolicy.reset(); uplinkPolicy.reset()
        fallbackHidden.clear(); localFallbackMuted = false; localFallbackBitrate = null; localFallbackTrack = null
        resetVoiceProtection()
    }

    /* ------------------------------------------------------------------ */
    /* Pre-call network test                                               */
    /* ------------------------------------------------------------------ */

    private var networkTestJob: Job? = null

    /**
     * Test the network before a call: opens a short, separate connection with
     * [token] (mint it for a throwaway test channel, e.g. "nettest-<uid>";
     * nothing is published), samples connection quality, round-trip time,
     * jitter and loss for about 5 s, leaves, and calls [callback] once on the
     * main thread. Gives up after 10 s with [AppNetworkTestResult.error] set.
     * Does not touch the channel you are in. Loss and jitter are measured on
     * the control traffic only, so they read 0 on a clean line; quality is
     * the media server's estimate. Since 0.4.16.
     */
    fun startNetworkTest(serverUrl: String, token: String, callback: (AppNetworkTestResult) -> Unit) {
        networkTestJob?.cancel()
        networkTestJob = scope.launch {
            val probe = try {
                Transport.create(appContext, options = RoomOptions(adaptiveStream = false), overrides = TransportOverrides(audioOptions = AudioOptions(audioHandler = com.applooma.rtc.transport.audio.NoAudioHandler())))
            } catch (t: Throwable) { callback(failedTest("could not start: ${t.message}")); return@launch }
            var delivered = false
            try {
                val result = kotlinx.coroutines.withTimeoutOrNull(10_000) {
                    probe.connect(serverUrl, token, ConnectOptions(autoSubscribe = false))
                    var rtt = -1; var jitter = -1
                    var outSent = 0L; var outLost = 0L; var inRecv = 0L; var inLost = 0L
                    val qualities = ArrayList<AppNetworkQuality>()
                    repeat(5) {
                        delay(1000)
                        qualities += qualityOf(probe.localParticipant.connectionQuality)
                        for (publisher in listOf(true, false)) {
                            val report = kotlinx.coroutines.suspendCancellableCoroutine<org.webrtc.RTCStatsReport?> { cont ->
                                try {
                                    if (publisher) probe.getPublisherRTCStats { cont.resume(it) {} } else probe.getSubscriberRTCStats { cont.resume(it) {} }
                                } catch (_: Throwable) { cont.resume(null) {} }
                            }
                            report?.statsMap?.values?.forEach { st ->
                                val m = st.members
                                when (st.type) {
                                    "candidate-pair" -> if (m["state"] == "succeeded") (m["currentRoundTripTime"] as? Double)?.let { rtt = (it * 1000).toInt() }
                                    "outbound-rtp" -> outSent = (m["packetsSent"] as? Number)?.toLong() ?: outSent
                                    "remote-inbound-rtp" -> outLost = (m["packetsLost"] as? Number)?.toLong() ?: outLost
                                    "inbound-rtp" -> {
                                        inRecv = (m["packetsReceived"] as? Number)?.toLong() ?: inRecv
                                        inLost = (m["packetsLost"] as? Number)?.toLong() ?: inLost
                                        (m["jitter"] as? Double)?.let { jitter = (it * 1000).toInt() }
                                    }
                                }
                            }
                        }
                    }
                    val known = qualities.filter { it != AppNetworkQuality.UNKNOWN }
                    // The worst reading of the window, so a spike is not hidden.
                    val quality = known.maxByOrNull { it.ordinal } ?: AppNetworkQuality.UNKNOWN
                    val upLoss = if (outSent + outLost > 0) outLost.toFloat() / (outSent + outLost) else 0f
                    val downLoss = if (inRecv + inLost > 0) inLost.toFloat() / (inRecv + inLost) else 0f
                    AppNetworkTestResult(
                        uplinkQuality = if (upLoss > FallbackPolicy.POOR_LOSS && quality.ordinal < AppNetworkQuality.POOR.ordinal) AppNetworkQuality.POOR else quality,
                        downlinkQuality = if (downLoss > FallbackPolicy.POOR_LOSS && quality.ordinal < AppNetworkQuality.POOR.ordinal) AppNetworkQuality.POOR else quality,
                        rttMs = rtt, jitterMs = jitter, uplinkLoss = upLoss, downlinkLoss = downLoss,
                    )
                }
                delivered = true
                callback(result ?: failedTest("timed out"))
            } catch (t: kotlinx.coroutines.CancellationException) {
                throw t
            } catch (t: Throwable) {
                delivered = true
                callback(failedTest(t.message ?: "network test failed"))
            } finally {
                try { probe.disconnect() } catch (_: Throwable) {}
                try { probe.release() } catch (_: Throwable) {}
                if (!delivered) debug("network test stopped")
            }
        }
    }

    /** Stop a running [startNetworkTest]; its callback is not called. Since 0.4.16. */
    fun stopNetworkTest() { networkTestJob?.cancel(); networkTestJob = null }

    private fun failedTest(error: String) = AppNetworkTestResult(AppNetworkQuality.UNKNOWN, AppNetworkQuality.UNKNOWN, -1, -1, 0f, 0f, error)

    /**
     * Upload this device's recent SDK log lines to AppLooma support now (or
     * with the next join when not in a channel), for example from a "report a
     * problem" button. [reason] is a short label you choose ("user_report").
     * Only SDK-produced lines are sent, scrubbed of names, metadata, tokens
     * and URL parameters; never audio, video or messages. Does nothing when
     * [AppEngineOptions.remoteDiagnostics] is false. Since 0.4.16.
     */
    fun uploadDiagnostics(reason: String) {
        try { Diagnostics.requestUpload(reason) } catch (_: Throwable) {}
    }

    /** Release all resources. */
    fun destroy() {
        destroyed = true
        liveEngine.compareAndSet(this, null)
        stopNetworkTest()
        leaveChannel()
        SharedAudio.unlisten(this)
        keepAlive.release()
        earMonitor.release()
        AppLoomaVideoEncoderFactory.removeFailureListener(encoderFailureListener)
        scope.launch { room.release() }
    }
}

/**
 * Post-processing microphone chain, run after WebRTC's AEC/NS/AGC on the
 * capture path: residual-noise gate → target-level AGC → gain → soft limiter.
 *
 * Everything here works on what the suppressor left behind, so pushing the
 * gate or the gain does not also lift what was about to be removed, and the
 * limiter keeps loud moments from clipping (the pre-processing recording gain
 * had no such guard). One buffer is 10 ms; the smoothing constants are per
 * buffer.
 */
internal class MicProcessor(
    @Volatile var gainPercent: Int,
    @Volatile var gateThresholdDbfs: Float,
    /** 0 = off. */
    @Volatile var agcTargetDbfs: Int,
    /** Fixed gain from the audio profile, on top of [gainPercent]. */
    @Volatile var fixedGain: Float = 1f,
    /** Peak ceiling of the soft limiter (linear); 1 = full scale. */
    @Volatile var ceiling: Float = 1f,
) : AudioProcessorInterface {
    private var gateGain = 1f
    private var agcGain = 1f
    /** True once a sample above ±2 proves the buffer is in 16-bit float range. */
    @Volatile private var s16Scale = false
    /** Clear Voice ([AppNoiseSuppression.CLEAR]): spectral suppression before the gate. */
    @Volatile var clearVoice = false
    private val denoiser = ClearVoiceDenoiser()

    /** Voice changer preset (see VoiceChanger); applied after noise handling, before gain. */
    @Volatile var voicePreset: AppVoiceChanger = AppVoiceChanger.OFF
    /** Voice style and room acoustics, run by the same VoiceChanger after the changer. */
    @Volatile var stylePreset: AppVoiceStyle = AppVoiceStyle.OFF
    @Volatile var roomPreset: AppAudioEffect = AppAudioEffect.OFF
    /** In-ear monitoring sink, fed with the final processed microphone. */
    @Volatile var ear: EarMonitor? = null
    @Volatile private var rate = 48_000
    private var voice: VoiceChanger? = null
    private var scratch = FloatArray(960)

    override fun isEnabled(): Boolean = voicePreset != AppVoiceChanger.OFF || stylePreset != AppVoiceStyle.OFF || roomPreset != AppAudioEffect.OFF || voice?.active == true || ear?.enabled == true || CaptureProbes.sent.active || AudioDump.enabled || clearVoice || gainPercent != 100 || fixedGain != 1f || ceiling < 1f || gateThresholdDbfs > Float.NEGATIVE_INFINITY || agcTargetDbfs != 0
    override fun getName(): String = "applooma-mic"
    override fun initializeAudioProcessing(sampleRateHz: Int, numChannels: Int) { gateGain = 1f; agcGain = 1f; if (sampleRateHz > 0) rate = sampleRateHz }
    override fun resetAudioProcessing(newRate: Int) { gateGain = 1f; agcGain = 1f; if (newRate > 0) rate = newRate }

    override fun processAudio(numBands: Int, numFrames: Int, buffer: java.nio.ByteBuffer) {
        // Never let an exception escape into the native audio thread: the
        // engine aborts the whole process on it (seen on realme/vivo, Android 16).
        try { process(numBands, numFrames, buffer) } catch (_: Throwable) {}
    }

    private fun process(numBands: Int, numFrames: Int, buffer: java.nio.ByteBuffer) {
        val fb = buffer.order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
        // Real devices report numBands = 3 for the 48 kHz band split while the
        // buffer holds only the full-band samples (480 floats per 10 ms), so the
        // product overshoots the buffer; the buffer's own limit is the truth.
        val n = minOf(numBands * numFrames, fb.limit())
        if (n <= 0) return
        if (clearVoice) denoiser.process(fb, n) else denoiser.reset()
        if (CaptureProbes.sent.active) CaptureProbes.sent.feedFloat(fb, minOf(n, numFrames), numFrames * 100)
        if (AudioDump.enabled) AudioDump.sent(fb, minOf(n, numFrames), numFrames * 100)

        // The engine hands this stage audio as floats in 16-bit range
        // (±32768), not ±1. Treating it as ±1 made every gain other than
        // unity (setMicGain, AGC target) squash the voice to ±1 in the limiter,
        // i.e. silence (reported by a customer: host inaudible with
        // setMicGain(200)). Detect the scale once from the signal and work in
        // ±1 internally; the gate and AGC levels are then true dBFS.
        var peak = 0f
        var sum = 0.0
        for (i in 0 until n) { val v = fb.get(i); val a = kotlin.math.abs(v); if (a > peak) peak = a; sum += (v * v).toDouble() }
        if (!s16Scale && peak > 2f) s16Scale = true
        val scale = if (s16Scale) S16 else 1f
        val levelDb = (20.0 * kotlin.math.log10(kotlin.math.sqrt(sum / n) / scale + 1e-9)).toFloat()
        val speaking = levelDb >= gateThresholdDbfs

        // Gate: opens fast so the first syllable is not lost, closes slowly so
        // a pause mid-sentence does not pump.
        val gateTarget = if (speaking) 1f else GATE_FLOOR
        gateGain += (gateTarget - gateGain) * (if (gateTarget > gateGain) 0.5f else 0.05f)

        // AGC: only steers while someone is talking — silence is never lifted.
        if (agcTargetDbfs != 0 && speaking) {
            val wanted = Math.pow(10.0, ((agcTargetDbfs - levelDb) / 20.0).toDouble()).toFloat().coerceIn(AGC_MIN, AGC_MAX)
            agcGain += (wanted - agcGain) * (if (wanted < agcGain) 0.3f else 0.02f)
        } else if (agcTargetDbfs == 0) agcGain = 1f

        // Voice changer: on the cleaned-up voice, before gain and the limiter
        // (which then also catches any peaks the effect adds).
        var v = voice
        if (v == null || v.rate != rate) { v = VoiceChanger(rate); voice = v }
        v.set(voicePreset)
        v.setStyle(stylePreset)
        v.setRoom(roomPreset)
        if (v.busy) {
            if (scratch.size < n) scratch = FloatArray(n)
            for (i in 0 until n) scratch[i] = fb.get(i) / scale
            v.process(scratch, n)
            for (i in 0 until n) fb.put(i, scratch[i] * scale)
        }

        val g = gateGain * agcGain * (gainPercent / 100f) * fixedGain
        if (g == 1f && ceiling >= 1f) { feedEar(fb, n, scale); return }
        val top = ceiling.coerceIn(0.1f, 1f)
        val knee = KNEE * top
        for (i in 0 until n) {
            var y = fb.get(i) / scale * g
            // Soft knee above 0.8 x ceiling, never above the ceiling (±1 by default, -3 dBFS in HD_VOICE): loud peaks compress instead of clip.
            val a = kotlin.math.abs(y)
            if (a > knee) {
                val over = a - knee
                val limited = knee + (top - knee) * (1f - kotlin.math.exp(-over / (top - knee)))
                y = if (y < 0) -limited else limited
            }
            fb.put(i, y * scale)
        }
        feedEar(fb, n, scale)
    }

    /** Hands the final microphone, exactly as it is sent, to in-ear monitoring. */
    private fun feedEar(fb: java.nio.FloatBuffer, n: Int, scale: Float) {
        val e = ear ?: return
        if (!e.enabled) return
        if (scratch.size < n) scratch = FloatArray(n)
        for (i in 0 until n) scratch[i] = fb.get(i) / scale
        e.feed(scratch, n, rate)
    }

    private companion object {
        const val KNEE = 0.8f
        const val S16 = 32768f
        /** -20 dB: noise is eased down, not muted, so the room never sounds "dead". */
        const val GATE_FLOOR = 0.1f
        const val AGC_MIN = 0.25f  // -12 dB
        const val AGC_MAX = 8f     // +18 dB
    }
}
