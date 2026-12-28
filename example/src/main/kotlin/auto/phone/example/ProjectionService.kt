package auto.phone.example

import aap_protobuf.service.inputsource.message.InputReportOuterClass.InputReport
import aap_protobuf.service.media.sink.message.AudioStreamTypeOuterClass.AudioStreamType
import aap_protobuf.service.mediaplayback.message.MediaPlaybackStatusOuterClass.MediaPlaybackStatus
import aap_protobuf.service.navigationstatus.message.NavigationDistanceOuterClass.NavigationDistance.DistanceUnits
import aap_protobuf.service.navigationstatus.message.NavigationManeuverOuterClass.NavigationManeuver.NavigationType
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import auto.phone.sdk.CarTouch
import auto.phone.sdk.Guidance
import auto.phone.sdk.NowPlaying
import auto.phone.sdk.PlaybackState
import auto.phone.sdk.ProjectionConfig
import auto.phone.sdk.ProjectionEvent
import auto.phone.sdk.ProjectionListener
import auto.phone.sdk.ProjectionSession
import auto.phone.sdk.Routes
import auto.phone.sdk.ScreenCapture
import auto.phone.sdk.TravelDistance
import auto.phone.sdk.VideoFormat
import auto.phone.sdk.VideoLayout
import net.prototux.aare.aap.AapLog
import net.prototux.aare.aap.MemoryPinStore
import net.prototux.aare.aap.PhoneDescription

/** The foreground service that Android requires around a screen capture. It owns the session. */
class ProjectionService : Service() {
    private var session: ProjectionSession? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        @Suppress("DEPRECATION") val consent = intent?.getParcelableExtra<Intent>("data")
        if (consent == null || session != null) {
            if (session == null) stopSelf()
            return START_NOT_STICKY
        }
        val projection = getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(intent.getIntExtra("code", 0), consent)
        val sound = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val config = ProjectionConfig(
            identity = Identity.get(this),
            phone = PhoneDescription(Build.MODEL, "Android Auto SDK example"),
            pins = MemoryPinStore().apply { add(CAR, intent.getStringExtra("carPin").orEmpty()) },
            peerKey = CAR,
            audioStreams = if (sound) setOf(AudioStreamType.AUDIO_STREAM_MEDIA) else emptySet(),
            retries = 3,
            log = Logcat,
            carNavigation = true,
            carNowPlaying = true,
        )
        session = ScreenCapture.start(
            projection!!, resources.displayMetrics.densityDpi, Routes.tcp("127.0.0.1", intent.getIntExtra("port", 0)), config,
            listener, playbackAudio = sound, onCaptureError = { Log.e(TAG, "capture failed", it) },
        ).apply {
            showGuidance(Guidance(NavigationType.TURN_NORMAL_LEFT, road = "Main Street", instruction = "Turn left",
                distance = TravelDistance(350.0, DistanceUnits.METERS), secondsToTurn = 25))
            showNowPlaying(NowPlaying("Test tone", "Android Auto SDK", durationSeconds = 60))
            showPlayback(PlaybackState(MediaPlaybackStatus.State.PLAYING, source = "Example"))
        }
        return START_NOT_STICKY
    }

    private val listener = object : ProjectionListener {
        private var carTouch: CarTouch? = null

        override fun onEvent(event: ProjectionEvent) {
            Log.i(TAG, "event $event")
            if (event is ProjectionEvent.Closed) stopSelf()
        }

        override fun onVideoFormat(session: ProjectionSession, format: VideoFormat) { Log.i(TAG, "video $format") }

        override fun onVideoLayout(layout: VideoLayout) { Log.i(TAG, "layout $layout") }

        override fun onCarTouch(touch: CarTouch) { carTouch = touch }

        override fun onInput(report: InputReport) {
            val pointer = report.touchEvent.pointerDataList.firstOrNull() ?: return
            val screen = screenSize()
            val point = carTouch?.toScreen(pointer.x, pointer.y, screen.widthPixels, screen.heightPixels)
            // An app with its own UI dispatches the touch to it here.
            Log.i(TAG, "touch ${report.touchEvent.action} " +
                if (point == null) "beside the screen" else "at ${point.x.toInt()},${point.y.toInt()} of ${screen.widthPixels}x${screen.heightPixels}")
        }
    }

    @Suppress("DEPRECATION") // The replacement needs Android 11.
    private fun screenSize() = DisplayMetrics().also { getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(it) }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("projection", "Projection", NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, "projection").setContentTitle("Projecting the screen")
            .setSmallIcon(android.R.drawable.ic_menu_view).build()
    }

    override fun onDestroy() {
        session?.close()
        super.onDestroy()
    }

    private object Logcat : AapLog {
        override fun i(msg: String) { Log.i(TAG, msg) }
        override fun w(msg: String, t: Throwable?) { Log.w(TAG, msg, t) }
        override fun e(msg: String, t: Throwable?) { Log.e(TAG, msg, t) }
    }

    private companion object {
        const val CAR = "bench"
    }
}
