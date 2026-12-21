package com.attendance.prototype

import android.Manifest
import android.annotation.SuppressLint
import android.app.DatePickerDialog
import android.app.Dialog
import android.app.TimePickerDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executors
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.LocationServices
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.launch
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class TeacherActivity : AppCompatActivity() {

    private lateinit var bleAdvertiser: BleBeaconAdvertiser
    private lateinit var receiptGattServer: TeacherReceiptGattServer
    private var proofScannerDialog: Dialog? = null
    private val proofCameraExecutor = Executors.newSingleThreadExecutor()
    private val proofCameraPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) openScanProofQr() else Toast.makeText(this, "Camera permission is needed to scan proof QRs", Toast.LENGTH_SHORT).show()
    }
    private lateinit var rootLayout: LinearLayout
    private lateinit var contentContainer: FrameLayout
    private lateinit var navToday: LinearLayout
    private lateinit var navLive: LinearLayout
    private lateinit var navReports: LinearLayout
    private lateinit var navStudents: LinearLayout

    private var currentTab = 0
    private var serverClockOffsetMs: Long = 0L

    private var activeSessionId: String? = null
    private var activeSessionSecret: String? = null
    private var activeCourseCode: String = ""
    private var activeStartedAtMs: Long = 0L
    private var activeScanWindowUntilMs: Long = 0L

    private var scheduleData: ScheduleResponse = ScheduleResponse()
    private var coursesList: List<CourseItem> = emptyList()
    private var studentsOverview: List<StudentOverviewItem> = emptyList()
    private var latestRosterRecords: List<RosterRecord> = emptyList()
    private var selectedReportCourse: String = ""
    private var currentAnalytics: CourseAnalyticsResponse? = null
    private var studentSearchQuery: String = ""
    private var bleAdvertisingActive: Boolean = false

    // In-place Live view handles so buttons are never destroyed mid-tap
    private var liveQrImageView: ImageView? = null
    private var fullscreenQrImageView: ImageView? = null
    private var liveBeaconChip: TextView? = null
    private var liveTitleView: TextView? = null
    private var liveCounterText: TextView? = null
    private var liveSubCounterText: TextView? = null
    private var liveWindowText: TextView? = null
    private var liveWindowBtn: TextView? = null
    private var liveRosterContainer: LinearLayout? = null
    private var lastRenderedRosterSig: String = ""
    private var lastRotatedSlot: Long = -1L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var networkCallbackRegistered = false

    private var wasOnline = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        private fun onValidatedOnline() {
            mainHandler.post {
                lifecycleScope.launch {
                    try {
                        val synced = TeacherOfflineStore.syncNow(this@TeacherActivity)
                        if (!synced) ApiClient.scheduleBackgroundSync(this@TeacherActivity)
                        syncServerClock()
                        refreshAllData()
                    } catch (e: Exception) {
                        Log.w("TeacherActivity", "Reconnect sync failed: ${e.message}")
                        ApiClient.scheduleBackgroundSync(this@TeacherActivity)
                    }
                }
            }
        }
        override fun onAvailable(network: Network) {
            if (isOnline()) onValidatedOnline()
        }
        override fun onLost(network: android.net.Network) {
            wasOnline = false
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val attendLockOnline = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (!attendLockOnline) {
                wasOnline = false
                return
            }
            if (wasOnline) return
            wasOnline = true
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                onValidatedOnline()
            }
        }
    }
    private val liveTicker = object : Runnable {
        override fun run() {
            try {
                rotateBeaconAndQrIfNeeded()
                if (currentTab == 1 && !activeSessionId.isNullOrBlank()) {
                    updateLiveDynamicViews(forceRosterRedraw = false)
                }
            } catch (_: Throwable) {}
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val rosterPoller = object : Runnable {
        override fun run() {
            if (!activeSessionId.isNullOrBlank() && isOnline()) {
                lifecycleScope.launch {
                    fetchLiveRosterOnly()
                }
            }
            mainHandler.postDelayed(this, 2500L)
        }
    }

    private val enableBtLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        lastRotatedSlot = -1L
        rotateBeaconAndQrIfNeeded()
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        lastRotatedSlot = -1L
        rotateBeaconAndQrIfNeeded()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                getSharedPreferences("attendlock_diag", Context.MODE_PRIVATE)
                    .edit()
                    .putString("last_crash", Log.getStackTraceString(throwable).take(3500))
                    .commit()
            } catch (_: Throwable) {}
            prevHandler?.uncaughtException(thread, throwable)
        }

        bleAdvertiser = BleBeaconAdvertiser(this).apply {
            onAdvertiseSuccess = {
                bleAdvertisingActive = true
                mainHandler.post { updateBeaconChipUi() }
            }
            onAdvertiseFailure = {
                bleAdvertisingActive = false
                mainHandler.post { updateBeaconChipUi() }
            }
        }
        receiptGattServer = TeacherReceiptGattServer(this).apply {
            onReceiptReceived = { line ->
                mainHandler.post { handleIncomingReceipt(line, "BLE") }
            }
        }

        // Hydrate state immediately from local offline store so offline startup is instant
        hydrateFromOfflineStore()

        buildScaffold()
        requestTeacherPermissions()

        lifecycleScope.launch {
            if (isOnline()) {
                try { TeacherOfflineStore.syncNow(this@TeacherActivity) } catch (_: Exception) {}
                syncServerClock()
            }
            refreshAllData()
        }
    }

    private fun hydrateFromOfflineStore() {
        scheduleData = TeacherOfflineStore.getSchedule(this)
        coursesList = TeacherOfflineStore.getCourses(this)
        studentsOverview = TeacherOfflineStore.getStudentsOverview(this)
        val cachedAct = TeacherOfflineStore.getActiveSession(this)
        if (cachedAct != null) {
            activeSessionId = cachedAct.sessionId
            activeSessionSecret = cachedAct.sessionSecret
            activeCourseCode = cachedAct.courseCode
            activeStartedAtMs = cachedAct.startedAtMs
            activeScanWindowUntilMs = cachedAct.scanWindowUntilMs
            latestRosterRecords = TeacherOfflineStore.getRoster(this, cachedAct.sessionId)
        }
        if (selectedReportCourse.isEmpty() && coursesList.isNotEmpty()) {
            selectedReportCourse = safeStr(coursesList.first().courseCode)
            currentAnalytics = TeacherOfflineStore.getCourseAnalytics(this, selectedReportCourse)
        }
    }

    override fun onResume() {
        super.onResume()
        registerNetworkMonitor()
        lastRotatedSlot = -1L
        mainHandler.removeCallbacks(liveTicker)
        mainHandler.removeCallbacks(rosterPoller)
        mainHandler.post(liveTicker)
        mainHandler.post(rosterPoller)
        if (isOnline() && TeacherOfflineStore.pendingSyncCount(this) > 0) {
            lifecycleScope.launch {
                try {
                    val ok = TeacherOfflineStore.syncNow(this@TeacherActivity)
                    if (!ok) ApiClient.scheduleBackgroundSync(this@TeacherActivity)
                    refreshAllData()
                } catch (e: Exception) {
                    Log.w("TeacherActivity", "Resume sync failed: ${e.message}")
                    ApiClient.scheduleBackgroundSync(this@TeacherActivity)
                }
            }
        }
    }
    override fun onPause() {
        unregisterNetworkMonitor()
        mainHandler.removeCallbacks(liveTicker)
        mainHandler.removeCallbacks(rosterPoller)
        super.onPause()
    }

    override fun onDestroy() {
        unregisterNetworkMonitor()
        mainHandler.removeCallbacks(liveTicker)
        mainHandler.removeCallbacks(rosterPoller)
        proofScannerDialog?.dismiss()
        proofCameraExecutor.shutdown()
        receiptGattServer.stop()
        bleAdvertiser.stop()
        super.onDestroy()
    }

    private fun registerNetworkMonitor() {
        if (networkCallbackRegistered) return
        try {
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                .build()
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.registerNetworkCallback(req, networkCallback)
            networkCallbackRegistered = true
        } catch (_: Exception) {}
    }

    private fun unregisterNetworkMonitor() {
        if (!networkCallbackRegistered) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {}
        networkCallbackRegistered = false
    }

    private fun isOnline(): Boolean = ApiClient.isValidatedOnline(this)
    private fun dp(v: Int): Int = ThemeHelper.dp(this, v)
    private fun safeStr(s: String?): String = s ?: ""
    private fun <T> safeList(l: List<T>?): List<T> = l ?: emptyList()

    private fun createBottomDialog(): Dialog {
        val d = Dialog(this)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        return d
    }

    private fun buildScaffold() {
        val p = ThemeHelper.palette(this)
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.bg)
        }

        contentContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val divider = View(this).apply {
            setBackgroundColor(p.border)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        }

        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(p.card)
            setPadding(dp(8), dp(6), dp(8), dp(8))
        }

        navToday = makeNavItem("Today", "calendar", 0)
        navLive = makeNavItem("Live", "qr", 1)
        navReports = makeNavItem("Reports", "chart", 2)
        navStudents = makeNavItem("Students", "users", 3)

        bottomBar.addView(navToday)
        bottomBar.addView(navLive)
        bottomBar.addView(navReports)
        bottomBar.addView(navStudents)

        rootLayout.addView(contentContainer)
        rootLayout.addView(divider)
        rootLayout.addView(bottomBar)

        setContentView(rootLayout)
        ThemeHelper.applyWindowAndInsets(this, rootLayout)
        updateNavSelection()
        renderCurrentTab()
    }

    private fun makeNavItem(label: String, iconType: String, index: Int): LinearLayout {
        val p = ThemeHelper.palette(this)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(6), dp(4), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            val icon = ImageView(this@TeacherActivity).apply {
                setImageDrawable(ThemeHelper.navIcon(iconType, p.navInactive))
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { bottomMargin = dp(2) }
            }
            val tv = TextView(this@TeacherActivity).apply {
                text = label
                textSize = 11.5f
                setTextColor(p.navInactive)
                gravity = Gravity.CENTER
            }
            addView(icon)
            addView(tv)
            setOnClickListener {
                currentTab = index
                updateNavSelection()
                renderCurrentTab()
                if (index == 2 && selectedReportCourse.isNotEmpty()) {
                    lifecycleScope.launch { loadCourseAnalytics(selectedReportCourse) }
                }
            }
        }
    }

    private fun updateNavSelection() {
        val p = ThemeHelper.palette(this)
        listOf(navToday, navLive, navReports, navStudents).forEachIndexed { idx, item ->
            val selected = idx == currentTab
            val color = if (selected) p.accentBlue else p.navInactive
            (item.getChildAt(0) as? ImageView)?.setColorFilter(color)
            (item.getChildAt(1) as? TextView)?.apply {
                setTextColor(color)
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
            item.background = if (selected) ThemeHelper.raisedBg(this, 12) else null
        }
    }

    private fun renderCurrentTab() {
        contentContainer.removeAllViews()
        when (currentTab) {
            0 -> renderTodayTab()
            1 -> renderLiveTab()
            2 -> renderReportsTab()
            3 -> renderStudentsTab()
        }
    }

    private fun buildOfflineSyncBanner(): View? {
        val online = isOnline()
        val pending = TeacherOfflineStore.pendingSyncCount(this)
        if (online && pending == 0) return null

        val p = ThemeHelper.palette(this)
        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ThemeHelper.tintedCardBg(
                this@TeacherActivity,
                if (p.isDark) "#292111" else "#FFFBEB",
                if (p.isDark) "#57431D" else "#FDE68A",
                14
            )
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val head = TextView(this).apply {
            text = if (!online) {
                if (pending > 0) "Offline mode · $pending item(s) waiting to sync" else "Offline mode · using cached data"
            } else {
                "$pending offline item(s) waiting to sync"
            }
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.amber)
        }
        val sub = TextView(this).apply {
            text = if (!online) {
                "Classes, QR codes & manual marks work offline and auto-sync online."
            } else {
                "Internet detected — tap Sync now to upload offline classes."
            }
            textSize = 11.5f
            setTextColor(p.textSecondary)
        }
        textCol.addView(head)
        textCol.addView(sub)
        banner.addView(textCol)

        if (pending > 0) {
            val syncBtn = TextView(this).apply {
                text = "Sync now"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                background = ThemeHelper.primaryBtnBg(this@TeacherActivity, 10)
                setPadding(dp(12), dp(7), dp(12), dp(7))
                setOnClickListener {
                    text = "Syncing..."
                    lifecycleScope.launch {
                        val ok = try {
                            TeacherOfflineStore.syncNow(this@TeacherActivity)
                        } catch (_: Exception) {
                            false
                        }
                        if (ok) {
                            Toast.makeText(this@TeacherActivity, "All offline data synced!", Toast.LENGTH_SHORT).show()
                            refreshAllData()
                        } else {
                            Toast.makeText(this@TeacherActivity, "Still offline — saved locally", Toast.LENGTH_SHORT).show()
                            renderCurrentTab()
                        }
                    }
                }
            }
            banner.addView(syncBtn)
        }
        return banner
    }

    // ========================================================================
    // TAB 0: TODAY
    // ========================================================================
    private fun renderTodayTab() {
        val p = ThemeHelper.palette(this)
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(28))
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val titleTv = TextView(this).apply {
            text = "Today"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val refreshBtn = TextView(this).apply {
            text = "Refresh"
            textSize = 13f
            setTextColor(p.textSecondary)
            background = ThemeHelper.raisedBg(this@TeacherActivity, 12)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener {
                lifecycleScope.launch {
                    if (isOnline()) {
                        try { TeacherOfflineStore.syncNow(this@TeacherActivity) } catch (_: Exception) {}
                        refreshAllData()
                    } else {
                        hydrateFromOfflineStore()
                        renderCurrentTab()
                        Toast.makeText(this@TeacherActivity, "Showing cached offline data", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        topRow.addView(titleTv)
        topRow.addView(refreshBtn)
        col.addView(topRow)

        buildOfflineSyncBanner()?.let { col.addView(it) }

        if (!activeSessionId.isNullOrBlank()) {
            val liveBanner = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = ThemeHelper.tintedCardBg(
                    this@TeacherActivity,
                    if (p.isDark) "#0F291E" else "#ECFDF5",
                    if (p.isDark) "#1E4D38" else "#A7F3D0",
                    16
                )
                setPadding(dp(16), dp(14), dp(16), dp(14))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
                setOnClickListener {
                    currentTab = 1
                    updateNavSelection()
                    renderCurrentTab()
                }
            }
            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val bHead = TextView(this).apply {
                text = "● Live now: $activeCourseCode"
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(p.green)
            }
            val bSub = TextView(this).apply {
                text = "Tap to open QR code and live attendance"
                textSize = 12f
                setTextColor(p.textSecondary)
            }
            infoCol.addView(bHead)
            infoCol.addView(bSub)
            val openTv = TextView(this).apply {
                text = "Open"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                background = ThemeHelper.primaryBtnBg(this@TeacherActivity, 10)
                setPadding(dp(14), dp(8), dp(14), dp(8))
            }
            liveBanner.addView(infoCol)
            liveBanner.addView(openTv)
            col.addView(liveBanner)
        }

        val actRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        val schedBtn = TextView(this).apply {
            text = "+ Schedule"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = ThemeHelper.primaryBtnBg(this@TeacherActivity, 12)
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(6) }
            setOnClickListener { showScheduleClassSheet() }
        }
        val quickBtn = TextView(this).apply {
            text = "Quick start"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            gravity = Gravity.CENTER
            background = ThemeHelper.raisedBg(this@TeacherActivity, 12)
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(6) }
            setOnClickListener { showQuickStartSheet() }
        }
        val courseBtn = TextView(this).apply {
            text = "+ Course"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            gravity = Gravity.CENTER
            background = ThemeHelper.raisedBg(this@TeacherActivity, 12)
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
            setOnClickListener { showCreateCourseSheet() }
        }
        actRow.addView(schedBtn)
        actRow.addView(quickBtn)
        actRow.addView(courseBtn)
        col.addView(actRow)

        val todayHeading = TextView(this).apply {
            text = "Today's classes"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            setPadding(0, 0, 0, dp(8))
        }
        col.addView(todayHeading)

        val todayItems = safeList(scheduleData.today)
        if (todayItems.isEmpty()) {
            val emptyCard = makeCard()
            val tv = TextView(this).apply {
                text = "No classes scheduled for today. Tap + Schedule or Quick start to begin (works offline too)."
                textSize = 13f
                setTextColor(p.textSecondary)
            }
            emptyCard.addView(tv)
            col.addView(emptyCard)
        } else {
            for (item in todayItems) {
                col.addView(buildScheduleCard(item, allowStart = true))
            }
        }

        val upcomingItems = safeList(scheduleData.upcoming)
        if (upcomingItems.isNotEmpty()) {
            val upHeading = TextView(this).apply {
                text = "Upcoming"
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(p.textPrimary)
                setPadding(0, dp(8), 0, dp(8))
            }
            col.addView(upHeading)
            for (item in upcomingItems.take(8)) {
                col.addView(buildScheduleCard(item, allowStart = true))
            }
        }

        scroll.addView(col)
        contentContainer.addView(scroll)
    }

    private fun buildScheduleCard(item: ScheduledClassItem, allowStart: Boolean): View {
        val p = ThemeHelper.palette(this)
        val card = makeCard()

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val topicStr = safeStr(item.topic)
        val title = TextView(this).apply {
            text = if (topicStr.isNotBlank()) "${safeStr(item.courseCode)} · $topicStr" else safeStr(item.courseCode)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
        }
        val sub = TextView(this).apply {
            text = "${safeStr(item.classDate)} · ${safeStr(item.startTime)} (${item.durationMinutes}m)"
            textSize = 13f
            setTextColor(p.textSecondary)
            setPadding(0, dp(2), 0, 0)
        }
        left.addView(title)
        left.addView(sub)
        row.addView(left)

        val status = safeStr(item.status)
        if (status == "COMPLETED") {
            val doneTv = TextView(this).apply {
                text = "Completed (${item.attendanceCount})"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(p.green)
            }
            row.addView(doneTv)
        } else if (allowStart) {
            val startBtn = TextView(this).apply {
                text = if (status == "LIVE") "Resume" else "Start class"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                background = ThemeHelper.primaryBtnBg(this@TeacherActivity, 10)
                setPadding(dp(14), dp(9), dp(14), dp(9))
                setOnClickListener {
                    isEnabled = false
                    text = "Starting..."
                    startScheduledClass(item) {
                        isEnabled = true
                        text = "Start class"
                    }
                }
            }
            row.addView(startBtn)
        }
        card.addView(row)
        return card
    }

    // ========================================================================
    // TAB 1: LIVE SESSION (NON-DESTRUCTIVE IN-PLACE CONTROLS + OFFLINE SUPPORT)
    // ========================================================================
    private fun renderLiveTab() {
        val p = ThemeHelper.palette(this)
        lastRenderedRosterSig = ""
        liveQrImageView = null
        liveBeaconChip = null
        liveTitleView = null
        liveCounterText = null
        liveSubCounterText = null
        liveWindowText = null
        liveWindowBtn = null
        liveRosterContainer = null

        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(28))
        }

        buildOfflineSyncBanner()?.let { col.addView(it) }

        val sid = activeSessionId
        val sec = activeSessionSecret

        if (sid.isNullOrBlank() || sec.isNullOrBlank()) {
            val emptyCard = makeCard()
            val title = TextView(this).apply {
                text = "No active class session"
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(p.textPrimary)
            }
            val sub = TextView(this).apply {
                text = "Start a class from Today or launch an instant session now (works online and offline)."
                textSize = 13f
                setTextColor(p.textSecondary)
                setPadding(0, dp(6), 0, dp(14))
            }
            val quickBtn = TextView(this).apply {
                text = "Start instant session"
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = ThemeHelper.primaryBtnBg(this@TeacherActivity, 12)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52))
                setOnClickListener { showQuickStartSheet() }
            }
            emptyCard.addView(title)
            emptyCard.addView(sub)
            emptyCard.addView(quickBtn)
            col.addView(emptyCard)
            scroll.addView(col)
            contentContainer.addView(scroll)
            return
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleTv = TextView(this).apply {
            text = formatSessionHeader(activeCourseCode, activeStartedAtMs)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
        }
        liveTitleView = titleTv

        val beaconTv = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(3), 0, 0)
            setOnClickListener {
                lastRotatedSlot = -1L
                rotateBeaconAndQrIfNeeded()
                Toast.makeText(this@TeacherActivity, "Refreshing Bluetooth beacon...", Toast.LENGTH_SHORT).show()
            }
        }
        liveBeaconChip = beaconTv
        updateBeaconChipUi()

        titleCol.addView(titleTv)
        titleCol.addView(beaconTv)

        val endBtn = TextView(this).apply {
            text = "End class"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = ThemeHelper.dangerBtnBg(this@TeacherActivity, 12)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            setOnClickListener { openEndClassConfirm() }
        }
        topRow.addView(titleCol)
        topRow.addView(endBtn)
        col.addView(topRow)

        val qrCard = makeCard().apply {
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val qrFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        val qrImg = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(220), dp(220))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setOnClickListener { openLiveFullscreenQr() }
        }
        liveQrImageView = qrImg
        qrFrame.addView(qrImg)
        qrCard.addView(qrFrame)

        val counterTv = TextView(this).apply {
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(2))
        }
        val subCounterTv = TextView(this).apply {
            textSize = 13f
            setTextColor(p.textSecondary)
            gravity = Gravity.CENTER
        }
        liveCounterText = counterTv
        liveSubCounterText = subCounterTv
        qrCard.addView(counterTv)
        qrCard.addView(subCounterTv)

        val winRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(12))
        }
        val winTv = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textSecondary)
        }
        val winBtn = TextView(this).apply {
            text = "Reopen (+5m)"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.accentBlue)
            background = ThemeHelper.raisedBg(this@TeacherActivity, 14)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(8) }
            setOnClickListener {
                val nowMs = System.currentTimeMillis() + serverClockOffsetMs
                val winUntil = if (activeScanWindowUntilMs > 0L) activeScanWindowUntilMs else (activeStartedAtMs + 600_000L)
                val extendMins = if (winUntil > nowMs) 0 else 5
                val localNewUntil = if (extendMins == 0) nowMs else (nowMs + extendMins * 60_000L)
                lifecycleScope.launch {
                    try {
                        val auth = "Bearer ${ApiClient.getTeacherToken(this@TeacherActivity)}"
                        val res = ApiClient.create(this@TeacherActivity).updateScanWindow(auth, sid, WindowControlRequest(extendMins))
                        activeScanWindowUntilMs = res.scanWindowUntilMs
                    } catch (_: Exception) {
                        activeScanWindowUntilMs = localNewUntil
                    }
                    TeacherOfflineStore.saveActiveSession(
                        this@TeacherActivity,
                        CachedActiveSession(sid, activeCourseCode, sec, activeStartedAtMs, activeScanWindowUntilMs)
                    )
                    updateLiveDynamicViews(forceRosterRedraw = false)
                }
            }
        }
        liveWindowText = winTv
        liveWindowBtn = winBtn
        winRow.addView(winTv)
        winRow.addView(winBtn)
        qrCard.addView(winRow)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        fun actionBtn(label: String, primary: Boolean, rightMarginDp: Int, action: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (primary) Color.WHITE else p.textPrimary)
                gravity = Gravity.CENTER
                background = if (primary) ThemeHelper.primaryBtnBg(this@TeacherActivity, 12) else ThemeHelper.raisedBg(this@TeacherActivity, 12)
                setPadding(dp(6), dp(12), dp(6), dp(12))
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    rightMargin = dp(rightMarginDp)
                }
                setOnClickListener { action() }
            }
        }
        btnRow.addView(actionBtn("Fullscreen QR", primary = true, rightMarginDp = 6) { openLiveFullscreenQr() })
        btnRow.addView(actionBtn("Full roster", primary = false, rightMarginDp = 6) { openLiveFullRoster() })
        btnRow.addView(actionBtn("Add manually", primary = false, rightMarginDp = 0) { openLiveManualMark() })
        qrCard.addView(btnRow)
        val proofQrBtn = TextView(this).apply {
            text = "Scan proof QR (offline fallback)"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.accentBlue)
            gravity = Gravity.CENTER
            background = ThemeHelper.raisedBg(this@TeacherActivity, 12)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(44)
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                if (ContextCompat.checkSelfPermission(this@TeacherActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    openScanProofQr()
                } else {
                    proofCameraPermLauncher.launch(Manifest.permission.CAMERA)
                }
            }
        }
        qrCard.addView(proofQrBtn)
        col.addView(qrCard)

        val rosterBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        liveRosterContainer = rosterBox
        col.addView(rosterBox)

        scroll.addView(col)
        contentContainer.addView(scroll)

        lastRotatedSlot = -1L
        rotateBeaconAndQrIfNeeded()
        updateLiveDynamicViews(forceRosterRedraw = true)
    }

    private fun updateBeaconChipUi() {
        val tv = liveBeaconChip ?: return
        val p = ThemeHelper.palette(this)
        val btOn = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled == true
        when {
            !btOn -> {
                tv.text = "! Bluetooth off — tap to enable"
                tv.setTextColor(p.red)
            }
            bleAdvertisingActive -> {
                tv.text = "● Beacon broadcasting"
                tv.setTextColor(p.green)
            }
            else -> {
                tv.text = "● Starting beacon..."
                tv.setTextColor(p.amber)
            }
        }
    }

    private fun updateLiveDynamicViews(forceRosterRedraw: Boolean) {
        if (activeSessionId.isNullOrBlank()) return
        val p = ThemeHelper.palette(this)

        liveTitleView?.text = formatSessionHeader(activeCourseCode, activeStartedAtMs)

        val validRecords = latestRosterRecords.filter {
            safeStr(it.status) in setOf("VERIFIED", "APPROVED_OVERRIDE", "MANUAL_OVERRIDE")
        }
        val flaggedRecords = latestRosterRecords.filter {
            safeStr(it.status) in setOf("FLAGGED", "OFFLINE_FLAGGED")
        }
        val bleCount = validRecords.count { it.bleVerified }
        val enrolledTotal = safeList(coursesList.firstOrNull {
            safeStr(it.courseCode).equals(activeCourseCode, ignoreCase = true)
        }?.rollNos).size

        liveCounterText?.text = if (enrolledTotal > 0) {
            "${validRecords.size} / $enrolledTotal present"
        } else {
            "Verified ${validRecords.size} · Needs review ${flaggedRecords.size}"
        }
        liveSubCounterText?.text = if (enrolledTotal > 0) {
            "Verified ${validRecords.size} · Needs review ${flaggedRecords.size} ($bleCount BLE)"
        } else {
            "$bleCount Bluetooth verified"
        }

        val nowMs = System.currentTimeMillis() + serverClockOffsetMs
        val winUntil = if (activeScanWindowUntilMs > 0L) activeScanWindowUntilMs else (activeStartedAtMs + 600_000L)
        val remSec = (winUntil - nowMs) / 1000L
        if (remSec > 0L) {
            liveWindowText?.text = "Scan window: ${remSec / 60L}m ${remSec % 60L}s left"
            liveWindowText?.setTextColor(p.textSecondary)
            liveWindowBtn?.text = "Close now"
        } else {
            liveWindowText?.text = "Scan window closed (10m limit)"
            liveWindowText?.setTextColor(p.amber)
            liveWindowBtn?.text = "Reopen (+5m)"
        }

        val box = liveRosterContainer ?: return
        val sig = latestRosterRecords.joinToString("|") { "${safeStr(it.studentId)}:${safeStr(it.status)}:${safeStr(it.displayName)}:${it.bleVerified}:${safeList(it.flags).joinToString(",")}" }
        if (!forceRosterRedraw && sig == lastRenderedRosterSig && box.childCount > 0) return
        lastRenderedRosterSig = sig

        box.removeAllViews()

        if (flaggedRecords.isNotEmpty()) {
            val revHead = TextView(this).apply {
                text = "Needs review (${flaggedRecords.size})"
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(p.amber)
                setPadding(0, dp(4), 0, dp(8))
            }
            box.addView(revHead)

            for (rec in flaggedRecords) {
                val card = makeCard()
                val roll = safeStr(rec.studentId)
                val dName = safeStr(rec.displayName)
                val title = TextView(this).apply {
                    text = if (dName.isNotBlank()) "$dName · $roll" else roll
                    textSize = 15f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(p.textPrimary)
                }
                val reasonText = if (safeStr(rec.status) == "OFFLINE_FLAGGED") {
                    "Scanned offline — confirm student is present"
                } else {
                    "Classroom Bluetooth not detected"
                }
                val sub = TextView(this).apply {
                    text = reasonText
                    textSize = 13f
                    setTextColor(p.textSecondary)
                    setPadding(0, dp(2), 0, dp(10))
                }
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                val approveBtn = TextView(this).apply {
                    text = "Approve"
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        setColor(p.green)
                        cornerRadius = dp(10).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { rightMargin = dp(8) }
                    setOnClickListener {
                        isEnabled = false
                        text = "Approving..."
                        handleReviewDecision(roll, approve = true)
                    }
                }
                val rejectBtn = TextView(this).apply {
                    text = "Reject"
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(p.red)
                    gravity = Gravity.CENTER
                    background = ThemeHelper.raisedBg(this@TeacherActivity, 10)
                    layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f)
                    setOnClickListener {
                        isEnabled = false
                        text = "Rejecting..."
                        handleReviewDecision(roll, approve = false)
                    }
                }
                row.addView(approveBtn)
                row.addView(rejectBtn)
                card.addView(title)
                card.addView(sub)
                card.addView(row)
                box.addView(card)
            }
        }

        val checkedHead = TextView(this).apply {
            text = "Checked in (${validRecords.size})"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            setPadding(0, dp(6), 0, dp(8))
        }
        box.addView(checkedHead)

        if (validRecords.isEmpty()) {
            val emptyCard = makeCard()
            val tv = TextView(this).apply {
                text = if (isOnline()) {
                    "Waiting for students to scan the QR code..."
                } else {
                    "Offline mode: students can scan this QR code now and sync when online, or tap Add manually to mark present."
                }
                textSize = 13f
                setTextColor(p.textSecondary)
            }
            emptyCard.addView(tv)
            box.addView(emptyCard)
        } else {
            val listCard = makeCard()
            val fmt = SimpleDateFormat("h:mm a", Locale.getDefault())
            validRecords.forEachIndexed { idx, rec ->
                if (idx > 0) {
                    listCard.addView(View(this).apply {
                        setBackgroundColor(p.border)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
                    })
                }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(9), 0, dp(9))
                }
                val roll = safeStr(rec.studentId)
                val dName = safeStr(rec.displayName)
                val nameStr = if (dName.isNotBlank()) "$dName · $roll" else roll
                val left = TextView(this).apply {
                    text = nameStr
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(p.textPrimary)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val st = safeStr(rec.status)
                val isOfflineLocal = safeList(rec.flags).contains("OFFLINE_LOCAL")
                val statusLabel = when {
                    isOfflineLocal && rec.bleVerified -> "Verified (offline · pending sync)"
                    isOfflineLocal -> "Offline · pending sync"
                    st == "MANUAL_OVERRIDE" -> "Manual"
                    st == "APPROVED_OVERRIDE" -> "Approved"
                    rec.bleVerified -> "BLE ✓"
                    else -> "Present"
                }
                val timePart = rec.scanTimestampMs?.let {
                    " · " + fmt.format(Date(it)).lowercase(Locale.getDefault())
                } ?: ""
                val right = TextView(this).apply {
                    text = "$statusLabel$timePart"
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(p.green)
                }
                row.addView(left)
                row.addView(right)
                listCard.addView(row)
            }
            box.addView(listCard)
        }
    }

    private fun openLiveFullscreenQr() {
        val sid = activeSessionId
        val sec = activeSessionSecret
        if (sid.isNullOrBlank() || sec.isNullOrBlank()) {
            Toast.makeText(this, "No active session QR", Toast.LENGTH_SHORT).show()
            return
        }

        val dialog = Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.window?.attributes = dialog.window?.attributes?.apply { screenBrightness = 1.0f }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0B1220"))
            setPadding(dp(20), dp(32), dp(20), dp(32))
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        val header = TextView(this).apply {
            text = "$activeCourseCode · Live QR"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(18))
        }

        val whiteBox = FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
            setPadding(dp(22), dp(22), dp(22), dp(22))
        }
        val slot = (System.currentTimeMillis() + serverClockOffsetMs) / 10_000L
        val img = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(300), dp(300))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(makeQrBitmap(buildQrToken(sid, sec, slot), 720))
        }
        fullscreenQrImageView = img
        whiteBox.addView(img)

        val hint = TextView(this).apply {
            text = "Students: open AttendLock and tap Scan QR"
            textSize = 14f
            setTextColor(Color.parseColor("#CBD5E1"))
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(24))
        }

        val closeBtn = TextView(this).apply {
            text = "Close fullscreen"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = ThemeHelper.primaryBtnBg(this@TeacherActivity, 14)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52))
            setOnClickListener { dialog.dismiss() }
        }

        root.addView(header)
        root.addView(whiteBox)
        root.addView(hint)
        root.addView(closeBtn)

        dialog.setOnDismissListener { fullscreenQrImageView = null }
        dialog.setContentView(root)
        dialog.show()
    }

    private fun openLiveFullRoster() {
        val sid = activeSessionId ?: return
        val p = ThemeHelper.palette(this)
        val sheet = createBottomDialog()

        val enrolled = safeList(coursesList.firstOrNull {
            safeStr(it.courseCode).equals(activeCourseCode, ignoreCase = true)
        }?.rollNos)
        val dirRolls = studentsOverview.map { safeStr(it.rollNo) }
        val scannedRolls = latestRosterRecords.map { safeStr(it.studentId) }
        val rosterBase = if (enrolled.isNotEmpty()) enrolled else dirRolls
        val allRolls = (rosterBase + scannedRolls)
            .map { it.trim().uppercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()

        val nameMap = mutableMapOf<String, String>()
        studentsOverview.forEach {
            val dn = safeStr(it.displayName)
            if (dn.isNotBlank()) nameMap[safeStr(it.rollNo).uppercase()] = dn
        }
        latestRosterRecords.forEach {
            val dn = safeStr(it.displayName)
            if (dn.isNotBlank()) nameMap[safeStr(it.studentId).uppercase()] = dn
        }
        val statusMap = latestRosterRecords.associate { safeStr(it.studentId).uppercase() to safeStr(it.status) }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.card)
            setPadding(dp(18), dp(18), dp(18), dp(24))
        }
        val title = TextView(this).apply {
            text = "$activeCourseCode full roster (${allRolls.size})"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            setPadding(0, 0, 0, dp(10))
        }
        val searchBox = EditText(this).apply {
            hint = "Search roll number or name"
            setTextColor(p.textPrimary)
            setHintTextColor(p.textSecondary)
            background = ThemeHelper.inputBg(this@TeacherActivity, 12)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(340))
        }
        val listCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listCol)

        fun renderFiltered(queryRaw: String) {
            listCol.removeAllViews()
            val q = queryRaw.trim().uppercase()
            val filtered = if (q.isEmpty()) allRolls else allRolls.filter { r ->
                r.contains(q) || (nameMap[r]?.uppercase()?.contains(q) == true)
            }
            if (filtered.isEmpty()) {
                val empty = TextView(this).apply {
                    text = if (allRolls.isEmpty()) "No students in directory yet. Tap Add manually to mark a student." else "No matching students."
                    textSize = 14f
                    setTextColor(p.textSecondary)
                    setPadding(0, dp(12), 0, dp(12))
                }
                listCol.addView(empty)
                return
            }
            for (roll in filtered) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(9), 0, dp(9))
                }
                val fullName = nameMap[roll]
                val label = TextView(this).apply {
                    text = if (!fullName.isNullOrBlank()) "$fullName · $roll" else roll
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(p.textPrimary)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val st = statusMap[roll] ?: "ABSENT"
                if (st in setOf("VERIFIED", "APPROVED_OVERRIDE", "MANUAL_OVERRIDE")) {
                    val badge = TextView(this).apply {
                        text = "Present"
                        textSize = 12f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(p.green)
                    }
                    row.addView(label)
                    row.addView(badge)
                } else {
                    val markBtn = TextView(this).apply {
                        text = if (st in setOf("FLAGGED", "OFFLINE_FLAGGED")) "Approve" else "Mark present"
                        textSize = 12f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(Color.WHITE)
                        background = ThemeHelper.primaryBtnBg(this@TeacherActivity, 10)
                        setPadding(dp(12), dp(7), dp(12), dp(7))
                        setOnClickListener {
                            isEnabled = false
                            text = "..."
                            lifecycleScope.launch {
                                try {
                                    val auth = "Bearer ${ApiClient.getTeacherToken(this@TeacherActivity)}"
                                    if (st in setOf("FLAGGED", "OFFLINE_FLAGGED")) {
                                        ApiClient.create(this@TeacherActivity).approveScan(
                                            auth,
                                            ScanDecisionRequest(sessionId = sid, rollNo = roll, reason = "ROSTER_APPROVE")
                                        )
                                        Toast.makeText(this@TeacherActivity, "Approved $roll", Toast.LENGTH_SHORT).show()
                                    } else {
                                        ApiClient.create(this@TeacherActivity).manualMark(
                                            auth,
                                            ManualMarkRequest(sessionId = sid, rollNo = roll, reason = "ROSTER_MARK")
                                        )
                                        Toast.makeText(this@TeacherActivity, "Marked $roll present", Toast.LENGTH_SHORT).show()
                                    }
                                    sheet.dismiss()
                                    fetchLiveRosterOnly()
                                } catch (e: retrofit2.HttpException) {
                                    Toast.makeText(this@TeacherActivity, ApiClient.parseHttpError(e), Toast.LENGTH_LONG).show()
                                    isEnabled = true
                                    text = if (st in setOf("FLAGGED", "OFFLINE_FLAGGED")) "Approve" else "Mark present"
                                } catch (_: java.io.IOException) {
                                    latestRosterRecords = TeacherOfflineStore.recordOfflineManualMark(
                                        this@TeacherActivity,
                                        sid,
                                        roll,
                                        fullName ?: "",
                                        "OFFLINE_ROSTER_MARK"
                                    )
                                    Toast.makeText(this@TeacherActivity, "Marked $roll present offline", Toast.LENGTH_SHORT).show()
                                    sheet.dismiss()
                                    updateLiveDynamicViews(forceRosterRedraw = true)
                                } catch (e: Exception) {
                                    Toast.makeText(this@TeacherActivity, e.message ?: "Failed to mark $roll", Toast.LENGTH_SHORT).show()
                                    isEnabled = true
                                    text = if (st in setOf("FLAGGED", "OFFLINE_FLAGGED")) "Approve" else "Mark present"
                                }
                            }
                        }
                    }
                    row.addView(label)
                    row.addView(markBtn)
                }
                listCol.addView(row)
            }
        }

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                renderFiltered(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        renderFiltered("")
        box.addView(title)
        box.addView(searchBox)
        box.addView(scroll)
        sheet.setContentView(box)
        sheet.show()
    }

    private fun openLiveManualMark() {
        val sid = activeSessionId ?: return
        val p = ThemeHelper.palette(this)
        val sheet = createBottomDialog()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.card)
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        val title = TextView(this).apply {
            text = "Add student manually"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            setPadding(0, 0, 0, dp(10))
        }
        val input = EditText(this).apply {
            hint = "Roll number (e.g. 110123098)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            setTextColor(p.textPrimary)
            setHintTextColor(p.textSecondary)
            background = ThemeHelper.inputBg(this@TeacherActivity, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        box.addView(title)

        val presentSet = latestRosterRecords.map { safeStr(it.studentId).uppercase() }.toSet()
        val activeEnrolled = safeList(coursesList.firstOrNull { safeStr(it.courseCode).equals(activeCourseCode, ignoreCase = true) }?.rollNos)
        val candidateBase = if (activeEnrolled.isNotEmpty()) activeEnrolled else studentsOverview.map { safeStr(it.rollNo) }
        val candidates = candidateBase
            .map { it.uppercase() }.filter { it.isNotEmpty() }.distinct().filter { it !in presentSet }.take(15)

        if (candidates.isNotEmpty()) {
            val qScroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            val qRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (cand in candidates) {
                val chip = TextView(this).apply {
                    text = cand
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(p.accentBlue)
                    background = ThemeHelper.raisedBg(this@TeacherActivity, 16)
                    setPadding(dp(12), dp(7), dp(12), dp(7))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = dp(6) }
                    setOnClickListener { input.setText(cand) }
                }
                qRow.addView(chip)
            }
            qScroll.addView(qRow)
            box.addView(qScroll)
        }

        box.addView(input)

        val saveBtn = TextView(this).apply {
            text = "Mark present"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = ThemeHelper.primaryBtnBg(this@TeacherActivity, 12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(14) }
            setOnClickListener {
                val roll = input.text.toString().trim().uppercase()
                if (roll.isEmpty()) {
                    Toast.makeText(this@TeacherActivity, "Enter a roll number first", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                isEnabled = false
                text = "Saving..."
                val knownName = studentsOverview.firstOrNull { safeStr(it.rollNo).equals(roll, ignoreCase = true) }?.displayName.orEmpty()
                lifecycleScope.launch {
                    try {
                        val auth = "Bearer ${ApiClient.getTeacherToken(this@TeacherActivity)}"
                        ApiClient.create(this@TeacherActivity).manualMark(
                            auth,
                            ManualMarkRequest(sessionId = sid, rollNo = roll, reason = "TEACHER_OVERRIDE")
                        )
                        Toast.makeText(this@TeacherActivity, "Marked $roll present", Toast.LENGTH_SHORT).show()
                        sheet.dismiss()
                        fetchLiveRosterOnly()
                    } catch (e: retrofit2.HttpException) {
                        Toast.makeText(this@TeacherActivity, ApiClient.parseHttpError(e), Toast.LENGTH_LONG).show()
                        isEnabled = true
                        text = "Mark present"
                    } catch (_: java.io.IOException) {
                        latestRosterRecords = TeacherOfflineStore.recordOfflineManualMark(
                            this@TeacherActivity,
                            sid,
                            roll,
                            knownName,
                            "OFFLINE_MANUAL_MARK"
                        )
                        Toast.makeText(this@TeacherActivity, "Marked $roll present offline (will sync)", Toast.LENGTH_SHORT).show()
                        sheet.dismiss()
                        updateLiveDynamicViews(forceRosterRedraw = true)
                    } catch (e: Exception) {
                        Toast.makeText(this@TeacherActivity, e.message ?: "Failed to mark $roll", Toast.LENGTH_SHORT).show()
                        isEnabled = true
                        text = "Mark present"
                    }
                }
            }
        }
        box.addView(saveBtn)
        sheet.setContentView(box)
        sheet.show()
    }

    private fun handleReviewDecision(rollNo: String, approve: Boolean) {
        val sid = activeSessionId ?: return
        lifecycleScope.launch {
            try {
                val api = ApiClient.create(this@TeacherActivity)
                val auth = "Bearer ${ApiClient.getTeacherToken(this@TeacherActivity)}"
                val req = ScanDecisionRequest(sessionId = sid, rollNo = rollNo, reason = "TEACHER_REVIEW")
                if (approve) api.approveScan(auth, req) else api.rejectScan(auth, req)
                Toast.makeText(
                    this@TeacherActivity,
                    if (approve) "Approved $rollNo" else "Rejected $rollNo",
                    Toast.LENGTH_SHORT
                ).show()
                fetchLiveRosterOnly()
            } catch (e: Exception) {
                Toast.makeText(this@TeacherActivity, "Action failed: ${e.message}", Toast.LENGTH_SHORT).show()
                updateLiveDynamicViews(forceRosterRedraw = true)
            }
        }
    }

    private fun openEndClassConfirm() {
        val sid = activeSessionId ?: return
        val p = ThemeHelper.palette(this)
        val sheet = createBottomDialog()

        val presentCount = latestRosterRecords.count {
            safeStr(it.status) in setOf("VERIFIED", "APPROVED_OVERRIDE", "MANUAL_OVERRIDE")
        }
        val flaggedCount = latestRosterRecords.count {
            safeStr(it.status) in setOf("FLAGGED", "OFFLINE_FLAGGED")
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.card)
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        val title = TextView(this).apply {
            text = if (flaggedCount > 0) {
                "End class? $presentCount present, $flaggedCount need review"
            } else {
                "End class? $presentCount present"
            }
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
        }
        val sub = TextView(this).apply {
            text = "Students will no longer be able to scan attendance for $activeCourseCode."
            textSize = 13f
            setTextColor(p.textSecondary)
            setPadding(0, dp(6), 0, dp(18))
        }
        val confirmBtn = TextView(this).apply {
            text = "End class now"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = ThemeHelper.dangerBtnBg(this@TeacherActivity, 12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply { bottomMargin = dp(10) }
            setOnClickListener {
                isEnabled = false
                text = "Ending class..."
                lifecycleScope.launch {
                    receiptGattServer.stop()
                    bleAdvertiser.stop()
                    bleAdvertisingActive = false
                    var endedOnline = false
                    try {
                        val auth = "Bearer ${ApiClient.getTeacherToken(this@TeacherActivity)}"
                        ApiClient.create(this@TeacherActivity).endSession(auth, sid)
                        endedOnline = true
                    } catch (_: Exception) {}

                    if (endedOnline) {
                        TeacherOfflineStore.markSessionEndedIfQueued(this@TeacherActivity, sid)
                        TeacherOfflineStore.saveActiveSession(this@TeacherActivity, null)
                    } else {
                        TeacherOfflineStore.recordOfflineSessionEnd(this@TeacherActivity, sid)
                    }

                    activeSessionId = null
                    activeSessionSecret = null
                    latestRosterRecords = emptyList()
                    lastRenderedRosterSig = ""
                    scheduleData = TeacherOfflineStore.getSchedule(this@TeacherActivity)
                    sheet.dismiss()
                    Toast.makeText(
                        this@TeacherActivity,
                        if (endedOnline) "Class ended" else "Class ended offline (will sync)",
                        Toast.LENGTH_SHORT
                    ).show()
                    renderCurrentTab()
                    if (isOnline()) refreshAllData()
                }
            }
        }
        val cancelBtn = TextView(this).apply {
            text = "Cancel"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            gravity = Gravity.CENTER
            background = ThemeHelper.raisedBg(this@TeacherActivity, 12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
            setOnClickListener { sheet.dismiss() }
        }
        box.addView(title)
        box.addView(sub)
        box.addView(confirmBtn)
        box.addView(cancelBtn)
        sheet.setContentView(box)
        sheet.show()
    }

    // ========================================================================
    // TAB 2: REPORTS
    // ========================================================================
    private fun renderReportsTab() {
        val p = ThemeHelper.palette(this)
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(28))
        }

        val titleTv = TextView(this).apply {
            text = "Reports"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            setPadding(0, 0, 0, dp(12))
        }
        col.addView(titleTv)

        if (coursesList.isEmpty()) {
            val card = makeCard()
            val tv = TextView(this).apply {
                text = "Create a course on the Today tab to view attendance analytics."
                textSize = 14f
                setTextColor(p.textSecondary)
            }
            card.addView(tv)
            col.addView(card)
            scroll.addView(col)
            contentContainer.addView(scroll)
            return
        }

        if (selectedReportCourse.isEmpty() || coursesList.none { safeStr(it.courseCode) == selectedReportCourse }) {
            selectedReportCourse = safeStr(coursesList.first().courseCode)
            currentAnalytics = TeacherOfflineStore.getCourseAnalytics(this, selectedReportCourse)
            lifecycleScope.launch { loadCourseAnalytics(selectedReportCourse) }
        }

        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (c in coursesList) {
            val code = safeStr(c.courseCode)
            val selected = code == selectedReportCourse
            val chip = TextView(this).apply {
                text = code
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (selected) Color.WHITE else p.textPrimary)
                background = if (selected) ThemeHelper.primaryBtnBg(this@TeacherActivity, 18) else ThemeHelper.raisedBg(this@TeacherActivity, 18)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = dp(8) }
                setOnClickListener {
                    selectedReportCourse = code
                    currentAnalytics = TeacherOfflineStore.getCourseAnalytics(this@TeacherActivity, code)
                    renderCurrentTab()
                    lifecycleScope.launch { loadCourseAnalytics(code) }
                }
            }
            chipRow.addView(chip)
        }
        chipScroll.addView(chipRow)
        col.addView(chipScroll)

        val stats = currentAnalytics
        val classesHeld = stats?.totalClasses ?: stats?.totalSessions ?: 0
        val classAvg = (stats?.classAverage ?: stats?.averagePercentage ?: 0.0).toInt()
        val below75 = stats?.below75Count ?: 0

        val statsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        statsRow.addView(makeStatTile("$classesHeld", "Classes held", p.textPrimary, rightGap = true))
        statsRow.addView(makeStatTile(if (classesHeld == 0) "—" else "$classAvg%", "Class average", if (classesHeld == 0) p.textSecondary else p.accentBlue, rightGap = true))
        statsRow.addView(makeStatTile(if (classesHeld == 0) "—" else "$below75", "Below 75%", if (classesHeld == 0) p.textSecondary else if (below75 > 0) p.red else p.green, rightGap = false))
        col.addView(statsRow)

        val rows = safeList(stats?.students ?: stats?.records)
        if (rows.isEmpty()) {
            val card = makeCard()
            val tv = TextView(this).apply {
                text = "No attendance sessions recorded for $selectedReportCourse yet."
                textSize = 13f
                setTextColor(p.textSecondary)
            }
            card.addView(tv)
            col.addView(card)
        } else {
            val card = makeCard()
            rows.forEachIndexed { idx, item ->
                if (idx > 0) {
                    card.addView(View(this).apply {
                        setBackgroundColor(p.border)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
                    })
                }
                val r = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(10), 0, dp(10))
                }
                val left = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val dName = safeStr(item.displayName)
                val roll = safeStr(item.rollNo)
                val nameTv = TextView(this).apply {
                    text = if (dName.isNotBlank()) "$dName · $roll" else roll
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(p.textPrimary)
                }
                val subTv = TextView(this).apply {
                    text = "${item.attended} of ${item.total} classes"
                    textSize = 12f
                    setTextColor(p.textSecondary)
                }
                left.addView(nameTv)
                left.addView(subTv)

                val pct = item.percentage.toInt()
                val pctTv = TextView(this).apply {
                    text = "$pct%"
                    textSize = 15f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(if (pct < 75) p.red else p.green)
                }
                r.addView(left)
                r.addView(pctTv)
                card.addView(r)
            }
            col.addView(card)
        }

        scroll.addView(col)
        contentContainer.addView(scroll)
    }

    private fun makeStatTile(value: String, label: String, color: Int, rightGap: Boolean): LinearLayout {
        val p = ThemeHelper.palette(this)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = ThemeHelper.cardBg(this@TeacherActivity, 14)
            setPadding(dp(10), dp(14), dp(10), dp(14))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (rightGap) rightMargin = dp(8)
            }
            val vTv = TextView(this@TeacherActivity).apply {
                text = value
                textSize = 20f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(color)
            }
            val lTv = TextView(this@TeacherActivity).apply {
                text = label
                textSize = 11.5f
                setTextColor(p.textSecondary)
                setPadding(0, dp(2), 0, 0)
            }
            addView(vTv)
            addView(lTv)
        }
    }

    // ========================================================================
    // TAB 3: STUDENTS
    // ========================================================================
    private fun renderStudentsTab() {
        val p = ThemeHelper.palette(this)
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(28))
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val titleTv = TextView(this).apply {
            text = "Students (${studentsOverview.size})"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val themeBtn = TextView(this).apply {
            text = if (p.isDark) "Light theme" else "Dark theme"
            textSize = 12f
            setTextColor(p.textSecondary)
            background = ThemeHelper.raisedBg(this@TeacherActivity, 16)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener {
                ThemeHelper.setDarkTheme(this@TeacherActivity, !p.isDark)
                buildScaffold()
            }
        }
        topRow.addView(titleTv)
        topRow.addView(themeBtn)
        col.addView(topRow)

        val btnPair = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val addBtn = TextView(this).apply {
            text = "+ Add students"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = ThemeHelper.primaryBtnBg(this@TeacherActivity, 12)
            layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f).apply { rightMargin = dp(8) }
            setOnClickListener { showAddStudentsDirectorySheet() }
        }
        val genBtn = TextView(this).apply {
            text = "Generate codes"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            gravity = Gravity.CENTER
            background = ThemeHelper.raisedBg(this@TeacherActivity, 12)
            layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f)
            setOnClickListener { showGenerateCodesSheet() }
        }
        btnPair.addView(addBtn)
        btnPair.addView(genBtn)
        col.addView(btnPair)

        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun populateStudentCards() {
            listBox.removeAllViews()
            val q = studentSearchQuery.trim().uppercase()
            val list = if (q.isEmpty()) studentsOverview else studentsOverview.filter {
                safeStr(it.rollNo).uppercase().contains(q) || safeStr(it.displayName).uppercase().contains(q)
            }
            if (list.isEmpty()) {
                val card = makeCard()
                val tv = TextView(this).apply {
                    text = if (studentsOverview.isEmpty()) {
                        "No students added yet. Tap + Add students or Generate codes to enroll students."
                    } else {
                        "No students match \"$studentSearchQuery\"."
                    }
                    textSize = 13f
                    setTextColor(p.textSecondary)
                }
                card.addView(tv)
                listBox.addView(card)
            } else {
                for (st in list) {
                    listBox.addView(buildStudentDirectoryCard(st))
                }
            }
        }

        if (studentsOverview.size > 10) {
            val searchBox = EditText(this).apply {
                hint = "Search students..."
                setText(studentSearchQuery)
                setTextColor(p.textPrimary)
                setHintTextColor(p.textSecondary)
                background = ThemeHelper.inputBg(this@TeacherActivity, 12)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        studentSearchQuery = s?.toString().orEmpty()
                        populateStudentCards()
                    }
                    override fun afterTextChanged(s: Editable?) {}
                })
            }
            col.addView(searchBox)
        }

        populateStudentCards()
        col.addView(listBox)

        scroll.addView(col)
        contentContainer.addView(scroll)
    }

    private fun buildStudentDirectoryCard(st: StudentOverviewItem): View {
        val p = ThemeHelper.palette(this)
        val card = makeCard()

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val roll = safeStr(st.rollNo)
        val dName = safeStr(st.displayName)
        val title = TextView(this).apply {
            text = if (dName.isNotBlank()) "$dName · $roll" else roll
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
        }
        val stState = safeStr(st.state)
        val stCourses = safeList(st.courses)
        val resetSuffix = if (st.resetCount > 0) " · ${st.resetCount} reset${if (st.resetCount == 1) "" else "s"}" else ""
        val (baseStatusText, statusColor) = when (stState) {
            "BOUND" -> "Bound · ${safeStr(st.deviceModel)}" to p.green
            "CODE_PENDING" -> "Code: ${safeStr(st.pendingCode)} (active)" to p.amber
            "EXPIRED" -> "Code expired" to p.red
            else -> (if (stCourses.isNotEmpty()) stCourses.joinToString(", ") else "Not enrolled") to p.textSecondary
        }
        val sub = TextView(this).apply {
            text = baseStatusText + resetSuffix
            textSize = 12.5f
            setTextColor(statusColor)
            setPadding(0, dp(2), 0, 0)
        }
        left.addView(title)
        left.addView(sub)
        row.addView(left)

        val btnLabel = when (stState) {
            "BOUND" -> "Reset phone"
            "CODE_PENDING" -> "Share code"
            "EXPIRED" -> "Regenerate"
            else -> "New code"
        }
        val actBtn = TextView(this).apply {
            text = btnLabel
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (stState == "CODE_PENDING") Color.WHITE else p.textPrimary)
            background = if (stState == "CODE_PENDING") ThemeHelper.primaryBtnBg(this@TeacherActivity, 10) else ThemeHelper.raisedBg(this@TeacherActivity, 10)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener {
                val pCode = safeStr(st.pendingCode)
                if (stState == "CODE_PENDING" && pCode.isNotBlank()) {
                    shareEnrollmentCode(roll, pCode)
                } else {
                    lifecycleScope.launch {
                        try {
                            val res = ApiClient.create(this@TeacherActivity).rebindStudentDevice(roll)
                            val newCode = safeStr(res.newCode).ifEmpty { safeStr(res.code) }
                            if (newCode.isNotEmpty()) {
                                shareEnrollmentCode(roll, newCode)
                            }
                            refreshAllData()
                        } catch (_: Exception) {
                            Toast.makeText(this@TeacherActivity, "Requires internet connection to generate binding codes", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        row.addView(actBtn)
        card.addView(row)
        return card
    }

    private fun shareEnrollmentCode(rollNo: String, code: String) {
        val dlUrl = TeacherOfflineStore.getLatestApkUrl(this).ifBlank { "https://smartattendance-production-f3d0d029.up.railway.app/app-debug.apk" }
        val message = "Open AttendLock, enter ID $rollNo and code $code within 15 minutes. Don't share it.\nDownload app: $dlUrl"
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("AttendLock Code", message))
        Toast.makeText(this, "Copied code $code for $rollNo", Toast.LENGTH_SHORT).show()
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, message)
        }
        startActivity(Intent.createChooser(intent, "Share enrollment code"))
    }

    // ========================================================================
    // BOTTOM DIALOG SHEETS
    // ========================================================================
    private fun showQuickStartSheet() {
        val p = ThemeHelper.palette(this)
        val sheet = createBottomDialog()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.card)
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        val title = TextView(this).apply {
            text = "Start instant class session"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            setPadding(0, 0, 0, dp(10))
        }
        val input = EditText(this).apply {
            hint = "Course code (e.g. IC401)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            setTextColor(p.textPrimary)
            setHintTextColor(p.textSecondary)
            background = ThemeHelper.inputBg(this@TeacherActivity, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            if (coursesList.isNotEmpty()) setText(safeStr(coursesList.first().courseCode))
        }
        box.addView(title)

        if (coursesList.isNotEmpty()) {
            val cScroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            val cRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in coursesList) {
                val code = safeStr(c.courseCode)
                val chip = TextView(this).apply {
                    text = code
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(p.accentBlue)
                    background = ThemeHelper.raisedBg(this@TeacherActivity, 16)
                    setPadding(dp(12), dp(7), dp(12), dp(7))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = dp(6) }
                    setOnClickListener { input.setText(code) }
                }
                cRow.addView(chip)
            }
            cScroll.addView(cRow)
            box.addView(cScroll)
        }

        box.addView(input)

        val startBtn = TextView(this).apply {
            text = "Start class now"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = ThemeHelper.primaryBtnBg(this@TeacherActivity, 12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(14) }
            setOnClickListener {
                val code = input.text.toString().trim().uppercase()
                if (code.isEmpty()) {
                    Toast.makeText(this@TeacherActivity, "Enter a course code", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                isEnabled = false
                text = "Starting..."
                startInstantSession(code) { ok ->
                    if (ok) {
                        sheet.dismiss()
                    } else {
                        isEnabled = true
                        text = "Start class now"
                    }
                }
            }
        }
        box.addView(startBtn)
        sheet.setContentView(box)
        sheet.show()
    }

    private fun showScheduleClassSheet() {
        val p = ThemeHelper.palette(this)
        val sheet = createBottomDialog()
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.card)
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        val title = TextView(this).apply {
            text = "Schedule class"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            setPadding(0, 0, 0, dp(10))
        }
        val courseInput = EditText(this).apply {
            hint = "Course code (e.g. IC401)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            setTextColor(p.textPrimary)
            setHintTextColor(p.textSecondary)
            background = ThemeHelper.inputBg(this@TeacherActivity, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            if (coursesList.isNotEmpty()) setText(safeStr(coursesList.first().courseCode))
        }
        val topicInput = EditText(this).apply {
            hint = "Topic (optional)"
            setTextColor(p.textPrimary)
            setHintTextColor(p.textSecondary)
            background = ThemeHelper.inputBg(this@TeacherActivity, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
        }

        val cal = Calendar.getInstance()
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val timeFmt = SimpleDateFormat("HH:mm", Locale.US)
        var pickedDate = dateFmt.format(cal.time)
        var pickedTime = timeFmt.format(cal.time)

        val dateBtn = TextView(this).apply {
            text = "Date: $pickedDate"
            textSize = 14f
            setTextColor(p.textPrimary)
            background = ThemeHelper.raisedBg(this@TeacherActivity, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
            setOnClickListener {
                DatePickerDialog(
                    this@TeacherActivity,
                    { _, y, m, d ->
                        pickedDate = String.format(Locale.US, "%04d-%02d-%02d", y, m + 1, d)
                        text = "Date: $pickedDate"
                    },
                    cal.get(Calendar.YEAR),
                    cal.get(Calendar.MONTH),
                    cal.get(Calendar.DAY_OF_MONTH)
                ).show()
            }
        }
        val timeBtn = TextView(this).apply {
            text = "Start time: $pickedTime"
            textSize = 14f
            setTextColor(p.textPrimary)
            background = ThemeHelper.raisedBg(this@TeacherActivity, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
            setOnClickListener {
                TimePickerDialog(
                    this@TeacherActivity,
                    { _, h, min ->
                        pickedTime = String.format(Locale.US, "%02d:%02d", h, min)
                        text = "Start time: $pickedTime"
                    },
                    cal.get(Calendar.HOUR_OF_DAY),
                    cal.get(Calendar.MINUTE),
                    true
                ).show()
            }
        }

        val selectedDays = mutableSetOf<Int>()
        val dayLabels = listOf(1 to "Mon", 2 to "Tue", 3 to "Wed", 4 to "Thu", 5 to "Fri", 6 to "Sat")
        val dayRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
        }
        for ((dayIdx, lbl) in dayLabels) {
            val chip = TextView(this).apply {
                text = lbl
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(p.textPrimary)
                gravity = Gravity.CENTER
                background = ThemeHelper.raisedBg(this@TeacherActivity, 14)
                layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { rightMargin = dp(4) }
                setOnClickListener {
                    if (selectedDays.contains(dayIdx)) {
                        selectedDays.remove(dayIdx)
                        background = ThemeHelper.raisedBg(this@TeacherActivity, 14)
                        setTextColor(p.textPrimary)
                    } else {
                        selectedDays.add(dayIdx)
                        background = ThemeHelper.primaryBtnBg(this@TeacherActivity, 14)
                        setTextColor(Color.WHITE)
                    }
                }
            }
            dayRow.addView(chip)
        }

        val saveBtn = TextView(this).apply {
            text = "Save schedule"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = ThemeHelper.primaryBtnBg(this@TeacherActivity, 12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(16) }
            setOnClickListener {
                val code = courseInput.text.toString().trim().uppercase()
                if (code.isEmpty()) {
                    Toast.makeText(this@TeacherActivity, "Enter course code", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val req = CreateScheduleRequest(
                    courseCode = code,
                    topic = topicInput.text.toString().trim(),
                    classDate = pickedDate,
                    startTime = pickedTime,
                    durationMinutes = 60,
                    repeatWeekly = selectedDays.isNotEmpty(),
                    daysOfWeek = selectedDays.toList()
                )
                lifecycleScope.launch {
                    try {
                        val auth = "Bearer ${ApiClient.getTeacherToken(this@TeacherActivity)}"
                        ApiClient.create(this@TeacherActivity).createSchedule(auth, req)
                        sheet.dismiss()
                        Toast.makeText(this@TeacherActivity, "Class scheduled", Toast.LENGTH_SHORT).show()
                        refreshAllData()
                    } catch (e: retrofit2.HttpException) {
                        Toast.makeText(this@TeacherActivity, ApiClient.parseHttpError(e), Toast.LENGTH_LONG).show()
                    } catch (_: java.io.IOException) {
                        TeacherOfflineStore.recordOfflineSchedule(this@TeacherActivity, req)
                        scheduleData = TeacherOfflineStore.getSchedule(this@TeacherActivity)
                        sheet.dismiss()
                        Toast.makeText(this@TeacherActivity, "Scheduled offline (will sync)", Toast.LENGTH_SHORT).show()
                        renderCurrentTab()
                    } catch (e: Exception) {
                        Toast.makeText(this@TeacherActivity, e.message ?: "Failed to save schedule", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        box.addView(title)
        box.addView(courseInput)
        box.addView(topicInput)
        box.addView(dateBtn)
        box.addView(timeBtn)
        box.addView(dayRow)
        box.addView(saveBtn)
        scroll.addView(box)
        sheet.setContentView(scroll)
        sheet.show()
    }

    private fun showCreateCourseSheet() {
        val p = ThemeHelper.palette(this)
        val sheet = createBottomDialog()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.card)
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        val title = TextView(this).apply {
            text = "Create course"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            setPadding(0, 0, 0, dp(10))
        }
        val codeInput = EditText(this).apply {
            hint = "Course code (e.g. IC401)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            setTextColor(p.textPrimary)
            setHintTextColor(p.textSecondary)
            background = ThemeHelper.inputBg(this@TeacherActivity, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val nameInput = EditText(this).apply {
            hint = "Course name (e.g. Industrial Automation)"
            setTextColor(p.textPrimary)
            setHintTextColor(p.textSecondary)
            background = ThemeHelper.inputBg(this@TeacherActivity, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
        }
        val rollsInput = EditText(this).apply {
            hint = "Roll numbers (comma or newline separated)"
            setTextColor(p.textPrimary)
            setHintTextColor(p.textSecondary)
            background = ThemeHelper.inputBg(this@TeacherActivity, 12)
            minLines = 3
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
        }
        val saveBtn = TextView(this).apply {
            text = "Save course"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = ThemeHelper.primaryBtnBg(this@TeacherActivity, 12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(14) }
            setOnClickListener {
                val code = codeInput.text.toString().trim().uppercase()
                if (code.isEmpty()) {
                    Toast.makeText(this@TeacherActivity, "Enter course code", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val cName = nameInput.text.toString().trim().ifEmpty { code }
                val rollsRaw = rollsInput.text.toString()
                lifecycleScope.launch {
                    try {
                        val auth = "Bearer ${ApiClient.getTeacherToken(this@TeacherActivity)}"
                        ApiClient.create(this@TeacherActivity).saveCourse(
                            auth,
                            CreateCourseRequest(
                                courseCode = code,
                                courseName = cName,
                                rollNos = rollsRaw
                            )
                        )
                        sheet.dismiss()
                        Toast.makeText(this@TeacherActivity, "Course $code saved", Toast.LENGTH_SHORT).show()
                        refreshAllData()
                    } catch (e: retrofit2.HttpException) {
                        Toast.makeText(this@TeacherActivity, ApiClient.parseHttpError(e), Toast.LENGTH_LONG).show()
                    } catch (_: java.io.IOException) {
                        TeacherOfflineStore.recordOfflineCourse(this@TeacherActivity, code, cName, rollsRaw)
                        coursesList = TeacherOfflineStore.getCourses(this@TeacherActivity)
                        sheet.dismiss()
                        Toast.makeText(this@TeacherActivity, "Course $code saved offline (will sync)", Toast.LENGTH_SHORT).show()
                        renderCurrentTab()
                    } catch (e: Exception) {
                        Toast.makeText(this@TeacherActivity, e.message ?: "Failed to save course", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        box.addView(title)
        box.addView(codeInput)
        box.addView(nameInput)
        box.addView(rollsInput)
        box.addView(saveBtn)
        sheet.setContentView(box)
        sheet.show()
    }

    private fun showAddStudentsDirectorySheet() {
        val p = ThemeHelper.palette(this)
        val sheet = createBottomDialog()
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.card)
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        val title = TextView(this).apply {
            text = "Add students & assign courses"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            setPadding(0, 0, 0, dp(6))
        }
        val sub = TextView(this).apply {
            text = "One per line: RollNo, Name (e.g. 110123098, Tejas Salunkhe)"
            textSize = 13f
            setTextColor(p.textSecondary)
            setPadding(0, 0, 0, dp(12))
        }
        val input = EditText(this).apply {
            hint = "110123098, Tejas Salunkhe\nSAGAR, Sagar"
            setTextColor(p.textPrimary)
            setHintTextColor(p.textSecondary)
            background = ThemeHelper.inputBg(this@TeacherActivity, 12)
            minLines = 4
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        box.addView(title)
        box.addView(sub)
        box.addView(input)

        val selectedCourses = mutableSetOf<String>()
        if (coursesList.isNotEmpty()) {
            val cLbl = TextView(this).apply {
                text = "Assign to courses (tap to select)"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(p.textPrimary)
                setPadding(0, dp(12), 0, dp(8))
            }
            box.addView(cLbl)
            val cScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
            val cRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in coursesList) {
                val code = safeStr(c.courseCode)
                val chip = TextView(this).apply {
                    text = code
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(p.textPrimary)
                    background = ThemeHelper.raisedBg(this@TeacherActivity, 18)
                    setPadding(dp(14), dp(7), dp(14), dp(7))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = dp(8) }
                    setOnClickListener {
                        if (selectedCourses.contains(code)) {
                            selectedCourses.remove(code)
                            background = ThemeHelper.raisedBg(this@TeacherActivity, 18)
                            setTextColor(p.textPrimary)
                        } else {
                            selectedCourses.add(code)
                            background = ThemeHelper.primaryBtnBg(this@TeacherActivity, 18)
                            setTextColor(Color.WHITE)
                        }
                    }
                }
                cRow.addView(chip)
            }
            cScroll.addView(cRow)
            box.addView(cScroll)
        }

        val saveBtn = TextView(this).apply {
            text = "Save students"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = ThemeHelper.primaryBtnBg(this@TeacherActivity, 12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(16) }
            setOnClickListener {
                val lines = input.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
                val parsed = lines.mapNotNull { line ->
                    val parts = line.split(",", "\t").map { it.trim() }
                    val roll = parts.getOrNull(0)?.uppercase().orEmpty()
                    val name = parts.getOrNull(1).orEmpty()
                    if (roll.isNotEmpty()) DirectoryStudentInput(roll, name) else null
                }
                if (parsed.isEmpty()) {
                    Toast.makeText(this@TeacherActivity, "Enter at least one roll number", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                lifecycleScope.launch {
                    try {
                        val auth = "Bearer ${ApiClient.getTeacherToken(this@TeacherActivity)}"
                        ApiClient.create(this@TeacherActivity).upsertDirectoryStudents(
                            auth,
                            UpsertDirectoryStudentsRequest(parsed, selectedCourses.toList())
                        )
                        sheet.dismiss()
                        Toast.makeText(this@TeacherActivity, "Saved ${parsed.size} student(s)", Toast.LENGTH_SHORT).show()
                        refreshAllData()
                    } catch (_: Exception) {
                        Toast.makeText(this@TeacherActivity, "Connect to internet to add new directory students", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        box.addView(saveBtn)
        scroll.addView(box)
        sheet.setContentView(scroll)
        sheet.show()
    }

    private fun showGenerateCodesSheet() {
        val p = ThemeHelper.palette(this)
        val sheet = createBottomDialog()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.card)
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        val title = TextView(this).apply {
            text = "Generate 15-minute enrollment codes"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            setPadding(0, 0, 0, dp(10))
        }
        val input = EditText(this).apply {
            hint = "Roll numbers (comma or newline separated)"
            setTextColor(p.textPrimary)
            setHintTextColor(p.textSecondary)
            background = ThemeHelper.inputBg(this@TeacherActivity, 12)
            minLines = 3
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val genBtn = TextView(this).apply {
            text = "Generate codes"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = ThemeHelper.primaryBtnBg(this@TeacherActivity, 12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(14) }
            setOnClickListener {
                val rolls = input.text.toString().split(",", "\n", " ", "\t")
                    .map { it.trim().uppercase() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                if (rolls.isEmpty()) {
                    Toast.makeText(this@TeacherActivity, "Enter at least one roll number", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                lifecycleScope.launch {
                    try {
                        val res = ApiClient.create(this@TeacherActivity).generateAdminCodes(AdminCodesRequest(rolls))
                        sheet.dismiss()
                        val list = safeList(res.codes)
                        if (list.size == 1) {
                            shareEnrollmentCode(safeStr(list[0].rollNo), safeStr(list[0].code))
                        } else {
                            Toast.makeText(this@TeacherActivity, "Generated ${list.size} codes", Toast.LENGTH_SHORT).show()
                        }
                        refreshAllData()
                    } catch (_: Exception) {
                        Toast.makeText(this@TeacherActivity, "Connect to internet for one-time device binding codes", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        box.addView(title)
        box.addView(input)
        box.addView(genBtn)
        sheet.setContentView(box)
        sheet.show()
    }

    // ========================================================================
    // NETWORKING, OFFLINE SESSION ACTIVATION & CRYPTO ROTATION
    // ========================================================================
    private suspend fun syncServerClock() {
        try {
            val h = ApiClient.create(this).getHealth()
            if (h.serverTimeMs > 0L) {
                serverClockOffsetMs = h.serverTimeMs - System.currentTimeMillis()
                ApiClient.cacheServerTime(this, h.serverTimeMs)
            }
        } catch (_: Exception) {}
    }

    private suspend fun refreshAllData() {
        if (!isOnline()) {
            hydrateFromOfflineStore()
            runOnUiThread { renderCurrentTab() }
            return
        }

        val api = ApiClient.create(this)
        val auth = "Bearer ${ApiClient.getTeacherToken(this)}"

        try {
            val activeRes = api.getActiveSession(auth)
            val act = activeRes.activeSession
            if (act != null) {
                activeSessionId = act.sessionId
                activeSessionSecret = act.sessionSecret
                activeCourseCode = safeStr(act.courseCode)
                activeStartedAtMs = act.startedAtMs
                activeScanWindowUntilMs = act.scanWindowUntilMs
                TeacherOfflineStore.saveActiveSession(
                    this,
                    CachedActiveSession(
                        act.sessionId,
                        activeCourseCode,
                        act.sessionSecret,
                        act.startedAtMs,
                        act.scanWindowUntilMs
                    )
                )
            } else {
                val curSid = activeSessionId
                if (curSid.isNullOrBlank() || !TeacherOfflineStore.isSessionQueuedOffline(this, curSid)) {
                    activeSessionId = null
                    activeSessionSecret = null
                    TeacherOfflineStore.saveActiveSession(this, null)
                    bleAdvertiser.stop()
                    bleAdvertisingActive = false
                }
            }
        } catch (_: Exception) {}

        try {
            val freshSched = api.getSchedule(auth)
            scheduleData = freshSched
            TeacherOfflineStore.saveSchedule(this, freshSched)
        } catch (_: Exception) {}

        try {
            val freshCourses = safeList(api.getCourses(auth).courses)
            coursesList = freshCourses
            TeacherOfflineStore.saveCourses(this, freshCourses)
        } catch (_: Exception) {}

        try {
            val freshStudents = safeList(api.getStudentsOverview().students)
            studentsOverview = freshStudents
            TeacherOfflineStore.saveStudentsOverview(this, freshStudents)
        } catch (_: Exception) {}

        try {
            val keys = safeList(api.getStudentKeys(auth).students)
            if (keys.isNotEmpty()) {
                TeacherOfflineStore.saveStudentKeys(this, keys)
            }
        } catch (e: Exception) {
            Log.w("TeacherActivity", "Student keys refresh skipped: ${e.message}")
        }

        try {
            val latest = api.getLatestApp()
            if (latest.apkUrl.isNotBlank()) {
                TeacherOfflineStore.saveLatestApkUrl(this, latest.apkUrl)
            }
        } catch (_: Exception) {}

        if (!activeSessionId.isNullOrBlank()) {
            fetchLiveRosterOnly()
        }
        if (selectedReportCourse.isNotEmpty()) {
            loadCourseAnalytics(selectedReportCourse)
        }

        runOnUiThread {
            if (currentTab == 1) {
                if (liveRosterContainer == null && !activeSessionId.isNullOrBlank()) {
                    renderLiveTab()
                } else {
                    updateLiveDynamicViews(forceRosterRedraw = false)
                }
            } else {
                renderCurrentTab()
            }
        }
    }

    private suspend fun fetchLiveRosterOnly() {
        val sid = activeSessionId ?: return
        try {
            val api = ApiClient.create(this)
            val auth = "Bearer ${ApiClient.getTeacherToken(this)}"
            val res = api.getRoster(auth, sid)
            val serverRecords = safeList(res.records)
            val cachedRecords = TeacherOfflineStore.getRoster(this, sid)
            val pendingRolls = TeacherOfflineStore.queuedManualMarkRolls(this, sid) + TeacherOfflineStore.queuedOfflineScanRolls(this, sid)
            val serverRolls = serverRecords.map { safeStr(it.studentId).uppercase() }.toSet()
            val extraLocal = cachedRecords.filter {
                val r = safeStr(it.studentId).uppercase()
                r in pendingRolls && r !in serverRolls
            }
            latestRosterRecords = serverRecords + extraLocal
            TeacherOfflineStore.saveRoster(this, sid, latestRosterRecords)
            runOnUiThread {
                if (currentTab == 1) {
                    updateLiveDynamicViews(forceRosterRedraw = false)
                }
            }
        } catch (_: Exception) {}
    }

    private suspend fun loadCourseAnalytics(courseCode: String) {
        try {
            val auth = "Bearer ${ApiClient.getTeacherToken(this)}"
            val fresh = ApiClient.create(this).getCourseAnalytics(auth, courseCode)
            currentAnalytics = fresh
            TeacherOfflineStore.saveCourseAnalytics(this, courseCode, fresh)
            runOnUiThread {
                if (currentTab == 2) renderCurrentTab()
            }
        } catch (_: Exception) {
            currentAnalytics = TeacherOfflineStore.getCourseAnalytics(this, courseCode)
            runOnUiThread {
                if (currentTab == 2) renderCurrentTab()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startInstantSession(courseCode: String, onDone: (Boolean) -> Unit) {
        val hasLoc = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasLoc) {
            launchStartSessionApi(courseCode, 0.0, 0.0, onDone)
            return
        }
        try {
            val fused = LocationServices.getFusedLocationProviderClient(this)
            fused.lastLocation.addOnCompleteListener { task ->
                val loc = if (task.isSuccessful) task.result else null
                launchStartSessionApi(courseCode, loc?.latitude ?: 0.0, loc?.longitude ?: 0.0, onDone)
            }
        } catch (_: Throwable) {
            launchStartSessionApi(courseCode, 0.0, 0.0, onDone)
        }
    }

    private fun generateLocalHexSecret(numBytes: Int = 24): String {
        val bytes = ByteArray(numBytes)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun activateOfflineSession(
        courseCode: String,
        lat: Double = 0.0,
        lng: Double = 0.0,
        scheduleId: String? = null
    ) {
        val code = courseCode.trim().uppercase()
        val nowMs = System.currentTimeMillis() + serverClockOffsetMs
        val sid = "${code}_${nowMs}"
        val sec = generateLocalHexSecret(24)
        val winUntil = nowMs + 600_000L

        TeacherOfflineStore.recordOfflineSessionStart(
            this,
            sessionId = sid,
            courseCode = code,
            secretHex = sec,
            startedAtMs = nowMs,
            scanWindowUntilMs = winUntil,
            lat = lat,
            lng = lng,
            scheduleId = scheduleId
        )

        activeSessionId = sid
        activeSessionSecret = sec
        activeCourseCode = code
        activeStartedAtMs = nowMs
        activeScanWindowUntilMs = winUntil
        latestRosterRecords = emptyList()
        lastRotatedSlot = -1L
        coursesList = TeacherOfflineStore.getCourses(this)
        scheduleData = TeacherOfflineStore.getSchedule(this)

        Toast.makeText(this, "Started $code offline (auto-syncs when online)", Toast.LENGTH_SHORT).show()
        currentTab = 1
        updateNavSelection()
        renderCurrentTab()
    }

    private fun launchStartSessionApi(courseCode: String, lat: Double, lng: Double, onDone: (Boolean) -> Unit) {
        lifecycleScope.launch {
            try {
                val auth = "Bearer ${ApiClient.getTeacherToken(this@TeacherActivity)}"
                val resp = ApiClient.create(this@TeacherActivity).startSession(
                    auth,
                    StartSessionRequest(
                        courseCode = courseCode,
                        facultyId = "FAC01",
                        roomLat = lat,
                        roomLng = lng
                    )
                )
                activeSessionId = resp.sessionId
                activeSessionSecret = resp.sessionSecret
                activeCourseCode = safeStr(resp.courseCode)
                activeStartedAtMs = if (resp.startedAtMs > 0L) resp.startedAtMs else System.currentTimeMillis()
                activeScanWindowUntilMs = if (resp.scanWindowUntilMs > 0L) resp.scanWindowUntilMs else (activeStartedAtMs + 600_000L)
                latestRosterRecords = emptyList()
                lastRotatedSlot = -1L
                TeacherOfflineStore.saveActiveSession(
                    this@TeacherActivity,
                    CachedActiveSession(
                        resp.sessionId,
                        activeCourseCode,
                        resp.sessionSecret,
                        activeStartedAtMs,
                        activeScanWindowUntilMs
                    )
                )
                onDone(true)
                currentTab = 1
                updateNavSelection()
                renderCurrentTab()
            } catch (e: retrofit2.HttpException) {
                Toast.makeText(this@TeacherActivity, ApiClient.parseHttpError(e), Toast.LENGTH_LONG).show()
                onDone(false)
            } catch (_: java.io.IOException) {
                onDone(true)
                activateOfflineSession(courseCode, lat, lng)
            } catch (e: Exception) {
                Toast.makeText(this@TeacherActivity, e.message ?: "Could not start session", Toast.LENGTH_SHORT).show()
                onDone(false)
            }
        }
    }

    private fun startScheduledClass(item: ScheduledClassItem, onDone: () -> Unit) {
        lifecycleScope.launch {
            try {
                val auth = "Bearer ${ApiClient.getTeacherToken(this@TeacherActivity)}"
                val resp = ApiClient.create(this@TeacherActivity).startScheduledSession(auth, item.scheduleId)
                activeSessionId = resp.sessionId
                activeSessionSecret = resp.sessionSecret
                activeCourseCode = safeStr(resp.courseCode)
                activeStartedAtMs = if (resp.startedAtMs > 0L) resp.startedAtMs else System.currentTimeMillis()
                activeScanWindowUntilMs = if (resp.scanWindowUntilMs > 0L) resp.scanWindowUntilMs else (activeStartedAtMs + 600_000L)
                latestRosterRecords = emptyList()
                lastRotatedSlot = -1L
                TeacherOfflineStore.saveActiveSession(
                    this@TeacherActivity,
                    CachedActiveSession(
                        resp.sessionId,
                        activeCourseCode,
                        resp.sessionSecret,
                        activeStartedAtMs,
                        activeScanWindowUntilMs
                    )
                )
                onDone()
                currentTab = 1
                updateNavSelection()
                renderCurrentTab()
            } catch (e: retrofit2.HttpException) {
                Toast.makeText(this@TeacherActivity, ApiClient.parseHttpError(e), Toast.LENGTH_LONG).show()
                onDone()
            } catch (_: java.io.IOException) {
                onDone()
                activateOfflineSession(safeStr(item.courseCode), scheduleId = item.scheduleId)
            } catch (e: Exception) {
                Toast.makeText(this@TeacherActivity, e.message ?: "Could not start class", Toast.LENGTH_SHORT).show()
                onDone()
            }
        }
    }

    private fun rotateBeaconAndQrIfNeeded() {
        val sid = activeSessionId ?: return
        val sec = activeSessionSecret ?: return
        val slot = (System.currentTimeMillis() + serverClockOffsetMs) / 10_000L
        if (slot == lastRotatedSlot) return
        lastRotatedSlot = slot

        val qrToken = buildQrToken(sid, sec, slot)
        liveQrImageView?.setImageBitmap(makeQrBitmap(qrToken, 520))
        fullscreenQrImageView?.setImageBitmap(makeQrBitmap(qrToken, 720))

        val btAdapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (btAdapter?.isEnabled == true) {
            bleAdvertiser.updateToken(buildBleBytes(sid, sec, slot))
            receiptGattServer.start()
        } else {
            bleAdvertisingActive = false
            updateBeaconChipUi()
        }
    }

    private fun handleIncomingReceipt(rawLine: String, sourceLabel: String) {
        val sid = activeSessionId
        val sec = activeSessionSecret
        if (sid.isNullOrBlank() || sec.isNullOrBlank()) {
            Toast.makeText(this, "No active session to receive $sourceLabel receipt", Toast.LENGTH_SHORT).show()
            return
        }
        val parsed = OfflineReceipt.parse(rawLine)
        if (parsed == null) {
            Log.w("TeacherActivity", "Rejected malformed $sourceLabel receipt")
            return
        }
        if (parsed.sessionId != sid) {
            Toast.makeText(this, "Receipt is for another session (${parsed.sessionId})", Toast.LENGTH_SHORT).show()
            return
        }
        val teacherNowSlot = (System.currentTimeMillis() + serverClockOffsetMs) / 10_000L
        val sessionStartSlot = if (activeStartedAtMs > 0L) activeStartedAtMs / 10_000L else teacherNowSlot
        if (parsed.timeSlot < sessionStartSlot - 2 || parsed.timeSlot > teacherNowSlot + 2) {
            Toast.makeText(this, "Receipt slot out of range for ${parsed.rollNo}", Toast.LENGTH_SHORT).show()
            return
        }
        if (!OfflineReceipt.verifyQrHmac(sec, sid, parsed.timeSlot, parsed.nonce, parsed.qrHmac)) {
            Toast.makeText(this, "Invalid QR signature from ${parsed.rollNo}", Toast.LENGTH_SHORT).show()
            return
        }
        val bleValid = OfflineReceipt.verifyBleToken(sec, sid, parsed.timeSlot, parsed.bleTokenHex)

        val keyMap = TeacherOfflineStore.getStudentKeyMap(this)
        val cachedKey = keyMap[parsed.rollNo]
        var keyPending = false
        if (cachedKey != null && cachedKey.publicKeyBase64.isNotBlank()) {
            val sigOk = OfflineReceipt.verifyStudentSignature(
                publicKeyBase64 = cachedKey.publicKeyBase64,
                sessionId = parsed.sessionId,
                rollNo = parsed.rollNo,
                timeSlot = parsed.timeSlot,
                scanTimestampMs = parsed.scanTimestampMs,
                bleTokenHex = parsed.bleTokenHex,
                isOffline = parsed.isOffline,
                signatureBase64 = parsed.signatureBase64
            )
            if (!sigOk) {
                Toast.makeText(this, "Rejected bad device signature for ${parsed.rollNo}", Toast.LENGTH_SHORT).show()
                return
            }
        } else {
            keyPending = true
        }

        val dName = cachedKey?.displayName?.ifBlank { "" }
            ?: studentsOverview.firstOrNull { safeStr(it.rollNo).equals(parsed.rollNo, ignoreCase = true) }?.displayName.orEmpty()

        latestRosterRecords = TeacherOfflineStore.recordOfflineScan(
            context = this,
            scan = OfflineReceipt.toOfflineScanDto(parsed),
            displayName = dName,
            bleVerifiedLocal = bleValid,
            keyPending = keyPending
        )
        val statusMsg = if (bleValid) "Verified (offline)" else "Needs review (no BLE)"
        Toast.makeText(this, "${parsed.rollNo}: $statusMsg via $sourceLabel", Toast.LENGTH_SHORT).show()
        if (currentTab == 1) {
            updateLiveDynamicViews(forceRosterRedraw = true)
        }
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun openScanProofQr() {
        if (proofScannerDialog?.isShowing == true) return
        val dialog = Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        proofScannerDialog = dialog

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        val previewView = PreviewView(this).apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        }
        root.addView(previewView)

        val closeBtn = TextView(this).apply {
            text = "✕ Close"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#990F172A"))
                cornerRadius = dp(20).toFloat()
            }
            setPadding(dp(14), dp(8), dp(14), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply { leftMargin = dp(16); topMargin = dp(36) }
            setOnClickListener { dialog.dismiss() }
        }
        val hint = TextView(this).apply {
            text = "Point at the student's Show proof QR"
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#990F172A"))
                cornerRadius = dp(16).toFloat()
            }
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(32) }
        }
        root.addView(closeBtn)
        root.addView(hint)

        val scanner = BarcodeScanning.getClient()
        val handled = java.util.concurrent.atomic.AtomicBoolean(false)
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)

        dialog.setOnDismissListener {
            proofScannerDialog = null
            try { scanner.close() } catch (_: Exception) {}
            try { cameraProviderFuture.get().unbindAll() } catch (_: Exception) {}
        }

        dialog.setContentView(root)
        dialog.show()

        cameraProviderFuture.addListener({
            try {
                val cameraProvider = cameraProviderFuture.get()
                cameraProvider.unbindAll()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(proofCameraExecutor) { imageProxy ->
                    val mediaImage = imageProxy.image
                    if (mediaImage == null || handled.get()) {
                        imageProxy.close()
                        return@setAnalyzer
                    }
                    val input = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
                    scanner.process(input)
                        .addOnSuccessListener { barcodes ->
                            val raw = barcodes.firstOrNull { !it.rawValue.isNullOrBlank() }?.rawValue ?: return@addOnSuccessListener
                            if (raw.startsWith("v1|") && handled.compareAndSet(false, true)) {
                                runOnUiThread {
                                    dialog.dismiss()
                                    handleIncomingReceipt(raw, "Proof QR")
                                }
                            }
                        }
                        .addOnCompleteListener { imageProxy.close() }
                }
                cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                Toast.makeText(this, "Camera error: ${e.message}", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun secretBytes(secretHex: String): ByteArray {
        val clean = secretHex.trim()
        if (clean.length % 2 == 0 && clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return ByteArray(clean.length / 2) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }
        return clean.toByteArray(Charsets.UTF_8)
    }

    private fun buildQrToken(sessionId: String, secretHex: String, timeSlot: Long): String {
        val nonce = UUID.randomUUID().toString().replace("-", "").take(8)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secretBytes(secretHex), "HmacSHA256"))
        val digest = mac.doFinal("QR:$sessionId:$timeSlot:$nonce".toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }.take(16)
        return "$sessionId|$timeSlot|$nonce|$hex"
    }

    private fun buildBleBytes(sessionId: String, secretHex: String, timeSlot: Long): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secretBytes(secretHex), "HmacSHA256"))
        val digest = mac.doFinal("BLE:$sessionId:$timeSlot".toByteArray(Charsets.UTF_8))
        return digest.copyOfRange(0, 16)
    }

    private fun makeQrBitmap(content: String, sizePx: Int): Bitmap {
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
        for (x in 0 until sizePx) {
            for (y in 0 until sizePx) {
                bmp.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
        return bmp
    }

    private fun formatSessionHeader(courseCode: String, startedAtMs: Long): String {
        val safeStart = if (startedAtMs > 0L) startedAtMs else System.currentTimeMillis()
        val timeStr = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(safeStart)).lowercase(Locale.getDefault())
        val elapsedMin = ((System.currentTimeMillis() - safeStart) / 60000L).coerceAtLeast(0L)
        val elapsedStr = if (elapsedMin >= 60L) "${elapsedMin / 60L}h ${elapsedMin % 60L}m" else "${elapsedMin}m"
        return "$courseCode, started $timeStr · $elapsedStr"
    }

    private fun makeCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ThemeHelper.cardBg(this@TeacherActivity, 16)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
    }

    private fun requestTeacherPermissions() {
        val needed = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            val btAdapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            if (btAdapter != null && !btAdapter.isEnabled) {
                enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            }
        }
    }
}
