package com.memorylink.photoframe

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.animation.ValueAnimator
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.PowerManager
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.LruCache
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.ceil
import java.io.File
import java.math.BigInteger
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * The photoframe. First launch (or long-press on the frame) shows a single
 * field: the HTTPS URL of the server. After that it polls the server and
 * shows whatever it is told to show, fullscreen.
 */
class MainActivity : Activity() {

    private lateinit var frameView: ImageView
    private lateinit var nextFrameView: ImageView
    private lateinit var transition3D: Transition3DView
    private lateinit var backdropView: ImageView
    private lateinit var backdropDim: View
    private lateinit var configView: View
    private lateinit var urlInput: EditText
    private lateinit var connectBtn: Button
    private lateinit var statusView: TextView
    private lateinit var splashView: ImageView
    // On top of the splash during the change, inside its picture frame, from
    // the Droste image to the last photo.
    private lateinit var splashOverlay: ImageView
    private lateinit var pidView: TextView
    private lateinit var versionView: TextView
    private lateinit var ownerView: TextView
    private lateinit var clockView: View
    private lateinit var clockTime: TextView
    private lateinit var clockDate: TextView
    private lateinit var captionView: TextView
    private var captionsEnabled = false
    private lateinit var browseView: BrowseView
    private lateinit var browseLabel: TextView
    private lateinit var browseBack: ImageButton
    private lateinit var browseResume: TextView
    private lateinit var browseTagBar: HorizontalScrollView
    private lateinit var browseTagRow: LinearLayout

    private var clockEnabled = false
    @Volatile
    private var blurEnabled = false

    /** fill, fit, blur or pan (see DISPLAY_MODES). UI thread. */
    private var displayMode = "fit"
    /** Around a whole photo in "fit" mode; elsewhere the background stays black. */
    private var borderColor = Color.BLACK
    private var panAnimator: ValueAnimator? = null

    /** One pan across the photo takes this long (the slideshow interval). */
    @Volatile
    private var panSeconds = 30

    /** Screen size in pixels as the tablet is held now; sent to the server. */
    @Volatile
    private var screenWidth = 0

    @Volatile
    private var screenHeight = 0

    // ---- Sleeping ------------------------------------------------------------
    // The frame sleeps on a nightly schedule (in its own local time) and on
    // Sleep/Wake commands from the web page; a touch wakes it. Whichever of
    // these happened last decides, except that a scheduled switch overrides
    // anything from before it.

    @Volatile
    private var sleeping = false

    /** True when the screen was really switched off (device owner only). */
    private var sleepingReal = false
    private var sleepStartedAt = 0L
    private var sleepAtMin = -1
    private var wakeAtMin = -1
    private var sleepCmd: String? = null
    private var sleepCmdId = 0L
    private var sleepCmdAt = 0L
    private var touchWakeAt = 0L
    private lateinit var sleepView: View
    private val sleepHandler = Handler(Looper.getMainLooper())
    private val sleepTicker = object : Runnable {
        override fun run() {
            evaluateSleep()
            sleepHandler.postDelayed(this, SLEEP_CHECK_MS)
        }
    }

    /** auto, portrait or landscape (from the server). UI thread. */
    private var orientationLock = "auto"

    /** The splash artwork in use; chosen from how the tablet is held. */
    private var splashLandscape = false
    private var splashShownAt = 0L
    private var backdropBitmap: Bitmap? = null
    private var appVersionCode = 0L
    private var appVersionName = "?"

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var bleScanner: BluetoothLeScanner? = null
    private var bluetoothScanning = false
    private var bluetoothPermissionRequested = false
    private var bluetoothEnableAsked = false
    private val bluetoothResults = LinkedHashMap<String, BluetoothSeen>()
    private val bluetoothHandler = Handler(Looper.getMainLooper())
    private val bluetoothScanRunnable = Runnable { beginBluetoothScan() }
    private val bluetoothStopRunnable = Runnable { finishBluetoothScan() }
    private val bluetoothScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            recordBluetoothResult(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>?) {
            results?.forEach { recordBluetoothResult(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            bluetoothScanning = false
            Log.w("MemoryLink", "Bluetooth scan failed: $errorCode")
            bluetoothHandler.removeCallbacks(bluetoothStopRunnable)
            bluetoothHandler.postDelayed(bluetoothScanRunnable, BLUETOOTH_INTERVAL_MS)
        }
    }
    private val clockHandler = Handler(Looper.getMainLooper())
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("EEE d MMM", Locale.getDefault())
    private val clockTicker = object : Runnable {
        override fun run() {
            updateClockText()
            clockHandler.postDelayed(this, 15000L)
        }
    }

    private var client: FrameClient? = null
    private var frameThread: Thread? = null

    @Volatile
    private var running = false

    // Keep at most two decoded frames. The frame only ever displays one image
    // at a time, and this device's heap is too small to hold the whole library
    // (a full 1080x1920 bitmap alone is ~8 MB).
    // The last decoded photos. On Android 7 and older, a bitmap's pixels are
    // freed only some time after it becomes garbage (two collections and a
    // cleanup thread later), so with an 8 MB photo every few seconds the heap
    // filled up and the frame stopped after about ten photos. Photos that
    // leave the cache are therefore recycled explicitly, once they are no
    // longer on screen.
    private val bitmapCache = object : LruCache<String, Bitmap>(2) {
        override fun entryRemoved(evicted: Boolean, key: String, oldValue: Bitmap, newValue: Bitmap?) {
            if (oldValue !== newValue) releaseLater(oldValue)
        }
    }
    private val releaseHandler = Handler(Looper.getMainLooper())

    /** Recycle [bmp] a little later, unless it is (still or again) in use by then. */
    private fun releaseLater(bmp: Bitmap) {
        releaseHandler.postDelayed({
            val inUse = isOnScreen(bmp) || bitmapCache.snapshot().values.any { it === bmp }
            if (!inUse && !bmp.isRecycled) bmp.recycle()
        }, RELEASE_DELAY_MS)
    }

    private fun isOnScreen(bmp: Bitmap): Boolean =
        arrayOf(frameView, nextFrameView, backdropView, splashView).any { view ->
            (view.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap === bmp
        }

    /** Note the heap use in the log, to spot memory trouble from a logcat. */
    private fun logMemory(what: String) {
        val rt = Runtime.getRuntime()
        val used = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
        Log.i("MemoryLink", "$what: heap ${used} MB used of ${rt.maxMemory() / (1024 * 1024)} MB")
    }

    @Volatile
    private var currentUrl: String? = null

    /** The photo actually on screen (UI thread only). */
    private var screenUrl: String? = null
        set(value) {
            field = value
            updateCaption()
        }

    // Downloaded originals are kept on disk so they survive restarts and
    // slideshow intervals do not refetch them from the server.
    private val imageDir by lazy { File(cacheDir, "images").apply { mkdirs() } }
    private val random = Random()
    private var permissionPromptedFor = 0L

    @Volatile
    private var enabledTransitions: List<String> = emptyList()

    private val prefs by lazy { getSharedPreferences(FramePrefs.NAME, MODE_PRIVATE) }

    /** Stable identity of this installation; generated once and kept over updates. */
    private val frameId: String by lazy { FramePrefs.ensureFrameId(prefs) }

    // ---- Browsing ("offline mode") ------------------------------------------
    // Swiping or pinching on the frame takes it out of the slideshow. The
    // slideshow comes back after BROWSE_TIMEOUT_MS without a touch, but that
    // time only runs while the server can be reached: away from home the frame
    // stays in browsing mode for as long as it is used.

    @Volatile
    private var browsing = false

    @Volatile
    private var browseDeadline = 0L

    /** Set when browsing ends, so the frame loop shows the slideshow again at once. */
    @Volatile
    private var resumeSlideshow = false

    /**
     * The photo on screen when browsing ended (its id; -1: none): the
     * slideshow carries on from it, as a music player resumes from where you
     * are, instead of going back to where it was when browsing started.
     */
    @Volatile
    private var resumeFromId = -1L

    /** Last successful exchange with the server (elapsedRealtime). */
    @Volatile
    private var lastContactAt = 0L

    // What the frame knows, kept on disk so it is also there without a server:
    // the slideshow's selection and every photo in gallery order.
    @Volatile
    private var knownPlaylist: List<ImageRef> = emptyList()

    @Volatile
    private var knownLibrary: List<ImageRef> = emptyList()

    // The last known slideshow settings, so the frame can carry on by itself
    // (also after a restart) when it can't reach the server.
    @Volatile
    private var knownMode = "slideshow"

    @Volatile
    private var knownSingle: ImageRef? = null

    @Volatile
    private var knownRandom = false

    @Volatile
    private var knownInterval = 30

    @Volatile
    private var knownVersion = -1L

    // UI thread only.
    private var browseAll: List<ImageRef> = emptyList()
    private var browseItems: List<ImageRef> = emptyList()
    private var browseTag: String? = null
    private var browseIndex = -1
    private var openedFromGrid = false
    private var gridColumns = BrowseView.MIN_COLUMNS
    private var browseRequest = 0

    private val browseExecutor = Executors.newSingleThreadExecutor()
    private val browseHandler = Handler(Looper.getMainLooper())
    private val browseTimeoutCheck = Runnable { checkBrowseTimeout() }
    private val hideBrowseLabel = Runnable {
        browseLabel.animate().alpha(0f).setDuration(400)
            .withEndAction { browseLabel.visibility = View.GONE }
    }

    // Thumbnails for the grid, decoded small from the photos on disk.
    private val thumbCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8).coerceAtMost(32L * 1024 * 1024).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val thumbLoading = HashSet<String>()
    private val thumbFailed = HashSet<String>()
    private val thumbExecutor = Executors.newFixedThreadPool(2)

    // Downloads of the same file must not overlap (they share a .part file).
    private val downloadLock = Any()
    private val prefetching = AtomicBoolean(false)

    @Volatile
    private var prefetchAgain = false

    @Volatile
    private var lastPrefetchAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        frameView = findViewById(R.id.frameView)
        nextFrameView = findViewById(R.id.frameViewNext)
        transition3D = findViewById(R.id.transition3D)
        backdropView = findViewById(R.id.backdropView)
        backdropDim = findViewById(R.id.backdropDim)
        configView = findViewById(R.id.configView)
        urlInput = findViewById(R.id.urlInput)
        connectBtn = findViewById(R.id.connectBtn)
        statusView = findViewById(R.id.statusView)
        splashView = findViewById(R.id.splashView)
        splashOverlay = findViewById(R.id.splashOverlay)
        pidView = findViewById(R.id.pidView)
        versionView = findViewById(R.id.versionView)
        ownerView = findViewById(R.id.ownerView)
        clockView = findViewById(R.id.clockView)
        clockTime = findViewById(R.id.clockTime)
        clockDate = findViewById(R.id.clockDate)
        captionView = findViewById(R.id.captionView)
        browseView = findViewById(R.id.browseView)
        startUiWatchdog()
        browseLabel = findViewById(R.id.browseLabel)
        browseBack = findViewById(R.id.browseBack)
        browseTagBar = findViewById(R.id.browseTagBar)
        browseTagRow = findViewById(R.id.browseTagRow)
        sleepView = findViewById(R.id.sleepView)
        sleepView.setOnClickListener {
            // A touch wakes the frame until the next scheduled sleep.
            touchWakeAt = System.currentTimeMillis()
            evaluateSleep()
        }
        loadSleepSettings()
        sleepHandler.postDelayed(sleepTicker, SLEEP_CHECK_MS)
        browseBack.setOnClickListener {
            touchBrowse()
            openGrid()
        }
        browseResume = findViewById(R.id.browseResume)
        // Leave browsing at once: back to the slideshow, or to the photo
        // chosen with "Show on frame".
        browseResume.setOnClickListener { endBrowse() }
        browseView.listener = browseListener
        browseView.thumbs = BrowseView.ThumbSource { ref, width, height -> thumbFor(ref, width, height) }
        pidView.text = "PID: ${Process.myPid()}"
        loadAppVersion()
        versionView.text = appVersionLabel() + "\nFrame ID: " + frameId
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        ownerView.text = if (dpm.isDeviceOwnerApp(packageName)) {
            "Device owner: yes — silent updates"
        } else {
            "Device owner: no"
        }
        updateClockText()
        clockHandler.post(clockTicker)

        // Show the artwork that matches how the tablet is held right now. The
        // app never asks for an orientation, so the splash doesn't rotate the
        // screen. Show it briefly, then fade it away over whatever is behind it.
        // A lock set on the server holds even when the frame starts without it.
        applyOrientationLock(prefs.getString(FramePrefs.ORIENTATION_LOCK, "auto") ?: "auto")
        measureScreen()
        // Black until the screen has the orientation the lock asks for; then
        // the splash, for at least SPLASH_MIN_MS.
        splashView.setImageDrawable(null)
        splashView.setBackgroundColor(Color.BLACK)
        startSplashWhenOriented(SystemClock.elapsedRealtime())

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Stay reachable with the screen off (power button, night sleep).
        holdAwakeLocks()
        KeepOnlineService.start(this)

        // Follow the screen going off and on (power button), so the server
        // can show the frame as asleep.
        screenIsOff = !(getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        registerReceiver(
            screenReceiver,
            android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            },
        )

        connectBtn.setOnClickListener {
            val url = urlInput.text.toString().trim().trimEnd('/')
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                setStatus("URL must start with http:// or https://")
                return@setOnClickListener
            }
            prefs.edit().putString(FramePrefs.SERVER_URL, url).apply()
            startFrame(url)
        }

        findViewById<Button>(R.id.settingsBtn).setOnClickListener {
            openSystemSettings()
        }
        findViewById<Button>(R.id.appsBtn).setOnClickListener {
            showAppLauncher()
        }
        findViewById<Button>(R.id.keyboardBtn).setOnClickListener {
            showKeyboardPicker()
        }
        findViewById<Button>(R.id.launcherBtn).setOnClickListener {
            setAsLauncher()
        }
        findViewById<Button>(R.id.resumeBtn).setOnClickListener {
            val saved = prefs.getString(FramePrefs.SERVER_URL, null)
            if (saved.isNullOrBlank()) {
                setStatus("Enter the server URL first")
            } else {
                startFrame(saved)
            }
        }

        // Long-pressing the frame to reconfigure is handled by browseListener,
        // because the browse layer on top of the photo receives the touches.

        val saved = prefs.getString(FramePrefs.SERVER_URL, null)
        if (saved.isNullOrBlank()) showConfig() else startFrame(saved)
    }

    private fun appVersionLabel() = "Version $appVersionName ($appVersionCode)"

    @Suppress("DEPRECATION")
    private fun loadAppVersion() {
        val info = packageManager.getPackageInfo(packageName, 0)
        appVersionName = info.versionName ?: "?"
        appVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
    }

    private fun isLandscapeNow(): Boolean {
        val metrics = resources.displayMetrics
        return metrics.widthPixels > metrics.heightPixels
    }

    private var splashStarted = false

    /**
     * Show the splash once the screen has the locked orientation (or after
     * SPLASH_ORIENTATION_WAIT_MS, whatever it has then), so it doesn't turn
     * halfway; from then on it stays at least SPLASH_MIN_MS.
     */
    private fun startSplashWhenOriented(since: Long) {
        if (splashStarted || splashView.visibility != View.VISIBLE) return
        val waited = SystemClock.elapsedRealtime() - since
        if (!orientationMatches() && waited < SPLASH_ORIENTATION_WAIT_MS) {
            splashView.postDelayed({ startSplashWhenOriented(since) }, 100L)
            return
        }
        if (!orientationMatches()) {
            Log.w("MemoryLink", "Splash: screen still not $orientationLock after ${waited} ms; showing it anyway")
        }
        splashStarted = true
        splashLandscape = isLandscapeNow()
        // Still black: the splash appears when its Droste image is ready.
        drosteSplash()
    }

    // The splash is visible (its minimum time runs from splashShownAt).
    private var splashShowing = false

    /**
     * Put the splash image up ([image] null: the plain artwork, only when the
     * Droste image takes too long); the first time, start its minimum time.
     */
    private fun showSplashImage(image: Bitmap?) {
        if (image != null) {
            splashView.setImageBitmap(image)
        } else if (!splashShowing) {
            splashView.setImageResource(splashResource())
        }
        if (!splashShowing) {
            splashShowing = true
            splashShownAt = SystemClock.elapsedRealtime()
            splashView.postDelayed({ hideSplashWhenReady() }, SPLASH_MIN_MS)
        }
    }

    private fun splashResource(): Int =
        if (splashLandscape) R.drawable.splash_landscape else R.drawable.splash_portrait

    /**
     * Fade the splash out. While the tablet is still looking for a network,
     * keep it up to SPLASH_WIFI_EXTRA_MS longer.
     */
    private fun hideSplashWhenReady() {
        if (splashView.visibility != View.VISIBLE) return
        val waited = SystemClock.elapsedRealtime() - splashShownAt
        if (!networkAvailable() && waited < SPLASH_MIN_MS + SPLASH_WIFI_EXTRA_MS) {
            splashView.postDelayed({ hideSplashWhenReady() }, 500L)
            return
        }
        fadeSplash()
    }

    private fun fadeSplash() {
        splashOverlay.animate().cancel()
        if (splashOverlay.visibility == View.VISIBLE) {
            splashOverlay.animate().alpha(0f).setDuration(450)
                .withEndAction { hideSplashOverlay() }
        }
        splashView.animate()
            .alpha(0f)
            .setDuration(450)
            .withEndAction {
                splashView.visibility = View.GONE
                // Release the full-screen splash bitmap after the fade.
                splashView.setImageDrawable(null)
            }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        Log.i("MemoryLink", "Screen turned: ${orientationReport()}")
        // Turned while the splash is up: switch to the matching artwork.
        val landscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (splashStarted && splashView.visibility == View.VISIBLE && landscape != splashLandscape) {
            splashLandscape = landscape
            // Black (not the plain artwork) until the turned Droste image is ready.
            splashView.setImageDrawable(null)
            drosteSplash()
        }
        // The pan depends on the screen's shape.
        frameView.post { refreshPan() }
        // Tell the server right away, so the web page can follow the turn.
        val before = screenWidth to screenHeight
        measureScreen()
        if (before != (screenWidth to screenHeight)) {
            val c = client
            if (c != null) {
                val w = screenWidth
                val h = screenHeight
                Thread {
                    try {
                        c.reportHeartbeat(appVersionCode, appVersionName, w, h, asleepForServer())
                    } catch (e: Exception) {
                        // The next poll reports it anyway.
                    }
                }.start()
            }
        }
    }

    private fun parseMinutes(value: String?): Int {
        val parts = value?.split(":") ?: return -1
        if (parts.size != 2) return -1
        val h = parts[0].toIntOrNull() ?: return -1
        val m = parts[1].toIntOrNull() ?: return -1
        return if (h in 0..23 && m in 0..59) h * 60 + m else -1
    }

    private fun loadSleepSettings() {
        sleepAtMin = parseMinutes(prefs.getString(FramePrefs.SLEEP_AT, null))
        wakeAtMin = parseMinutes(prefs.getString(FramePrefs.WAKE_AT, null))
        sleepCmd = prefs.getString(FramePrefs.SLEEP_CMD, null)
        sleepCmdId = prefs.getLong(FramePrefs.SLEEP_CMD_ID, 0L)
        sleepCmdAt = prefs.getLong(FramePrefs.SLEEP_CMD_AT, 0L)
    }

    /** New sleep settings from the server (UI thread). */
    private fun applySleepInfo(info: SleepInfo) {
        val editor = prefs.edit()
        val sleepAt = parseMinutes(info.sleepAt)
        val wakeAt = parseMinutes(info.wakeAt)
        if (sleepAt != sleepAtMin || wakeAt != wakeAtMin) {
            sleepAtMin = sleepAt
            wakeAtMin = wakeAt
            editor.putString(FramePrefs.SLEEP_AT, info.sleepAt ?: "")
                .putString(FramePrefs.WAKE_AT, info.wakeAt ?: "")
        }
        if (info.commandId != sleepCmdId) {
            val fresh = sleepCmdId != 0L || info.commandAgeSeconds?.let { it < 60L } == true
            sleepCmdId = info.commandId
            sleepCmd = info.command
            // "Wake" from the web app while the screen was switched off by
            // hand (power button): the schedule thinks the frame is awake, so
            // switch the screen on here.
            if (fresh && info.command == "wake" && screenIsOff) {
                Log.i("MemoryLink", "Wake command while the screen is off: switching it on")
                screenOn()
            }
            val age = (info.commandAgeSeconds ?: 0L) * 1000L
            sleepCmdAt = System.currentTimeMillis() - age
            editor.putString(FramePrefs.SLEEP_CMD, sleepCmd ?: "")
                .putLong(FramePrefs.SLEEP_CMD_ID, sleepCmdId)
                .putLong(FramePrefs.SLEEP_CMD_AT, sleepCmdAt)
        }
        editor.apply()
        evaluateSleep()
    }

    /** Whether the schedule says "asleep" now; null without a schedule. */
    private fun scheduledAsleep(now: java.util.Calendar): Boolean? {
        val s = sleepAtMin
        val w = wakeAtMin
        if (s < 0 || w < 0 || s == w) return null
        val m = now.get(java.util.Calendar.HOUR_OF_DAY) * 60 + now.get(java.util.Calendar.MINUTE)
        return if (s < w) m in s until w else m >= s || m < w
    }

    /** Wall-clock time of the last scheduled switch; null without a schedule. */
    private fun lastScheduledSwitch(nowMs: Long): Long? {
        if (sleepAtMin < 0 || wakeAtMin < 0 || sleepAtMin == wakeAtMin) return null
        var latest = Long.MIN_VALUE
        for (minutes in intArrayOf(sleepAtMin, wakeAtMin)) {
            val c = java.util.Calendar.getInstance()
            c.timeInMillis = nowMs
            c.set(java.util.Calendar.HOUR_OF_DAY, minutes / 60)
            c.set(java.util.Calendar.MINUTE, minutes % 60)
            c.set(java.util.Calendar.SECOND, 0)
            c.set(java.util.Calendar.MILLISECOND, 0)
            if (c.timeInMillis > nowMs) c.add(java.util.Calendar.DAY_OF_MONTH, -1)
            latest = maxOf(latest, c.timeInMillis)
        }
        return latest
    }

    /** Decide whether the frame should sleep now, and do it. UI thread. */
    private fun evaluateSleep() {
        if (!running || frameView.visibility != View.VISIBLE) return
        val nowMs = System.currentTimeMillis()
        val now = java.util.Calendar.getInstance()
        var want = scheduledAsleep(now) ?: false
        var newest = lastScheduledSwitch(nowMs) ?: Long.MIN_VALUE
        val cmd = sleepCmd
        if (cmd != null && sleepCmdAt > newest) {
            want = cmd == "sleep"
            newest = sleepCmdAt
        }
        if (touchWakeAt > newest) want = false
        if (want != sleeping) {
            if (want) goToSleep() else wakeUp()
        }
    }

    private fun goToSleep() {
        endBrowse()
        sleeping = true
        sleepStartedAt = SystemClock.elapsedRealtime()
        panAnimator?.cancel()
        sleepView.visibility = View.VISIBLE
        statusView.visibility = View.GONE
        applyClockVisibility()
        setWindowBrightness(0f)
        sleepingReal = screenOff()
        reportSleepState()
    }

    private fun wakeUp() {
        sleeping = false
        sleepView.visibility = View.GONE
        setWindowBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        if (sleepingReal) screenOn()
        sleepingReal = false
        resumeSlideshow = true
        wakeSlides()
        applyClockVisibility()
        refreshPan()
        reportSleepState()
    }

    private fun setWindowBrightness(value: Float) {
        val attributes = window.attributes
        attributes.screenBrightness = value
        window.attributes = attributes
    }

    /**
     * Switch the screen really off; only possible when the app is the device
     * owner. Otherwise the frame just shows black at the lowest brightness.
     */
    private fun screenOff(): Boolean {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(packageName)) return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    // Wake straight into the frame, not onto a lock screen.
                    dpm.setKeyguardDisabled(ComponentName(this, AdminReceiver::class.java), true)
                } catch (e: Exception) {
                    // A screen lock with a PIN keeps the lock screen; fine.
                }
            }
            dpm.lockNow()
            true
        } catch (e: SecurityException) {
            Log.w("MemoryLink", "Cannot switch the screen off; showing black instead", e)
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun screenOn() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE,
            "memorylink:wake",
        )
        wakeLock.acquire(5_000L)
    }

    // Keep the processor and Wi-Fi running while the screen is off: without
    // these Android suspends the processor and puts Wi-Fi to sleep, and the
    // frame drops off the server. The frame runs on wall power, so the extra
    // power use doesn't matter.
    private var cpuLock: PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    @Suppress("DEPRECATION")
    private fun holdAwakeLocks() {
        try {
            if (cpuLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "memorylink:online").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE)
                    as android.net.wifi.WifiManager
                wifiLock = wm.createWifiLock(
                    android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                    "memorylink:online",
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
            Log.i("MemoryLink", "Holding wake and Wi-Fi locks: the frame stays online with the screen off")
        } catch (e: Exception) {
            Log.w("MemoryLink", "Could not hold the wake or Wi-Fi lock", e)
        }
    }

    private fun releaseAwakeLocks() {
        try {
            cpuLock?.let { if (it.isHeld) it.release() }
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            // Released already.
        }
        cpuLock = null
        wifiLock = null
    }

    // The screen is off, whatever switched it off (power button, timeout,
    // the frame's own sleep). Kept up to date by [screenReceiver].
    @Volatile
    private var screenIsOff = false

    /** What the server is told: asleep by schedule/command, or screen off. */
    private fun asleepForServer(): Boolean = sleeping || screenIsOff

    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val off = when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> true
                Intent.ACTION_SCREEN_ON -> false
                else -> return
            }
            if (off == screenIsOff) return
            screenIsOff = off
            Log.i("MemoryLink", "Screen ${if (off) "off" else "on"}")
            reportSleepState()
            // The slideshow pauses while the screen is off and goes on after.
            wakeSlides()
        }
    }

    /** Tell the server at once that the frame went to sleep or woke up. */
    private fun reportSleepState() {
        val c = client ?: return
        val w = screenWidth
        val h = screenHeight
        val asleep = asleepForServer()
        Thread {
            try {
                c.reportHeartbeat(appVersionCode, appVersionName, w, h, asleep)
            } catch (e: Exception) {
                // The next poll reports it anyway.
            }
        }.start()
    }

    /** Remember the screen's size in pixels, as the tablet is held now. */
    private fun measureScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            screenWidth = bounds.width()
            screenHeight = bounds.height()
        } else {
            val size = android.graphics.Point()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealSize(size)
            screenWidth = size.x
            screenHeight = size.y
        }
    }

    /**
     * Hold the screen upright, on its side, or let it follow the tablet.
     * Either way up is allowed, so the tablet can stand on any edge.
     */
    private fun applyOrientationLock(lock: String) {
        orientationLock = lock
        requestOrientation("lock $lock")
        checkOrientationLater(ORIENTATION_CHECKS)
    }

    private var orientationCheckToken = 0

    /**
     * Check that Android really turned the screen. At boot it can record the
     * request without acting on it (seen on a tablet that starts the frame as
     * its Home app), and asking again with the same value is ignored. So
     * nudge it, and keep checking a few times.
     */
    private fun checkOrientationLater(checksLeft: Int) {
        orientationCheckToken++
        val token = orientationCheckToken
        window.decorView.postDelayed({
            if (token != orientationCheckToken || orientationMatches()) return@postDelayed
            Log.w("MemoryLink", "Screen did not turn to $orientationLock (${orientationReport()}); nudging")
            nudgeOrientation("retry")
            if (checksLeft > 1) checkOrientationLater(checksLeft - 1)
        }, ORIENTATION_CHECK_MS)
    }

    /**
     * Make Android look at the orientation again. Requesting the same value
     * again does nothing, so first ask for the fixed variant of the lock
     * (same orientation, so nothing turns the wrong way), then the sensor one.
     */
    private fun nudgeOrientation(why: String) {
        val fixed = when (orientationLock) {
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else -> return
        }
        requestedOrientation = fixed
        Log.i("MemoryLink", "Orientation $why (fixed): ${orientationReport()}")
        window.decorView.postDelayed({ requestOrientation("$why (sensor)") }, ORIENTATION_NUDGE_MS)
    }

    /** Ask Android for the orientation the lock wants (again). */
    private fun requestOrientation(why: String) {
        val wanted = when (orientationLock) {
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        // Setting it again (even to the same value) makes Android look at the
        // orientation again.
        requestedOrientation = wanted
        Log.i("MemoryLink", "Orientation $why: ${orientationReport()}")
    }

    private fun orientationMatches(): Boolean {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        return when (orientationLock) {
            "portrait" -> !landscape
            "landscape" -> landscape
            else -> true
        }
    }

    /** What Android says about the screen, for the log. */
    private fun orientationReport(): String {
        val config = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            "landscape"
        } else {
            "portrait"
        }
        @Suppress("DEPRECATION")
        val rotation = windowManager.defaultDisplay.rotation * 90
        val autoRotate = try {
            Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION)
        } catch (e: Exception) {
            -1
        }
        return "wanted $orientationLock, requested $requestedOrientation, screen $config, " +
            "rotation $rotation°, auto-rotate ${if (autoRotate == 1) "on" else if (autoRotate == 0) "off" else "?"}, " +
            "focus ${hasWindowFocus()}"
    }

    /**
     * The splash with itself in its picture frame, a few levels deep (the
     * Droste effect). Shown as soon as it is ready; the plain artwork until then.
     */
    private fun drosteSplash() {
        val landscape = splashLandscape
        val token = ++splashComposeToken
        hideSplashOverlay()
        val lastUrl = prefs.getString(FramePrefs.LAST_SHOWN_URL, null)
        val current = { splashView.visibility == View.VISIBLE && landscape == splashLandscape &&
            token == splashComposeToken }
        // Never wait forever: after a while show the plain artwork.
        splashView.postDelayed({
            if (current() && splashView.drawable == null) {
                Log.w("MemoryLink", "Droste splash not ready after ${SPLASH_DROSTE_WAIT_MS} ms")
                showSplashImage(null)
            }
        }, SPLASH_DROSTE_WAIT_MS)
        Thread {
            val droste = try {
                loadDroste(landscape)
            } catch (e: OutOfMemoryError) {
                Log.w("MemoryLink", "Not enough memory for the Droste splash", e)
                null
            }
            runOnUiThread {
                if (current()) showSplashImage(droste) else droste?.recycle()
            }
            // The same splash with the last photo in its frame, if there is one.
            val file = lastUrl?.let { imageFile(it) }
            val withPhoto = try {
                if (file != null && file.isFile) {
                    decodeSampled(file, SPLASH_PHOTO_SIZE, SPLASH_PHOTO_SIZE)?.let { photo ->
                        decodeArtwork(landscape)?.let { art -> composeSplash(photo, art, landscape) }
                            .also { photo.recycle() }
                    }
                } else null
            } catch (e: OutOfMemoryError) {
                null
            }
            if (withPhoto != null) {
                runOnUiThread {
                    if (!current()) {
                        withPhoto.recycle()
                        return@runOnUiThread
                    }
                    // Show the Droste image a while, then change the picture.
                    val shownFor = SystemClock.elapsedRealtime() - splashShownAt
                    val delay = (SPLASH_DROSTE_SHOW_MS - shownFor).coerceAtLeast(0L)
                    splashView.postDelayed({
                        if (current()) splashToPhoto(withPhoto) else withPhoto.recycle()
                    }, delay)
                }
            }
            // Prepare the other orientation too, so turning shows it at once.
            try {
                if (!drosteCacheFile(!landscape).isFile) loadDroste(!landscape)?.recycle()
            } catch (e: OutOfMemoryError) {
                // Then it is made when it is needed.
            }
        }.start()
    }

    /** Where the finished Droste splash is kept (per orientation and app version). */
    private fun drosteCacheFile(landscape: Boolean): File =
        File(filesDir, "splash_droste_${if (landscape) "l" else "p"}_$appVersionCode.jpg")

    /**
     * The Droste splash: from the file made earlier, or made now and saved
     * (copies from older app versions are removed). Background thread.
     */
    private fun loadDroste(landscape: Boolean): Bitmap? {
        val file = drosteCacheFile(landscape)
        if (file.isFile) {
            BitmapFactory.decodeFile(file.path)?.let { return it }
            file.delete()
        }
        val started = SystemClock.elapsedRealtime()
        val image = composeDroste(landscape) ?: return null
        try {
            val tmp = File(file.path + ".part")
            java.io.FileOutputStream(tmp).use { image.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            if (!tmp.renameTo(file)) tmp.delete()
            filesDir.listFiles()?.filter {
                it.name.startsWith("splash_droste_") && it.name != file.name &&
                    !it.name.endsWith("_$appVersionCode.jpg")
            }?.forEach { it.delete() }
        } catch (e: java.io.IOException) {
            Log.w("MemoryLink", "Could not save the Droste splash", e)
        }
        Log.i("MemoryLink", "Made the ${if (landscape) "landscape" else "portrait"} Droste splash " +
            "in ${SystemClock.elapsedRealtime() - started} ms")
        return image
    }

    private var splashComposeToken = 0

    /**
     * Transition inside the splash's picture frame: everything around it is
     * the same in both images, so dissolving the whole picture only changes
     * what is in the frame.
     */
    private fun splashToPhoto(withPhoto: Bitmap) {
        splashOverlay.animate().cancel()
        splashOverlay.setImageBitmap(withPhoto)
        splashOverlay.alpha = 0f
        splashOverlay.visibility = View.VISIBLE
        splashOverlay.animate()
            .alpha(1f)
            .setDuration(SPLASH_CHANGE_MS)
            .setInterpolator(AccelerateDecelerateInterpolator())
            .withEndAction {
                if (splashView.visibility == View.VISIBLE) splashView.setImageBitmap(withPhoto)
                hideSplashOverlay()
            }
    }

    private fun hideSplashOverlay() {
        splashOverlay.animate().cancel()
        splashOverlay.visibility = View.GONE
        splashOverlay.alpha = 1f
        splashOverlay.setImageDrawable(null)
    }

    /**
     * The last photo, drawn into the picture frame on the splash artwork.
     *
     * The photo is laid out on a flat canvas with the opening's proportions
     * and that canvas is warped onto the opening (the frame stands at a slight
     * angle), then cut to the opening with a smooth edge. The picture is never
     * stretched: it fills the opening when only a little has to be trimmed for
     * that, and is otherwise shown whole on a soft blurred copy of itself.
     */
    private fun decodeArtwork(landscape: Boolean): Bitmap? {
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }
        return BitmapFactory.decodeResource(
            resources,
            if (landscape) R.drawable.splash_landscape else R.drawable.splash_portrait,
            options,
        )
    }

    private fun composeDroste(landscape: Boolean): Bitmap? {
        var image = decodeArtwork(landscape) ?: return null
        repeat(SPLASH_DROSTE_DEPTH) {
            val artwork = decodeArtwork(landscape) ?: return image
            // The whole splash, fitted, on a blurred copy of itself (like the
            // "blurred border" display mode), at every level.
            val next = composeSplash(image, artwork, landscape, fillOpening = false)
            image.recycle()
            image = next
        }
        return image
    }

    /**
     * [photo] drawn into the picture frame on [artwork] (which is changed and
     * returned). [fillOpening] null: fill the opening only if little of the
     * photo has to be cut off for that.
     */
    private fun composeSplash(
        photo: Bitmap,
        artwork: Bitmap,
        landscape: Boolean,
        fillOpening: Boolean? = null,
    ): Bitmap {
        val width = artwork.width
        val height = artwork.height
        val opening = if (landscape) SPLASH_OPENING_LANDSCAPE else SPLASH_OPENING_PORTRAIT
        val quad = FloatArray(8) { i -> opening[i] * (if (i % 2 == 0) width else height) }
        fun side(a: Int, b: Int) = Math.hypot(
            (quad[2 * a] - quad[2 * b]).toDouble(),
            (quad[2 * a + 1] - quad[2 * b + 1]).toDouble(),
        ).toFloat()
        val openWidth = (side(0, 1) + side(3, 2)) / 2f
        val openHeight = (side(0, 3) + side(1, 2)) / 2f

        // Flat canvas with the opening's proportions, oversampled a little so
        // the warp stays sharp.
        val canvasW = Math.round(openWidth * SPLASH_OVERSAMPLE)
        val canvasH = Math.round(openHeight * SPLASH_OVERSAMPLE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val content = Bitmap.createBitmap(canvasW, canvasH, Bitmap.Config.ARGB_8888)
        val contentCanvas = Canvas(content)
        contentCanvas.drawColor(Color.BLACK)

        val photoAspect = photo.width.toFloat() / photo.height
        val openAspect = canvasW.toFloat() / canvasH
        // Share of the photo that survives when it is cropped to the opening.
        val kept = minOf(photoAspect / openAspect, openAspect / photoAspect)
        val fill = fillOpening ?: (kept >= SPLASH_FILL_MIN_KEPT)
        if (!fill) {
            val soft = blurredBackdrop(photo)
            contentCanvas.drawBitmap(soft, centered(soft, canvasW, canvasH, true), paint)
            soft.recycle()
            contentCanvas.drawColor(0x66000000)
        }
        contentCanvas.drawBitmap(photo, centered(photo, canvasW, canvasH, fill), paint)

        val warp = Matrix()
        warp.setPolyToPoly(
            floatArrayOf(
                0f, 0f,
                canvasW.toFloat(), 0f,
                canvasW.toFloat(), canvasH.toFloat(),
                0f, canvasH.toFloat(),
            ),
            0, quad, 0, 4,
        )
        // Warp the photo onto a full-size layer, then paint that layer onto
        // the artwork through the opening's outline (anti-aliased).
        val layer = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(layer).drawBitmap(content, warp, paint)
        content.recycle()
        val outline = Path().apply {
            moveTo(quad[0], quad[1])
            lineTo(quad[2], quad[3])
            lineTo(quad[4], quad[5])
            lineTo(quad[6], quad[7])
            close()
        }
        val through = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            shader = android.graphics.BitmapShader(
                layer,
                android.graphics.Shader.TileMode.CLAMP,
                android.graphics.Shader.TileMode.CLAMP,
            )
        }
        Canvas(artwork).drawPath(outline, through)
        layer.recycle()
        return artwork
    }

    /** Matrix that centres [bitmap] in a w x h box, covering it or fitting inside. */
    private fun centered(bitmap: Bitmap, w: Int, h: Int, cover: Boolean): Matrix {
        val sx = w.toFloat() / bitmap.width
        val sy = h.toFloat() / bitmap.height
        val scale = if (cover) maxOf(sx, sy) else minOf(sx, sy)
        return Matrix().apply {
            setScale(scale, scale)
            postTranslate(
                (w - bitmap.width * scale) / 2f,
                (h - bitmap.height * scale) / 2f,
            )
        }
    }

    /** Decode an image file at reduced size, but no smaller than w x h. */
    private fun decodeSampled(file: File, w: Int, h: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= w && bounds.outHeight / (sample * 2) >= h) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inSampleSize = sample
        }
        return BitmapFactory.decodeFile(file.path, options)
    }

    @Suppress("DEPRECATION")
    private fun installedVersionCode(): Long {
        val info = packageManager.getPackageInfo(packageName, 0)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
    }

    @Suppress("DEPRECATION")
    private fun apkVersionCode(file: File): Long? {
        val info = packageManager.getPackageArchiveInfo(file.path, 0) ?: return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
    }

    private fun openSystemSettings() {
        try {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        } catch (e: Exception) {
            setStatus("Could not open Settings: ${e.message}")
        }
    }

    private fun showAppLauncher() {
        val launcherIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(launcherIntent, 0)
            .filter { it.activityInfo.packageName != packageName }
            .sortedBy {
                it.loadLabel(packageManager).toString().lowercase(Locale.getDefault())
            }
        if (apps.isEmpty()) {
            setStatus("No launchable apps found")
            return
        }
        val labels = apps.map { it.loadLabel(packageManager).toString() }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Open app")
            .setItems(labels) { _, which ->
                val app = apps[which]
                val launch = Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(
                        ComponentName(app.activityInfo.packageName, app.activityInfo.name)
                    )
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    startActivity(launch)
                } catch (e: Exception) {
                    setStatus("Could not open app: ${e.message}")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showKeyboardPicker() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            urlInput.requestFocus()
            imm.showInputMethodPicker()
        } catch (e: Exception) {
            setStatus("Could not show keyboards: ${e.message}")
        }
    }

    private fun setAsLauncher() {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (dpm.isDeviceOwnerApp(packageName)) {
            val filter = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            try {
                dpm.addPersistentPreferredActivity(
                    ComponentName(this, AdminReceiver::class.java),
                    filter,
                    ComponentName(this, MainActivity::class.java),
                )
                setStatus("MemoryLink is now the Home app")
            } catch (e: Exception) {
                setStatus("Could not set Home app: ${e.message}")
            }
        } else {
            try {
                startActivity(Intent(Settings.ACTION_HOME_SETTINGS))
            } catch (e: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                } catch (e2: Exception) {
                    setStatus("Could not open Home settings: ${e.message}")
                }
            }
        }
    }

    private fun updateClockText() {
        val now = Date()
        clockTime.text = timeFormat.format(now)
        clockDate.text = dateFormat.format(now)
    }

    private fun setClockEnabled(enabled: Boolean) {
        if (clockEnabled == enabled) return
        clockEnabled = enabled
        applyClockVisibility()
    }

    private fun applyClockVisibility() {
        val visible = clockEnabled && frameView.visibility == View.VISIBLE &&
            !browseView.gridVisible && !sleeping
        clockView.visibility = if (visible) View.VISIBLE else View.GONE
        updateCaption()
    }

    private fun setCaptionsEnabled(enabled: Boolean) {
        if (captionsEnabled == enabled) return
        captionsEnabled = enabled
        updateCaption()
    }

    /** The caption of the photo on screen (from the lists the server sent). */
    private fun captionFor(url: String?): String? {
        if (url == null) return null
        knownSingle?.let { if (it.url == url) return it.caption }
        return (knownLibrary.firstOrNull { it.url == url } ?: knownPlaylist.firstOrNull { it.url == url })?.caption
    }

    /** Show or hide the caption for what is on screen now (any thread). */
    private fun updateCaption() {
        if (!::captionView.isInitialized) return
        runOnUiThread {
            val text = if (captionsEnabled && frameView.visibility == View.VISIBLE &&
                !browseView.gridVisible && !sleeping) captionFor(screenUrl) else null
            if (text == null) {
                captionView.visibility = View.GONE
                return@runOnUiThread
            }
            captionView.text = text
            // Keep clear of the clock in the bottom-right corner.
            val clockRoom = if (clockView.visibility == View.VISIBLE) {
                (resources.displayMetrics.density * 200).toInt()
            } else {
                (resources.displayMetrics.density * 28).toInt()
            }
            val lp = captionView.layoutParams as android.view.ViewGroup.MarginLayoutParams
            if (lp.marginEnd != clockRoom) {
                lp.marginEnd = clockRoom
                captionView.layoutParams = lp
            }
            captionView.visibility = View.VISIBLE
        }
    }

    private fun updateBackdropVisibility() {
        val visible = blurEnabled && backdropBitmap != null &&
            frameView.visibility == View.VISIBLE
        backdropView.visibility = if (visible) View.VISIBLE else View.GONE
        backdropDim.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun setBackdrop(bitmap: Bitmap?) {
        backdropBitmap = bitmap
        if (bitmap != null) {
            backdropView.setImageBitmap(bitmap)
        } else {
            backdropView.setImageDrawable(null)
        }
        updateBackdropVisibility()
    }

    private fun setBlurEnabled(enabled: Boolean) {
        if (blurEnabled == enabled) {
            updateBackdropVisibility()
            return
        }
        blurEnabled = enabled
        if (!enabled) {
            backdropBitmap = null
            backdropView.setImageDrawable(null)
            updateBackdropVisibility()
            return
        }
        val url = currentUrl
        val source = url?.let { bitmapCache.get(it) }
        if (source == null) {
            updateBackdropVisibility()
            return
        }
        Thread {
            val blurred = try {
                blurredBackdrop(source)
            } catch (e: Exception) {
                return@Thread // the photo was released meanwhile
            }
            runOnUiThread {
                if (blurEnabled && currentUrl == url) {
                    setBackdrop(blurred)
                }
            }
        }.start()
    }

    /**
     * How photos that don't have the screen's shape are shown: zoomed in to
     * fill (fill), whole on a coloured border (fit, [border]: black unless the
     * server says otherwise), whole on a blurred copy (blur), or zoomed in and
     * slowly panned from one edge to the other (pan).
     */
    private fun setDisplayMode(mode: String, border: Int = borderColor) {
        val backChanged = border != borderColor || mode != displayMode
        borderColor = border
        if (mode != displayMode) {
            displayMode = mode
            val type = when (mode) {
                "fill" -> ImageView.ScaleType.CENTER_CROP
                "pan" -> ImageView.ScaleType.MATRIX
                else -> ImageView.ScaleType.FIT_CENTER
            }
            frameView.scaleType = type
            nextFrameView.scaleType = type
            refreshPan()
        }
        setBlurEnabled(mode == "blur")
        if (backChanged) applyBackColor()
    }

    /** What shows around a photo that doesn't fill the screen. */
    private fun backColor(): Int = if (displayMode == "fit") borderColor else Color.BLACK

    private fun applyBackColor() {
        (frameView.parent as? View)?.setBackgroundColor(backColor())
        if (!blurEnabled) nextFrameView.setBackgroundColor(backColor())
    }

    /** Image matrix that covers [view] with its photo, [progress] of the way across. */
    private fun panMatrix(view: ImageView, progress: Float): Matrix? {
        val drawable = view.drawable ?: return null
        val bw = drawable.intrinsicWidth.toFloat()
        val bh = drawable.intrinsicHeight.toFloat()
        if (bw <= 0f || bh <= 0f) return null
        val vw = (if (view.width > 0) view.width else resources.displayMetrics.widthPixels).toFloat()
        val vh = (if (view.height > 0) view.height else resources.displayMetrics.heightPixels).toFloat()
        val scale = maxOf(vw / bw, vh / bh)
        // One of these is zero: the photo overflows the screen in one direction.
        val overflowX = vw - bw * scale
        val overflowY = vh - bh * scale
        return Matrix().apply {
            setScale(scale, scale)
            postTranslate(overflowX * progress, overflowY * progress)
        }
    }

    /** (Re)start the slow pan of the photo on screen, in pan mode. */
    private fun refreshPan() {
        panAnimator?.cancel()
        panAnimator = null
        if (displayMode != "pan") return
        val start = panMatrix(frameView, 0f) ?: return
        frameView.imageMatrix = start
        val animator = ValueAnimator.ofFloat(0f, 1f)
        animator.duration = panSeconds.coerceAtLeast(10) * 1000L
        animator.repeatMode = ValueAnimator.REVERSE
        animator.repeatCount = ValueAnimator.INFINITE
        animator.interpolator = AccelerateDecelerateInterpolator()
        animator.addUpdateListener { a ->
            panMatrix(frameView, a.animatedValue as Float)?.let { frameView.imageMatrix = it }
        }
        animator.start()
        panAnimator = animator
    }

    /** Tiny, heavily downscaled image used as a soft fill behind the photo. */
    private fun blurredBackdrop(source: Bitmap): Bitmap {
        val maxDim = 64
        val scale = maxDim.toFloat() / maxOf(source.width, source.height)
        val width = (source.width * scale).toInt().coerceAtLeast(1)
        val height = (source.height * scale).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(source, width, height, true)
        var src = IntArray(width * height)
        small.getPixels(src, 0, width, 0, 0, width, height)
        var dst = IntArray(src.size)
        repeat(2) {
            for (y in 0 until height) {
                for (x in 0 until width) {
                    var a = 0
                    var r = 0
                    var g = 0
                    var b = 0
                    var n = 0
                    for (dy in -2..2) {
                        val yy = (y + dy).coerceIn(0, height - 1)
                        for (dx in -2..2) {
                            val xx = (x + dx).coerceIn(0, width - 1)
                            val color = src[yy * width + xx]
                            a += Color.alpha(color)
                            r += Color.red(color)
                            g += Color.green(color)
                            b += Color.blue(color)
                            n++
                        }
                    }
                    dst[y * width + x] = Color.argb(a / n, r / n, g / n, b / n)
                }
            }
            val tmp = src
            src = dst
            dst = tmp
        }
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        out.setPixels(src, 0, width, 0, 0, width, height)
        return out
    }

    private fun showConfig() {
        if (sleeping) wakeUp()
        endBrowse()
        browseView.visibility = View.GONE
        resetNextFrame()
        frameView.visibility = View.GONE
        applyClockVisibility()
        updateBackdropVisibility()
        configView.visibility = View.VISIBLE
        statusView.visibility = View.GONE
        hideSystemBars(false)
        val saved = prefs.getString(FramePrefs.SERVER_URL, null)
        if (!saved.isNullOrBlank()) urlInput.setText(saved)
    }

    private fun startFrame(url: String) {
        configView.visibility = View.GONE
        statusView.visibility = View.GONE
        resetNextFrame()
        frameView.visibility = View.VISIBLE
        browseView.visibility = View.VISIBLE
        applyClockVisibility()
        updateBackdropVisibility()
        hideSystemBars(true)
        currentUrl = null
        loadLists()
        showLastPhoto()
        client = FrameClient(url, frameId)
        stopFrame()
        running = true
        frameThread = Thread({ frameLoop() }, "frame-loop").also { it.start() }
        slideThread = Thread({ slideLoop() }, "slideshow").also { it.start() }
        startBluetoothScanning()
        // Started during sleeping hours (or after Sleep): go dark right away.
        sleepHandler.post { evaluateSleep() }
    }

    private fun stopFrame() {
        running = false
        frameThread?.interrupt()
        frameThread = null
        slideThread?.interrupt()
        slideThread = null
        stopBluetoothScanning()
    }

    // ---- Slideshow and network, on separate threads -------------------------
    // The slideshow thread changes photos from the slideshow the frame knows
    // and never waits for the network; the network thread only talks to the
    // server and updates what the frame knows. (When both were one thread, a
    // slow server or flaky wifi held up the slideshow for 20 s and more.)

    /** The slideshow as the frame knows it; always replaced as a whole. */
    private class Slideshow(
        val mode: String,
        val single: ImageRef?,
        val list: List<ImageRef>,
        val random: Boolean,
        val intervalSeconds: Int,
        val version: Long,
    )

    @Volatile
    private var slideshow = Slideshow("slideshow", null, emptyList(), false, 30, -1L)

    @Volatile
    private var slideThread: Thread? = null
    private val slideLock = Object()

    @Volatile
    private var slideWake = false

    /**
     * Log (tag MemoryLink) when the UI thread is stuck for more than 3 s, with
     * what it was doing, so a logcat shows where a hang comes from.
     */
    private fun startUiWatchdog() {
        val thread = Thread({
            val handler = Handler(Looper.getMainLooper())
            try {
                while (true) {
                    val answered = java.util.concurrent.CountDownLatch(1)
                    val sent = SystemClock.elapsedRealtime()
                    handler.post { answered.countDown() }
                    if (!answered.await(3, java.util.concurrent.TimeUnit.SECONDS)) {
                        val stack = Looper.getMainLooper().thread.stackTrace.joinToString("\n    at ")
                        Log.w("MemoryLink", "UI thread stuck for 3 s, doing:\n    at $stack")
                        answered.await()
                        Log.w(
                            "MemoryLink",
                            "UI thread free again after ${SystemClock.elapsedRealtime() - sent} ms",
                        )
                    }
                    Thread.sleep(2_000L)
                }
            } catch (e: InterruptedException) {
                // Stopped.
            }
        }, "ui-watchdog")
        thread.isDaemon = true
        thread.start()
    }

    /** Let the slideshow thread look again right away (new state, Resume). */
    private fun wakeSlides() {
        synchronized(slideLock) {
            slideWake = true
            slideLock.notifyAll()
        }
    }

    // Reports to the server go out on their own thread, so they can't hold up
    // anything either. Only the latest photo is reported; if that fails it is
    // sent again once the server answers.
    private val reporter = Executors.newSingleThreadExecutor()
    private val pendingReport = java.util.concurrent.atomic.AtomicLong(-1L)
    private val heartbeatQueued = AtomicBoolean(false)

    private fun reportShownLater(id: Long) {
        if (id < 0L) return
        pendingReport.set(id)
        reporter.execute { flushReport() }
    }

    private fun flushReport() {
        val id = pendingReport.getAndSet(-1L)
        if (id < 0L) return
        try {
            val c = client ?: throw java.io.IOException("no server")
            c.reportShown(id)
        } catch (e: Exception) {
            pendingReport.compareAndSet(-1L, id) // try again later, unless newer
        }
    }

    private fun sendHeartbeatLater() {
        if (!heartbeatQueued.compareAndSet(false, true)) return
        reporter.execute {
            heartbeatQueued.set(false)
            try {
                client?.reportHeartbeat(appVersionCode, appVersionName, screenWidth, screenHeight, asleepForServer())
            } catch (e: Exception) {
                // Best effort; the web UI shows the frame offline if they stop.
            }
        }
    }

    // A photo change is handed to the UI thread as "the latest photo": if the
    // UI thread is held up, photos don't queue up and play in a burst
    // afterwards; only the newest one is shown.
    private val pendingPhoto = java.util.concurrent.atomic.AtomicReference<Runnable?>(null)

    /** Show the photo on the UI thread; waits (a while) until it has started. */
    private fun presentOnUi(bmp: Bitmap, backdrop: Bitmap?, url: String) {
        val started = java.util.concurrent.CountDownLatch(1)
        val job = Runnable {
            if (!browsing && !sleeping) {
                // Behind the splash: no transition (the splash ends with one).
                if (splashView.visibility == View.VISIBLE) showAtOnce(bmp, backdrop, url)
                else transitionTo(bmp, backdrop, url)
            }
            started.countDown()
        }
        if (pendingPhoto.getAndSet(job) == null) {
            runOnUiThread { pendingPhoto.getAndSet(null)?.run() }
        }
        val prompt = started.await(UI_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!prompt) Log.w("MemoryLink", "UI thread did not show a photo within ${UI_WAIT_MS} ms")
    }

    private fun slideLoop() {
        var lastVersion = -1L
        var nextSlideAt = 0L
        var images: List<ImageRef> = emptyList()
        var lastUrl: String? = null
        var nextIndex = 0
        // Time left for the current photo when the slideshow was paused.
        var pausedLeftMs = -1L
        try {
            while (running) {
                if (resumeSlideshow) {
                    resumeSlideshow = false
                    nextSlideAt = 0L
                    val fromId = resumeFromId
                    resumeFromId = -1L
                    val resumed = slideshow
                    if (fromId >= 0 && resumed.mode != "single") {
                        if (resumed.version != lastVersion) {
                            images = resumed.list
                            lastVersion = resumed.version
                            nextIndex = 0
                        }
                        // Matched by id: browsing may show another version
                        // (variant) of the photo than the slideshow would.
                        val at = images.indexOfFirst { it.id == fromId }
                        if (at >= 0) {
                            // The photo on screen gets a full turn; then the
                            // slideshow goes on after it (or with the rest
                            // of the shuffle round).
                            val ref = images[at]
                            if (resumed.random) shuffleMarkShown(images, ref.url) else nextIndex = (at + 1) % images.size
                            lastUrl = ref.url
                            nextSlideAt = SystemClock.elapsedRealtime() +
                                resumed.intervalSeconds.coerceAtLeast(5) * 1000L
                            Log.i("MemoryLink", "Slideshow resumes from photo $fromId")
                        }
                        // Not in the slideshow (browsing shows every photo):
                        // it goes on from where it was, straight away.
                    }
                }
                var waitMs = SLIDE_IDLE_MS
                val show = slideshow
                // Download missing photos only while the server answers;
                // otherwise play the photos on the tablet.
                val online = serverReachable()
                val single = show.single
                val paused = sleeping || screenIsOff
                if (paused && pausedLeftMs < 0) {
                    pausedLeftMs = (nextSlideAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                    Log.i("MemoryLink", "Slideshow paused (${if (screenIsOff) "screen off" else "asleep"})")
                } else if (!paused && pausedLeftMs >= 0) {
                    // Carry on where it was: the photo gets the rest of its time.
                    if (nextSlideAt != 0L) nextSlideAt = SystemClock.elapsedRealtime() + pausedLeftMs
                    pausedLeftMs = -1L
                    Log.i("MemoryLink", "Slideshow resumed")
                }
                if (browsing || paused) {
                    // Leave the screen to the viewer, or to the night (or to a
                    // screen switched off by hand): nothing is decoded or shown.
                } else if (show.mode == "single" && single != null) {
                    if ((online || isCached(single)) && showImage(single)) lastUrl = single.url
                } else {
                    if (show.version != lastVersion) {
                        images = show.list
                        lastVersion = show.version
                        lastUrl = null
                        nextIndex = 0
                        nextSlideAt = 0L
                    }
                    if (images.isEmpty()) {
                        if (online) showPlaceholder()
                    } else {
                        if (SystemClock.elapsedRealtime() >= nextSlideAt) {
                            if (nextIndex >= images.size) nextIndex = 0
                            var pick: ImageRef? = null
                            if (show.random) {
                                val playable = if (online) images else images.filter { isCached(it) }
                                if (playable.isNotEmpty()) pick = shuffledNext(playable, lastUrl)
                            } else {
                                // In order; without a server skip photos not on the tablet.
                                for (k in images.indices) {
                                    val candidate = images[(nextIndex + k) % images.size]
                                    if (online || isCached(candidate)) {
                                        pick = candidate
                                        nextIndex = (nextIndex + k) % images.size
                                        break
                                    }
                                }
                            }
                            if (pick != null && showImage(pick)) {
                                lastUrl = pick.url
                                if (!show.random) nextIndex = (nextIndex + 1) % images.size
                                // Counted from when the photo is on screen.
                                nextSlideAt = SystemClock.elapsedRealtime() +
                                    show.intervalSeconds.coerceAtLeast(5) * 1000L
                            } else {
                                nextSlideAt = SystemClock.elapsedRealtime() + SLIDE_RETRY_MS
                            }
                        }
                        waitMs = (nextSlideAt - SystemClock.elapsedRealtime())
                            .coerceIn(20L, SLIDE_MAX_WAIT_MS)
                    }
                }
                synchronized(slideLock) {
                    if (!slideWake) slideLock.wait(waitMs)
                    slideWake = false
                }
            }
        } catch (e: InterruptedException) {
            // Stopped.
        }
    }

    private fun frameLoop() {
        var stateVersion = -1L
        var stateUpdateId = 0L
        var stateUpdateStatus = ""
        var stateShowClock = false
        var stateShowCaptions = false
        var stateBlur = false
        var stateDisplayMode = "fit"
        var stateBorderColor = Color.BLACK
        var stateOrientation = prefs.getString(FramePrefs.ORIENTATION_LOCK, "auto") ?: "auto"
        var stateSleepToken = ""
        var stateRestartId = 0L
        var lastRestartId = prefs.getLong(FramePrefs.HANDLED_RESTART, 0L)
        var pendingState: FrameState? = null
        var failingSince = 0L
        var listsVersion = -1L
        var seenState = false
        var lastSingleId: Long? = null
        var offlineSince = 0L
        var lostAt = 0L
        var lostLoggedAt = 0L

        /** Log losing the server (at once, then every minute) for logcat. */
        fun logLost(why: String) {
            val now = SystemClock.elapsedRealtime()
            if (lostAt == 0L) lostAt = now
            if (lostLoggedAt == 0L || now - lostLoggedAt >= 60_000L) {
                lostLoggedAt = now
                Log.w(
                    "MemoryLink",
                    "No server contact for ${(now - lostAt) / 1000}s: $why " +
                        "(screen ${if (screenIsOff) "off" else "on"})",
                )
            }
        }

        fun logBack() {
            if (lostAt == 0L) return
            Log.i("MemoryLink", "Server reachable again after ${(SystemClock.elapsedRealtime() - lostAt) / 1000}s")
            lostAt = 0L
            lostLoggedAt = 0L
        }

        /** Without a server: show why for a while, then keep out of the way. */
        fun offlineNotice(message: String) {
            if (offlineSince == 0L) offlineSince = SystemClock.elapsedRealtime()
            val offlineFor = SystemClock.elapsedRealtime() - offlineSince
            if (currentUrl != null && offlineFor > OFFLINE_NOTICE_MS) clearStatus() else setStatus(message)
        }

        fun failureMessage(e: Exception): String {
            if (failingSince == 0L) failingSince = SystemClock.elapsedRealtime()
            val waited = SystemClock.elapsedRealtime() - failingSince
            return if (waited < SERVER_GRACE_MS) {
                "Contacting server… (${(waited + 999) / 1000}s)"
            } else {
                "Server unreachable: ${e.message ?: "connection failed"} — retrying"
            }
        }

        /** After a failure: tell, and wait a little before trying again. */
        fun retryLater(e: Exception): Boolean {
            logLost(
                if (networkAvailable()) "${e.javaClass.simpleName}: ${e.message ?: "connection failed"}"
                else "no network",
            )
            return if (!networkAvailable()) {
                failingSince = 0L
                offlineNotice("Waiting for network…")
                sleepInterruptible(NETWORK_RETRY_MS)
            } else {
                offlineNotice(failureMessage(e))
                sleepInterruptible(POLL_MS)
            }
        }

        while (running) {
            if (!networkAvailable()) {
                logLost("no network")
                failingSince = 0L
                offlineNotice("Waiting for network…")
                if (!sleepInterruptible(NETWORK_RETRY_MS)) break
                continue
            }

            try {
                val state = pendingState ?: client!!.fetchState()
                pendingState = null
                failingSince = 0L
                offlineSince = 0L
                logBack()
                lastContactAt = SystemClock.elapsedRealtime()
                stateVersion = state.version
                stateUpdateId = state.update?.id ?: 0L
                stateUpdateStatus = state.update?.status ?: ""
                stateShowClock = state.showClock
                stateShowCaptions = state.showCaptions
                stateBlur = state.blurBackground
                stateDisplayMode = state.displayMode
                stateBorderColor = state.borderColor
                if (state.orientation != stateOrientation) {
                    prefs.edit().putString(FramePrefs.ORIENTATION_LOCK, state.orientation).apply()
                }
                stateOrientation = state.orientation
                stateSleepToken = state.sleep.token()
                val sleepInfo = state.sleep
                runOnUiThread { applySleepInfo(sleepInfo) }
                panSeconds = state.intervalSeconds
                stateRestartId = state.restartId
                if (state.restartId > lastRestartId) {
                    prefs.edit()
                        .putLong(FramePrefs.HANDLED_RESTART, state.restartId)
                        .commit()
                    lastRestartId = state.restartId
                    runOnUiThread {
                        setStatus("Restarting frame…")
                        recreate()
                    }
                    return
                }
                runOnUiThread {
                    setClockEnabled(stateShowClock)
                    setCaptionsEnabled(stateShowCaptions)
                    setDisplayMode(stateDisplayMode, stateBorderColor)
                    if (stateOrientation != orientationLock) applyOrientationLock(stateOrientation)
                }
                clearStatus()
                sendHeartbeatLater()
                enabledTransitions = state.transitions
                state.update?.let { maybeInstallUpdate(it) }
                slideshow = Slideshow(
                    state.mode, state.single, state.images, state.random,
                    state.intervalSeconds, state.version,
                )
                if (state.version != listsVersion) {
                    listsVersion = state.version
                    updateKnownLists(state)
                } else if (SystemClock.elapsedRealtime() - lastPrefetchAt > PREFETCH_RETRY_MS) {
                    startPrefetch(state.library != null)
                }

                // "Show on frame" from the web page wins over browsing.
                val singleId = if (state.mode == "single") state.single?.id else null
                if (seenState && singleId != null && singleId != lastSingleId && browsing) {
                    browsing = false
                    runOnUiThread { endBrowse() }
                }
                seenState = true
                lastSingleId = singleId

                // Back in contact: send what couldn't be reported meanwhile.
                if (pendingReport.get() >= 0L) reporter.execute { flushReport() }
                wakeSlides()
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                if (!retryLater(e)) break
                continue
            }

            try {
                // Long poll: return as soon as the server has new state, so
                // commands like "Show on frame" apply immediately. The
                // slideshow doesn't wait for this; it runs on its own thread.
                pendingState = client!!.waitForChange(
                    stateVersion,
                    stateUpdateId,
                    stateUpdateStatus,
                    stateShowClock,
                    stateBlur,
                    stateDisplayMode,
                    stateOrientation,
                    stateSleepToken,
                    stateRestartId,
                    LONGPOLL_SECONDS,
                )
                lastContactAt = SystemClock.elapsedRealtime()
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                if (!retryLater(e)) break
            }
        }
    }

    private fun networkAvailable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun sleepInterruptible(ms: Long): Boolean = try {
        Thread.sleep(ms)
        true
    } catch (e: InterruptedException) {
        false
    }

    private fun requiredBluetoothPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun hasBluetoothPermissions(): Boolean =
        requiredBluetoothPermissions().all {
            checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }

    /**
     * Switch location services back on (needed for Bluetooth scanning up to
     * Android 11). Only a device-owner app may; true if location is on now.
     */
    @Suppress("DEPRECATION")
    private fun turnLocationOn(): Boolean {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(packageName)) return false
        val admin = ComponentName(this, AdminReceiver::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                dpm.setLocationEnabled(admin, true)
            } else {
                dpm.setSecureSetting(
                    admin,
                    Settings.Secure.LOCATION_MODE,
                    Settings.Secure.LOCATION_MODE_HIGH_ACCURACY.toString(),
                )
            }
        } catch (e: Exception) {
            Log.w("MemoryLink", "Could not switch location services on", e)
            return false
        }
        val on = locationEnabled()
        Log.i("MemoryLink", if (on) "Switched location services on (for Bluetooth scanning)"
            else "Asked to switch location services on, but they are still off")
        return on
    }

    private fun locationEnabled(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return true
        val manager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return try {
            manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (e: Exception) {
            false
        }
    }

    private fun requestBluetoothPermissions() {
        if (bluetoothPermissionRequested) return
        bluetoothPermissionRequested = true
        requestPermissions(requiredBluetoothPermissions(), BLUETOOTH_PERMISSION_REQUEST)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == BLUETOOTH_PERMISSION_REQUEST) {
            bluetoothPermissionRequested = false
            if (hasBluetoothPermissions()) {
                startBluetoothScanning()
            } else {
                setStatus("Bluetooth scanning needs permission")
            }
        }
    }

    private fun startBluetoothScanning() {
        if (!running) return
        if (!hasBluetoothPermissions()) {
            requestBluetoothPermissions()
            return
        }
        if (!locationEnabled() && !turnLocationOn()) {
            setStatus("Enable location services for Bluetooth scanning")
            bluetoothHandler.removeCallbacks(bluetoothScanRunnable)
            bluetoothHandler.postDelayed(bluetoothScanRunnable, BLUETOOTH_ENABLE_RETRY_MS)
            return
        }
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = manager.adapter
        if (adapter == null) {
            setStatus("Bluetooth is not available")
            return
        }
        bluetoothAdapter = adapter
        val enabled = try {
            adapter.isEnabled
        } catch (e: SecurityException) {
            false
        }
        if (!enabled) {
            if (!bluetoothEnableAsked) {
                bluetoothEnableAsked = true
                setStatus("Enable Bluetooth for nearby-device scanning")
                try {
                    startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                } catch (e: Exception) {
                    Log.w("MemoryLink", "Could not request Bluetooth enable", e)
                }
            }
            bluetoothHandler.removeCallbacks(bluetoothScanRunnable)
            bluetoothHandler.postDelayed(bluetoothScanRunnable, BLUETOOTH_ENABLE_RETRY_MS)
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            setStatus("Bluetooth LE is not supported")
            return
        }
        bleScanner = scanner
        bluetoothHandler.removeCallbacks(bluetoothScanRunnable)
        bluetoothHandler.post(bluetoothScanRunnable)
    }

    private fun beginBluetoothScan() {
        if (!running || bluetoothScanning) return
        if (!hasBluetoothPermissions()) {
            requestBluetoothPermissions()
            return
        }
        if (!locationEnabled() && !turnLocationOn()) {
            bluetoothHandler.postDelayed(bluetoothScanRunnable, BLUETOOTH_ENABLE_RETRY_MS)
            return
        }
        val scanner = bleScanner ?: return
        val adapter = bluetoothAdapter ?: return
        val enabled = try {
            adapter.isEnabled
        } catch (e: SecurityException) {
            false
        }
        if (!enabled) {
            bluetoothHandler.postDelayed(bluetoothScanRunnable, BLUETOOTH_ENABLE_RETRY_MS)
            return
        }
        bluetoothResults.clear()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            bluetoothScanning = true
            scanner.startScan(null, settings, bluetoothScanCallback)
            bluetoothHandler.postDelayed(bluetoothStopRunnable, BLUETOOTH_SCAN_MS)
        } catch (e: SecurityException) {
            bluetoothScanning = false
            requestBluetoothPermissions()
        } catch (e: Exception) {
            bluetoothScanning = false
            Log.w("MemoryLink", "Could not start Bluetooth scan", e)
            bluetoothHandler.postDelayed(bluetoothScanRunnable, BLUETOOTH_INTERVAL_MS)
        }
    }

    private fun recordBluetoothResult(result: ScanResult?) {
        if (!bluetoothScanning || result == null) return
        val device = result.device ?: return
        val address = try {
            device.address
        } catch (e: SecurityException) {
            return
        }
        if (address.isNullOrBlank()) return
        val rssi = result.rssi
        val previous = bluetoothResults[address]
        bluetoothResults[address] = BluetoothSeen(address, previous?.name, rssi)
        // Looking up the name asks the Bluetooth service, which can take
        // seconds; do it off the UI thread, once per device per scan.
        if (previous == null) {
            bluetoothNameExecutor.execute {
                val name = try {
                    device.name
                } catch (e: Exception) {
                    null
                }
                if (name != null) {
                    runOnUiThread {
                        bluetoothResults[address]?.let {
                            bluetoothResults[address] = BluetoothSeen(address, name, it.rssi)
                        }
                    }
                }
            }
        }
    }

    private val bluetoothNameExecutor = Executors.newSingleThreadExecutor()

    private fun finishBluetoothScan() {
        if (!bluetoothScanning) return
        bluetoothScanning = false
        try {
            bleScanner?.stopScan(bluetoothScanCallback)
        } catch (e: Exception) {
            Log.w("MemoryLink", "Could not stop Bluetooth scan", e)
        }
        val devices = bluetoothResults.values.toList()
        bluetoothResults.clear()
        bluetoothHandler.postDelayed(bluetoothScanRunnable, BLUETOOTH_INTERVAL_MS)
        if (devices.isEmpty()) return
        val activeClient = client ?: return
        Thread {
            try {
                activeClient.reportBluetooth(devices)
            } catch (e: Exception) {
                Log.w("MemoryLink", "Could not report Bluetooth devices", e)
            }
        }.start()
    }

    private fun stopBluetoothScanning() {
        bluetoothHandler.removeCallbacksAndMessages(null)
        if (bluetoothScanning) {
            try {
                bleScanner?.stopScan(bluetoothScanCallback)
            } catch (e: Exception) {
                Log.w("MemoryLink", "Could not stop Bluetooth scan", e)
            }
        }
        bluetoothScanning = false
        bluetoothResults.clear()
        bleScanner = null
        bluetoothAdapter = null
    }

    // Shuffle: the photos still to come this round, and those already shown.
    // Only used on the slideshow thread.
    private val shuffleQueue = ArrayList<String>()
    private val shuffleShown = LinkedHashSet<String>() // in the order shown
    private val shuffleLock = Any()

    /**
     * This round of the shuffle as browsing should follow it: the photos
     * shown so far (in that order, the one on screen last), then those still
     * to come. Empty when the slideshow isn't shuffled.
     */
    private fun shuffleOrder(): List<String> {
        val show = slideshow
        if (show == null || !show.random || show.mode == "single") return emptyList()
        synchronized(shuffleLock) { return shuffleShown.toList() + shuffleQueue }
    }

    /**
     * Next photo in shuffled order: every photo once per round, in a random
     * order; then a new round in a new order, which doesn't start with the
     * photo on screen. Photos added during a round get a random place in
     * what is left of it; removed ones are skipped.
     */
    private fun shuffledNext(images: List<ImageRef>, avoidUrl: String?): ImageRef =
        synchronized(shuffleLock) { shuffledNextLocked(images, avoidUrl) }

    /**
     * Count [url] as shown in this round of the shuffle (browsing ended on
     * it): the round goes on with the photos it hasn't shown yet.
     */
    private fun shuffleMarkShown(images: List<ImageRef>, url: String) {
        synchronized(shuffleLock) {
            syncShuffleLocked(images.associateBy { it.url })
            if (shuffleQueue.remove(url)) {
                shuffleShown.add(url)
            } else if (url in shuffleShown) {
                shuffleShown.remove(url)  // now the last one shown
                shuffleShown.add(url)
            }
            Unit
        }
    }

    /** Bring the round up to date with the photos there are now. */
    private fun syncShuffleLocked(byUrl: Map<String, ImageRef>) {
        shuffleQueue.retainAll { it in byUrl }
        for (url in byUrl.keys) {
            if (url !in shuffleShown && url !in shuffleQueue) {
                shuffleQueue.add(random.nextInt(shuffleQueue.size + 1), url)
            }
        }
    }

    private fun shuffledNextLocked(images: List<ImageRef>, avoidUrl: String?): ImageRef {
        val byUrl = images.associateBy { it.url }
        syncShuffleLocked(byUrl)
        if (shuffleQueue.isEmpty()) {
            shuffleShown.clear()
            shuffleQueue.addAll(byUrl.keys)
            java.util.Collections.shuffle(shuffleQueue, random)
            if (shuffleQueue.size > 1 && shuffleQueue[0] == avoidUrl) {
                java.util.Collections.swap(shuffleQueue, 0, 1 + random.nextInt(shuffleQueue.size - 1))
            }
        }
        val url = shuffleQueue.removeAt(0)
        shuffleShown.add(url)
        return byUrl.getValue(url)
    }

    /** Show [ref] (slideshow thread); true once it is on screen. */
    private fun showImage(ref: ImageRef): Boolean {
        if (ref.url == currentUrl) return true
        try {
            val bmp = bitmapCache.get(ref.url) ?: loadBitmap(ref).also {
                bitmapCache.put(ref.url, it)
                logMemory("Decoded ${it.width}x${it.height}")
            }
            val backdrop = if (blurEnabled) blurredBackdrop(bmp) else null
            currentUrl = ref.url
            prefs.edit().putString(FramePrefs.LAST_SHOWN_URL, ref.url).apply()
            presentOnUi(bmp, backdrop, ref.url)
            reportShownLater(ref.id)
            return true
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } catch (e: Exception) {
            setStatus("Could not load image: ${e.message}")
            return false
        } catch (e: OutOfMemoryError) {
            // Free what can be freed and try again on the next round, instead
            // of stopping the app.
            Log.w("MemoryLink", "Out of memory loading ${ref.url}", e)
            bitmapCache.evictAll()
            System.gc()
            return false
        }
    }

    private fun loadBitmap(ref: ImageRef): Bitmap {
        val file = imageFile(ref.url)
        if (file.isFile && file.length() > 0) {
            decodeForScreen(file)?.let { return it }
            file.delete() // corrupt cached copy: fetch it again
        }
        ensureFile(ref)
        return decodeForScreen(file) ?: throw java.io.IOException("undecodable image")
    }

    /**
     * Decode a photo no larger than the screen needs. Photos are stored at
     * their original size (a 12 MP photo is 48 MB decoded); the frame only
     * needs enough to cover a square of the screen's longer side, so the
     * photo stays sharp when the tablet turns and when it is zoomed to fill.
     */
    private fun decodeForScreen(file: File): Bitmap? {
        val metrics = resources.displayMetrics
        val side = maxOf(screenWidth, screenHeight, metrics.widthPixels, metrics.heightPixels)
            .coerceAtLeast(1)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= side && bounds.outHeight / (sample * 2) >= side) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeFile(file.path, options) ?: return null
        val shorter = minOf(decoded.width, decoded.height)
        if (shorter <= side * 5 / 4) return decoded
        val scale = side.toFloat() / shorter
        val scaled = Bitmap.createScaledBitmap(
            decoded,
            Math.round(decoded.width * scale).coerceAtLeast(1),
            Math.round(decoded.height * scale).coerceAtLeast(1),
            true,
        )
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    private fun imageFile(url: String): File {
        val name = url.substringBefore('?').substringAfterLast('/')
        val safe = name.isNotEmpty() && name != "." && name != ".." &&
            name.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }
        return File(imageDir, if (safe) name else "img-" + url.hashCode())
    }

    /**
     * Download a pushed APK and hand it to the system installer. Android shows
     * a confirmation dialog; the updated app is started by UpdateReceiver.
     */
    private fun maybeInstallUpdate(update: UpdateRef) {
        if (update.status != "pending") return
        if (update.id <= prefs.getLong(FramePrefs.HANDLED_UPDATE, 0L)) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!packageManager.canRequestPackageInstalls()) {
                promptInstallPermission(update.id)
                return
            }
        } else if (!unknownSourcesAllowed()) {
            promptInstallPermission(update.id)
            return
        }

        try {
            setStatus("Downloading update…")
            val file = File(filesDir, UPDATE_FILE)
            client!!.downloadFile(update.url, file)
            if (!file.isFile || file.length() == 0L) {
                throw java.io.IOException("downloaded update is missing")
            }
            val expected = update.sha256
            if (!expected.isNullOrBlank() && !sha256(file).equals(expected, ignoreCase = true)) {
                file.delete()
                throw java.io.IOException("checksum mismatch")
            }

            val newCode = apkVersionCode(file)
            if (newCode == null) {
                file.delete()
                throw java.io.IOException("could not read APK version")
            }
            val currentCode = installedVersionCode()
            if (newCode <= currentCode) {
                file.delete()
                val message = "APK versionCode $newCode is not newer than installed $currentCode"
                setStatus("Update failed: $message")
                try {
                    client!!.reportUpdateResult(update.id, "failed", message)
                } catch (ignored: Exception) {
                    // Best effort.
                }
                return
            }

            // The update may have been canceled/replaced while downloading.
            val latest = client!!.fetchUpdate()
            if (latest == null || latest.id != update.id || latest.status != "pending") {
                file.delete()
                setStatus("Update is no longer pending")
                return
            }

            prefs.edit()
                .putLong(FramePrefs.HANDLED_UPDATE, update.id)
                .putLong(FramePrefs.INSTALLING_UPDATE, update.id)
                .commit()
            try {
                client!!.reportUpdateResult(update.id, "installing", null)
            } catch (e: Exception) {
                // Result reporting is best effort.
            }
            try {
                installApk(file, update.id)
            } catch (e: Exception) {
                prefs.edit().remove(FramePrefs.INSTALLING_UPDATE).apply()
                val detail = "Install error: ${e.message ?: e.javaClass.simpleName}"
                try {
                    client!!.reportUpdateResult(update.id, "failed", detail)
                } catch (ignored: Exception) {
                    // Best effort.
                }
                throw e
            }
            setStatus("Update ready — confirm the install on the frame")
        } catch (e: Exception) {
            setStatus("Update failed: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun unknownSourcesAllowed(): Boolean =
        Settings.Secure.getInt(
            contentResolver,
            Settings.Secure.INSTALL_NON_MARKET_APPS,
            0,
        ) == 1

    private fun promptInstallPermission(updateId: Long) {
        if (permissionPromptedFor == updateId) return
        permissionPromptedFor = updateId
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            setStatus("Allow installs for MemoryLink; the update will continue")
            startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                    .setData(Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } else {
            setStatus("Enable Unknown sources in Settings; the update will continue")
            startActivity(
                Intent(Settings.ACTION_SECURITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    private fun installApk(file: File, updateId: Long) {
        val installer = packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(packageName)
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            session.openWrite("memorylink.apk", 0, file.length()).use { out ->
                file.inputStream().use { input -> input.copyTo(out) }
                session.fsync(out)
            }
            val intent = Intent(this, InstallResultReceiver::class.java)
                .putExtra(InstallResultReceiver.EXTRA_UPDATE_ID, updateId)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(this, sessionId, intent, flags)
            session.commit(pending.intentSender)
        } finally {
            session.close()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return BigInteger(1, digest.digest()).toString(16).padStart(64, '0')
    }

    private fun showPlaceholder() {
        if (currentUrl == PLACEHOLDER) return
        currentUrl = PLACEHOLDER
        runOnUiThread {
            resetNextFrame()
            setBackdrop(null)
            frameView.setImageBitmap(null)
            screenUrl = null
            refreshPan()
        }
    }

    private val browseListener = object : BrowseView.Listener {
        override fun onBrowseSwipe(step: Int) {
            if (!beginBrowse()) return
            val size = browseItems.size
            val index = if (browseIndex < 0) {
                if (step > 0) 0 else size - 1
            } else {
                ((browseIndex + step) % size + size) % size
            }
            showBrowsed(index, if (step > 0) Transition.SLIDE_LEFT else Transition.SLIDE_RIGHT)
        }

        override fun onBrowsePinchOut() {
            if (beginBrowse()) openGrid()
        }

        override fun onBrowseOpen(index: Int) {
            touchBrowse()
            // Keep the grid up until the photo is ready, then swap at once:
            // no glimpse of the previous photo, no transition.
            showBrowsed(index, null) {
                closeGrid()
                openedFromGrid = true
                updateBackButton()
            }
        }

        override fun onBrowseLongPress() {
            endBrowse()
            stopFrame()
            showConfig()
        }

        override fun onBrowseActivity() {
            if (browsing) touchBrowse()
        }
    }

    private fun serverReachable(): Boolean =
        lastContactAt > 0L && SystemClock.elapsedRealtime() - lastContactAt < CONTACT_FRESH_MS

    private fun isCached(ref: ImageRef): Boolean {
        val file = imageFile(ref.url)
        return file.isFile && file.length() > 0
    }

    /** The photo's file on disk, downloaded first if needed. */
    private fun ensureFile(ref: ImageRef): File {
        val file = imageFile(ref.url)
        synchronized(downloadLock) {
            if (!(file.isFile && file.length() > 0)) {
                val c = client ?: throw java.io.IOException("no server configured")
                c.downloadFile(ref.url, file)
            }
        }
        return file
    }

    /**
     * What browsing walks through: the slideshow's selection, then every other
     * photo in gallery order. Without a server only photos on the tablet count.
     */
    private fun browseSequence(): List<ImageRef> {
        var refs = (knownPlaylist + knownLibrary).distinctBy { it.url }
        if (refs.isEmpty()) {
            // Never reached a server with this version: use what is on disk.
            refs = imageDir.listFiles()
                ?.filter { it.isFile && it.length() > 0 && !it.name.endsWith(".part") }
                ?.sortedBy { it.lastModified() }
                ?.map { ImageRef(-1L, "/images/" + it.name) }
                ?: emptyList()
        }
        return if (serverReachable()) refs else refs.filter { isCached(it) }
    }

    /**
     * Swiping from a shuffled slideshow follows the shuffle: this round's
     * photos as shown and still to come, then the other photos in server
     * order. Otherwise (or once zoomed out) it's [all] as it is.
     */
    private fun shuffledBrowseOrder(all: List<ImageRef>): List<ImageRef> {
        val order = shuffleOrder()
        if (order.isEmpty()) return all
        val byUrl = all.associateBy { it.url }
        val first = order.mapNotNull { byUrl[it] }
        val taken = first.mapTo(HashSet()) { it.url }
        return first + all.filter { it.url !in taken }
    }

    /** Enter browsing (if not browsing yet); false when there is nothing to show. */
    private fun beginBrowse(): Boolean {
        if (!browsing) {
            browseAll = browseSequence()
            browseTag = null
            browseItems = shuffledBrowseOrder(browseAll)
            if (browseItems.isEmpty()) return false
            val url = screenUrl
            browseIndex = browseItems.indexOfFirst { it.url == url }
            openedFromGrid = false
            browsing = true
            statusView.visibility = View.GONE
            browseResume.visibility = View.VISIBLE
            browseHandler.removeCallbacks(browseTimeoutCheck)
            browseHandler.postDelayed(browseTimeoutCheck, BROWSE_CHECK_MS)
        }
        touchBrowse()
        return true
    }

    private fun touchBrowse() {
        browseDeadline = SystemClock.elapsedRealtime() + BROWSE_TIMEOUT_MS
    }

    private fun checkBrowseTimeout() {
        if (!browsing) return
        val now = SystemClock.elapsedRealtime()
        // Without the server the clock stands still.
        if (!serverReachable()) browseDeadline = maxOf(browseDeadline, now + BROWSE_TIMEOUT_MS)
        if (now >= browseDeadline) {
            endBrowse()
        } else {
            browseHandler.postDelayed(browseTimeoutCheck, BROWSE_CHECK_MS)
        }
    }

    /** Leave browsing; the frame loop picks up the slideshow again. */
    private fun endBrowse() {
        browseHandler.removeCallbacks(browseTimeoutCheck)
        browseRequest++
        val wasBrowsing = browsing
        if (wasBrowsing) resumeFromId = browseItems.getOrNull(browseIndex)?.id ?: -1L
        browsing = false
        openedFromGrid = false
        closeGrid()
        browseHandler.removeCallbacks(hideBrowseLabel)
        browseLabel.animate().cancel()
        browseLabel.visibility = View.GONE
        browseTag = null
        updateBackButton()
        browseResume.visibility = View.GONE
        if (wasBrowsing) {
            resumeSlideshow = true
            wakeSlides()
        }
    }

    private fun openGrid() {
        openedFromGrid = false
        // The overview (and swiping after it) is in server order, also when
        // browsing started in the shuffled order.
        val current = browseItems.getOrNull(browseIndex)?.url ?: screenUrl
        val tag = browseTag
        browseItems = if (tag == null) browseAll else browseAll.filter { tag in it.tags }
        browseIndex = browseItems.indexOfFirst { it.url == current }
        thumbFailed.clear() // retry photos that may have arrived since
        showTagBar(true)
        browseView.showGrid(browseItems, browseIndex, gridColumns)
        browseHandler.removeCallbacks(hideBrowseLabel)
        browseLabel.visibility = View.GONE
        updateBackButton()
        applyClockVisibility()
    }

    private fun closeGrid() {
        if (browseView.gridVisible) {
            gridColumns = browseView.columns
            browseView.hideGrid()
        }
        showTagBar(false)
        updateBackButton()
        applyClockVisibility()
    }

    /** The arrow back to the overview, on a photo that was opened from it. */
    private fun updateBackButton() {
        val show = browsing && openedFromGrid && !browseView.gridVisible
        browseBack.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun dp(value: Int): Int = Math.round(value * resources.displayMetrics.density)

    /** Tag chips above the grid; choosing one narrows the photos to that tag. */
    private fun showTagBar(visible: Boolean) {
        val tags = browseAll.flatMap { it.tags }.distinct().sorted()
        val show = visible && tags.isNotEmpty()
        browseTagBar.visibility = if (show) View.VISIBLE else View.GONE
        browseView.topInset = if (show) dp(TAG_BAR_DP).toFloat() else 0f
        browseTagRow.removeAllViews()
        if (!show) return
        browseTagRow.addView(tagChip(getString(R.string.browse_all_tags, browseAll.size), browseTag == null) {
            selectBrowseTag(null)
        })
        for (tag in tags) {
            val count = browseAll.count { tag in it.tags }
            browseTagRow.addView(tagChip("$tag ($count)", tag == browseTag) { selectBrowseTag(tag) })
        }
    }

    private fun tagChip(text: String, selected: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 18f
            setTextColor(if (selected) Color.BLACK else Color.WHITE)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(if (selected) Color.WHITE else 0x40ffffff)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }
            setOnClickListener { onClick() }
        }

    private fun selectBrowseTag(tag: String?) {
        touchBrowse()
        val current = browseItems.getOrNull(browseIndex)?.url ?: screenUrl
        browseTag = tag
        browseItems = if (tag == null) browseAll else browseAll.filter { tag in it.tags }
        browseIndex = browseItems.indexOfFirst { it.url == current }
        showTagBar(true)
        browseView.showGrid(browseItems, browseIndex, browseView.columns)
    }

    /** Show browseItems[index] with the given transition. */
    /**
     * Show browseItems[index] with the given transition, or at once when
     * [kind] is null; [onShown] runs when the photo is on screen.
     */
    private fun showBrowsed(index: Int, kind: Transition?, onShown: (() -> Unit)? = null) {
        if (index !in browseItems.indices) return
        browseIndex = index
        val ref = browseItems[index]
        showBrowseLabel("${index + 1} / ${browseItems.size}")
        val request = ++browseRequest
        browseExecutor.execute {
            val bmp = try {
                bitmapCache.get(ref.url) ?: loadBitmap(ref).also { bitmapCache.put(ref.url, it) }
            } catch (e: Exception) {
                null
            } catch (e: OutOfMemoryError) {
                bitmapCache.evictAll()
                null
            }
            val backdrop = if (bmp != null && blurEnabled) blurredBackdrop(bmp) else null
            runOnUiThread {
                if (!browsing || request != browseRequest) return@runOnUiThread
                if (bmp != null) {
                    currentUrl = ref.url
                    prefs.edit().putString(FramePrefs.LAST_SHOWN_URL, ref.url).apply()
                    if (kind == null) {
                        showAtOnce(bmp, backdrop, ref.url)
                    } else {
                        transitionTo(bmp, backdrop, ref.url, kind, BROWSE_TRANSITION_MS)
                    }
                }
                onShown?.invoke()
            }
            if (bmp != null && ref.id >= 0 && serverReachable()) {
                try {
                    client?.reportShown(ref.id)
                } catch (e: Exception) {
                    // Best effort.
                }
            }
        }
    }

    private fun showBrowseLabel(text: String) {
        browseHandler.removeCallbacks(hideBrowseLabel)
        browseLabel.animate().cancel()
        browseLabel.text = text
        browseLabel.alpha = 1f
        browseLabel.visibility = View.VISIBLE
        browseHandler.postDelayed(hideBrowseLabel, BROWSE_LABEL_MS)
    }

    /** Grid thumbnail from the cache, or null while it is being decoded. UI thread. */
    private fun thumbFor(ref: ImageRef, width: Int, height: Int): Bitmap? {
        val key = "${ref.url}|$width"
        val cached = thumbCache.get(key)
        if (cached == null && key !in thumbFailed && thumbLoading.add(key)) {
            thumbExecutor.execute {
                val bmp = try {
                    loadThumb(ref, width, height)
                } catch (e: Exception) {
                    null
                }
                runOnUiThread {
                    thumbLoading.remove(key)
                    if (bmp == null) thumbFailed.add(key) else thumbCache.put(key, bmp)
                    browseView.invalidate()
                }
            }
        }
        return cached
    }

    /** Decode a photo just big enough to cover a width x height cell. */
    private fun loadThumb(ref: ImageRef, width: Int, height: Int): Bitmap? {
        val file = when {
            isCached(ref) -> imageFile(ref.url)
            serverReachable() -> ensureFile(ref)
            else -> return null
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val scale = maxOf(
            width.toFloat() / bounds.outWidth,
            height.toFloat() / bounds.outHeight,
        )
        var sample = 1
        while (sample * 2 <= 1f / scale) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val decoded = BitmapFactory.decodeFile(file.path, options) ?: return null
        val targetW = ceil(bounds.outWidth * scale).toInt().coerceAtLeast(1)
        val targetH = ceil(bounds.outHeight * scale).toInt().coerceAtLeast(1)
        if (decoded.width <= targetW * 5 / 4) return decoded
        val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    /** Put the last photo on screen at start, before (or without) the server. */
    private fun showLastPhoto() {
        if (screenUrl != null) return
        val url = prefs.getString(FramePrefs.LAST_SHOWN_URL, null) ?: return
        val file = imageFile(url)
        if (!file.isFile) return
        Thread {
            val bmp = decodeForScreen(file) ?: return@Thread
            runOnUiThread {
                if (screenUrl == null && frameView.visibility == View.VISIBLE) {
                    screenUrl = url
                    frameView.setImageBitmap(bmp)
                    refreshPan()
                }
            }
        }.start()
    }

    private fun updateKnownLists(state: FrameState) {
        knownPlaylist = state.images
        knownLibrary = state.library ?: state.images
        knownMode = state.mode
        knownSingle = state.single
        knownRandom = state.random
        knownInterval = state.intervalSeconds
        knownVersion = state.version
        saveLists()
        updateCaption()  // a caption may have changed
        startPrefetch(state.library != null)
    }

    private fun refsToJson(refs: List<ImageRef>): JSONArray {
        val array = JSONArray()
        for (ref in refs) {
            array.put(
                JSONObject().put("id", ref.id).put("url", ref.url).put("tags", JSONArray(ref.tags))
                    .put("caption", ref.caption ?: JSONObject.NULL)
            )
        }
        return array
    }

    private fun refsFromJson(array: JSONArray?): List<ImageRef> {
        if (array == null) return emptyList()
        return (0 until array.length()).map { ImageRef.fromJson(array.getJSONObject(it)) }
    }

    private fun saveLists() {
        try {
            val json = JSONObject()
                .put("playlist", refsToJson(knownPlaylist))
                .put("library", refsToJson(knownLibrary))
                .put("mode", knownMode)
                .put("random", knownRandom)
                .put("interval", knownInterval)
                .put("version", knownVersion)
            knownSingle?.let { json.put("single", refsToJson(listOf(it)).getJSONObject(0)) }
            val file = File(filesDir, LISTS_FILE)
            val tmp = File(filesDir, "$LISTS_FILE.tmp")
            tmp.writeText(json.toString())
            if (!tmp.renameTo(file)) tmp.delete()
        } catch (e: Exception) {
            Log.w("MemoryLink", "Could not save image lists", e)
        }
    }

    private fun loadLists() {
        try {
            val file = File(filesDir, LISTS_FILE)
            if (!file.isFile) return
            val json = JSONObject(file.readText())
            knownPlaylist = refsFromJson(json.optJSONArray("playlist"))
            knownLibrary = refsFromJson(json.optJSONArray("library"))
            knownMode = json.optString("mode", "slideshow")
            knownRandom = json.optBoolean("random", false)
            knownInterval = json.optInt("interval", 30)
            knownVersion = json.optLong("version", -1L)
            knownSingle = json.optJSONObject("single")?.let { ImageRef.fromJson(it) }
            slideshow = Slideshow(
                knownMode, knownSingle, knownPlaylist, knownRandom, knownInterval, knownVersion,
            )
        } catch (e: Exception) {
            Log.w("MemoryLink", "Could not read image lists", e)
        }
    }

    /**
     * Download every known photo in the background, so the frame can show them
     * all when it is away from home. With [cleanUp], photos that are no longer
     * on the server are removed from the tablet afterwards.
     */
    private fun startPrefetch(cleanUp: Boolean) {
        lastPrefetchAt = SystemClock.elapsedRealtime()
        if (!prefetching.compareAndSet(false, true)) {
            prefetchAgain = true
            return
        }
        val thread = Thread({
            try {
                do {
                    prefetchAgain = false
                    prefetchAll(cleanUp)
                } while (prefetchAgain && running)
            } finally {
                prefetching.set(false)
            }
        }, "prefetch")
        thread.priority = Thread.MIN_PRIORITY
        thread.start()
    }

    private fun prefetchAll(cleanUp: Boolean) {
        val refs = (knownPlaylist + knownLibrary).distinctBy { it.url }
        for (ref in refs) {
            if (!running) return
            if (isCached(ref)) continue
            if (imageDir.usableSpace < MIN_FREE_BYTES) return
            try {
                ensureFile(ref)
            } catch (e: Exception) {
                return // server gone; try again later
            }
        }
        if (cleanUp) removeUnusedFiles(refs)
    }

    private fun removeUnusedFiles(refs: List<ImageRef>) {
        val keep = HashSet<String>()
        for (ref in refs) keep.add(imageFile(ref.url).name)
        prefs.getString(FramePrefs.LAST_SHOWN_URL, null)?.let { keep.add(imageFile(it).name) }
        val cutoff = System.currentTimeMillis() - 3_600_000L
        imageDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name !in keep && file.lastModified() < cutoff) file.delete()
        }
    }

    private enum class Transition {
        DISSOLVE, SLIDE_LEFT, SLIDE_RIGHT, SLIDE_UP, SLIDE_DOWN, ZOOM_IN, ZOOM_OUT,

        // 3D, drawn by Transition3DView (same names there).
        LEAPFROG, TURNAROUND, CUBE, DOOR, FALL_AWAY, CAROUSEL, CARD_STACK, BLINDS,
    }

    /** The 3D counterpart of [kind], or null for the flat transitions. */
    private fun kind3D(kind: Transition): Transition3DView.Kind? =
        Transition3DView.Kind.values().firstOrNull { it.name == kind.name }

    /** How long each 3D transition takes. */
    private fun duration3D(kind: Transition3DView.Kind): Long = when (kind) {
        Transition3DView.Kind.LEAPFROG, Transition3DView.Kind.TURNAROUND -> 1700L
        Transition3DView.Kind.FALL_AWAY, Transition3DView.Kind.CAROUSEL,
        Transition3DView.Kind.BLINDS -> 1500L
        Transition3DView.Kind.CUBE, Transition3DView.Kind.DOOR -> 1300L
        Transition3DView.Kind.CARD_STACK -> 1200L
    }

    // Two screen pictures, reused by every 3D transition (allocating new
    // full-screen bitmaps for each one ran the frame out of memory).
    // Two pairs, used in turn, so a picture is never redrawn while the
    // previous transition may still be drawing it.
    private val snapshots = arrayOfNulls<Bitmap>(4)
    private var snapshotPair = 0

    // 3D transitions that ran far slower than planned (the tablet can't keep
    // up); after two, the frame uses the flat transitions for a while.
    private var slow3DCount = 0
    private var no3DUntil = 0L

    /**
     * Picture of what the photo area shows now (backdrop and photo), into slot
     * [slot]. Taken at a reduced size (at most SNAPSHOT_MAX_SIDE), which is
     * plenty while it moves and keeps the work small on older tablets.
     */
    private fun snapshotScreen(slot: Int): Bitmap? {
        val w = frameView.width
        val h = frameView.height
        if (w <= 0 || h <= 0) return null
        val scale = minOf(1f, SNAPSHOT_MAX_SIDE.toFloat() / maxOf(w, h))
        val sw = Math.round(w * scale).coerceAtLeast(1)
        val sh = Math.round(h * scale).coerceAtLeast(1)
        return try {
            var bmp = snapshots[slot]
            if (bmp == null || bmp.width != sw || bmp.height != sh) {
                snapshots[slot] = null
                bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.RGB_565)
                snapshots[slot] = bmp
            }
            val canvas = Canvas(bmp!!)
            canvas.drawColor(backColor())
            canvas.scale(sw.toFloat() / w, sh.toFloat() / h)
            for (view in arrayOf(backdropView, backdropDim, frameView)) {
                if (view.visibility != View.VISIBLE) continue
                if (view.alpha < 1f) {
                    val save = canvas.saveLayerAlpha(
                        0f, 0f, w.toFloat(), h.toFloat(), (view.alpha * 255f).toInt(),
                    )
                    view.draw(canvas)
                    canvas.restoreToCount(save)
                } else {
                    view.draw(canvas)
                }
            }
            bmp
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    /**
     * Show [bmp] with a 3D transition: take a picture of the screen now, put
     * the new photo in place underneath, take a picture of that, and let
     * Transition3DView play between the two. False if that isn't possible
     * (then the caller falls back to a flat transition).
     */
    private fun transition3DTo(
        bmp: Bitmap,
        backdrop: Bitmap?,
        url: String?,
        kind: Transition3DView.Kind,
    ): Boolean {
        panAnimator?.cancel()
        val prepStart = SystemClock.elapsedRealtime()
        snapshotPair = 1 - snapshotPair
        val old = snapshotScreen(2 * snapshotPair) ?: return false
        screenUrl = url
        if (blurEnabled) setBackdrop(backdrop) else setBackdrop(null)
        frameView.setImageBitmap(bmp)
        if (displayMode == "pan") panMatrix(frameView, 0f)?.let { frameView.imageMatrix = it }
        val new = snapshotScreen(2 * snapshotPair + 1)
        if (new == null) {
            refreshPan()
            return true
        }
        val direction = when (kind) {
            Transition3DView.Kind.CUBE -> intArrayOf(1, -1, 2, -2)[random.nextInt(4)]
            Transition3DView.Kind.LEAPFROG, Transition3DView.Kind.FALL_AWAY -> 1
            else -> if (random.nextBoolean()) 1 else -1
        }
        val prepMs = SystemClock.elapsedRealtime() - prepStart
        val planned = duration3D(kind)
        transition3D.start(kind, old, new, planned, direction) { tookMs ->
            refreshPan()
            note3DSpeed(kind, prepMs, tookMs, planned)
        }
        return true
    }

    /**
     * Keep an eye on how long 3D transitions really take. Some tablets can't
     * keep up and stall for many seconds; after two such transitions the frame
     * uses the flat transitions for an hour.
     */
    private fun note3DSpeed(kind: Transition3DView.Kind, prepMs: Long, tookMs: Long, plannedMs: Long) {
        val slow = prepMs > SLOW_3D_PREP_MS || tookMs > plannedMs * 5 / 2 + 500L
        if (!slow) {
            slow3DCount = 0
            return
        }
        slow3DCount++
        Log.w(
            "MemoryLink",
            "3D transition $kind slow: preparing $prepMs ms, playing $tookMs ms (planned $plannedMs)",
        )
        if (slow3DCount >= 2) {
            slow3DCount = 0
            no3DUntil = SystemClock.elapsedRealtime() + NO_3D_MS
            Log.w("MemoryLink", "This tablet can't keep up with 3D transitions; flat ones for an hour")
        }
    }

    /** Effects enabled in the web UI; an empty selection means all of them. */
    private fun transitionKinds(): List<Transition> {
        val names = enabledTransitions
        val all = Transition.values().toList()
        var kinds = if (names.isEmpty()) all else {
            val allowed = names.toSet()
            all.filter { it.name in allowed }.ifEmpty { all }
        }
        if (SystemClock.elapsedRealtime() < no3DUntil) {
            kinds = kinds.filter { kind3D(it) == null }
                .ifEmpty { all.filter { kind3D(it) == null } }
        }
        return kinds
    }

    /** Animate the new bitmap in over the old one with a random effect. */
    private fun transitionTo(
        bmp: Bitmap,
        backdrop: Bitmap?,
        url: String?,
        forced: Transition? = null,
        durationMs: Long = 0L,
    ) {
        val kinds = transitionKinds()
        var kind = forced ?: kinds[random.nextInt(kinds.size)]
        resetNextFrame()
        val kind3D = kind3D(kind)
        if (kind3D != null) {
            if (transition3DTo(bmp, backdrop, url, kind3D)) return
            kind = Transition.DISSOLVE
        }
        screenUrl = url
        nextFrameView.setBackgroundColor(if (blurEnabled) Color.TRANSPARENT else backColor())
        if (blurEnabled) setBackdrop(backdrop) else setBackdrop(null)
        nextFrameView.setImageBitmap(bmp)
        if (displayMode == "pan") panMatrix(nextFrameView, 0f)?.let { nextFrameView.imageMatrix = it }
        nextFrameView.visibility = View.VISIBLE

        val duration = if (durationMs > 0L) durationMs else 550L + random.nextInt(450)
        val width = (if (frameView.width > 0) frameView.width
            else resources.displayMetrics.widthPixels).toFloat()
        val height = (if (frameView.height > 0) frameView.height
            else resources.displayMetrics.heightPixels).toFloat()

        val animator = nextFrameView.animate().setDuration(duration)
        when (kind) {
            Transition.DISSOLVE -> {
                nextFrameView.alpha = 0f
                animator.alpha(1f).setInterpolator(AccelerateDecelerateInterpolator())
            }
            Transition.SLIDE_LEFT -> {
                nextFrameView.translationX = width
                animator.translationX(0f).setInterpolator(DecelerateInterpolator())
            }
            Transition.SLIDE_RIGHT -> {
                nextFrameView.translationX = -width
                animator.translationX(0f).setInterpolator(DecelerateInterpolator())
            }
            Transition.SLIDE_UP -> {
                nextFrameView.translationY = height
                animator.translationY(0f).setInterpolator(DecelerateInterpolator())
            }
            Transition.SLIDE_DOWN -> {
                nextFrameView.translationY = -height
                animator.translationY(0f).setInterpolator(DecelerateInterpolator())
            }
            Transition.ZOOM_IN -> {
                nextFrameView.scaleX = 1.18f
                nextFrameView.scaleY = 1.18f
                nextFrameView.alpha = 0f
                animator.scaleX(1f).scaleY(1f).alpha(1f)
                    .setInterpolator(DecelerateInterpolator())
            }
            Transition.ZOOM_OUT -> {
                nextFrameView.scaleX = 0.82f
                nextFrameView.scaleY = 0.82f
                nextFrameView.alpha = 0f
                animator.scaleX(1f).scaleY(1f).alpha(1f)
                    .setInterpolator(DecelerateInterpolator())
            }
            else -> {
                // 3D kinds are handled above; never reached.
                nextFrameView.alpha = 0f
                animator.alpha(1f)
            }
        }
        animator.withEndAction { finishTransition(bmp) }
    }

    /** Put [bmp] on screen without any transition. */
    private fun showAtOnce(bmp: Bitmap, backdrop: Bitmap?, url: String?) {
        screenUrl = url
        resetNextFrame()
        if (blurEnabled) setBackdrop(backdrop) else setBackdrop(null)
        frameView.setImageBitmap(bmp)
        refreshPan()
    }

    private fun finishTransition(bmp: Bitmap) {
        frameView.setImageBitmap(bmp)
        resetNextFrame()
        refreshPan()
    }

    private fun resetNextFrame() {
        transition3D.cancel()
        nextFrameView.animate().cancel()
        nextFrameView.alpha = 1f
        nextFrameView.translationX = 0f
        nextFrameView.translationY = 0f
        nextFrameView.scaleX = 1f
        nextFrameView.scaleY = 1f
        nextFrameView.setImageDrawable(null)
        nextFrameView.visibility = View.GONE
    }

    private fun setStatus(msg: String) {
        runOnUiThread {
            statusView.text = msg
            statusView.visibility = if (browsing) View.GONE else View.VISIBLE
        }
    }

    private fun clearStatus() {
        runOnUiThread { statusView.visibility = View.GONE }
    }

    private fun hideSystemBars(immersive: Boolean) {
        val decor = window.decorView
        decor.systemUiVisibility = if (immersive) {
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                .or(View.SYSTEM_UI_FLAG_FULLSCREEN)
                .or(View.SYSTEM_UI_FLAG_HIDE_NAVIGATION)
                .or(View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
                .or(View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
                .or(View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        } else {
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && frameView.visibility == View.VISIBLE) hideSystemBars(true)
        // Back in front (after the lock screen or a dialog): make sure the
        // orientation lock holds.
        if (hasFocus && orientationLock != "auto" && !orientationMatches()) {
            nudgeOrientation("on focus")
        }
    }

    override fun onResume() {
        super.onResume()
        // Again here: on Android 12+ a service can only be started from the
        // front, so if it was stopped this brings it back.
        KeepOnlineService.start(this)
        if (orientationLock != "auto" && !orientationMatches()) nudgeOrientation("on resume")
        // Someone switched the screen on (power button) while it was off for
        // sleep: treat that like a touch.
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (sleeping && sleepingReal && pm.isInteractive &&
            SystemClock.elapsedRealtime() - sleepStartedAt > 3_000L
        ) {
            touchWakeAt = System.currentTimeMillis()
            evaluateSleep()
        }
        if (running && hasBluetoothPermissions()) {
            startBluetoothScanning()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseAwakeLocks()
        KeepOnlineService.stop(this)
        try {
            unregisterReceiver(screenReceiver)
        } catch (e: IllegalArgumentException) {
            // Not registered.
        }
        clockHandler.removeCallbacks(clockTicker)
        browseHandler.removeCallbacksAndMessages(null)
        sleepHandler.removeCallbacksAndMessages(null)
        panAnimator?.cancel()
        stopFrame()
        browseExecutor.shutdownNow()
        bluetoothNameExecutor.shutdownNow()
        reporter.shutdownNow()
        thumbExecutor.shutdownNow()
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when {
            // From the grid back to the photo.
            browseView.gridVisible -> {
                touchBrowse()
                closeGrid()
            }
            // From a photo opened in the grid back to the grid.
            browsing && openedFromGrid -> {
                touchBrowse()
                openGrid()
            }
            browsing -> endBrowse()
            else -> super.onBackPressed()
        }
    }

    companion object {
        /**
         * Corners of the picture opening in splash_landscape.jpg and
         * splash_portrait.jpg (top-left, top-right, bottom-right, bottom-left),
         * as x,y fractions of the artwork's size. Change these together with
         * the artwork.
         */
        private val SPLASH_OPENING_LANDSCAPE = floatArrayOf(
            0.410920f, 0.566489f,
            0.595905f, 0.561170f,
            0.609914f, 0.757979f,
            0.421695f, 0.771277f,
        )
        private val SPLASH_OPENING_PORTRAIT = floatArrayOf(
            0.311170f, 0.492098f,
            0.722074f, 0.491379f,
            0.740691f, 0.775144f,
            0.319149f, 0.777299f,
        )

        /** The splash stays at least this long ... */
        private const val SPLASH_MIN_MS = 5_000L

        /** The splash waits at most this long for the locked orientation. */
        private const val SPLASH_ORIENTATION_WAIT_MS = 4_000L

        /** Levels of the splash shown inside itself. */
        private const val SPLASH_DROSTE_DEPTH = 4

        /** Longest wait for the Droste splash before the plain artwork shows. */
        private const val SPLASH_DROSTE_WAIT_MS = 8_000L

        /** The Droste image shows this long before the last photo comes in. */
        private const val SPLASH_DROSTE_SHOW_MS = 2_000L

        /** Duration of the change from the Droste image to the last photo. */
        private const val SPLASH_CHANGE_MS = 1_200L

        /** The last photo is decoded at most this big for the splash. */
        private const val SPLASH_PHOTO_SIZE = 1024

        /** ... and up to this much longer while the tablet looks for a network. */
        private const val SPLASH_WIFI_EXTRA_MS = 7_000L

        /** Photos leaving the cache are recycled this long after (past any transition). */
        private const val RELEASE_DELAY_MS = 4_000L

        /** Longer side of the screen pictures used by 3D transitions. */
        /** How long after asking for an orientation the frame checks it. */
        private const val ORIENTATION_CHECK_MS = 2_000L

        /** How often the frame checks (and nudges) after asking. */
        private const val ORIENTATION_CHECKS = 5

        /** Time between the fixed and the sensor request of a nudge. */
        private const val ORIENTATION_NUDGE_MS = 600L

        private const val SNAPSHOT_MAX_SIDE = 1024

        /** Preparing a 3D transition longer than this counts as slow. */
        private const val SLOW_3D_PREP_MS = 1_000L

        /** How long the frame keeps to flat transitions after slow 3D ones. */
        private const val NO_3D_MS = 60 * 60_000L

        /** How often the frame checks its sleep schedule. */
        private const val SLEEP_CHECK_MS = 20_000L

        /** Height of the tag chips above the photo grid. */
        private const val TAG_BAR_DP = 64

        private const val SPLASH_OVERSAMPLE = 1.5f

        /** Crop the photo to fill the opening only if at least this much of it stays visible. */
        private const val SPLASH_FILL_MIN_KEPT = 0.75f

        private const val POLL_MS = 6000L
        private const val NETWORK_RETRY_MS = 2000L
        private const val SERVER_GRACE_MS = 20000L

        /** Without a server, the notice on screen goes away after this long. */
        private const val OFFLINE_NOTICE_MS = 30_000L
        private const val LONGPOLL_SECONDS = 15
        private const val PLACEHOLDER = "\u0000placeholder"
        private const val UPDATE_FILE = "update.apk"
        private const val BLUETOOTH_PERMISSION_REQUEST = 1001
        private const val BLUETOOTH_SCAN_MS = 10_000L
        private const val BLUETOOTH_INTERVAL_MS = 120_000L
        private const val BLUETOOTH_ENABLE_RETRY_MS = 30_000L

        /** Browsing ends after this long without a touch, while the server is reachable. */
        private const val BROWSE_TIMEOUT_MS = 3 * 60_000L
        private const val BROWSE_CHECK_MS = 5_000L
        /** The slideshow thread looks again at least this often when idle... */
        private const val SLIDE_IDLE_MS = 1_000L

        /** ...and at most this long ahead of the next slide. */
        private const val SLIDE_MAX_WAIT_MS = 5_000L

        /** A photo that couldn't be shown is tried again after this long. */
        private const val SLIDE_RETRY_MS = 2_000L

        /** How long the slideshow waits for the UI thread to start a photo. */
        private const val UI_WAIT_MS = 10_000L
        private const val BROWSE_TRANSITION_MS = 350L
        private const val BROWSE_LABEL_MS = 2_000L
        private const val CONTACT_FRESH_MS = 30_000L
        private const val PREFETCH_RETRY_MS = 10 * 60_000L
        private const val MIN_FREE_BYTES = 200L * 1024 * 1024
        private const val LISTS_FILE = "image-lists.json"
    }
}
