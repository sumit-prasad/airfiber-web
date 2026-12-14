package com.airfiber.dialer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object CallBus {
    @Volatile var phase: String = "idle"
    @Volatile var message: String = ""
    @Volatile var party: String = ""
    @Volatile var lineState: String = ""
    @Volatile var callId: String? = null
    @Volatile var connectedAt: Long = 0
    @Volatile var speakerOn: Boolean = false
    @Volatile var muted: Boolean = false
    @Volatile var held: Boolean = false

    var listener: (() -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())

    fun publish(nextPhase: String, nextMessage: String) {
        phase = nextPhase
        message = nextMessage
        val current = listener
        main.post { current?.invoke() }
    }

    fun refresh() {
        val current = listener
        main.post { current?.invoke() }
    }
}

class CallService : Service() {
    private var work = Executors.newCachedThreadPool()
    private var client: PhoneClient? = null
    private var audio: CallAudio? = null
    private var callId: String? = null
    private val closed = AtomicBoolean(false)
    private val dialing = AtomicBoolean(false)
    @Volatile private var commandStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HANGUP -> tasks().execute { finishCall("Call ended") }
            ACTION_SPEAKER -> {
                CallBus.speakerOn = !CallBus.speakerOn
                audio?.setSpeaker(CallBus.speakerOn)
                CallBus.refresh()
                updateNotification(callNotice())
            }
            ACTION_HOLD -> {
                if (CallBus.phase != "setup" && CallBus.phase != "live") return START_NOT_STICKY
                CallBus.held = !CallBus.held
                audio?.setHeld(CallBus.held)
                CallBus.refresh()
                updateNotification(callNotice())
            }
            ACTION_MUTE -> {
                CallBus.muted = !CallBus.muted
                audio?.setMuted(CallBus.muted)
                CallBus.refresh()
            }
            ACTION_DIAL, ACTION_ANSWER -> {
                // The activity marks the call as setup before this runs. Android kills the process
                // if this start returns without startForeground, so that promotion happens first.
                val alreadyDialing = !dialing.compareAndSet(false, true)
                showOngoing(
                    if (alreadyDialing) {
                        CallBus.message.ifBlank { getString(R.string.call_in_progress) }
                    } else {
                        getString(R.string.connecting_audio)
                    },
                )
                if (alreadyDialing) return START_NOT_STICKY
                commandStartId = startId
                val hosts = PhoneClient.splitHosts(intent.getStringExtra(EXTRA_HOST).orEmpty())
                val token = intent.getStringExtra(EXTRA_TOKEN).orEmpty()
                val number = intent.getStringExtra(EXTRA_NUMBER)
                val incomingId = intent.getStringExtra(EXTRA_CALL_ID)
                closed.set(false)
                CallBus.speakerOn = false
                CallBus.muted = false
                CallBus.held = false
                CallBus.connectedAt = 0
                CallBus.lineState = "calling"
                CallBus.publish("setup", "Calling")
                tasks().execute {
                    try {
                        val phone = PhoneClient(hosts, token)
                        client = phone
                        val status = if (intent.action == ACTION_DIAL) {
                            phone.dial(number.orEmpty())
                        } else {
                            phone.answer(incomingId.orEmpty())
                        }
                        if (closed.get()) {
                            phone.close()
                            return@execute
                        }
                        val id = status.callId ?: throw PhoneException("The call ended before audio was connected.")
                        callId = id
                        CallBus.callId = id
                        CallBus.lineState = status.state
                        if (CallBus.party.isBlank()) CallBus.party = PhoneClient.displayRemote(status.remote)
                        CallBus.refresh()
                        if (closed.get()) {
                            phone.close()
                            return@execute
                        }
                        watchCall(phone, id)
                        val callAudio = CallAudio(this, phone)
                        audio = callAudio
                        if (closed.get()) {
                            callAudio.stop()
                            audio = null
                            return@execute
                        }
                        callAudio.start(id)
                        if (closed.get()) {
                            callAudio.stop()
                            audio = null
                            return@execute
                        }
                        CallBus.publish("live", "")
                        updateNotification(callNotice())
                    } catch (error: Exception) {
                        if (closed.get() || error.message == "Call ended") return@execute
                        Log.e(TAG, "Call failed", error)
                        abandon(error.message ?: "Call failed")
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun tasks(): java.util.concurrent.ExecutorService {
        val current = work
        if (!current.isShutdown) return current
        return Executors.newCachedThreadPool().also { work = it }
    }

    override fun onDestroy() {
        if (!closed.get()) {
            try {
                work.execute { finishCall("Call ended") }
            } catch (_: Exception) {
                finishCall("Call ended")
            }
        }
        super.onDestroy()
    }

    private fun watchCall(phone: PhoneClient, id: String) {
        tasks().execute {
            while (!closed.get()) {
                try {
                    val status = phone.status()
                    if (closed.get()) return@execute
                    val stillThisCall = status.callId == id && status.state != "idle"
                    if (stillThisCall) {
                        CallBus.lineState = status.state
                        if (status.state == "active" && CallBus.connectedAt == 0L) {
                            CallBus.connectedAt = SystemClock.elapsedRealtime()
                        }
                        val party = PhoneClient.displayRemote(status.remote)
                        if (CallBus.party.isBlank() && party != "Unknown caller") CallBus.party = party
                        if (CallBus.phase == "setup" || CallBus.phase == "live") CallBus.refresh()
                        updateNotification(callNotice())
                    } else {
                        finishCall(PhoneClient.endedText(status.reason))
                        return@execute
                    }
                } catch (_: Exception) {
                    if (closed.get()) return@execute
                }
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    return@execute
                }
            }
        }
    }

    private fun finishCall(endMessage: String) {
        if (!closed.compareAndSet(false, true)) return
        val phone = client
        val id = callId
        audio?.stop()
        audio = null
        client = null
        callId = null
        CallBus.callId = null
        CallBus.lineState = "idle"
        CallBus.connectedAt = 0
        CallBus.muted = false
        CallBus.speakerOn = false
        CallBus.held = false
        CallBus.publish("ended", endMessage)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (phone != null && id != null) {
            try {
                phone.hangup(id)
            } catch (_: Exception) {
                /* The host may already have ended the call. */
            }
        }
        phone?.close()
        val stopId = commandStartId
        dialing.set(false)
        stopSelf(stopId)
    }

    private fun abandon(text: String) {
        if (!closed.compareAndSet(false, true)) return
        val phone = client
        val id = callId
        audio?.stop()
        audio = null
        if (phone != null && id != null) {
            try {
                phone.hangup(id)
            } catch (_: Exception) {
            }
        }
        phone?.close()
        client = null
        callId = null
        CallBus.callId = null
        CallBus.lineState = "idle"
        CallBus.connectedAt = 0
        CallBus.muted = false
        CallBus.speakerOn = false
        CallBus.held = false
        CallBus.publish("error", text)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        val stopId = commandStartId
        dialing.set(false)
        stopSelf(stopId)
    }

    private fun showOngoing(text: String) {
        createChannel()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification(text),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
        )
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, notification(text))
    }

    private fun callNotice(): String = when {
        CallBus.held -> getString(R.string.on_hold)
        CallBus.lineState == "ringing" -> getString(R.string.ringing)
        CallBus.speakerOn -> getString(R.string.speaker_on)
        CallBus.lineState == "active" -> getString(R.string.in_call)
        else -> getString(R.string.calling)
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val hangup = PendingIntent.getService(
            this,
            1,
            Intent(this, CallService::class.java).setAction(ACTION_HANGUP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_call)
            .setContentTitle("Airfiber")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(0, getString(R.string.hang_up), hangup)
            .build()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.channel_calls), NotificationManager.IMPORTANCE_LOW)
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_DIAL = "com.airfiber.dialer.DIAL"
        const val ACTION_ANSWER = "com.airfiber.dialer.ANSWER"
        const val ACTION_HANGUP = "com.airfiber.dialer.HANGUP"
        const val ACTION_SPEAKER = "com.airfiber.dialer.SPEAKER"
        const val ACTION_MUTE = "com.airfiber.dialer.MUTE"
        const val ACTION_HOLD = "com.airfiber.dialer.HOLD"
        const val EXTRA_HOST = "host"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_NUMBER = "number"
        const val EXTRA_CALL_ID = "callId"
        private const val TAG = "Airfiber"
        private const val CHANNEL_ID = "calls"
        private const val NOTIFICATION_ID = 7

        fun start(context: Context, action: String, hosts: List<String>, token: String, number: String?, callId: String?) {
            val intent = Intent(context, CallService::class.java).setAction(action)
                .putExtra(EXTRA_HOST, hosts.joinToString(","))
                .putExtra(EXTRA_TOKEN, token)
                .putExtra(EXTRA_NUMBER, number)
                .putExtra(EXTRA_CALL_ID, callId)
            context.startForegroundService(intent)
        }
    }
}

private class CallAudio(
    private val context: Context,
    private val phone: PhoneClient,
) {
    private val running = AtomicBoolean(false)
    private val established = AtomicBoolean(false)
    private val gatherLatch = CountDownLatch(1)
    private val connectedLatch = CountDownLatch(1)
    private val audioFailed = AtomicBoolean(false)
    private var failureText = "Call audio connection failed."
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var previousMode = AudioManager.MODE_NORMAL
    private var audioDevice: JavaAudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var peer: PeerConnection? = null
    private var localSource: AudioSource? = null
    private var localTrack: AudioTrack? = null
    private val remoteTracks = java.util.concurrent.CopyOnWriteArrayList<AudioTrack>()

    fun start(callId: String) {
        previousMode = audioManager.mode
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        setSpeaker(CallBus.speakerOn)
        running.set(true)
        ensureInitialized(context)
        val module = JavaAudioDeviceModule.builder(context)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        audioDevice = module
        val options = PeerConnectionFactory.Options()
        // Cellular addresses are never reachable. VPN stays included so Tailscale's
        // tun interface (100.x) can carry call audio off the home LAN.
        options.networkIgnoreMask = PeerConnectionFactory.Options.ADAPTER_TYPE_CELLULAR
        val created = PeerConnectionFactory.builder()
            .setOptions(options)
            .setAudioDeviceModule(module)
            .createPeerConnectionFactory()
        factory = created
        val connection = created.createPeerConnection(
            PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            },
            observer,
        ) ?: throw PhoneException("Call audio could not be started")
        peer = connection
        val source = created.createAudioSource(MediaConstraints())
        localSource = source
        val track = created.createAudioTrack("mic", source)
        localTrack = track
        applyTalkState()
        connection.addTrack(track, listOf("call"))
        setLocalOffer(connection)
        if (running.get() && connection.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) {
            gatherLatch.await(8, TimeUnit.SECONDS)
        }
        if (!running.get()) throw PhoneException("Call ended")
        val offer = connection.localDescription?.description.orEmpty()
        if (!offer.contains("a=candidate:")) {
            stop()
            throw PhoneException("Could not find a network path to the host")
        }
        val answer = phone.offer(callId, offer)
        if (!running.get()) throw PhoneException("Call ended")
        setRemoteAnswer(connection, answer)
        if (!connectedLatch.await(15, TimeUnit.SECONDS) || audioFailed.get()) {
            if (!running.get()) throw PhoneException("Call ended")
            stop()
            throw PhoneException(if (audioFailed.get()) failureText else "Could not reach the host for call audio")
        }
        if (!running.get()) throw PhoneException("Call ended")
        established.set(true)
        applyTalkState()
    }

    fun setMuted(muted: Boolean) {
        CallBus.muted = muted
        applyTalkState()
    }

    fun setHeld(held: Boolean) {
        CallBus.held = held
        applyTalkState()
    }

    private fun applyTalkState() {
        localTrack?.setEnabled(!CallBus.muted && !CallBus.held)
        remoteTracks.forEach { it.setEnabled(!CallBus.held) }
    }

    fun setSpeaker(on: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val wanted = if (on) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            val device = audioManager.availableCommunicationDevices.firstOrNull { it.type == wanted }
            if (device != null) audioManager.setCommunicationDevice(device) else audioManager.clearCommunicationDevice()
        }
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = on
    }

    fun stop() {
        established.set(false)
        gatherLatch.countDown()
        connectedLatch.countDown()
        if (!running.compareAndSet(true, false)) {
            restoreAudioMode()
            return
        }
        remoteTracks.clear()
        try {
            peer?.dispose()
        } catch (_: Exception) {
        }
        peer = null
        try {
            localTrack?.dispose()
        } catch (_: Exception) {
        }
        localTrack = null
        try {
            localSource?.dispose()
        } catch (_: Exception) {
        }
        localSource = null
        try {
            factory?.dispose()
        } catch (_: Exception) {
        }
        factory = null
        try {
            audioDevice?.release()
        } catch (_: Exception) {
        }
        audioDevice = null
        restoreAudioMode()
    }

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(newState: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {
            when (newState) {
                PeerConnection.IceConnectionState.CONNECTED,
                PeerConnection.IceConnectionState.COMPLETED,
                -> connectedLatch.countDown()
                PeerConnection.IceConnectionState.FAILED -> {
                    failureText = "Could not reach the host for call audio"
                    audioFailed.set(true)
                    connectedLatch.countDown()
                    if (established.get()) endFromNetwork()
                }
                else -> Unit
            }
        }
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) {
            if (newState == PeerConnection.IceGatheringState.COMPLETE) gatherLatch.countDown()
        }
        override fun onIceCandidate(candidate: IceCandidate) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(channel: DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: RtpReceiver, mediaStreams: Array<out MediaStream>) {
            rememberRemote(receiver.track())
        }
        override fun onTrack(transceiver: RtpTransceiver) {
            rememberRemote(transceiver.receiver.track())
        }
    }

    private fun rememberRemote(track: org.webrtc.MediaStreamTrack?) {
        if (!running.get() || track !is AudioTrack || remoteTracks.contains(track)) return
        remoteTracks.add(track)
        track.setEnabled(!CallBus.held)
    }

    private fun endFromNetwork() {
        if (!established.compareAndSet(true, false)) return
        context.startService(Intent(context, CallService::class.java).setAction(CallService.ACTION_HANGUP))
    }

    private fun setLocalOffer(connection: PeerConnection) {
        val latch = CountDownLatch(1)
        var error: String? = null
        connection.createOffer(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) {
                connection.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() = latch.countDown()
                    override fun onSetFailure(message: String?) {
                        error = message
                        latch.countDown()
                    }
                    override fun onCreateSuccess(description: SessionDescription?) = Unit
                    override fun onCreateFailure(message: String?) = Unit
                }, description)
            }
            override fun onCreateFailure(message: String?) {
                error = message
                latch.countDown()
            }
            override fun onSetSuccess() = Unit
            override fun onSetFailure(message: String?) {
                error = message
                latch.countDown()
            }
        }, MediaConstraints())
        if (!latch.await(8, TimeUnit.SECONDS)) throw PhoneException("Timed out creating call audio")
        if (error != null) throw PhoneException(error ?: "Call audio could not be started")
    }

    private fun setRemoteAnswer(connection: PeerConnection, sdp: String) {
        val latch = CountDownLatch(1)
        var error: String? = null
        connection.setRemoteDescription(object : SdpObserver {
            override fun onSetSuccess() = latch.countDown()
            override fun onSetFailure(message: String?) {
                error = message
                latch.countDown()
            }
            override fun onCreateSuccess(description: SessionDescription?) = Unit
            override fun onCreateFailure(message: String?) = Unit
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
        if (!latch.await(8, TimeUnit.SECONDS)) throw PhoneException("Timed out connecting call audio")
        if (error != null) throw PhoneException(error ?: "Call audio could not be started")
    }

    private fun restoreAudioMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) audioManager.clearCommunicationDevice()
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = false
        audioManager.mode = previousMode
    }

    companion object {
        private val initLock = Any()

        @Volatile
        private var initialized = false

        private fun ensureInitialized(context: Context) {
            if (initialized) return
            synchronized(initLock) {
                if (initialized) return
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                        .setFieldTrials("WebRTC-HideLocalIpsWithMdns/Disabled/")
                        .createInitializationOptions(),
                )
                initialized = true
            }
        }
    }
}
