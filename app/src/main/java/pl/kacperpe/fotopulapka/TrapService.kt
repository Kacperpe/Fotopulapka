package pl.kacperpe.fotopulapka

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * Usługa pierwszoplanowa: trzyma kamerę, wykrywa ruch i nagrywa klipy.
 * Działa dalej przy zgaszonym ekranie (wake lock + foreground service).
 */
class TrapService : LifecycleService() {

    companion object {
        @Volatile var instance: TrapService? = null
        @Volatile var sensitivity = 6
        @Volatile var torchOnRecord = false

        const val ARM_DELAY_MS = 15_000L
        private const val POST_ROLL_MS = 8_000L
        private const val MIN_CLIP_MS = 5_000L
        private const val MAX_CLIP_MS = 90_000L
        private const val CHANNEL = "trap"
        private const val NOTIF_ID = 1

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, TrapService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, TrapService::class.java))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val detector = MotionDetector()

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var orientationListener: OrientationEventListener? = null

    private var activeRecording: Recording? = null
    private var recStart = 0L
    private var lastMotion = 0L
    private var frameNo = 0
    private var consecutive = 0
    private var lastNotifText = ""

    @Volatile var armedAt = 0L
    @Volatile private var ignoreUntil = 0L
    @Volatile private var liveScore = 0
    @Volatile private var cameraReady = false
    @Volatile private var recording = false
    @Volatile private var recordingSeconds = 0
    @Volatile private var lastError: String? = null

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()

        var type = 0
        if (Build.VERSION.SDK_INT >= 30) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (hasPerm(Manifest.permission.RECORD_AUDIO)) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        }
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification("Uruchamiam kamerę…"), type)
        } catch (e: Exception) {
            lastError = "Nie można uruchomić usługi: ${e.message}"
            stopSelf()
            return
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fotopulapka:trap").apply {
            acquire(14 * 60 * 60 * 1000L)
        }

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val r = when {
                    o >= 315 || o < 45 -> Surface.ROTATION_0
                    o < 135 -> Surface.ROTATION_270
                    o < 225 -> Surface.ROTATION_180
                    else -> Surface.ROTATION_90
                }
                videoCapture?.targetRotation = r
            }
        }.also { if (it.canDetectOrientation()) it.enable() }

        bindCamera()
        handler.post(ticker)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        try { activeRecording?.stop() } catch (_: Exception) {}
        activeRecording = null
        setTorch(false)
        orientationListener?.disable()
        try { provider?.unbindAll() } catch (_: Exception) {}
        analysisExecutor.shutdown()
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        cameraReady = false
        armedAt = 0L
        instance = null
        super.onDestroy()
    }

    // ---------- API dla aktywności ----------

    fun arm() {
        consecutive = 0
        armedAt = SystemClock.elapsedRealtime() + ARM_DELAY_MS
    }

    fun disarm() {
        armedAt = 0L
        try { activeRecording?.stop() } catch (_: Exception) {}
    }

    fun attachPreview(provider: Preview.SurfaceProvider) {
        preview?.setSurfaceProvider(provider)
    }

    fun detachPreview() {
        preview?.setSurfaceProvider(null)
    }

    fun isArmed(): Boolean = armedAt != 0L

    fun statusText(): String {
        lastError?.let { return it }
        if (!cameraReady) return "Uruchamiam kamerę…"
        if (recording) return "● NAGRYWAM ${recordingSeconds}s"
        val a = armedAt
        val now = SystemClock.elapsedRealtime()
        if (a == 0L) return "Rozbrojona – ustaw kadr (ruch: $liveScore)"
        if (now < a) return "Uzbrajam za ${(a - now) / 1000 + 1} s – wyjdź z kadru"
        return "Czuwam (ruch: $liveScore)"
    }

    // ---------- kamera ----------

    private fun bindCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val p = future.get()
                provider = p

                val pv = Preview.Builder().build()
                val recorder = Recorder.Builder()
                    .setQualitySelector(
                        QualitySelector.from(
                            Quality.FHD,
                            FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD)
                        )
                    )
                    .build()
                val vc = VideoCapture.withOutput(recorder)
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(640, 480),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                                )
                            )
                            .build()
                    )
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analysisExecutor) { image -> analyze(image) }

                p.unbindAll()
                camera = p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, vc, analysis)
                preview = pv
                videoCapture = vc
                cameraReady = true
            } catch (e: Exception) {
                lastError = "Błąd kamery: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyze(image: ImageProxy) {
        try {
            frameNo++
            if (frameNo % 2 != 0) return
            val s = sensitivity
            val threshold = 32f - 2.6f * s
            val minCells = max(1, 5 - s / 3)
            val changed = detector.process(image, threshold)
            liveScore = max(changed, 0)

            val now = SystemClock.elapsedRealtime()
            val a = armedAt
            val active = a != 0L && now >= a && now >= ignoreUntil
            if (active && changed >= minCells) {
                consecutive++
                if (consecutive >= 2) {
                    handler.post { onMotion() }
                }
            } else {
                consecutive = 0
            }
        } finally {
            image.close()
        }
    }

    // ---------- nagrywanie ----------

    private fun onMotion() {
        if (armedAt == 0L) return
        lastMotion = SystemClock.elapsedRealtime()
        if (activeRecording == null) startRecording()
    }

    @SuppressLint("MissingPermission")
    private fun startRecording() {
        val vc = videoCapture ?: return
        val now = SystemClock.elapsedRealtime()
        if (torchOnRecord) {
            setTorch(true)
            ignoreUntil = now + 2000
        }
        val name = "mysz_" + SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val cv = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Fotopulapka")
            }
        }
        val opts = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(cv)
            .build()
        try {
            var pending = vc.output.prepareRecording(this, opts)
            if (hasPerm(Manifest.permission.RECORD_AUDIO)) pending = pending.withAudioEnabled()
            recStart = now
            lastMotion = now
            recordingSeconds = 0
            recording = true
            activeRecording = pending.start(ContextCompat.getMainExecutor(this)) { ev ->
                if (ev is VideoRecordEvent.Finalize) onRecordingFinished(ev)
            }
        } catch (e: Exception) {
            recording = false
            activeRecording = null
            setTorch(false)
            lastError = "Błąd nagrywania: ${e.message}"
        }
    }

    private fun onRecordingFinished(ev: VideoRecordEvent.Finalize) {
        activeRecording = null
        recording = false
        setTorch(false)
        ignoreUntil = SystemClock.elapsedRealtime() + 2500
        val sec = ((SystemClock.elapsedRealtime() - recStart) / 1000).toInt()
        if (!ev.hasError()) {
            EventLog.add(this, ev.outputResults.outputUri.toString(), System.currentTimeMillis(), sec)
        } else if (ev.error != VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA) {
            lastError = "Błąd zapisu nagrania (kod ${ev.error})"
        }
    }

    private fun setTorch(on: Boolean) {
        try {
            if (camera?.cameraInfo?.hasFlashUnit() == true) camera?.cameraControl?.enableTorch(on)
        } catch (_: Exception) {}
    }

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        val ac = activeRecording
        if (ac != null) {
            recordingSeconds = ((now - recStart) / 1000).toInt()
            val quiet = now - lastMotion > POST_ROLL_MS
            if ((quiet && now - recStart > MIN_CLIP_MS) || now - recStart > MAX_CLIP_MS) {
                try { ac.stop() } catch (_: Exception) {}
            }
        }
        val text = statusText() + " • klipów: ${EventLog.all(this).size}"
        if (text != lastNotifText) {
            lastNotifText = text
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(text))
        }
    }

    // ---------- powiadomienie ----------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Fotopułapka", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(text: String): android.app.Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Fotopułapka")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .build()
    }

    private fun hasPerm(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
}
