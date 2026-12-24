package com.heybaby.assistant

import android.Manifest
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.min

// =====================================================================
// भाग 1: लाइव डेटा शेयर और सेटिंग (Android 11 से 16 सुरक्षित)
// =====================================================================
object AppBus {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    var onUpdate: ((status: String, log: String?, running: Boolean) -> Unit)? = null

    fun send(status: String, log: String?, running: Boolean) {
        mainHandler.post { onUpdate?.invoke(status, log, running) }
    }
}

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("hey_baby_prefs", Context.MODE_PRIVATE)

    var geminiApiKey: String
        get() = sp.getString("gemini_api_key", "") ?: ""
        set(v) = sp.edit().putString("gemini_api_key", v.trim()).apply()

    var geminiModel: String
        get() = sp.getString("gemini_model", "gemini-4-hydrogen") ?: "gemini-4-hydrogen"
        set(v) = sp.edit().putString("gemini_model", v.trim().ifEmpty { "gemini-4-hydrogen" }).apply()

    var muteBeep: Boolean
        get() = sp.getBoolean("mute_beep", false)
        set(v) = sp.edit().putBoolean("mute_beep", v).apply()

    var lastCrash: String
        get() = sp.getString("last_crash", "") ?: ""
        set(v) = sp.edit().putString("last_crash", v).apply()
}

// =====================================================================
// भाग 2: मुख्य स्क्रीन (बटन, अनुमतियाँ, लाइव लॉग, AI सेटिंग)
// =====================================================================
class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_PERMS = 1001
    }

    private lateinit var prefs: Prefs
    private lateinit var statusBadge: TextView
    private lateinit var statusText: TextView
    private lateinit var permSummary: TextView
    private lateinit var logText: TextView
    private lateinit var logScroll: ScrollView
    private val logs = mutableListOf<String>()

    private val basicPermissions: Array<String> by lazy {
        val list = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_CONTACTS
        )
        if (Build.VERSION.SDK_INT >= 33) {
            list.add("android.permission.POST_NOTIFICATIONS")
        }
        list.toTypedArray()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)

        val oldHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            prefs.lastCrash = "${throwable.javaClass.simpleName}: ${throwable.message}"
            oldHandler?.uncaughtException(thread, throwable)
        }

        buildUi()

        if (prefs.lastCrash.isNotBlank()) {
            appendLog("पिछला क्रैश: ${prefs.lastCrash}")
            prefs.lastCrash = ""
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) {
            refreshChecklist()
            val micGranted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (micGranted) {
                appendLog("माइक्रोफोन की अनुमति मिल गई! अब '▶ शुरू' दबाएँ")
            } else {
                appendLog("माइक्रोफोन की अनुमति ज़रूरी है")
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshChecklist()
        AppBus.onUpdate = { status, log, isRunning ->
            statusText.text = status
            updateBadge(isRunning)
            if (!log.isNullOrBlank()) appendLog(log)
        }
    }

    override fun onPause() {
        super.onPause()
        AppBus.onUpdate = null
    }

    @Suppress("DEPRECATION")
    private fun buildUi() {
        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F4F6FA"))
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            v.setPadding(
                dp(16) + insets.systemWindowInsetLeft,
                dp(14) + insets.systemWindowInsetTop,
                dp(16) + insets.systemWindowInsetRight,
                dp(14) + insets.systemWindowInsetBottom
            )
            insets
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "Hey Baby v2.0"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111827"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val settingsBtn = Button(this).apply {
            text = "⚙ AI सेटिंग"
            setOnClickListener { showSettingsDialog() }
        }
        topBar.addView(title)
        topBar.addView(settingsBtn)
        root.addView(topBar)

        val statusCard = cardLayout(dp).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        statusBadge = TextView(this).apply {
            text = "🔴 बंद है"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#DC2626"))
        }
        statusText = TextView(this).apply {
            text = "पहले नीचे के 3 बटन ✅ करें, फिर शुरू दबाएँ"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#1F2937"))
            setPadding(0, dp(4), 0, dp(6))
        }
        val hints = TextView(this).apply {
            text = "बोलिए: \"हे बेबी, राहुल को कॉल करो\" • \"टॉर्च जलाओ\" • \"यूट्यूब खोलो\" • \"सुबह 6 बजे का अलार्म लगाओ\""
            textSize = 13f
            setTextColor(Color.parseColor("#4B5563"))
        }
        statusCard.addView(statusBadge)
        statusCard.addView(statusText)
        statusCard.addView(hints)
        root.addView(statusCard)

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val btnStart = Button(this).apply {
            text = "▶ शुरू"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { startAssistantSafely() }
        }
        val btnTalk = Button(this).apply {
            text = "🎤 बोलें"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { triggerWakeNow() }
        }
        val btnStop = Button(this).apply {
            text = "⏹ बंद"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                startService(Intent(this@MainActivity, ListenService::class.java).setAction(ListenService.ACTION_STOP))
            }
        }
        controls.addView(btnStart)
        controls.addView(btnTalk)
        controls.addView(btnStop)
        root.addView(controls)

        val permCard = cardLayout(dp).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        permSummary = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#374151"))
        }
        val permBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        val bBasic = Button(this).apply {
            text = "1. अनुमतियाँ"
            textSize = 11f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { askMissingBasicPermissions() }
        }
        val bOverlay = Button(this).apply {
            text = "2. Overlay"
            textSize = 11f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { openOverlaySettings() }
        }
        val bBattery = Button(this).apply {
            text = "3. Battery"
            textSize = 11f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { openBatterySettings() }
        }
        permBtns.addView(bBasic)
        permBtns.addView(bOverlay)
        permBtns.addView(bBattery)
        permCard.addView(permSummary)
        permCard.addView(permBtns)
        root.addView(permCard)

        val logCard = cardLayout(dp).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(10) }
        }
        val logHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logTitle = TextView(this).apply {
            text = "लाइव लॉग (माइक ने क्या सुना)"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111827"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val clearBtn = Button(this).apply {
            text = "Clear"
            textSize = 11f
            setOnClickListener {
                logs.clear()
                logText.text = "साफ कर दिया गया"
            }
        }
        logHeader.addView(logTitle)
        logHeader.addView(clearBtn)

        logText = TextView(this).apply {
            text = "तैयार..."
            textSize = 12f
            setTextColor(Color.parseColor("#1F2937"))
            typeface = Typeface.MONOSPACE
        }
        logScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(logText)
        }
        logCard.addView(logHeader)
        logCard.addView(logScroll)
        root.addView(logCard)

        setContentView(root)
    }

    private fun cardLayout(dp: (Int) -> Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#E5E7EB"))
            }
        }
    }

    private fun updateBadge(running: Boolean) {
        if (running) {
            statusBadge.text = "🟢 चालू है"
            statusBadge.setTextColor(Color.parseColor("#16A34A"))
        } else {
            statusBadge.text = "🔴 बंद है"
            statusBadge.setTextColor(Color.parseColor("#DC2626"))
        }
    }

    private fun startAssistantSafely() {
        val missing = basicPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMS)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            appendLog("Error: फोन में Google Speech Service चालू नहीं है")
            return
        }
        ContextCompat.startForegroundService(
            this, Intent(this, ListenService::class.java).setAction(ListenService.ACTION_START)
        )
    }

    private fun triggerWakeNow() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            askMissingBasicPermissions()
            return
        }
        ContextCompat.startForegroundService(
            this, Intent(this, ListenService::class.java).setAction(ListenService.ACTION_WAKE_NOW)
        )
    }

    private fun askMissingBasicPermissions() {
        val missing = basicPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) appendLog("सभी बेसिक अनुमतियाँ पहले से चालू हैं ✅")
        else ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMS)
    }

    private fun openOverlaySettings() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            appendLog("फोन सेटिंग > Display over other apps में अनुमति दें")
        }
    }

    private fun openBatterySettings() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            appendLog("फोन सेटिंग > Battery > Unrestricted चुनें")
        }
    }

    private fun refreshChecklist() {
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val contacts = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        val call = ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val overlay = if (Build.VERSION.SDK_INT >= 23) Settings.canDrawOverlays(this) else true
        val battery = if (Build.VERSION.SDK_INT >= 23) {
            (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)
        } else true

        permSummary.text = buildString {
            append(if (mic) "✅ Mic  " else "⚠️ Mic  ")
            append(if (contacts) "✅ Contacts  " else "⚠️ Contacts  ")
            append(if (call) "✅ Call\n" else "⚠️ Call\n")
            append(if (overlay) "✅ Overlay  " else "⚠️ Overlay (कॉल/ऐप के लिए)  ")
            append(if (battery) "✅ Battery" else "⚠️ Battery छूट दें")
        }
    }

    private fun showSettingsDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }
        val keyInput = EditText(this).apply {
            hint = "Gemini API Key (aistudio.google.com)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.geminiApiKey)
        }
        val modelInput = EditText(this).apply {
            hint = "Model (जैसे: gemini-4-hydrogen)"
            setText(prefs.geminiModel)
        }
        val muteCheck = CheckBox(this).apply {
            text = "माइक की बीप बंद करने की कोशिश करें"
            isChecked = prefs.muteBeep
        }
        container.addView(keyInput)
        container.addView(modelInput)
        container.addView(muteCheck)

        AlertDialog.Builder(this)
            .setTitle("Hey Baby सेटिंग")
            .setView(container)
            .setPositiveButton("सेव करें") { _, _ ->
                prefs.geminiApiKey = keyInput.text.toString()
                prefs.geminiModel = modelInput.text.toString()
                prefs.muteBeep = muteCheck.isChecked
                appendLog("सेटिंग सेव हो गई ✅")
            }
            .setNegativeButton("रद्द करें", null)
            .show()
    }

    private fun appendLog(msg: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        logs.add("[$time] $msg")
        if (logs.size > 40) logs.removeAt(0)
        logText.text = logs.joinToString("\n")
        logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }
}

// =====================================================================
// भाग 3: बैकग्राउंड सर्विस
// =====================================================================
class ListenService : Service(), RecognitionListener, TextToSpeech.OnInitListener {

    companion object {
        const val ACTION_START = "com.heybaby.assistant.START"
        const val ACTION_STOP = "com.heybaby.assistant.STOP"
        const val ACTION_WAKE_NOW = "com.heybaby.assistant.WAKE_NOW"
        private const val CHANNEL_ID = "hey_baby_channel"
        private const val NOTIF_ID = 101
    }

    private lateinit var prefs: Prefs
    private lateinit var brain: CommandBrain
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val hindi = Locale("hi", "IN")

    private var running = false
    private var speaking = false
    private var processing = false
    private var awake = false
    private var awakeUntil = 0L
    private var consecutiveErrors = 0
    private var mutedByUs = false

    private val listenTask = Runnable { listen() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        brain = CommandBrain(this, prefs)
        tts = TextToSpeech(this, this)
        initRecognizer()
    }

    private fun initRecognizer() {
        try { recognizer?.destroy() } catch (_: Exception) {}
    
