package com.zihad.room.ui

import android.graphics.Typeface
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Token warna & tipografi dari design/Room Prototype.html, dipakai semua layar. */
internal object C {
    val bg = Color(0xFF12100E)
    val surface = Color(0xFF1C1A17)
    val line = Color(0xFF34312D)
    val ink = Color(0xFFF6F4EE)
    val muted = Color(0xFFABA69C)
    val signal = Color(0xFFF5CB2E)
    val signalInk = Color(0xFF241E12)
    val live = Color(0xFF5BD982)
    val warn = Color(0xFFF7A25A)
    val warnSurface = Color(0xFF3F3021)
    val danger = Color(0xFFE5453A)
}

internal val Condensed = FontFamily(Typeface.create("sans-serif-condensed", Typeface.BOLD))
internal val Eyebrow = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp, color = C.muted)
