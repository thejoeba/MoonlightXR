package com.limelight.xr

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.ImageFormat
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.Log

/**
 * Debug check of the stream path without the XR scene (which doesn't render while the puck
 * is asleep): both stream processes decode into off-screen ImageReaders and log frame rates.
 * Start with: am start -n <pkg>/com.limelight.xr.XrStreamActivity --ez headless_test true
 */
class HeadlessStreamTest(
    private val context: Context,
    private val target: HostTarget,
    private val settings: XrSettings,
) {
    private val main = Handler(Looper.getMainLooper())
    private val imageThread = HandlerThread("headless-frames").apply { start() }
    private val streams = listOf(
        Stream("Left", LeftStreamService::class.java, settings.leftOutput, audio = true),
        Stream("Right", RightStreamService::class.java, settings.rightOutput, audio = false),
    )

    fun start() = streams.forEach { it.bind() }

    fun stop() {
        streams.forEach { it.release() }
        imageThread.quitSafely()
    }

    private inner class Stream(
        val name: String,
        val serviceClass: Class<out StreamService>,
        val output: String,
        val audio: Boolean,
    ) {
        private val reader = ImageReader.newInstance(
            settings.width, settings.height, ImageFormat.PRIVATE, 4,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE,
        )
        private var frames = 0
        private var lastReport = System.currentTimeMillis()
        private var service: IStreamService? = null
        var started = false

        init {
            reader.setOnImageAvailableListener({ r ->
                r.acquireLatestImage()?.close()
                frames++
                val now = System.currentTimeMillis()
                if (now - lastReport >= 5000) {
                    Log.i(TAG, "$name ($output): ${frames * 1000 / (now - lastReport)} fps")
                    frames = 0
                    lastReport = now
                }
            }, Handler(imageThread.looper))
        }

        private val connection = object : ServiceConnection {
            override fun onServiceConnected(component: ComponentName, binder: IBinder) {
                service = IStreamService.Stub.asInterface(binder)
                Log.i(TAG, "$name: service connected")
                maybeStart()
            }

            override fun onServiceDisconnected(component: ComponentName) {
                service = null
                Log.w(TAG, "$name: service process died")
            }
        }

        fun bind() {
            context.bindService(Intent(context, serviceClass), connection, Context.BIND_AUTO_CREATE)
        }

        fun release() {
            runCatching { service?.stop() }
            runCatching { context.unbindService(connection) }
            reader.close()
        }

        fun maybeStart() {
            val s = service ?: return
            if (name == "Right" && !streams.first().started) return
            val args = target.toArgs().apply {
                putString(StreamArgs.OUTPUT_NAME, output)
                putInt(StreamArgs.WIDTH, settings.width)
                putInt(StreamArgs.HEIGHT, settings.height)
                putInt(StreamArgs.FPS, settings.fps)
                putInt(StreamArgs.BITRATE_KBPS, settings.bitrateKbps)
                putBoolean(StreamArgs.AUDIO, audio)
            }
            Log.i(TAG, "$name: starting stream of $output")
            s.start(reader.surface, args, object : IStreamCallback.Stub() {
                override fun onStage(stage: String) = Log.i(TAG, "$name: $stage").let { }
                override fun onStarted() {
                    Log.i(TAG, "$name: STREAMING")
                    main.post {
                        started = true
                        if (name == "Left") streams.drop(1).forEach { it.maybeStart() }
                    }
                }
                override fun onTerminated(errorCode: Int, message: String) = Log.w(TAG, "$name: ended: $message").let { }
                override fun onMessage(message: String) = Log.i(TAG, "$name: $message").let { }
                override fun onConnectionStatus(status: Int) = Log.i(TAG, "$name: connection status $status").let { }
            })
        }
    }

    companion object {
        private const val TAG = "MoonlightXR"
    }
}
