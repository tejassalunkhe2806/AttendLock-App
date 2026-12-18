package com.attendance.prototype

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.bottomsheet.BottomSheetDialog

class MainActivity : AppCompatActivity() {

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
        renderUi()
        AppUpdater.checkForUpdate(this, manual = false)
    }

    private fun renderUi() {
        val p = ThemeHelper.palette(this)
        fun dp(v: Int) = ThemeHelper.dp(this, v)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.bg)
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }
        val settingsBtn = TextView(this).apply {
            text = "Settings"
            textSize = 13f
            setTextColor(p.textSecondary)
            background = ThemeHelper.raisedBg(this@MainActivity, 20)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { showAboutSheet() }
        }
        topBar.addView(settingsBtn)

        val centerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(16), dp(24), dp(32))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val logo = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            layoutParams = LinearLayout.LayoutParams(dp(80), dp(80)).apply {
                bottomMargin = dp(16)
            }
        }

        val title = TextView(this).apply {
            text = "AttendLock"
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(p.textPrimary)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(32)
            }
        }

        val btnStudent = TextView(this).apply {
            text = "Student mode"
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = ThemeHelper.primaryBtnBg(this@MainActivity, 12)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(52)
            ).apply {
                bottomMargin = dp(12)
            }
            setOnClickListener {
                startActivity(Intent(this@MainActivity, StudentActivity::class.java))
            }
        }

        val btnTeacher = TextView(this).apply {
            text = "Teacher mode"
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(p.textPrimary)
            gravity = Gravity.CENTER
            background = ThemeHelper.raisedBg(this@MainActivity, 12)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(52)
            )
            setOnClickListener {
                startActivity(Intent(this@MainActivity, TeacherActivity::class.java))
            }
        }

        centerBox.addView(logo)
        centerBox.addView(title)
        centerBox.addView(btnStudent)
        centerBox.addView(btnTeacher)

        root.addView(topBar)
        root.addView(centerBox)

        setContentView(root)
        ThemeHelper.applyWindowAndInsets(this, root)
    }

    private fun showAboutSheet() {
        val p = ThemeHelper.palette(this)
        fun dp(v: Int) = ThemeHelper.dp(this, v)
        val sheet = BottomSheetDialog(this)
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
            text = AppUpdater.versionLabel(this@MainActivity)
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
            background = ThemeHelper.raisedBg(this@MainActivity, 12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply {
                bottomMargin = dp(10)
            }
            setOnClickListener {
                ThemeHelper.setDarkTheme(this@MainActivity, !p.isDark)
                sheet.dismiss()
                renderUi()
            }
        }
        val updateBtn = TextView(this).apply {
            text = "Check for updates"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            gravity = Gravity.CENTER
            background = ThemeHelper.raisedBg(this@MainActivity, 12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52))
            setOnClickListener {
                sheet.dismiss()
                AppUpdater.checkForUpdate(this@MainActivity, manual = true)
            }
        }
        box.addView(h)
        box.addView(ver)
        box.addView(themeBtn)
        box.addView(updateBtn)
        sheet.setContentView(box)
        sheet.show()
    }
}