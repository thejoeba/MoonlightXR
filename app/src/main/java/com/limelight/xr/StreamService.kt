package com.limelight.xr

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.view.Surface
import com.limelight.LimeLog
import com.limelight.binding.PlatformBinding
import com.limelight.binding.audio.AndroidAudioRenderer
import com.limelight.binding.input.KeyboardTranslator
import com.limelight.binding.video.MediaCodecDecoderRenderer
import com.limelight.binding.video.MediaCodecHelper
import com.limelight.nvstream.http.ComputerDetails
import com.limelight.nvstream.NvConnection
import com.limelight.nvstream.NvConnectionListener
import com.limelight.nvstream.StreamConfiguration
import com.limelight.nvstream.av.audio.AudioRenderer
import com.limelight.nvstream.http.NvApp
import com.limelight.nvstream.input.KeyboardPacket
import com.limelight.nvstream.jni.MoonBridge
import com.limelight.preferences.GlPreferences
import com.limelight.preferences.PreferenceConfiguration
import java.io.ByteArrayInputStream
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/**
 * Streams one host display into a Surface handed over by [XrStreamActivity]. Each panel has
 * its own subclass declared in its own process, because moonlight-common-c keeps the
 * connection state in process globals and so allows one stream per process.
 */
abstract class StreamService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private var conn: NvConnection? = null
    private var callback: IStreamCallback? = null
    private val keyboard by lazy { KeyboardTranslator() }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        stopStream()
        super.onDestroy()
    }

    private val binder = object : IStreamService.Stub() {
        override fun start(surface: Surface, args: Bundle, cb: IStreamCallback) {
            main.post { startStream(surface, args, cb) }
        }

        override fun stop() {
            main.post { stopStream() }
        }

        override fun stopNow() {
            val done = java.util.concurrent.CountDownLatch(1)
            main.post {
                val c = conn
                conn = null
                if (c == null) done.countDown() else Thread { c.stop(); done.countDown() }.start()
            }
            done.await(2, java.util.concurrent.TimeUnit.SECONDS)
        }

        override fun mousePosition(x: Int, y: Int, refWidth: Int, refHeight: Int) {
            conn?.sendMousePosition(x.toShort(), y.toShort(), refWidth.toShort(), refHeight.toShort())
        }

        override fun mouseMove(dx: Int, dy: Int) {
            conn?.sendMouseMove(dx.toShort(), dy.toShort())
        }

        override fun mouseButton(down: Boolean, button: Int) {
            val c = conn ?: return
            if (down) c.sendMouseButtonDown(button.toByte()) else c.sendMouseButtonUp(button.toByte())
        }

        override fun scroll(amount: Int) {
            conn?.sendMouseHighResScroll(amount.toShort())
        }

        override fun hscroll(amount: Int) {
            conn?.sendMouseHighResHScroll(amount.toShort())
        }

        override fun text(text: String) {
            conn?.sendUtf8Text(text)
        }

        override fun key(keyCode: Int, deviceId: Int, down: Boolean, modifiers: Int) {
            val c = conn ?: return
            val translated = keyboard.translate(keyCode, deviceId)
            if (translated.toInt() == 0) return
            val flags: Byte = if (keyboard.hasNormalizedMapping(keyCode, deviceId)) 0 else MoonBridge.SS_KBE_FLAG_NON_NORMALIZED
            c.sendKeyboardInput(
                translated,
                if (down) KeyboardPacket.KEY_DOWN else KeyboardPacket.KEY_UP,
                modifiers.toByte(),
                flags,
            )
        }
    }

    private fun startStream(surface: Surface, args: Bundle, cb: IStreamCallback) {
        stopStream()
        callback = cb

        val prefs = PreferenceConfiguration.readPreferences(this)
        prefs.width = args.getInt(StreamArgs.WIDTH)
        prefs.height = args.getInt(StreamArgs.HEIGHT)
        prefs.fps = args.getInt(StreamArgs.FPS)
        prefs.bitrate = args.getInt(StreamArgs.BITRATE_KBPS)

        val glPrefs = GlPreferences.readPreferences(this)
        MediaCodecHelper.initialize(this, glPrefs.glRenderer)
        val decoder = MediaCodecDecoderRenderer(
            this, prefs, { e -> LimeLog.warning("Decoder crashed: $e") }, 0, false, false,
            glPrefs.glRenderer, { },
        )
        decoder.setRenderSurface(surface)

        var formats = MoonBridge.VIDEO_FORMAT_H264
        if (decoder.isHevcSupported) formats = formats or MoonBridge.VIDEO_FORMAT_H265
        if (decoder.isAv1Supported) formats = formats or MoonBridge.VIDEO_FORMAT_AV1_MAIN8

        val config = StreamConfiguration.Builder()
            .setResolution(prefs.width, prefs.height)
            .setLaunchRefreshRate(prefs.fps)
            .setRefreshRate(prefs.fps)
            .setApp(NvApp(args.getString(StreamArgs.APP_NAME), args.getInt(StreamArgs.APP_ID), false))
            .setBitrate(prefs.bitrate)
            .setEnableSops(false)
            .enableLocalAudioPlayback(false)
            .setMaxPacketSize(1392)
            .setRemoteConfiguration(StreamConfiguration.STREAM_CFG_AUTO)
            .setSupportedVideoFormats(formats)
            .setAttachedGamepadMask(0)
            .setClientRefreshRateX100(prefs.fps * 100)
            .setAudioConfiguration(MoonBridge.AUDIO_CONFIGURATION_STEREO)
            .setColorSpace(decoder.preferredColorSpace)
            .setColorRange(decoder.preferredColorRange)
            .setPersistGamepadsAfterDisconnect(false)
            .setOutputName(args.getString(StreamArgs.OUTPUT_NAME))
            .build()

        val certBytes = args.getByteArray(StreamArgs.SERVER_CERT)
        val cert = certBytes?.let {
            CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(it)) as X509Certificate
        }
        val connection = NvConnection(
            applicationContext,
            ComputerDetails.AddressTuple(args.getString(StreamArgs.HOST), args.getInt(StreamArgs.PORT)),
            args.getInt(StreamArgs.HTTPS_PORT), args.getString(StreamArgs.UNIQUE_ID), config,
            PlatformBinding.getCryptoProvider(this), cert,
        )
        conn = connection
        val audio = if (args.getBoolean(StreamArgs.AUDIO)) AndroidAudioRenderer(this, prefs.enableAudioFx) else SilentAudio
        connection.start(audio, decoder, Listener(connection))
    }

    private fun stopStream() {
        val c = conn ?: return
        conn = null
        // stop() waits for the connection threads, so keep it off the binder and main threads
        Thread { c.stop() }.start()
    }

    private fun report(block: IStreamCallback.() -> Unit) {
        try {
            callback?.block()
        } catch (e: RemoteException) {
            LimeLog.warning("Stream callback failed: $e")
        }
    }

    private inner class Listener(private val connection: NvConnection) : NvConnectionListener {
        override fun stageStarting(stage: String) = report { onStage("$stage…") }
        override fun stageComplete(stage: String) = Unit
        override fun stageFailed(stage: String, portFlags: Int, errorCode: Int) {
            main.post { if (conn === connection) stopStream() }
            report { onTerminated(errorCode, "$stage failed ($errorCode)") }
        }
        override fun connectionStarted() = report { onStarted() }
        override fun connectionTerminated(errorCode: Int) {
            main.post { if (conn === connection) stopStream() }
            report { onTerminated(errorCode, "Connection ended ($errorCode)") }
        }
        override fun connectionStatusUpdate(connectionStatus: Int) = report { onConnectionStatus(connectionStatus) }
        override fun displayMessage(message: String) = report { onMessage(message) }
        override fun displayTransientMessage(message: String) = report { onMessage(message) }
        override fun rumble(controllerNumber: Short, lowFreqMotor: Short, highFreqMotor: Short) = Unit
        override fun rumbleTriggers(controllerNumber: Short, leftTrigger: Short, rightTrigger: Short) = Unit
        override fun setHdrMode(enabled: Boolean, hdrMetadata: ByteArray?) = Unit
        override fun setMotionEventState(controllerNumber: Short, motionType: Byte, reportRateHz: Short) = Unit
        override fun setControllerLED(controllerNumber: Short, r: Byte, g: Byte, b: Byte) = Unit
    }

    private object SilentAudio : AudioRenderer {
        override fun setup(audioConfiguration: MoonBridge.AudioConfiguration, sampleRate: Int, samplesPerFrame: Int) = 0
        override fun start() = Unit
        override fun stop() = Unit
        override fun playDecodedAudio(audioData: ShortArray) = Unit
        override fun cleanup() = Unit
    }
}

class LeftStreamService : StreamService()

class RightStreamService : StreamService()

object StreamArgs {
    const val HOST = "host"
    const val PORT = "port"
    const val HTTPS_PORT = "httpsPort"
    const val UNIQUE_ID = "uniqueId"
    const val SERVER_CERT = "serverCert"
    const val APP_NAME = "appName"
    const val APP_ID = "appId"
    const val WIDTH = "width"
    const val HEIGHT = "height"
    const val FPS = "fps"
    const val BITRATE_KBPS = "bitrateKbps"
    const val OUTPUT_NAME = "outputName"
    const val AUDIO = "audio"
}
