package auto.phone.example

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.sin

/**
 * Asks for the consent that screen capture needs, then leaves the work to [ProjectionService].
 * It connects to a head unit that listens on a TCP port, such as an emulator on the desktop reached through
 * `adb reverse`. The intent extras `port` and `carPin` fill the form and start at once, which is how
 * tools/emulator drives this app.
 */
class MainActivity : Activity() {
    private var port = 0
    private var carPin = ""
    private var tone: AudioTrack? = null
    private var moving = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(TAG, "phone pin ${Identity.pin(this)}")
        val portField = EditText(this).apply { hint = "Port"; setText("5277") }
        val pinField = EditText(this).apply { hint = "SHA-256 of the head unit's certificate" }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(TextView(context).apply { text = "This phone's certificate:\n${Identity.pin(context)}"; setTextIsSelectable(true) })
            addView(portField)
            addView(pinField)
            addView(Button(context).apply {
                text = "Project the screen"
                setOnClickListener { begin(portField.text.toString().toIntOrNull() ?: 0, pinField.text.toString().trim().lowercase()) }
            })
        })
        if (savedInstanceState == null && intent.hasExtra("port")) {
            begin(intent.getIntExtra("port", 0), intent.getStringExtra("carPin").orEmpty())
        }
    }

    private fun begin(port: Int, carPin: String) {
        if (port !in 1..65535 || !carPin.matches(Regex("[0-9a-f]{64}"))) {
            Log.w(TAG, "a port and the head unit's pin are needed")
            return
        }
        this.port = port
        this.carPin = carPin
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) askForScreen()
        else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 0)
    }

    /** Without the permission the screen is projected without sound. */
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) = askForScreen()

    private fun askForScreen() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        val request = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        Log.i(TAG, "consent requested")
        @Suppress("DEPRECATION") // The replacement needs AndroidX.
        startActivityForResult(request, CONSENT)
    }

    @Deprecated("The replacement needs AndroidX.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != CONSENT) return
        if (resultCode != RESULT_OK || data == null) {
            Log.i(TAG, "consent denied")
            return
        }
        Log.i(TAG, "consent granted")
        startForegroundService(Intent(this, ProjectionService::class.java)
            .putExtra("port", port).putExtra("carPin", carPin).putExtra("code", resultCode).putExtra("data", data))
        showDemo()
    }

    /** Something to see and hear: a moving counter and a tone, until the screen is tapped. */
    private fun showDemo() {
        val view = TextView(this).apply { textSize = 64f; gravity = Gravity.CENTER }
        setContentView(view)
        playTone()
        view.setOnClickListener {
            moving = false
            tone?.release()
            tone = null
            Log.i(TAG, "demo stopped")
        }
        var count = 0
        view.post(object : Runnable {
            override fun run() {
                if (isDestroyed || !moving) return
                view.text = "${count++}"
                // Never dark: the picture then stands out from the black margins.
                view.setBackgroundColor(Color.rgb(160 + count % 90, 200, 160 + count * 3 % 90))
                view.postDelayed(this, 33)
            }
        })
    }

    private fun playTone() {
        val samples = ShortArray(RATE) { (sin(2 * PI * 440 * it / RATE) * 8_000).toInt().toShort() }
        tone = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(samples.size * 2)
            .build().apply {
                write(samples, 0, samples.size)
                setLoopPoints(0, samples.size, -1)
                play()
            }
    }

    override fun onDestroy() {
        tone?.release()
        super.onDestroy()
    }

    private companion object {
        const val CONSENT = 1
        const val RATE = 48_000
    }
}

internal const val TAG = "AutoExample"
