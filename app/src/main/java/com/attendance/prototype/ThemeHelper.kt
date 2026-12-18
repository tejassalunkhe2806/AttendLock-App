package com.attendance.prototype

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

object ThemeHelper {

    data class Palette(
        val isDark: Boolean,
        val bg: Int,
        val card: Int,
        val raised: Int,
        val border: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val navInactive: Int,
        val accentBlue: Int,
        val green: Int,
        val amber: Int,
        val red: Int
    )

    fun isDarkTheme(context: Context): Boolean {
        return context.getSharedPreferences("attendlock_prefs", Context.MODE_PRIVATE)
            .getBoolean("dark_theme", true)
    }

    fun setDarkTheme(context: Context, dark: Boolean) {
        context.getSharedPreferences("attendlock_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean("dark_theme", dark).apply()
        AppCompatDelegate.setDefaultNightMode(
            if (dark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
    }

    fun palette(context: Context): Palette {
        val dark = isDarkTheme(context)
        return if (dark) {
            Palette(
                isDark = true,
                bg = Color.parseColor("#0B1220"),
                card = Color.parseColor("#121A2B"),
                raised = Color.parseColor("#1A2438"),
                border = Color.parseColor("#243049"),
                textPrimary = Color.parseColor("#F1F5F9"),
                textSecondary = Color.parseColor("#9AA7BD"),
                navInactive = Color.parseColor("#CBD5E1"),
                accentBlue = Color.parseColor("#3B82F6"),
                green = Color.parseColor("#22C55E"),
                amber = Color.parseColor("#F59E0B"),
                red = Color.parseColor("#EF4444")
            )
        } else {
            Palette(
                isDark = false,
                bg = Color.parseColor("#F8FAFC"),
                card = Color.parseColor("#FFFFFF"),
                raised = Color.parseColor("#EEF2F6"),
                border = Color.parseColor("#CBD5E1"),
                textPrimary = Color.parseColor("#0F172A"),
                textSecondary = Color.parseColor("#475569"),
                navInactive = Color.parseColor("#334155"),
                accentBlue = Color.parseColor("#2563EB"),
                green = Color.parseColor("#16A34A"),
                amber = Color.parseColor("#D97706"),
                red = Color.parseColor("#DC2626")
            )
        }
    }

    fun applyWindowAndInsets(activity: Activity, root: ViewGroup) {
        val p = palette(activity)
        AppCompatDelegate.setDefaultNightMode(
            if (p.isDark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
        activity.window.statusBarColor = p.bg
        activity.window.navigationBarColor = p.card
        root.setBackgroundColor(p.bg)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    fun cardBg(context: Context, radiusDp: Int = 16): GradientDrawable {
        val p = palette(context)
        return GradientDrawable().apply {
            setColor(p.card)
            setStroke(dp(context, 1), p.border)
            cornerRadius = dp(context, radiusDp).toFloat()
        }
    }

    fun tintedCardBg(context: Context, fillHex: String, strokeHex: String, radiusDp: Int = 16): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            setStroke(dp(context, 1), Color.parseColor(strokeHex))
            cornerRadius = dp(context, radiusDp).toFloat()
        }
    }

    fun raisedBg(context: Context, radiusDp: Int = 12): GradientDrawable {
        val p = palette(context)
        return GradientDrawable().apply {
            setColor(p.raised)
            cornerRadius = dp(context, radiusDp).toFloat()
        }
    }

    fun inputBg(context: Context, radiusDp: Int = 12): GradientDrawable {
        val p = palette(context)
        return GradientDrawable().apply {
            setColor(p.raised)
            setStroke(dp(context, 1), p.border)
            cornerRadius = dp(context, radiusDp).toFloat()
        }
    }

    fun primaryBtnBg(context: Context, radiusDp: Int = 12): GradientDrawable {
        val p = palette(context)
        return GradientDrawable().apply {
            setColor(p.accentBlue)
            cornerRadius = dp(context, radiusDp).toFloat()
        }
    }

    fun dangerBtnBg(context: Context, radiusDp: Int = 12): GradientDrawable {
        val p = palette(context)
        return GradientDrawable().apply {
            setColor(p.red)
            cornerRadius = dp(context, radiusDp).toFloat()
        }
    }

    fun pillBg(context: Context, fillColor: Int, borderColor: Int = Color.TRANSPARENT): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fillColor)
            if (borderColor != Color.TRANSPARENT) {
                setStroke(dp(context, 1), borderColor)
            }
            cornerRadius = dp(context, 20).toFloat()
        }
    }

    fun dp(context: Context, v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics
    ).toInt()

    fun navIcon(type: String, initialColor: Int): Drawable = object : Drawable() {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = initialColor
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = initialColor
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            strokePaint.colorFilter = colorFilter
            fillPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        override fun setAlpha(alpha: Int) {
            strokePaint.alpha = alpha
            fillPaint.alpha = alpha
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        override fun draw(canvas: Canvas) {
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            if (w <= 0f || h <= 0f) return
            strokePaint.strokeWidth = (w * 0.085f).coerceAtLeast(3f)

            when (type) {
                "calendar" -> {
                    canvas.drawRoundRect(RectF(w * 0.16f, h * 0.22f, w * 0.84f, h * 0.84f), w * 0.1f, h * 0.1f, strokePaint)
                    canvas.drawLine(w * 0.16f, h * 0.40f, w * 0.84f, h * 0.40f, strokePaint)
                    canvas.drawLine(w * 0.34f, h * 0.14f, w * 0.34f, h * 0.28f, strokePaint)
                    canvas.drawLine(w * 0.66f, h * 0.14f, w * 0.66f, h * 0.28f, strokePaint)
                }
                "qr" -> {
                    canvas.drawRect(RectF(w * 0.16f, h * 0.16f, w * 0.42f, h * 0.42f), strokePaint)
                    canvas.drawRect(RectF(w * 0.58f, h * 0.16f, w * 0.84f, h * 0.42f), strokePaint)
                    canvas.drawRect(RectF(w * 0.16f, h * 0.58f, w * 0.42f, h * 0.84f), strokePaint)
                    canvas.drawRect(RectF(w * 0.58f, h * 0.58f, w * 0.70f, h * 0.70f), fillPaint)
                    canvas.drawRect(RectF(w * 0.72f, h * 0.72f, w * 0.85f, h * 0.85f), fillPaint)
                }
                "chart" -> {
                    canvas.drawRoundRect(RectF(w * 0.18f, h * 0.52f, w * 0.32f, h * 0.84f), 4f, 4f, fillPaint)
                    canvas.drawRoundRect(RectF(w * 0.43f, h * 0.24f, w * 0.57f, h * 0.84f), 4f, 4f, fillPaint)
                    canvas.drawRoundRect(RectF(w * 0.68f, h * 0.38f, w * 0.82f, h * 0.84f), 4f, 4f, fillPaint)
                }
                "users" -> {
                    canvas.drawCircle(w * 0.38f, h * 0.34f, w * 0.13f, strokePaint)
                    canvas.drawArc(RectF(w * 0.14f, h * 0.54f, w * 0.62f, h * 0.92f), 180f, 180f, false, strokePaint)
                    canvas.drawCircle(w * 0.68f, h * 0.38f, w * 0.10f, strokePaint)
                    canvas.drawArc(RectF(w * 0.54f, h * 0.56f, w * 0.88f, h * 0.88f), 200f, 150f, false, strokePaint)
                }
            }
        }
    }
}
