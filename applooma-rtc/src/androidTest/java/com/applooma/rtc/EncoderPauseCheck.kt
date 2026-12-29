package com.applooma.rtc

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.util.Log
import org.webrtc.*
import java.util.concurrent.atomic.AtomicInteger

/** Two peer connections inside this process; synthetic picture through the SDK's encoder factory. */
class EncoderPauseCheck : Instrumentation() {
    private var args = Bundle()
    override fun onCreate(a: Bundle?) { super.onCreate(a); args = a ?: Bundle(); start() }
    private fun log(s: String) { Log.i("EncCheck", s); sendStatus(0, Bundle().apply { putString("stream", "$s\n") }) }

    private open class Obs : PeerConnection.Observer {
        override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
        override fun onIceCandidate(c: IceCandidate) {}
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
        override fun onAddStream(s: MediaStream?) {}
        override fun onRemoveStream(s: MediaStream?) {}
        override fun onDataChannel(d: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
    }
    private class Sdp(val label: String) : SdpObserver {
        val latch = java.util.concurrent.CountDownLatch(1); var sdp: SessionDescription? = null; var err: String? = null
        override fun onCreateSuccess(d: SessionDescription) { sdp = d; latch.countDown() }
        override fun onSetSuccess() { latch.countDown() }
        override fun onCreateFailure(e: String?) { err = e; latch.countDown() }
        override fun onSetFailure(e: String?) { err = e; latch.countDown() }
        fun await(): SessionDescription? { latch.await(); check(err == null) { "$label: $err" }; return sdp }
    }

    override fun onStart() {
        val mode = args.getString("mode") ?: "leave"           // leave | again
        val pause = (args.getString("pause") ?: "35").toLong()
        try {
            AppLoomaVideoEncoderFactory.experimentalH264Codec2 = true
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(targetContext).createInitializationOptions())
            val egl = EglBase.create()
            val factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(AppLoomaVideoEncoderFactory(egl.eglBaseContext))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext)).createPeerConnectionFactory()
            log("hardware h264 encoder = ${AppLoomaVideoEncoderFactory.findHardwareEncoder("video/avc")?.name}")
            var a: PeerConnection? = null; var b: PeerConnection? = null
            val got = AtomicInteger()
            val cfg = PeerConnection.RTCConfiguration(emptyList()).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
            a = factory.createPeerConnection(cfg, object : Obs() { override fun onIceCandidate(c: IceCandidate) { b?.addIceCandidate(c) } })!!
            b = factory.createPeerConnection(cfg, object : Obs() {
                override fun onIceCandidate(c: IceCandidate) { a?.addIceCandidate(c) }
                override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) { (r?.track() as? VideoTrack)?.addSink { got.incrementAndGet() } }
            })!!
            val source = factory.createVideoSource(false)
            val track = factory.createVideoTrack("v", source)
            val tx = a.addTransceiver(track, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY))
            val h264 = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs.filter { it.name.equals("H264", true) }
            check(h264.isNotEmpty()) { "no H264 offered" }
            tx.setCodecPreferences(h264)
            val offer = Sdp("offer").also { a.createOffer(it, MediaConstraints()) }.await()!!
            Sdp("aL").also { a.setLocalDescription(it, offer) }.await(); Sdp("bR").also { b.setRemoteDescription(it, offer) }.await()
            val answer = Sdp("answer").also { b.createAnswer(it, MediaConstraints()) }.await()!!
            Sdp("bL").also { b.setLocalDescription(it, answer) }.await(); Sdp("aR").also { a.setRemoteDescription(it, answer) }.await()

            fun send(seconds: Int) {
                source.capturerObserver.onCapturerStarted(true)
                repeat(seconds * 15) {
                    val buf = JavaI420Buffer.allocate(640, 368)
                    val f = VideoFrame(buf, 0, System.nanoTime()); source.capturerObserver.onFrameCaptured(f); f.release()
                    Thread.sleep(66)
                }
            }
            send(8)
            val stats = java.util.concurrent.LinkedBlockingQueue<String>()
            a.getStats { r -> stats.put(r.statsMap.values.filter { it.type == "outbound-rtp" }.joinToString { "encoder=${it.members["encoderImplementation"]} encoded=${it.members["framesEncoded"]}" }) }
            log("sending: ${stats.take()} received=${got.get()}")
            track.setEnabled(false)
            log("camera off for $pause s"); Thread.sleep(pause * 1000)
            if (mode == "again") { got.set(0); track.setEnabled(true); log("camera on again"); send(6); log("received after = ${got.get()}") }
            log("leaving"); a.dispose(); b.dispose(); track.dispose(); source.dispose(); factory.dispose(); egl.release()
            Thread.sleep(1500)
            log("RESULT survived mode=$mode pause=$pause"); finish(Activity.RESULT_OK, Bundle())
        } catch (t: Throwable) { Log.e("EncCheck", "failed", t); log("RESULT exception $t"); finish(Activity.RESULT_CANCELED, Bundle()) }
    }
}
