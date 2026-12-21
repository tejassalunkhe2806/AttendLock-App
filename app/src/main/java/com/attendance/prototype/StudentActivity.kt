package com.attendance.prototype
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.camera2.interop.Camera2Interop
import android.widget.SeekBar
import android.view.GestureDetector
import android.hardware.camera2.CaptureRequest
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import java.util.concurrent.TimeUnit
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.AspectRatio
import android.view.ScaleGestureDetector
import android.view.MotionEvent

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.NetworkRequest
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.LocationServices
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.launch
import org.json.JSONObject
import retrofit2.HttpException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class StudentActivity : AppCompatActivity() {

    private lateinit var bleScanner: BleBeaconScanner
    private lateinit var rootLayout: LinearLayout
    private lateinit var contentContainer: FrameLayout
    private lateinit var navScan: LinearLayout
    private lateinit var navStats: LinearLayout

    private lateinit var chipBluetooth: TextView
    private lateinit var chipInternet: TextView
    private lateinit var chipProximity: TextView

    private var currentTab = 0
    private var detailsExpanded = false
    private var latestScan: ScanEntity? = null
    private var allScans: List<ScanEntity> = emptyList()
    private var pendingCount = 0
    private var attendanceData: StudentAttendanceResponse? = null

    private var scannerDialog: Dialog? = null
    private var activeCamera: Camera? = null
    private var torchEnabled = false

    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var studentNetRegistered = false
    private var wasOnline = false
    private val studentNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        private fun onValidatedOnline() {
            mainHandler.post {
                updateReadinessChips()
                lifecycleScope.launch {
                    syncServerClock()
                    syncDeviceBindingWithServer()
                    val dao = AppDatabase.get(this@StudentActivity).scanDao()
                    if (dao.getPending().isNotEmpty()) {
                        try {
                            val settled = ApiClient.flushQueueNow(this@StudentActivity, scheduleIfWaiting = false)
                            if (!settled) ApiClient.scheduleBackgroundSync(this@StudentActivity)
                        } catch (e: Exception) {
                            android.util.Log.w("StudentActivity", "Reconnect flush failed: ${e.message}")
                            ApiClient.scheduleBackgroundSync(this@StudentActivity)
                        }
                    }
                    reloadLocalScans()
                    loadMyAttendance()
                }
            }
        }
        override fun onAvailable(network: Network) {
            if (isOnline()) onValidatedOnline()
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
        override fun onLost(network: Network) {
            wasOnline = false
            mainHandler.post { updateReadinessChips() }
        }
    }

    private val time12Formatter = SimpleDateFormat("h:mm a", Locale.getDefault())
    private val markedSessionIds = mutableSetOf<String>()

    private val proximityTicker = object : Runnable {
        override fun run() {
            updateReadinessChips()
            mainHandler.postDelayed(this, 1500L)
        }
    }

    private val enableBtLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        ensureBluetoothAndStartScan()
        updateReadinessChips()
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        ensureBluetoothAndStartScan()
        updateReadinessChips()
    }

    private val cameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            openFullscreenQrScanner()
        } else {
            Toast.makeText(this, "Camera permission is needed to scan QR codes", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                getSharedPreferences("attendlock_diag", Context.MODE_PRIVATE)
                    .edit()
                    .putString("last_crash", android.util.Log.getStackTraceString(throwable).take(3500))
                    .commit()
            } catch (_: Throwable) {}
            prevHandler?.uncaughtException(thread, throwable)
        }

        bleScanner = BleBeaconScanner(this).apply {
            onBeaconDetected = {
                mainHandler.post { updateReadinessChips() }
            }
            onScanFailed = {
                mainHandler.post { updateReadinessChips() }
            }
        }

        buildScaffold()
        checkPermissionsAndStartBle()
        loadCachedAttendanceFromPrefs()
        lifecycleScope.launch {
            reloadLocalScans()
            syncServerClock()
            syncDeviceBindingWithServer()
            reloadLocalScans()
            loadMyAttendance()
        }
    }

    override fun onResume() {
        super.onResume()
        if (!studentNetRegistered) {
            try {
                val req = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    .build()
                (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                    .registerNetworkCallback(req, studentNetworkCallback)
                studentNetRegistered = true
            } catch (_: Exception) {}
        }
        ensureBluetoothAndStartScan()
        mainHandler.removeCallbacks(proximityTicker)
        mainHandler.post(proximityTicker)
        lifecycleScope.launch {
            if (isOnline()) {
                syncServerClock()
                syncDeviceBindingWithServer()
            }
            val dao = AppDatabase.get(this@StudentActivity).scanDao()
            if (dao.getPending().isNotEmpty() && isOnline()) {
                try {
                    val settled = ApiClient.flushQueueNow(this@StudentActivity, scheduleIfWaiting = false)
                    if (!settled) ApiClient.scheduleBackgroundSync(this@StudentActivity)
                } catch (e: Exception) {
                    android.util.Log.w("StudentActivity", "Resume flush failed: ${e.message}")
                    ApiClient.scheduleBackgroundSync(this@StudentActivity)
                }
            }
            reloadLocalScans()
            loadMyAttendance()
        }
    }
    override fun onPause() {
        if (studentNetRegistered) {
            try {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                    .unregisterNetworkCallback(studentNetworkCallback)
            } catch (_: Exception) {}
            studentNetRegistered = false
        }
        mainHandler.removeCallbacks(proximityTicker)
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(proximityTicker)
        scannerDialog?.dismiss()
        bleScanner.stop()
        cameraExecutor.shutdown()
        super.onDestroy()
    }

    private fun dp(v: Int): Int = ThemeHelper.dp(this, v)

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
            setPadding(dp(12), dp(6), dp(12), dp(8))
        }
        navScan = makeNavItem("Scan", "qr", 0)
        navStats = makeNavItem("My attendance", "chart", 1)
        bottomBar.addView(navScan)
        bottomBar.addView(navStats)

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
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            val icon = ImageView(this@StudentActivity).apply {
                setImageDrawable(ThemeHelper.navIcon(iconType, p.navInactive))
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { bottomMargin = dp(2) }
            }
            val tv = TextView(this@StudentActivity).apply {
                text = label
                textSize = 12f
                setTextColor(p.navInactive)
                gravity = Gravity.CENTER
            }
            addView(icon)
            addView(tv)
            setOnClickListener {
                currentTab = index
                updateNavSelection()
                renderCurrentTab()
                if (index == 1) {
                    lifecycleScope.launch { loadMyAttendance() }
                }
            }
        }
    }

    private fun updateNavSelection() {
        val p = ThemeHelper.palette(this)
        listOf(navScan, navStats).forEachIndexed { idx, item ->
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
        if (currentTab == 0) {
            renderScanTab()
        } else {
            renderMyAttendanceTab()
        }
    }

    // ========================================================================
    // TAB 1: SCAN (COLLAPSED BOUND CHIP, LIVE PROXIMITY, ON-DEMAND CAMERA)
    // ========================================================================
    private fun renderScanTab() {
        val p = ThemeHelper.palette(this)
        val prefs = getSharedPreferences("attendlock_student", MODE_PRIVATE)
        val isBound = prefs.getBoolean("is_bound", false)
        val rollNo = prefs.getString("student_id", "") ?: ""
        val displayName = prefs.getString("display_name", "") ?: ""
        val attested = prefs.getBoolean("attestation_verified", false)

        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(24))
        }

        // Top Bar: Student Name / Bound Chip + Settings
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val nameCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleTv = TextView(this).apply {
            text = if (isBound) {
                if (displayName.isNotBlank()) "$displayName · $rollNo" else rollNo
            } else {
                "Student check-in"
            }
            textSize = 20f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(p.textPrimary)
        }
        nameCol.addView(titleTv)

        if (isBound) {
            val badgeRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, 0)
            }
            val boundChip = TextView(this).apply {
                text = "✓ Bound"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(p.green)
                background = ThemeHelper.pillBg(this@StudentActivity, p.card, p.border)
                setPadding(dp(10), dp(3), dp(10), dp(3))
            }
            val attLabel = TextView(this).apply {
                text = if (attested) "  •  Hardware attested" else "  •  Device locked"
                textSize = 12f
                setTextColor(p.textSecondary)
            }
            badgeRow.addView(boundChip)
            badgeRow.addView(attLabel)
            nameCol.addView(badgeRow)
        } else {
            val subTv = TextView(this).apply {
                text = "Bind this phone once to mark attendance"
                textSize = 13f
                setTextColor(p.textSecondary)
            }
            nameCol.addView(subTv)
        }

        val settingsBtn = TextView(this).apply {
            text = "Settings"
            textSize = 13f
            setTextColor(p.textSecondary)
            background = ThemeHelper.raisedBg(this@StudentActivity, 20)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener { showStudentSettingsSheet() }
        }
        topBar.addView(nameCol)
        topBar.addView(settingsBtn)
        col.addView(topBar)

        // Live Readiness Chips: Bluetooth | Internet | Teacher nearby
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        chipBluetooth = makeStatusPill("Bluetooth") { fixBluetooth() }
        chipInternet = makeStatusPill("Internet") {
            lifecycleScope.launch {
                val dao = AppDatabase.get(this@StudentActivity).scanDao()
                if (dao.getPending().isNotEmpty() && isOnline()) {
                    try { ApiClient.flushQueueNow(this@StudentActivity) } catch (_: Exception) {}
                    reloadLocalScans()
                }
            }
        }
        chipProximity = makeStatusPill("Teacher not detected") {
            fixBluetooth()
            Toast.makeText(this, "Keep Bluetooth and Location turned on near the teacher's phone", Toast.LENGTH_SHORT).show()
        }
        chipRow.addView(chipBluetooth)
        chipRow.addView(chipInternet)
        chipRow.addView(chipProximity)
        chipScroll.addView(chipRow)
        col.addView(chipScroll)
        updateReadinessChips()

        // One-time Bind Form (ONLY shown when NOT bound)
        if (!isBound) {
            val bindCard = makeCard()
            val bindHeading = TextView(this).apply {
                text = "Bind your phone"
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(p.textPrimary)
                setPadding(0, 0, 0, dp(4))
            }
            val bindHint = TextView(this).apply {
                text = "Enter your roll number and the 6-character code shared by your teacher."
                textSize = 13f
                setTextColor(p.textSecondary)
                setPadding(0, 0, 0, dp(12))
            }
            val rollInput = EditText(this).apply {
                hint = "Roll number (e.g. 110123098)"
                setText(rollNo)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                setTextColor(p.textPrimary)
                setHintTextColor(p.textSecondary)
                background = ThemeHelper.inputBg(this@StudentActivity, 12)
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val codeInput = EditText(this).apply {
                hint = "6-character enrollment code"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                setTextColor(p.textPrimary)
                setHintTextColor(p.textSecondary)
                background = ThemeHelper.inputBg(this@StudentActivity, 12)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10); bottomMargin = dp(12) }
            }
            val errorTv = TextView(this).apply {
                textSize = 13f
                setTextColor(p.red)
                visibility = View.GONE
                setPadding(0, 0, 0, dp(10))
            }
            val bindBtn = TextView(this).apply {
                text = "Bind this phone"
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = ThemeHelper.primaryBtnBg(this@StudentActivity, 12)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52))
                setOnClickListener {
                    val cleanRoll = rollInput.text.toString().trim().uppercase()
                    val cleanCode = codeInput.text.toString().trim().uppercase()
                    if (cleanRoll.isEmpty() || cleanCode.isEmpty()) {
                        errorTv.text = "Enter both your roll number and 6-character enrollment code."
                        errorTv.visibility = View.VISIBLE
                        return@setOnClickListener
                    }
                    errorTv.visibility = View.GONE
                    text = "Binding..."
                    isEnabled = false
                    performDeviceBind(cleanRoll, cleanCode) { errMsg ->
                        text = "Bind this phone"
                        isEnabled = true
                        if (errMsg != null) {
                            errorTv.text = errMsg
                            errorTv.visibility = View.VISIBLE
                        }
                    }
                }
            }
            bindCard.addView(bindHeading)
            bindCard.addView(bindHint)
            bindCard.addView(rollInput)
            bindCard.addView(codeInput)
            bindCard.addView(errorTv)
            bindCard.addView(bindBtn)
            col.addView(bindCard)
        }

        // Primary Scan QR Button (on-demand fullscreen scanner)
        val scanBtn = TextView(this).apply {
            text = "Scan QR"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = ThemeHelper.primaryBtnBg(this@StudentActivity, 14)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(58)
            ).apply { bottomMargin = dp(10) }
            setOnClickListener {
                if (!prefs.getBoolean("is_bound", false)) {
                    Toast.makeText(this@StudentActivity, "Bind your phone first using your teacher's code", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (ContextCompat.checkSelfPermission(this@StudentActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    openFullscreenQrScanner()
                } else {
                    cameraPermLauncher.launch(Manifest.permission.CAMERA)
                }
            }
        }
        col.addView(scanBtn)

        // Separate Sync Pending Button (ONLY visible when offline scans are queued)
        if (pendingCount > 0) {
            val syncBtn = TextView(this).apply {
                text = "Sync $pendingCount pending"
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(p.textPrimary)
                gravity = Gravity.CENTER
                background = ThemeHelper.raisedBg(this@StudentActivity, 12)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(48)
                ).apply { bottomMargin = dp(12) }
                setOnClickListener {
                    text = "Syncing..."
                    lifecycleScope.launch {
                        try {
                            ApiClient.flushQueueNow(this@StudentActivity)
                        } catch (_: Exception) {
                            Toast.makeText(this@StudentActivity, "Still offline — will sync automatically when connected", Toast.LENGTH_SHORT).show()
                        }
                        reloadLocalScans()
                        loadMyAttendance()
                    }
                }
            }
            col.addView(syncBtn)
        }

        // Last Result Card (3 plain states + collapsible Details expander)
        latestScan?.let { scan ->
            col.addView(buildPlainResultCard(scan))
        }

        // Clean Recent Check-Ins List
        val histHeading = TextView(this).apply {
            text = "Recent check-ins"
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(p.textPrimary)
            setPadding(0, dp(8), 0, dp(8))
        }
        col.addView(histHeading)

        if (allScans.isEmpty()) {
            val emptyCard = makeCard()
            val tv = TextView(this).apply {
                text = "No check-ins yet. Tap Scan QR when your teacher displays the class QR code."
                textSize = 13f
                setTextColor(p.textSecondary)
            }
            emptyCard.addView(tv)
            col.addView(emptyCard)
        } else {
            val listCard = makeCard()
            allScans.take(10).forEachIndexed { idx, item ->
                listCard.addView(buildCleanCheckInRow(item, showDivider = idx > 0))
            }
            col.addView(listCard)
        }

        scroll.addView(col)
        contentContainer.addView(scroll)
    }

    private fun buildPlainResultCard(scan: ScanEntity): View {
        val p = ThemeHelper.palette(this)
        val courseLabel = extractCourseLabel(scan.sessionId)
        val timeLabel = time12Formatter.format(Date(scan.scanTimestampMs)).lowercase(Locale.getDefault())
        val reasonNote = if (scan.reason.isNotBlank()) " (${scan.reason})" else ""

        data class CardStyle(val bg: String, val border: String, val accent: Int, val headline: String, val body: String)

        val style = when (scan.status) {
            "VERIFIED", "ALREADY_MARKED" -> CardStyle(
                bg = if (p.isDark) "#0F291E" else "#ECFDF5",
                border = if (p.isDark) "#1E4D38" else "#A7F3D0",
                accent = p.green,
                headline = "You're marked present.",
                body = "$courseLabel · Checked in at $timeLabel"
            )
            "FLAGGED", "OFFLINE_FLAGGED" -> {
                val msg = if (scan.status == "OFFLINE_FLAGGED") {
                    "Marked, waiting for teacher review. Your scan was recorded offline and synced later$reasonNote."
                } else {
                    "Marked, waiting for teacher review. Your phone didn't detect the classroom Bluetooth$reasonNote. Turn on Bluetooth and Location, then scan again."
                }
                CardStyle(
                    bg = if (p.isDark) "#2B2110" else "#FFFBEB",
                    border = if (p.isDark) "#574118" else "#FDE68A",
                    accent = p.amber,
                    headline = "Waiting for teacher review",
                    body = msg
                )
            }
            "REJECTED" -> {
                val plainReason = when (scan.reason) {
                    "SCAN_WINDOW_CLOSED" -> "The 10-minute scan window has closed. Ask your teacher to reopen scanning."
                    "SESSION_ENDED" -> "This class session has already ended."
                    "NOT_ENROLLED_IN_COURSE" -> "You're not enrolled in this course. Ask your teacher to add your roll number."
                    "OFFLINE_DEADLINE_EXCEEDED" -> "This offline scan is older than 24 hours and can no longer be synced."
                    "UNREGISTERED_DEVICE" -> "This phone is no longer bound. Ask your teacher for a new enrollment code."
                    "HARDWARE_SIGNATURE_MISMATCH" -> "Device signature failed. Ask your teacher to reset your device binding."
                    "FORGED_QR_TOKEN", "PRE_SESSION_SLOT_INVALID", "FUTURE_SLOT_INVALID" -> "QR code expired. Scan the live QR code on your teacher's screen."
                    else -> "Scan could not be accepted (${scan.reason})."
                }
                CardStyle(
                    bg = if (p.isDark) "#2A1215" else "#FEF2F2",
                    border = if (p.isDark) "#5C2026" else "#FECACA",
                    accent = p.red,
                    headline = "Not marked",
                    body = plainReason
                )
            }
            else -> if (scan.bleTokenHex.isNotEmpty()) {
                val sentNote = if (isDirectSent(scan.sessionId)) {
                    "Sent directly to teacher's phone ✓ · Auto-syncs when online."
                } else {
                    "Classroom Bluetooth captured · Tap Show proof QR if teacher needs it now, or wait for auto-sync."
                }
                CardStyle(
                    bg = if (p.isDark) "#0F291E" else "#ECFDF5",
                    border = if (p.isDark) "#1E4D38" else "#A7F3D0",
                    accent = p.green,
                    headline = "Verified offline · Pending auto-sync",
                    body = "$courseLabel · Checked in at $timeLabel. $sentNote"
                )
            } else {
                CardStyle(
                    bg = if (p.isDark) "#161E2E" else "#F1F5F9",
                    border = if (p.isDark) "#2A364F" else "#CBD5E1",
                    accent = p.textSecondary,
                    headline = "Saved offline.",
                    body = "No classroom Bluetooth detected yet$reasonNote. Turn on Bluetooth and Location and scan again, or wait for auto-sync."
                )
            }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ThemeHelper.tintedCardBg(this@StudentActivity, style.bg, style.border, 16)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val headTv = TextView(this).apply {
            text = style.headline
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(style.accent)
        }
        val bodyTv = TextView(this).apply {
            text = style.body
            textSize = 13f
            setTextColor(p.textPrimary)
            setPadding(0, dp(4), 0, dp(8))
        }
        card.addView(headTv)
        card.addView(bodyTv)

        val showProofBtn = scan.status == "QUEUED_OFFLINE" ||
            (scan.status in setOf("FLAGGED", "OFFLINE_FLAGGED") && scan.bleTokenHex.isNotEmpty())
        if (showProofBtn) {
            val proofBtn = TextView(this).apply {
                text = "Show proof QR"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = ThemeHelper.primaryBtnBg(this@StudentActivity, 10)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(44)
                ).apply { bottomMargin = dp(8) }
                setOnClickListener { openProofQrDialog(scan) }
            }
            card.addView(proofBtn)
        }

        val detailsToggle = TextView(this).apply {
            text = if (detailsExpanded) "Details ▴" else "Details ▾"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textSecondary)
            setPadding(0, dp(2), 0, dp(2))
        }
        val detailsBox = TextView(this).apply {
            val hash = scan.receiptHash.ifEmpty { shortReceiptHash(scan.signatureBase64) }
            val bleNote = if (scan.bleTokenHex.isNotEmpty()) {
                val rssi = scan.bleRssi?.let { " (${it} dBm)" } ?: ""
                "Detected$rssi"
            } else {
                "Not detected"
            }
            text = "Course: $courseLabel\nSession ID: ${scan.sessionId}\nTime: $timeLabel\nClassroom Bluetooth: $bleNote\nNote: ${scan.reason}\nReceipt hash: $hash"
            textSize = 12f
            setTextColor(p.textSecondary)
            setTextIsSelectable(true)
            visibility = if (detailsExpanded) View.VISIBLE else View.GONE
            setPadding(0, dp(6), 0, 0)
        }
        detailsToggle.setOnClickListener {
            detailsExpanded = !detailsExpanded
            detailsToggle.text = if (detailsExpanded) "Details ▴" else "Details ▾"
            detailsBox.visibility = if (detailsExpanded) View.VISIBLE else View.GONE
        }

        card.addView(detailsToggle)
        card.addView(detailsBox)
        return card
    }
    private fun buildCleanCheckInRow(item: ScanEntity, showDivider: Boolean): View {
        val p = ThemeHelper.palette(this)
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        if (showDivider) {
            wrap.addView(View(this).apply {
                setBackgroundColor(p.border)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
            })
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            setOnClickListener { showCheckInDetailSheet(item) }
        }
        val courseLabel = extractCourseLabel(item.sessionId)
        val timeLabel = time12Formatter.format(Date(item.scanTimestampMs)).lowercase(Locale.getDefault())
        val leftTv = TextView(this).apply {
            text = "$courseLabel, $timeLabel"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val (badgeLabel, badgeColor) = when {
            item.status in setOf("VERIFIED", "ALREADY_MARKED") -> "Present" to p.green
            item.status == "QUEUED_OFFLINE" && item.bleTokenHex.isNotEmpty() -> "Verified (offline)" to p.green
            item.status in setOf("FLAGGED", "OFFLINE_FLAGGED") -> "Needs review" to p.amber
            item.status == "REJECTED" -> "Rejected" to p.red
            else -> "Saved offline" to p.textSecondary
        }
        val badgeTv = TextView(this).apply {
            text = badgeLabel
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(badgeColor)
            background = ThemeHelper.raisedBg(this@StudentActivity, 16)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        row.addView(leftTv)
        row.addView(badgeTv)
        wrap.addView(row)
        return wrap
    }

    // ========================================================================
    // PRO FULLSCREEN QR SCANNER (NATIVE 4:3 MAX CLARITY + PINCH/SLIDER ZOOM + AF)
    // ========================================================================
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun openFullscreenQrScanner() {
        if (scannerDialog?.isShowing == true) return
        val p = ThemeHelper.palette(this)
        torchEnabled = false

        val dialog = Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen).apply {
            window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        scannerDialog = dialog

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        val previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        root.addView(previewView)

        // Corner brackets viewfinder overlay
        val overlay = object : View(this) {
            private val dimPaint = Paint().apply { color = Color.parseColor("#88000000") }
            private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                style = Paint.Style.STROKE
                strokeWidth = dp(4).toFloat()
                strokeCap = Paint.Cap.ROUND
            }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val boxSize = (width.coerceAtMost(height) * 0.68f)
                val left = (width - boxSize) / 2f
                val top = (height - boxSize) / 2f
                val right = left + boxSize
                val bottom = top + boxSize
                val len = dp(28).toFloat()

                canvas.drawRect(0f, 0f, width.toFloat(), top, dimPaint)
                canvas.drawRect(0f, bottom, width.toFloat(), height.toFloat(), dimPaint)
                canvas.drawRect(0f, top, left, bottom, dimPaint)
                canvas.drawRect(right, top, width.toFloat(), bottom, dimPaint)

                canvas.drawLine(left, top, left + len, top, cornerPaint)
                canvas.drawLine(left, top, left, top + len, cornerPaint)
                canvas.drawLine(right - len, top, right, top, cornerPaint)
                canvas.drawLine(right, top, right, top + len, cornerPaint)
                canvas.drawLine(left, bottom - len, left, bottom, cornerPaint)
                canvas.drawLine(left, bottom, left + len, bottom, cornerPaint)
                canvas.drawLine(right - len, bottom, right, bottom, cornerPaint)
                canvas.drawLine(right, bottom - len, right, bottom, cornerPaint)
            }
        }.apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        root.addView(overlay)

        // Animated tap-to-focus yellow reticle
        val focusRingSize = dp(68)
        val focusRing = View(this).apply {
            visibility = View.GONE
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(2), Color.parseColor("#FACC15"))
            }
            layoutParams = FrameLayout.LayoutParams(focusRingSize, focusRingSize)
        }
        root.addView(focusRing)

        var lastManualFocusMs = 0L
        fun triggerFocusAt(x: Float, y: Float, showIndicator: Boolean) {
            val cam = activeCamera ?: return
            if (previewView.width <= 0 || previewView.height <= 0) return
            try {
                val point = previewView.meteringPointFactory.createPoint(x, y)
                val action = FocusMeteringAction.Builder(
                    point,
                    FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
                cam.cameraControl.startFocusAndMetering(action)

                if (showIndicator) {
                    lastManualFocusMs = System.currentTimeMillis()
                    focusRing.animate().cancel()
                    focusRing.x = x - focusRingSize / 2f
                    focusRing.y = y - focusRingSize / 2f
                    focusRing.scaleX = 1.35f
                    focusRing.scaleY = 1.35f
                    focusRing.alpha = 1f
                    focusRing.visibility = View.VISIBLE
                    focusRing.animate()
                        .scaleX(1.0f)
                        .scaleY(1.0f)
                        .setDuration(180L)
                        .withEndAction {
                            focusRing.animate()
                                .alpha(0f)
                                .setStartDelay(900L)
                                .setDuration(250L)
                                .withEndAction { focusRing.visibility = View.GONE }
                                .start()
                        }
                        .start()
                }
            } catch (_: Throwable) {}
        }

        // Top bar: Close, Live Zoom + Resolution HUD, Torch
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(36), dp(16), dp(12))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }

        val closeBtn = TextView(this).apply {
            text = "✕ Close"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#990F172A"))
                cornerRadius = dp(20).toFloat()
            }
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { dialog.dismiss() }
        }

        val zoomBadge = TextView(this).apply {
            text = "1.0x · MAX HD"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#38BDF8"))
            gravity = Gravity.CENTER
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#990F172A"))
                cornerRadius = dp(20).toFloat()
            }
            setPadding(dp(12), dp(7), dp(12), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(10) }
        }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        val torchBtn = TextView(this).apply {
            text = "Flash off"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#990F172A"))
                cornerRadius = dp(20).toFloat()
            }
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener {
                val cam = activeCamera ?: return@setOnClickListener
                if (!cam.cameraInfo.hasFlashUnit()) {
                    Toast.makeText(this@StudentActivity, "Flash not available on this camera", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                torchEnabled = !torchEnabled
                cam.cameraControl.enableTorch(torchEnabled)
                text = if (torchEnabled) "Flash on" else "Flash off"
                setTextColor(if (torchEnabled) Color.parseColor("#FACC15") else Color.WHITE)
            }
        }

        topBar.addView(closeBtn)
        topBar.addView(zoomBadge)
        topBar.addView(spacer)
        topBar.addView(torchBtn)
        root.addView(topBar)

        // Bottom controls: Hint + Zoom Slider + Hardware Presets + Exposure (EV) glare control
        val bottomControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(12), dp(16), dp(26))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }

        val hintTv = TextView(this).apply {
            text = "Pinch or slide to zoom · Tap QR to focus · Double-tap 2.5x"
            textSize = 12.5f
            setTextColor(Color.parseColor("#E2E8F0"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }

        val zoomSliderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#990F172A"))
                cornerRadius = dp(20).toFloat()
            }
            setPadding(dp(14), dp(6), dp(14), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val minZoomLabel = TextView(this).apply {
            text = "1x"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        val zoomSeekBar = SeekBar(this).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(8)
                rightMargin = dp(8)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val cam = activeCamera ?: return
                    cam.cameraControl.setLinearZoom((progress / 100f).coerceIn(0f, 1f))
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    triggerFocusAt(previewView.width / 2f, previewView.height / 2f, showIndicator = false)
                }
            })
        }
        val maxZoomLabel = TextView(this).apply {
            text = "Max"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        zoomSliderRow.addView(minZoomLabel)
        zoomSliderRow.addView(zoomSeekBar)
        zoomSliderRow.addView(maxZoomLabel)

        val zoomPresetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        val evRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#990F172A"))
                cornerRadius = dp(20).toFloat()
            }
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        val evMinusBtn = TextView(this).apply {
            text = "− EV"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        val evLabel = TextView(this).apply {
            text = "Brightness 0"
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        val evPlusBtn = TextView(this).apply {
            text = "+ EV"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        evRow.addView(evMinusBtn)
        evRow.addView(evLabel)
        evRow.addView(evPlusBtn)

        bottomControls.addView(hintTv)
        bottomControls.addView(zoomSliderRow)
        bottomControls.addView(zoomPresetRow)
        bottomControls.addView(evRow)
        root.addView(bottomControls)

        // Two-finger pinch-to-zoom + single-tap focus + double-tap 2.5x zoom toggle
        var wasPinching = false
        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                wasPinching = true
                return true
            }
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val cam = activeCamera ?: return false
                val zState = cam.cameraInfo.zoomState.value ?: return false
                val target = (zState.zoomRatio * detector.scaleFactor)
                    .coerceIn(zState.minZoomRatio, zState.maxZoomRatio)
                cam.cameraControl.setZoomRatio(target)
                return true
            }
            override fun onScaleEnd(detector: ScaleGestureDetector) {
                triggerFocusAt(previewView.width / 2f, previewView.height / 2f, showIndicator = false)
            }
        })

        val tapDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!wasPinching) {
                    triggerFocusAt(e.x, e.y, showIndicator = true)
                }
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val cam = activeCamera ?: return false
                val zState = cam.cameraInfo.zoomState.value ?: return false
                val target = if (zState.zoomRatio > 1.3f) {
                    1.0f.coerceIn(zState.minZoomRatio, zState.maxZoomRatio)
                } else {
                    2.5f.coerceAtMost(zState.maxZoomRatio)
                }
                cam.cameraControl.setZoomRatio(target)
                triggerFocusAt(e.x, e.y, showIndicator = true)
                return true
            }
        })

        previewView.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                wasPinching = false
            }
            scaleDetector.onTouchEvent(event)
            tapDetector.onTouchEvent(event)
            true
        }

        // Periodic center auto-focus loop while scanner is open
        val autoFocusTicker = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                if (System.currentTimeMillis() - lastManualFocusMs > 3000L) {
                    triggerFocusAt(previewView.width / 2f, previewView.height / 2f, showIndicator = false)
                }
                mainHandler.postDelayed(this, 2500L)
            }
        }

        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        dialog.setOnDismissListener {
            activeCamera?.cameraInfo?.zoomState?.removeObservers(this@StudentActivity)
            mainHandler.removeCallbacks(autoFocusTicker)
            try {
                activeCamera?.cameraControl?.enableTorch(false)
            } catch (_: Throwable) {}
            activeCamera = null
            torchEnabled = false
            scannerDialog = null
            try {
                cameraProviderFuture.get().unbindAll()
            } catch (_: Throwable) {}
        }

        dialog.setContentView(root)
        dialog.show()

        cameraProviderFuture.addListener({
            try {
                val cameraProvider = cameraProviderFuture.get()
                cameraProvider.unbindAll()

                // Native 4:3 highest available sensor resolution for maximum QR clarity
                val resolutionSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                    .build()

                val previewBuilder = Preview.Builder()
                    .setResolutionSelector(resolutionSelector)
                Camera2Interop.Extender(previewBuilder)
                    .setCaptureRequestOption(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                    )
                    .setCaptureRequestOption(
                        CaptureRequest.EDGE_MODE,
                        CaptureRequest.EDGE_MODE_HIGH_QUALITY
                    )

                val preview = previewBuilder.build()
                    .also { it.setSurfaceProvider(previewView.surfaceProvider) }

                val analysisBuilder = ImageAnalysis.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                Camera2Interop.Extender(analysisBuilder)
                    .setCaptureRequestOption(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                    )
                    .setCaptureRequestOption(
                        CaptureRequest.EDGE_MODE,
                        CaptureRequest.EDGE_MODE_HIGH_QUALITY
                    )

                val analysis = analysisBuilder.build()

                analysis.setAnalyzer(cameraExecutor, QrScanAnalyzer { scanned ->
                    runOnUiThread {
                        dialog.dismiss()
                        handleScannedQr(scanned)
                    }
                })

                val cam = cameraProvider.bindToLifecycle(
                    this@StudentActivity,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis
                )
                activeCamera = cam

                // Populate hardware-specific zoom presets & live zoom/resolution badge
                val initZoom = cam.cameraInfo.zoomState.value
                val minZ = initZoom?.minZoomRatio ?: 1.0f
                val maxZ = initZoom?.maxZoomRatio ?: 4.0f
                minZoomLabel.text = if (minZ < 0.95f) String.format(Locale.US, "%.1fx", minZ) else "1x"
                maxZoomLabel.text = if (maxZ % 1.0f == 0f) "${maxZ.toInt()}x" else String.format(Locale.US, "%.1fx", maxZ)

                val presets = buildList {
                    if (minZ < 0.85f) add(minZ)
                    add(1.0f)
                    if (maxZ >= 2.0f) add(2.0f)
                    if (maxZ >= 3.0f) add(3.0f)
                    if (maxZ >= 5.0f) add(5.0f)
                    if (maxZ >= 7.5f) add(maxZ)
                    else if (maxZ > 3.3f && maxZ < 5.0f) add(maxZ)
                }

                val presetViews = mutableListOf<Pair<Float, TextView>>()
                zoomPresetRow.removeAllViews()
                for (zVal in presets) {
                    val chip = TextView(this@StudentActivity).apply {
                        text = if (zVal % 1.0f == 0f) "${zVal.toInt()}x" else String.format(Locale.US, "%.1fx", zVal)
                        textSize = 13f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(Color.WHITE)
                        background = android.graphics.drawable.GradientDrawable().apply {
                            setColor(Color.parseColor("#990F172A"))
                            cornerRadius = dp(18).toFloat()
                        }
                        setPadding(dp(14), dp(8), dp(14), dp(8))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            leftMargin = dp(4)
                            rightMargin = dp(4)
                        }
                        setOnClickListener {
                            val clamped = zVal.coerceIn(minZ, maxZ)
                            cam.cameraControl.setZoomRatio(clamped)
                            triggerFocusAt(previewView.width / 2f, previewView.height / 2f, showIndicator = false)
                        }
                    }
                    presetViews.add(zVal to chip)
                    zoomPresetRow.addView(chip)
                }

                cam.cameraInfo.zoomState.observe(this@StudentActivity) { z ->
                    val ratio = z?.zoomRatio ?: 1.0f
                    val linear = z?.linearZoom ?: 0f
                    val resInfo = analysis.resolutionInfo?.resolution
                    val resTag = if (resInfo != null) "${resInfo.width}×${resInfo.height}" else "HD"
                    zoomBadge.text = String.format(Locale.US, "%.1fx · %s", ratio, resTag)
                    zoomSeekBar.progress = (linear * 100f).toInt().coerceIn(0, 100)

                    for ((pVal, chip) in presetViews) {
                        val active = kotlin.math.abs(ratio - pVal) < 0.25f
                        chip.background = android.graphics.drawable.GradientDrawable().apply {
                            setColor(if (active) p.accentBlue else Color.parseColor("#990F172A"))
                            cornerRadius = dp(18).toFloat()
                        }
                    }
                }

                // Hardware Exposure Compensation (-EV / +EV) for classroom projector glare
                val expState = cam.cameraInfo.exposureState
                if (expState.isExposureCompensationSupported) {
                    val range = expState.exposureCompensationRange
                    var currentEv = expState.exposureCompensationIndex
                    val step = kotlin.math.max(1, (range.upper - range.lower) / 6)

                    fun applyEv(nextIdx: Int) {
                        currentEv = nextIdx.coerceIn(range.lower, range.upper)
                        cam.cameraControl.setExposureCompensationIndex(currentEv)
                        evLabel.text = when {
                            currentEv > 0 -> "Brightness +${currentEv}"
                            currentEv < 0 -> "Brightness ${currentEv}"
                            else -> "Brightness 0"
                        }
                    }
                    evMinusBtn.setOnClickListener { applyEv(currentEv - step) }
                    evPlusBtn.setOnClickListener { applyEv(currentEv + step) }
                } else {
                    evRow.visibility = View.GONE
                }

                // Start initial + periodic center auto-focus
                previewView.postDelayed({
                    if (dialog.isShowing) {
                        triggerFocusAt(previewView.width / 2f, previewView.height / 2f, showIndicator = false)
                        mainHandler.postDelayed(autoFocusTicker, 2500L)
                    }
                }, 350L)
            } catch (e: Exception) {
                Toast.makeText(this@StudentActivity, "Camera error: ${e.message}", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun handleScannedQr(scanned: ScannedQr) {
        val prefs = getSharedPreferences("attendlock_student", MODE_PRIVATE)
        val studentId = prefs.getString("student_id", null)?.trim()?.uppercase() ?: return
        val (bleTokenHex, bleRssi, teacherDevice) = bleScanner.getFreshBleCapture(25_000L)

        val hasLoc = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasLoc) {
            processCapturedScan(scanned, studentId, bleTokenHex, bleRssi, teacherDevice, 0.0, 0.0)
            return
        }
        try {
            val fused = LocationServices.getFusedLocationProviderClient(this)
            fused.lastLocation.addOnCompleteListener { task ->
                val loc = if (task.isSuccessful) task.result else null
                processCapturedScan(
                    scanned, studentId, bleTokenHex, bleRssi, teacherDevice,
                    loc?.latitude ?: 0.0, loc?.longitude ?: 0.0
                )
            }
        } catch (_: Throwable) {
            processCapturedScan(scanned, studentId, bleTokenHex, bleRssi, teacherDevice, 0.0, 0.0)
        }
    }

    private fun processCapturedScan(
        scanned: ScannedQr,
        studentId: String,
        bleTokenHex: String,
        bleRssi: Int?,
        teacherDevice: android.bluetooth.BluetoothDevice?,
        lat: Double,
        lng: Double
    ) {
        val cleanBle = bleTokenHex.trim().lowercase()
        val scanTs = System.currentTimeMillis() + ApiClient.getClockOffsetMs(this)
        val isOffline = !isOnline()

        val canonical = "${scanned.sessionId}|$studentId|${scanned.timeSlot}|$scanTs|$cleanBle|$isOffline"
        val signature = CryptoEngine.signWithDeviceKey(canonical)
        val hash = shortReceiptHash(signature)

        lifecycleScope.launch {
            val dao = AppDatabase.get(this@StudentActivity).scanDao()
            val existing = dao.getBySession(scanned.sessionId)
            val canReplace = existing == null ||
                existing.status == "REJECTED" ||
                existing.status == "FLAGGED" ||
                existing.status == "OFFLINE_FLAGGED" ||
                (existing.status == "QUEUED_OFFLINE" && existing.bleTokenHex.isEmpty() && cleanBle.isNotEmpty())

            if (!canReplace && existing != null) {
                latestScan = existing
                reloadLocalScans()
                return@launch
            }
            if (existing != null) {
                if (existing.status != "REJECTED" && cleanBle.isEmpty()) {
                    latestScan = existing
                    reloadLocalScans()
                    return@launch
                }
                dao.deleteBySession(scanned.sessionId)
                clearDirectSent(scanned.sessionId)
            }

            val initialReason = if (cleanBle.isNotEmpty()) {
                "BLE captured offline — pending auto-sync"
            } else {
                "Waiting for internet (no BLE beacon detected)"
            }
            val initialScan = ScanEntity(
                studentId = studentId,
                sessionId = scanned.sessionId,
                courseCode = extractCourseLabel(scanned.sessionId),
                timeSlot = scanned.timeSlot,
                nonce = scanned.nonce,
                qrHmac = scanned.qrHmac,
                bleTokenHex = cleanBle,
                bleRssi = bleRssi,
                scanTimestampMs = scanTs,
                latitude = lat,
                longitude = lng,
                signatureBase64 = signature,
                isOffline = isOffline,
                reason = initialReason,
                receiptHash = hash
            )
            dao.insert(initialScan)
            vibrateOnScan()

            val savedScan = dao.getBySession(scanned.sessionId) ?: initialScan
            latestScan = savedScan
            reloadLocalScans()

            var needsDirectSend = isOffline
            if (!isOffline) {
                try {
                    val settled = ApiClient.flushQueueNow(this@StudentActivity, scheduleIfWaiting = false)
                    val synced = dao.getBySession(scanned.sessionId)
                    if (synced != null) {
                        latestScan = synced
                        if (synced.status in setOf("VERIFIED", "ALREADY_MARKED")) {
                            markedSessionIds.add(scanned.sessionId)
                        }
                    }
                    if (!settled) {
                        ApiClient.scheduleBackgroundSync(this@StudentActivity)
                        needsDirectSend = true
                    }
                    loadMyAttendance()
                } catch (e: Exception) {
                    android.util.Log.w("StudentActivity", "Immediate sync failed: ${e.message}")
                    ApiClient.scheduleBackgroundSync(this@StudentActivity)
                    needsDirectSend = true
                }
            } else {
                ApiClient.scheduleBackgroundSync(this@StudentActivity)
            }

            if (needsDirectSend && cleanBle.isNotEmpty() && teacherDevice != null) {
                val sent = StudentReceiptGattClient.sendReceipt(
                    this@StudentActivity,
                    teacherDevice,
                    OfflineReceipt.format(savedScan)
                )
                if (sent) {
                    markDirectSent(scanned.sessionId)
                } else {
                    runOnUiThread {
                        Toast.makeText(
                            this@StudentActivity,
                            "Saved offline — tap Show proof QR if teacher needs it now",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            reloadLocalScans()
        }
    }

    private fun isDirectSent(sessionId: String): Boolean {
        return getSharedPreferences("attendlock_student", MODE_PRIVATE)
            .getStringSet("direct_sent_sessions", emptySet())
            ?.contains(sessionId) == true
    }

    private fun markDirectSent(sessionId: String) {
        val prefs = getSharedPreferences("attendlock_student", MODE_PRIVATE)
        val set = prefs.getStringSet("direct_sent_sessions", emptySet())?.toMutableSet() ?: mutableSetOf()
        set.add(sessionId)
        prefs.edit().putStringSet("direct_sent_sessions", set).apply()
    }

    private fun clearDirectSent(sessionId: String) {
        val prefs = getSharedPreferences("attendlock_student", MODE_PRIVATE)
        val set = prefs.getStringSet("direct_sent_sessions", emptySet())?.toMutableSet() ?: return
        if (set.remove(sessionId)) {
            prefs.edit().putStringSet("direct_sent_sessions", set).apply()
        }
    }

    private suspend fun syncServerClock() {
        try {
            val h = ApiClient.create(this).getHealth()
            if (h.serverTimeMs > 0L) {
                ApiClient.cacheServerTime(this, h.serverTimeMs)
            }
        } catch (e: Exception) {
            android.util.Log.w("StudentActivity", "Clock sync skipped: ${e.message}")
        }
    }

    private fun openProofQrDialog(scan: ScanEntity) {
        val receipt = OfflineReceipt.format(scan)
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val matrix = QRCodeWriter().encode(receipt, BarcodeFormat.QR_CODE, 720, 720, hints)
        val bmp = Bitmap.createBitmap(720, 720, Bitmap.Config.RGB_565)
        for (x in 0 until 720) {
            for (y in 0 until 720) {
                bmp.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }

        val dialog = Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.window?.attributes = dialog.window?.attributes?.apply { screenBrightness = 1.0f }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0B1220"))
            setPadding(dp(20), dp(32), dp(20), dp(32))
        }
        val title = TextView(this).apply {
            text = "Offline proof QR"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }
        val sub = TextView(this).apply {
            text = "${extractCourseLabel(scan.sessionId)} · ${scan.studentId}"
            textSize = 14f
            setTextColor(Color.parseColor("#CBD5E1"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(16))
        }
        val whiteBox = FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        whiteBox.addView(ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(290), dp(290))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(bmp)
        })
        val hint = TextView(this).apply {
            text = "Ask your teacher to tap Scan proof QR"
            textSize = 14f
            setTextColor(Color.parseColor("#CBD5E1"))
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(24))
        }
        val closeBtn = TextView(this).apply {
            text = "Close"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = ThemeHelper.primaryBtnBg(this@StudentActivity, 14)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52))
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(title)
        root.addView(sub)
        root.addView(whiteBox)
        root.addView(hint)
        root.addView(closeBtn)
        dialog.setContentView(root)
        dialog.show()
    }
    // ========================================================================
    // TAB 2: MY ATTENDANCE (PER-COURSE % + 75% MARKER)
    // ========================================================================
    private fun renderMyAttendanceTab() {
        val p = ThemeHelper.palette(this)
        val prefs = getSharedPreferences("attendlock_student", MODE_PRIVATE)
        val isBound = prefs.getBoolean("is_bound", false)

        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(24))
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val titleTv = TextView(this).apply {
            text = "My attendance"
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(p.textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val refreshBtn = TextView(this).apply {
            text = "Refresh"
            textSize = 13f
            setTextColor(p.textSecondary)
            background = ThemeHelper.raisedBg(this@StudentActivity, 12)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener {
                lifecycleScope.launch { loadMyAttendance() }
            }
        }
        headerRow.addView(titleTv)
        headerRow.addView(refreshBtn)
        col.addView(headerRow)

        if (!isBound) {
            val card = makeCard()
            val tv = TextView(this).apply {
                text = "Bind your phone on the Scan tab to view your course attendance."
                textSize = 14f
                setTextColor(p.textSecondary)
            }
            card.addView(tv)
            col.addView(card)
            scroll.addView(col)
            contentContainer.addView(scroll)
            return
        }
        val prefsAtt = getSharedPreferences("attendlock_student", MODE_PRIVATE)
        val cachedTs = prefsAtt.getLong("cached_attendance_ts", 0L)
        if (!isOnline() && cachedTs > 0L) {
            val cacheBanner = TextView(this).apply {
                text = "Offline · cached ${time12Formatter.format(Date(cachedTs))}" +
                    if (pendingCount > 0) " (${pendingCount} scan waiting to sync)" else ""
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(p.amber)
                setPadding(0, 0, 0, dp(10))
            }
            col.addView(cacheBanner)
        } else if (pendingCount > 0) {
            val pendingNote = TextView(this).apply {
                text = "$pendingCount scan(s) queued — totals will update right after sync"
                textSize = 12f
                setTextColor(p.textSecondary)
                setPadding(0, 0, 0, dp(10))
            }
            col.addView(pendingNote)
        }
        val data = attendanceData
        if (data == null) {
            val card = makeCard()
            val tv = TextView(this).apply {
                text = "Loading your course attendance..."
                textSize = 14f
                setTextColor(p.textSecondary)
            }
            card.addView(tv)
            col.addView(card)
            scroll.addView(col)
            contentContainer.addView(scroll)
            return
        }

        // Overall summary card
        val overallCard = makeCard()
        val hasClasses = data.courses.any { it.total > 0 }
        val pctVal = data.overallPercentage.toInt()
        val pctColor = when {
            !hasClasses -> p.textSecondary
            pctVal < 75 -> p.red
            else -> p.green
        }
        val ovLabel = TextView(this).apply {
            text = "Overall attendance"
            textSize = 13f
            setTextColor(p.textSecondary)
        }
        val ovNum = TextView(this).apply {
            text = if (hasClasses) "${data.overallPercentage}%" else "—"
            textSize = 28f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(pctColor)
            setPadding(0, dp(2), 0, dp(2))
        }
        val targetNote = TextView(this).apply {
            text = "Minimum 75% required per course"
            textSize = 12f
            setTextColor(p.textSecondary)
        }
        overallCard.addView(ovLabel)
        overallCard.addView(ovNum)
        overallCard.addView(targetNote)
        col.addView(overallCard)

        if (data.courses.isEmpty()) {
            val card = makeCard()
            val tv = TextView(this).apply {
                text = "You aren't enrolled in any courses yet. Once your teacher adds you or you scan in class, courses appear here."
                textSize = 13f
                setTextColor(p.textSecondary)
            }
            card.addView(tv)
            col.addView(card)
        } else {
            for (course in data.courses) {
                col.addView(buildStudentCourseCard(course))
            }
        }

        scroll.addView(col)
        contentContainer.addView(scroll)
    }

    private fun buildStudentCourseCard(course: StudentCourseAttendanceItem): View {
        val p = ThemeHelper.palette(this)
        val card = makeCard()
        card.setOnClickListener { showCourseHistorySheet(course) }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        val codeCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val codeTv = TextView(this).apply {
            text = course.courseCode
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
        }
        val countTv = TextView(this).apply {
            text = if (course.total > 0) "${course.attended} of ${course.total} classes attended" else "No classes held yet"
            textSize = 13f
            setTextColor(p.textSecondary)
        }
        codeCol.addView(codeTv)
        codeCol.addView(countTv)

        val pct = course.percentage.toInt()
        val statusColor = when {
            course.total == 0 -> p.textSecondary
            pct < 75 -> p.red
            pct <= 80 -> p.amber
            else -> p.green
        }
        val pctTv = TextView(this).apply {
            text = if (course.total > 0) "$pct%" else "—"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(statusColor)
        }
        topRow.addView(codeCol)
        topRow.addView(pctTv)
        card.addView(topRow)

        // Progress bar with 75% marker line
        val barContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(14))
        }
        val prog = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = if (course.total > 0) pct.coerceIn(0, 100) else 0
            progressDrawable.setColorFilter(statusColor, android.graphics.PorterDuff.Mode.SRC_IN)
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(6), Gravity.CENTER_VERTICAL)
        }
        val marker75 = object : View(this) {
            private val paint = Paint().apply {
                color = p.textPrimary
                strokeWidth = dp(2).toFloat()
            }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val x = width * 0.75f
                canvas.drawLine(x, 0f, x, height.toFloat(), paint)
            }
        }
        barContainer.addView(prog)
        barContainer.addView(marker75)
        card.addView(barContainer)

        val markerCaption = TextView(this).apply {
            text = "75% target"
            textSize = 11f
            setTextColor(p.textSecondary)
            gravity = Gravity.END
            setPadding(0, dp(2), 0, 0)
        }
        card.addView(markerCaption)

        return card
    }

    private fun showCourseHistorySheet(course: StudentCourseAttendanceItem) {
        val p = ThemeHelper.palette(this)
        val sheet = Dialog(this)
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.card)
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        val h = TextView(this).apply {
            text = "${course.courseCode} history"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            setPadding(0, 0, 0, dp(10))
        }
        box.addView(h)

        if (course.history.isEmpty()) {
            val tv = TextView(this).apply {
                text = "No sessions recorded for ${course.courseCode} yet."
                textSize = 14f
                setTextColor(p.textSecondary)
            }
            box.addView(tv)
        } else {
            val fmt = SimpleDateFormat("EEE d MMM, h:mm a", Locale.getDefault())
            for (entry in course.history) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(8), 0, dp(8))
                }
                val dtTv = TextView(this).apply {
                    text = fmt.format(Date(entry.startedAtMs)) + (if (!entry.topic.isNullOrBlank()) "\n${entry.topic}" else "")
                    textSize = 14f
                    setTextColor(p.textPrimary)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val (stText, stColor) = when (entry.status) {
                    "VERIFIED", "APPROVED_OVERRIDE", "MANUAL_OVERRIDE" -> "Present" to p.green
                    "FLAGGED", "OFFLINE_FLAGGED" -> "Needs review" to p.amber
                    else -> "Absent" to p.red
                }
                val stTv = TextView(this).apply {
                    text = stText
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(stColor)
                }
                row.addView(dtTv)
                row.addView(stTv)
                box.addView(row)
            }
        }
        scroll.addView(box)
        sheet.setContentView(scroll)
        sheet.show()
    }

    private fun showCheckInDetailSheet(item: ScanEntity) {
        val p = ThemeHelper.palette(this)
        val sheet = Dialog(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.card)
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        val h = TextView(this).apply {
            text = "${extractCourseLabel(item.sessionId)} check-in"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            setPadding(0, 0, 0, dp(10))
        }
        val hash = item.receiptHash.ifEmpty { shortReceiptHash(item.signatureBase64) }
        val timeStr = SimpleDateFormat("EEE d MMM, h:mm:ss a", Locale.getDefault()).format(Date(item.scanTimestampMs))
        val body = TextView(this).apply {
            text = "Status: ${item.status}\nTime: $timeStr\nSession ID: ${item.sessionId}\nReceipt hash: $hash"
            textSize = 13f
            setTextColor(p.textSecondary)
            setTextIsSelectable(true)
        }
        box.addView(h)
        box.addView(body)
        sheet.setContentView(box)
        sheet.show()
    }

    private fun showStudentSettingsSheet() {
        val p = ThemeHelper.palette(this)
        val sheet = Dialog(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.card)
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        val h = TextView(this).apply {
            text = "AttendLock"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
        }
        val ver = TextView(this).apply {
            text = AppUpdater.versionLabel(this@StudentActivity)
            textSize = 13f
            setTextColor(p.textSecondary)
            setPadding(0, dp(4), 0, dp(16))
        }
        val themeBtn = TextView(this).apply {
            text = if (p.isDark) "Switch to light theme" else "Switch to dark theme"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            gravity = Gravity.CENTER
            background = ThemeHelper.raisedBg(this@StudentActivity, 12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply { bottomMargin = dp(10) }
            setOnClickListener {
                ThemeHelper.setDarkTheme(this@StudentActivity, !p.isDark)
                sheet.dismiss()
                buildScaffold()
            }
        }
        val updateBtn = TextView(this).apply {
            text = "Check for updates"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            gravity = Gravity.CENTER
            background = ThemeHelper.raisedBg(this@StudentActivity, 12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52))
            setOnClickListener {
                sheet.dismiss()
                AppUpdater.checkForUpdate(this@StudentActivity, manual = true)
            }
        }
        box.addView(h)
        box.addView(ver)
        box.addView(themeBtn)
        box.addView(updateBtn)
        sheet.setContentView(box)
        sheet.show()
    }

    // ========================================================================
    // BINDING, READINESS CHIPS, AND SYNC HELPERS
    // ========================================================================
    @SuppressLint("HardwareIds")
    private fun performDeviceBind(roll: String, code: String, onDone: (String?) -> Unit) {
        val androidId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: ""
        val prefs = getSharedPreferences("attendlock_student", MODE_PRIVATE)
        lifecycleScope.launch {
            try {
                val api = ApiClient.create(this@StudentActivity)
                val chal = api.getDeviceChallenge()
                val (pubKey, certChain) = CryptoEngine.generateAttestedKeyAndGetChain(chal.challengeBase64)
                val res = api.registerDevice(
                    DeviceRegisterRequest(
                        studentId = roll,
                        publicKeyBase64 = pubKey,
                        enrollmentCode = code,
                        androidId = androidId,
                        deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
                        challengeToken = chal.challengeToken,
                        attestationChain = certChain
                    )
                )
                if (res.status == "BOUND") {
                    prefs.edit()
                        .putString("student_id", roll)
                        .putString("display_name", res.displayName ?: "")
                        .putBoolean("attestation_verified", res.attestationVerified)
                        .putBoolean("is_bound", true)
                        .apply()
                    onDone(null)
                    renderCurrentTab()
                    loadMyAttendance()
                } else {
                    onDone("Bind failed: ${res.error}")
                }
            } catch (e: HttpException) {
                val errBody = e.response()?.errorBody()?.string()
                val errCode = try {
                    if (!errBody.isNullOrBlank()) JSONObject(errBody).optString("error") else ""
                } catch (_: Exception) { "" }
                val msg = when (errCode) {
                    "INVALID_OR_USED_CODE" -> "Invalid or already used enrollment code for $roll."
                    "CODE_EXPIRED" -> "Code expired (15 min limit). Ask your teacher for a fresh code."
                    "CODE_ATTEMPTS_EXCEEDED" -> "Too many wrong attempts. Ask your teacher for a new code."
                    "HARDWARE_ATTESTATION_FAILED" -> "Hardware attestation failed. Use an unrooted physical Android phone."
                    "INVALID_OR_EXPIRED_CHALLENGE" -> "Challenge timed out. Tap Bind this phone again."
                    "ROLL_ALREADY_BOUND" -> "Roll $roll is already bound to a phone. Ask your teacher to reset."
                    "DEVICE_ALREADY_USED" -> "This phone is already bound to another student."
                    else -> "Bind failed (${e.code()}): ${errCode.ifEmpty { e.message() }}"
                }
                onDone(msg)
            } catch (e: Exception) {
                onDone("Network error: ${e.message}")
            }
        }
    }

    @SuppressLint("HardwareIds")
    private suspend fun syncDeviceBindingWithServer() {
        val prefs = getSharedPreferences("attendlock_student", MODE_PRIVATE)
        val androidId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: return
        try {
            val status = ApiClient.create(this).getDeviceStatus(androidId)
            if (status.bound && !status.studentId.isNullOrBlank()) {
                prefs.edit()
                    .putString("student_id", status.studentId)
                    .putString("display_name", status.displayName ?: prefs.getString("display_name", "") ?: "")
                    .putBoolean("attestation_verified", status.attestationVerified)
                    .putBoolean("is_bound", true)
                    .apply()
                runOnUiThread { renderCurrentTab() }
            } else if (!status.bound && prefs.getBoolean("is_bound", false)) {
                prefs.edit()
                    .putBoolean("is_bound", false)
                    .putBoolean("attestation_verified", false)
                    .apply()
                runOnUiThread {
                    Toast.makeText(
                        this@StudentActivity,
                        "Your device binding was reset by your teacher. Enter a new code to re-bind.",
                        Toast.LENGTH_LONG
                    ).show()
                    renderCurrentTab()
                }
            }
        } catch (_: Exception) {}
    }

    private suspend fun reloadLocalScans() {
        val dao = AppDatabase.get(this).scanDao()
        allScans = dao.getAll()
        pendingCount = allScans.count { it.status == "QUEUED_OFFLINE" }
        val newest = allScans.firstOrNull()
        val activeWindowMs = 45L * 60L * 1000L
        latestScan = if (newest != null && (
                newest.status == "QUEUED_OFFLINE" ||
                (System.currentTimeMillis() - newest.scanTimestampMs) <= activeWindowMs
            )
        ) {
            newest
        } else {
            null
        }
        runOnUiThread {
            if (currentTab == 0) renderCurrentTab()
        }
    }




    private fun loadCachedAttendanceFromPrefs() {
        val prefs = getSharedPreferences("attendlock_student", MODE_PRIVATE)
        val raw = prefs.getString("cached_attendance_json", null) ?: return
        try {
            attendanceData = com.google.gson.Gson().fromJson(raw, StudentAttendanceResponse::class.java)
        } catch (_: Exception) {}
    }

    private suspend fun loadMyAttendance() {
        val prefs = getSharedPreferences("attendlock_student", MODE_PRIVATE)
        val rollNo = prefs.getString("student_id", "") ?: ""
        if (rollNo.isEmpty()) return
        try {
            val fresh = ApiClient.create(this).getStudentAttendance(rollNo)
            attendanceData = fresh
            prefs.edit()
                .putString("cached_attendance_json", com.google.gson.Gson().toJson(fresh))
                .putLong("cached_attendance_ts", System.currentTimeMillis())
                .apply()
            runOnUiThread {
                if (currentTab == 1) renderCurrentTab()
            }
        } catch (_: Exception) {
            if (attendanceData == null) loadCachedAttendanceFromPrefs()
        runOnUiThread {
                if (currentTab == 1) renderCurrentTab()
            }
        }
    }

    private fun updateReadinessChips() {
        if (!::chipBluetooth.isInitialized) return
        val p = ThemeHelper.palette(this)
        val btOn = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled == true
        val online = isOnline()
        val nearby = btOn && bleScanner.isTeacherNearby(20_000L)

        if (btOn) {
            chipBluetooth.text = "● Bluetooth"
            chipBluetooth.setTextColor(p.green)
        } else {
            chipBluetooth.text = "! Bluetooth off"
            chipBluetooth.setTextColor(p.red)
        }

        if (online) {
            chipInternet.text = "● Internet"
            chipInternet.setTextColor(p.green)
        } else {
            chipInternet.text = "● Offline"
            chipInternet.setTextColor(p.amber)
        }

        if (nearby) {
            chipProximity.text = "Teacher nearby ✓"
            chipProximity.setTextColor(p.green)
        } else {
            chipProximity.text = "Teacher not detected"
            chipProximity.setTextColor(p.amber)
        }
    }

    private fun makeStatusPill(initial: String, onClick: () -> Unit): TextView {
        val p = ThemeHelper.palette(this)
        return TextView(this).apply {
            text = initial
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            background = ThemeHelper.pillBg(this@StudentActivity, p.card, p.border)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(8) }
            setOnClickListener { onClick() }
        }
    }

    private fun makeCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ThemeHelper.cardBg(this@StudentActivity, 16)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
    }

    private fun extractCourseLabel(sessionId: String): String {
        val idx = sessionId.indexOf('_')
        return if (idx > 0) sessionId.substring(0, idx) else sessionId
    }

    private fun shortReceiptHash(signatureBase64: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(signatureBase64.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02X".format(it) }.take(12)
    }

    private fun vibrateOnScan() {
        val effect = VibrationEffect.createOneShot(150L, VibrationEffect.DEFAULT_AMPLITUDE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator?.vibrate(effect)
        } else {
            @Suppress("DEPRECATION")
            val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            vibrator?.vibrate(effect)
        }
    }

    private fun checkPermissionsAndStartBle() {
        val needed = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed.add(Manifest.permission.BLUETOOTH_SCAN)
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            ensureBluetoothAndStartScan()
        }
    }

    private fun fixBluetooth() {
        val btAdapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (btAdapter != null && !btAdapter.isEnabled) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                checkPermissionsAndStartBle()
                return
            }
            enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } else {
            checkPermissionsAndStartBle()
        }
    }

    private fun ensureBluetoothAndStartScan() {
        val btAdapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return
        if (!btAdapter.isEnabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED
        ) return
        bleScanner.start()
    }

    private fun isOnline(): Boolean = ApiClient.isValidatedOnline(this)
}
