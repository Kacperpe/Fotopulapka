package pl.kacperpe.fotopulapka

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.text.SimpleDateFormat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var statusView: TextView
    private lateinit var sensLabel: TextView
    private lateinit var sensBar: SeekBar
    private lateinit var torchSwitch: SwitchCompat
    private lateinit var armButton: Button
    private lateinit var batteryButton: Button
    private lateinit var quitButton: Button
    private lateinit var listView: ListView
    private lateinit var blackout: FrameLayout
    private lateinit var blackoutText: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var entries: List<EventLog.Entry> = emptyList()
    private lateinit var adapter: ArrayAdapter<String>
    private var attachedTo: TrapService? = null
    private var lastTouch = 0L
    private var batteryAsked = false
    private val dateFmt = SimpleDateFormat("dd.MM HH:mm:ss", Locale("pl"))

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            handler.postDelayed(this, 500)
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { startServiceIfAllowed() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        batteryAsked = savedInstanceState?.getBoolean("batteryAsked") ?: false
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        previewView = findViewById(R.id.preview)
        statusView = findViewById(R.id.status)
        sensLabel = findViewById(R.id.sensLabel)
        sensBar = findViewById(R.id.sens)
        torchSwitch = findViewById(R.id.torchSwitch)
        armButton = findViewById(R.id.armButton)
        batteryButton = findViewById(R.id.batteryButton)
        quitButton = findViewById(R.id.quitButton)
        listView = findViewById(R.id.eventList)
        blackout = findViewById(R.id.blackout)
        blackoutText = findViewById(R.id.blackoutText)

        val pad = (12 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.content)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left + pad, bars.top + pad, bars.right + pad, bars.bottom + pad)
            insets
        }

        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        TrapService.sensitivity = prefs.getInt("sens", 6)
        TrapService.torchOnRecord = prefs.getBoolean("torch", false)
        TrapService.orientMode = prefs.getInt("orient", 0)
        applyScreenOrientation()
        val orientGroup = findViewById<RadioGroup>(R.id.orientGroup)
        orientGroup.check(
            when (TrapService.orientMode) {
                1 -> R.id.orientPortrait
                2 -> R.id.orientLandscape
                else -> R.id.orientAuto
            }
        )
        orientGroup.setOnCheckedChangeListener { _, id ->
            val mode = when (id) {
                R.id.orientPortrait -> 1
                R.id.orientLandscape -> 2
                else -> 0
            }
            if (mode == TrapService.orientMode) return@setOnCheckedChangeListener
            TrapService.orientMode = mode
            prefs.edit().putInt("orient", mode).apply()
            TrapService.instance?.applyRotation()
            applyScreenOrientation()
        }
        sensBar.progress = TrapService.sensitivity - 1
        torchSwitch.isChecked = TrapService.torchOnRecord
        updateSensLabel()

        sensBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                TrapService.sensitivity = p + 1
                prefs.edit().putInt("sens", p + 1).apply()
                updateSensLabel()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        torchSwitch.setOnCheckedChangeListener { _, checked ->
            TrapService.torchOnRecord = checked
            prefs.edit().putBoolean("torch", checked).apply()
        }

        armButton.setOnClickListener {
            val svc = TrapService.instance
            if (svc == null) {
                requestPermsAndStart()
            } else if (svc.isArmed()) {
                svc.disarm()
                hideBlackout()
            } else {
                svc.arm()
                lastTouch = SystemClock.elapsedRealtime()
                if (!batteryAsked && !isIgnoringBattery()) {
                    batteryAsked = true
                    askBatteryExemption()
                }
            }
        }
        batteryButton.setOnClickListener { askBatteryExemption() }
        quitButton.setOnClickListener {
            TrapService.stop(this)
            hideBlackout()
        }
        blackout.setOnClickListener { hideBlackout() }

        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf<String>())
        listView.adapter = adapter
        listView.setOnItemClickListener { _, _, pos, _ ->
            val e = entries.getOrNull(pos) ?: return@setOnItemClickListener
            try {
                startActivity(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(Uri.parse(e.uri), "video/mp4")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                )
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "Brak odtwarzacza – otwórz w Galerii: Movies/Fotopulapka", Toast.LENGTH_LONG).show()
            }
        }

        lastTouch = SystemClock.elapsedRealtime()
        requestPermsAndStart()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("batteryAsked", batteryAsked)
    }

    override fun onStart() {
        super.onStart()
        handler.post(ticker)
    }

    override fun onStop() {
        handler.removeCallbacks(ticker)
        attachedTo?.detachPreview()
        attachedTo = null
        super.onStop()
    }

    override fun onDestroy() {
        // Jeśli nie czuwamy – zwolnij kamerę. Jeśli czuwamy, usługa działa dalej bez aktywności.
        val svc = TrapService.instance
        if (isFinishing && svc != null && !svc.isArmed()) TrapService.stop(this)
        super.onDestroy()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        lastTouch = SystemClock.elapsedRealtime()
        return super.dispatchTouchEvent(ev)
    }

    // ---------- uprawnienia ----------

    private fun requestPermsAndStart() {
        val need = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT <= 28) need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val missing = need.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startServiceIfAllowed() else permLauncher.launch(missing.toTypedArray())
    }

    private fun startServiceIfAllowed() {
        val cam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val storageOk = Build.VERSION.SDK_INT > 28 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        if (!cam || !storageOk) {
            statusView.text = "Brak zgody na kamerę/zapis – nadaj uprawnienia w ustawieniach aplikacji"
            return
        }
        if (TrapService.instance == null) TrapService.start(this)
    }

    // ---------- bateria ----------

    private fun isIgnoringBattery(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun askBatteryExemption() {
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "Wyłącz optymalizację baterii dla tej aplikacji w ustawieniach", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------- UI ----------

    /** Ekran obraca się razem z wybraną orientacją nagrania. */
    private fun applyScreenOrientation() {
        val want = when (TrapService.orientMode) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        }
        if (requestedOrientation != want) requestedOrientation = want
    }

    private fun updateSensLabel() {
        sensLabel.text = "Czułość: ${TrapService.sensitivity}/10 (wyżej = łapie mniejsze ruchy, ale więcej fałszywych alarmów)"
    }

    private fun showBlackout() {
        blackout.visibility = View.VISIBLE
        setBrightness(0.01f)
    }

    private fun hideBlackout() {
        blackout.visibility = View.GONE
        setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        lastTouch = SystemClock.elapsedRealtime()
    }

    private fun setBrightness(v: Float) {
        val lp = window.attributes
        lp.screenBrightness = v
        window.attributes = lp
    }

    private fun tick() {
        val svc = TrapService.instance
        val clips = EventLog.all(this)
        if (clips.size != entries.size || (clips.firstOrNull()?.time != entries.firstOrNull()?.time)) {
            entries = clips
            adapter.clear()
            adapter.addAll(clips.map { "${dateFmt.format(it.time)}  •  ${it.seconds} s" })
        }
        val count = "Klipów: ${clips.size}"

        if (svc == null) {
            statusView.text = "Kamera wyłączona"
            armButton.text = "Włącz kamerę"
            blackoutText.text = ""
            attachedTo = null
            if (blackout.visibility == View.VISIBLE) hideBlackout()
            return
        }

        if (attachedTo !== svc) {
            svc.attachPreview(previewView.surfaceProvider)
            attachedTo = svc
        }

        val st = svc.statusText()
        statusView.text = "$st  •  $count"
        blackoutText.text = "$st\n$count\n\n(dotknij, aby wyjść)"
        armButton.text = if (svc.isArmed()) "Rozbrój" else "Uzbrój (${TrapService.ARM_DELAY_MS / 1000} s na wyjście)"
        batteryButton.visibility = if (isIgnoringBattery()) View.GONE else View.VISIBLE

        if (svc.isArmed() && blackout.visibility != View.VISIBLE &&
            SystemClock.elapsedRealtime() - lastTouch > 20_000
        ) {
            showBlackout()
        }
    }
}
