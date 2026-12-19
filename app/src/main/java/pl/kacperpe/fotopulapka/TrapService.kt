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
import android.net.Uri
import android.os.Build
import android.os.Environment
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
import androidx.camera.video.FileOutputOptions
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
import android.graphics.Bitmap
import android.graphics.Matrix
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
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
        /** 0 = auto (wg czujnika), 1 = zawsze pionowo, 2 = zawsze poziomo */
        @Volatile var orientMode = 0

        const val ARM_DELAY_MS = 15_000L
        private const val SEG_MS = 10_000L          // długość segmentu bufora (przed ruchem: 10–20 s)
        private const val POST_ROLL_MS = 60_000L    // nagrywamy jeszcze minutę po ostatnim ruchu
        private const val MAX_EVENT_MS = 600_000L   // maks. długość jednego klipu (potem kolejny)
        private const val HEARTBEAT_MS = 600_000L   // podgląd + bateria co 10 min
        private const val PHOTO_EVERY_MS = 10_000L  // zdjęcie co 10 s podczas ruchu / oglądania strony
        private const val WATCH_TIMEOUT_MS = 35_000L
        private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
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
    private var imageAnalysis: ImageAnalysis? = null

    private class Snap(val type: String, val msg: String, val extra: String)
    private val snapRequest = AtomicReference<Snap?>(null)
    private var wakeLock: PowerManager.WakeLock? = null
    private var orientationListener: OrientationEventListener? = null
    private var sensorRotation = Surface.ROTATION_0
    private var lastLandscape = Surface.ROTATION_90

    private class Segment(val file: File) {
        var recording: Recording? = null
        var startMs = 0L
        var finalized = false
        var valid = false
        var discard = false
        var onFinalized: (() -> Unit)? = null
    }

    private val segs = ArrayList<Segment>()
    private var cur: Segment? = null
    @Volatile private var eventActive = false
    private var eventStart = 0L
    private var eventWall = 0L
    private var lastMotion = 0L
    private var frameNo = 0
    private var consecutive = 0
    private var lastNotifText = ""
    private var lastHeartbeat = 0L
    private var wasWatching = false
    private var lastPhoto = 0L
    @Volatile private var lastWatchPing = 0L
    private var control: Notifier.ControlListener? = null

    @Volatile var armedAt = 0L
    @Volatile private var ignoreUntil = 0L
    @Volatile private var liveScore = 0
    @Volatile private var cameraReady = false
    @Volatile private var eventSeconds = 0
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
        cacheDir.listFiles()?.forEach {
            if (it.name.startsWith("seg_") || it.name.startsWith("clip_")) it.delete()
        }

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
                sensorRotation = when {
                    o >= 315 || o < 45 -> Surface.ROTATION_0
                    o < 135 -> Surface.ROTATION_270
                    o < 225 -> Surface.ROTATION_180
                    else -> Surface.ROTATION_90
                }
                if (sensorRotation == Surface.ROTATION_90 || sensorRotation == Surface.ROTATION_270) {
                    lastLandscape = sensorRotation
                }
                applyRotation()
            }
        }.also { if (it.canDetectOrientation()) it.enable() }

        bindCamera()
        handler.post(ticker)
        control = Notifier.ControlListener { lastWatchPing = SystemClock.elapsedRealtime() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        control?.stop()
        if (eventActive) {
            finishEvent(false)
        } else {
            try { cur?.recording?.stop() } catch (_: Exception) {}
            cur = null
            discardSegs()
        }
        setTorch(false)
        orientationListener?.disable()
        try { provider?.unbindAll() } catch (_: Exception) {}
        analysisExecutor.shutdown()
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        if (armedAt != 0L) Notifier.send("off", "Aplikacja zatrzymana")
        cameraReady = false
        armedAt = 0L
        instance = null
        super.onDestroy()
    }

    // ---------- API dla aktywności ----------

    fun arm() {
        consecutive = 0
        lastError = null
        armedAt = SystemClock.elapsedRealtime() + ARM_DELAY_MS
    }

    fun disarm() {
        if (armedAt != 0L) Notifier.send("off", "Pułapka rozbrojona")
        wasWatching = false
        val wasEvent = eventActive
        armedAt = 0L
        if (wasEvent) {
            finishEvent(false)
        } else {
            try { cur?.recording?.stop() } catch (_: Exception) {}
            cur = null
            discardSegs()
        }
    }

    fun attachPreview(provider: Preview.SurfaceProvider) {
        preview?.setSurfaceProvider(provider)
    }

    fun detachPreview() {
        preview?.setSurfaceProvider(null)
    }

    fun isArmed(): Boolean = armedAt != 0L

    /** Orientacja zapisu wideo – zmiana działa od następnego segmentu. */
    fun applyRotation() {
        val r = when (orientMode) {
            1 -> Surface.ROTATION_0
            2 -> lastLandscape
            else -> sensorRotation
        }
        videoCapture?.targetRotation = r
        imageAnalysis?.targetRotation = r
    }

    fun statusText(): String {
        lastError?.let { return it }
        if (!cameraReady) return "Uruchamiam kamerę…"
        if (eventActive) return "● RUCH – zapisuję zdarzenie ${eventSeconds}s"
        val a = armedAt
        val now = SystemClock.elapsedRealtime()
        if (a == 0L) return "Rozbrojona – ustaw kadr (ruch: $liveScore)"
        if (now < a) return "Uzbrajam za ${(a - now) / 1000 + 1} s – wyjdź z kadru"
        return "Czuwam, nagrywam bufor (ruch: $liveScore)"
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
                            Quality.HD,
                            FallbackStrategy.lowerQualityOrHigherThan(Quality.HD)
                        )
                    )
                    .setTargetVideoEncodingBitRate(4_000_000)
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
                imageAnalysis = analysis

                p.unbindAll()
                camera = p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, vc, analysis)
                preview = pv
                videoCapture = vc
                applyRotation()
                cameraReady = true
            } catch (e: Exception) {
                lastError = "Błąd kamery: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyze(image: ImageProxy) {
        try {
            frameNo++
            snapRequest.getAndSet(null)?.let { takeSnapshot(image, it) }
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

    // ---------- nagrywanie ciągłe (bufor segmentów) ----------

    private fun onMotion() {
        val now = SystemClock.elapsedRealtime()
        if (armedAt == 0L || now < armedAt) return
        lastMotion = now
        if (!eventActive && cur != null) {
            eventActive = true
            eventStart = now
            eventWall = System.currentTimeMillis()
            eventSeconds = 0
            requestSnap("motion", "Wykryto ruch!")
            lastPhoto = now
            if (torchOnRecord) {
                setTorch(true)
                ignoreUntil = now + 2000
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startSegment() {
        val vc = videoCapture ?: return
        val f = File(cacheDir, "seg_${System.currentTimeMillis()}.mp4")
        val seg = Segment(f)
        try {
            var pending = vc.output.prepareRecording(this, FileOutputOptions.Builder(f).build())
            if (hasPerm(Manifest.permission.RECORD_AUDIO)) pending = pending.withAudioEnabled()
            seg.startMs = SystemClock.elapsedRealtime()
            seg.recording = pending.start(ContextCompat.getMainExecutor(this)) { ev ->
                if (ev is VideoRecordEvent.Finalize) onSegmentFinalized(seg, ev)
            }
            cur = seg
            segs.add(seg)
        } catch (e: Exception) {
            lastError = "Błąd nagrywania: ${e.message}"
        }
    }

    private fun onSegmentFinalized(seg: Segment, ev: VideoRecordEvent.Finalize) {
        seg.finalized = true
        seg.valid = seg.file.exists() && seg.file.length() > 2048 &&
            (!ev.hasError() || ev.error == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE)
        if (seg.discard || !seg.valid) seg.file.delete()
        val cb = seg.onFinalized
        seg.onFinalized = null
        cb?.invoke()
    }

    private fun rotateSegment() {
        val old = cur ?: return
        try { old.recording?.stop() } catch (_: Exception) {}
        cur = null
        startSegment()
        while (segs.size > 2) discardSeg(segs.removeAt(0))
    }

    private fun discardSeg(s: Segment) {
        s.discard = true
        if (s.finalized) s.file.delete()
    }

    private fun discardSegs() {
        for (s in segs) discardSeg(s)
        segs.clear()
    }

    /** Kończy zdarzenie: skleja poprzedni segment + segment ze zdarzeniem i zapisuje do Galerii. */
    private fun finishEvent(restart: Boolean) {
        val last = cur
        val list = ArrayList(segs)
        val wall = eventWall
        eventActive = false
        eventSeconds = 0
        setTorch(false)
        ignoreUntil = SystemClock.elapsedRealtime() + 2500
        segs.clear()
        cur = null
        if (last != null) {
            try { last.recording?.stop() } catch (_: Exception) {}
            last.onFinalized = { mergeAsync(list, wall) }
            if (last.finalized) {
                val cb = last.onFinalized
                last.onFinalized = null
                cb?.invoke()
            }
        }
        if (restart && armedAt != 0L) startSegment()
    }

    private fun mergeAsync(list: List<Segment>, wall: Long) {
        val files = list.filter { it.valid }.map { it.file }
        val app = applicationContext
        ioExecutor.execute {
            val out = File(app.cacheDir, "clip_$wall.mp4")
            try {
                if (files.isEmpty()) return@execute
                val durUs = ClipMerger.merge(files, out)
                val uri = saveToGallery(app, out, wall)
                if (uri != null) {
                    val sec = (durUs / 1_000_000).toInt()
                    EventLog.add(app, uri.toString(), wall, sec)
                    Notifier.send("clip", "Zapisano klip ${sec}s", ",\"sec\":$sec,\"at\":$wall")
                }
            } catch (e: Exception) {
                lastError = "Błąd składania klipu: ${e.message}"
            } finally {
                files.forEach { it.delete() }
                out.delete()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun saveToGallery(ctx: Context, file: File, timeMs: Long): Uri? {
        val name = "mysz_" + SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(timeMs))
        val cv = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Fotopulapka")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Fotopulapka")
                dir.mkdirs()
                put(MediaStore.Video.Media.DATA, File(dir, "$name.mp4").absolutePath)
            }
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
        resolver.openOutputStream(uri)?.use { o -> file.inputStream().use { it.copyTo(o) } }
        if (Build.VERSION.SDK_INT >= 29) {
            val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        }
        return uri
    }

    private fun setTorch(on: Boolean) {
        try {
            if (camera?.cameraInfo?.hasFlashUnit() == true) camera?.cameraControl?.enableTorch(on)
        } catch (_: Exception) {}
    }

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        if (armedAt != 0L && cameraReady) {
            if (cur == null) startSegment()
            val c = cur
            if (c != null) {
                if (eventActive) {
                    eventSeconds = ((now - eventStart) / 1000).toInt()
                    if (now - lastMotion > POST_ROLL_MS || now - eventStart > MAX_EVENT_MS) finishEvent(true)
                } else if (now - c.startMs >= SEG_MS) {
                    rotateSegment()
                }
            }
        }
        // zdjęcia co 10 s: podczas ruchu albo gdy ktoś ma otwartą stronę
        if (cameraReady && now - lastPhoto >= PHOTO_EVERY_MS) {
            if (eventActive) {
                requestSnap("photo", "Ruch trwa (${eventSeconds}s)")
                lastPhoto = now
            } else if (now - lastWatchPing < WATCH_TIMEOUT_MS) {
                requestSnap("live", if (armedAt != 0L) "Podgląd na żywo" else "Podgląd (pułapka rozbrojona)",
                    ",\"battery\":${batteryPct()}")
                lastPhoto = now
            }
        }
        val watching = armedAt != 0L && now >= armedAt && cameraReady
        if (watching && (!wasWatching || now - lastHeartbeat > HEARTBEAT_MS)) {
            val b = batteryPct()
            requestSnap("alive", if (!wasWatching) "Pułapka uzbrojona" else "Czuwam",
                ",\"battery\":$b,\"clips\":${EventLog.all(this).size}")
            lastHeartbeat = now
        }
        wasWatching = watching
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

    // ---------- zdjęcia na stronę ----------

    private fun requestSnap(type: String, msg: String, extra: String = "") {
        // ruch ma pierwszeństwo – nie nadpisuj zdjęcia ruchu zwykłym podglądem
        val pending = snapRequest.get()
        if (pending != null && pending.type == "motion" && type != "motion") return
        snapRequest.set(Snap(type, msg, extra))
    }

    private fun takeSnapshot(image: ImageProxy, s: Snap) {
        try {
            var bmp = image.toBitmap()
            val rot = image.imageInfo.rotationDegrees
            if (rot != 0) {
                val m = Matrix().apply { postRotate(rot.toFloat()) }
                val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                if (r !== bmp) bmp.recycle()
                bmp = r
            }
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 75, out)
            bmp.recycle()
            Notifier.sendImage(s.type, s.msg, out.toByteArray(), s.extra)
        } catch (e: Exception) {
            Notifier.send(s.type, s.msg, s.extra)
        }
    }

    private fun batteryPct(): Int = try {
        val bm = getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
        bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
    } catch (_: Exception) { -1 }

    private fun hasPerm(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
}
