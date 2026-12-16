package com.example.docscan.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.TextView

/** Small UI styling helpers for programmatic Material-inspired dark camera HUD controls. */
internal object ScannerUiFactory {

    fun pillDrawable(bgColor: Int, radiusDp: Float, density: Float, strokeColor: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = radiusDp * density
            if (strokeColor != 0) {
                setStroke((1.2f * density).toInt(), strokeColor)
            }
        }

    fun makeActionPill(
        context: Context,
        label: String,
        density: Float,
        bgColor: Int = 0xCC161B26.toInt(),
        textColor: Int = Color.WHITE
    ): TextView {
        val minTouch = (48 * density).toInt()
        val padH = (14 * density).toInt()
        val padV = (8 * density).toInt()
        return TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(textColor)
            gravity = Gravity.CENTER
            minHeight = minTouch
            minWidth = minTouch
            background = pillDrawable(bgColor, 22f, density)
            setPadding(padH, padV, padH, padV)
            isClickable = true
            isFocusable = true
        }
    }
}
