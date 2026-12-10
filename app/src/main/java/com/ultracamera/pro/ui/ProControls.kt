package com.ultracamera.pro.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.ultracamera.pro.R
import com.ultracamera.pro.camera.CameraCaps
import com.ultracamera.pro.camera.CaptureSettings
import com.ultracamera.pro.camera.FocusMode
import com.ultracamera.pro.camera.LiveInfo
import com.ultracamera.pro.camera.Metering
import com.ultracamera.pro.camera.WbMode
import com.ultracamera.pro.capture.ShotExecutor
import com.ultracamera.pro.ui.views.DialView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Samsung-Pro-style manual control strip: parameter buttons (ISO, shutter, EV, focus, WB,
 * metering) showing live values, and one shared ruler dial for the selected parameter. Controls
 * the hardware can't honour are shown disabled with an explanation.
 */
class ProControls(
    private val context: Context,
    private val params: LinearLayout,
    private val dialRow: View,
    private val dial: DialView,
    private val autoBtn: TextView,
    private val getSettings: () -> CaptureSettings,
    private val apply: (CaptureSettings) -> Unit,
    private val toast: (String) -> Unit,
) {
    enum class Param { ISO, SHUTTER, EV, FOCUS, WB, METER }

    private var caps: CameraCaps? = null
    private var selected: Param? = null
    private val buttons = HashMap<Param, TextView>()
    private var isoValues: List<Int> = emptyList()
    private var shutterValues: List<Long> = emptyList()
    private var evValues: List<Float> = emptyList()
    private var focusValues: List<Float> = emptyList()
    private val kelvinValues = (2000..10000 step 100).toList()

    init {
        val labels = mapOf(
            Param.ISO to R.string.iso, Param.SHUTTER to R.string.shutter, Param.EV to R.string.ev,
            Param.FOCUS to R.string.focus, Param.WB to R.string.wb, Param.METER to R.string.metering,
        )
        params.removeAllViews()
        for (p in Param.entries) {
            val tv = TextView(context).apply {
                gravity = Gravity.CENTER
                textSize = 11f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setPadding(0, 10, 0, 10)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                tag = context.getString(labels[p]!!)
                setOnClickListener { onParamClicked(p) }
                setOnLongClickListener { onParamLongClicked(p); true }
            }
            buttons[p] = tv
            params.addView(tv)
        }
        autoBtn.setOnClickListener { toggleAuto() }
        dial.onChanged = { i -> onDial(i) }
    }

    fun setCaps(c: CameraCaps) {
        caps = c
        val iso = c.isoRange
        isoValues = if (iso != null) {
            val std = listOf(25, 32, 40, 50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000,
                2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800, 16000, 20000, 25600, 51200)
            (listOf(iso.lower) + std.filter { it > iso.lower && it < iso.upper } + listOf(iso.upper)).distinct()
        } else emptyList()
        val exp = c.exposureRange
        shutterValues = if (exp != null) {
            val denoms = listOf(16000, 12000, 8000, 6400, 5000, 4000, 3200, 2500, 2000, 1600, 1250, 1000, 800, 640, 500, 400,
                320, 250, 200, 160, 125, 100, 80, 60, 50, 40, 30, 25, 20, 15, 13, 10, 8, 6, 5, 4, 3)
            val fr = denoms.map { 1_000_000_000L / it } + listOf(400_000_000L, 500_000_000L, 600_000_000L, 800_000_000L,
                1_000_000_000L, 1_300_000_000L, 1_600_000_000L, 2_000_000_000L, 2_500_000_000L, 3_200_000_000L, 4_000_000_000L,
                5_000_000_000L, 6_000_000_000L, 8_000_000_000L, 10_000_000_000L, 15_000_000_000L, 20_000_000_000L, 30_000_000_000L)
            fr.filter { it >= exp.lower && it <= exp.upper }
        } else emptyList()
        val step = c.evStep.toFloat()
        evValues = if (step > 0f && c.evRange.upper > c.evRange.lower) (c.evRange.lower..c.evRange.upper).map { it * step }
        else (-6..6).map { it / 3f }
        focusValues = if (c.hasManualFocus) {
            val n = 60
            // Spread steps evenly in diopters (perceptually uniform for focusing).
            (0..n).map { c.minFocusDistance * it / n }
        } else emptyList()
        refresh(null)
        if (selected != null) showDial(selected!!)
    }

    private fun onParamClicked(p: Param) {
        val c = caps ?: return
        if (p == Param.METER) {
            val s = getSettings()
            val next = Metering.entries[(s.metering.ordinal + 1) % Metering.entries.size]
            apply(s.copy(metering = next))
            toast("Medição: " + meteringName(next))
            return
        }
        val unsupported = when (p) {
            Param.ISO, Param.SHUTTER -> !c.manualSensor
            Param.FOCUS -> !c.hasManualFocus
            Param.WB -> false
            else -> false
        }
        if (unsupported) {
            toast(context.getString(if (p == Param.FOCUS) R.string.not_supported else R.string.manual_not_supported))
            return
        }
        if (selected == p) { selected = null; dialRow.visibility = View.GONE } else { selected = p; showDial(p) }
        refresh(null)
    }

    private fun onParamLongClicked(p: Param) {
        val s = getSettings()
        when (p) {
            Param.WB -> {
                val modes = WbMode.entries
                val names = modes.map { wbName(it) }.toTypedArray()
                AlertDialog.Builder(context).setTitle("Balanço de branco")
                    .setItems(names) { _, i -> apply(s.copy(wbMode = modes[i])); refresh(null) }.show()
            }
            Param.FOCUS -> {
                val modes = listOf(FocusMode.CONTINUOUS, FocusMode.SINGLE, FocusMode.MACRO, FocusMode.MANUAL)
                val names = arrayOf("AF contínuo", "AF único (toque)", "AF macro", "Manual")
                AlertDialog.Builder(context).setTitle("Modo de foco")
                    .setItems(names) { _, i -> apply(s.copy(focusMode = modes[i], afLocked = false)); refresh(null) }.show()
            }
            else -> {
                // Reset to auto.
                selected = p
                toggleAuto(forceAuto = true)
            }
        }
    }

    private fun toggleAuto(forceAuto: Boolean = false) {
        val p = selected ?: return
        val s = getSettings()
        val live = lastLive
        val ns = when (p) {
            Param.ISO -> if (!s.isoAuto || forceAuto) s.copy(isoAuto = true) else s.copy(isoAuto = false, iso = caps?.clampIso(live?.iso ?: s.iso) ?: s.iso)
            Param.SHUTTER -> if (!s.shutterAuto || forceAuto) s.copy(shutterAuto = true)
                else s.copy(shutterAuto = false, exposureNs = caps?.clampExposure(live?.exposureNs ?: s.exposureNs) ?: s.exposureNs)
            Param.EV -> s.copy(ev = 0f)
            Param.FOCUS -> if (s.focusMode == FocusMode.MANUAL || forceAuto) s.copy(focusMode = FocusMode.CONTINUOUS)
                else s.copy(focusMode = FocusMode.MANUAL, focusDiopters = live?.focusDiopters ?: 0f)
            Param.WB -> if (s.wbMode != WbMode.AUTO || forceAuto) s.copy(wbMode = WbMode.AUTO)
                else s.copy(wbMode = WbMode.KELVIN, kelvin = (live?.estimatedKelvin?.takeIf { it > 0 } ?: 5500))
            Param.METER -> s
        }
        apply(ns)
        showDial(p)
        refresh(null)
    }

    private fun showDial(p: Param) {
        val s = getSettings()
        val live = lastLive
        dialRow.visibility = View.VISIBLE
        when (p) {
            Param.ISO -> {
                val cur = if (s.isoAuto) live?.iso ?: s.iso else s.iso
                dial.setValues(isoValues.map { it.toString() }, nearestIndex(isoValues.map { it.toFloat() }, cur.toFloat()), 3)
                autoBtn.isSelected = s.isoAuto
            }
            Param.SHUTTER -> {
                val cur = if (s.shutterAuto) live?.exposureNs ?: s.exposureNs else s.exposureNs
                dial.setValues(shutterValues.map { ShotExecutor.formatShutter(it) }, nearestIndexLog(shutterValues, cur), 3)
                autoBtn.isSelected = s.shutterAuto
            }
            Param.EV -> {
                dial.setValues(evValues.map { if (abs(it) < 0.01f) "0" else String.format(java.util.Locale.US, "%+.1f", it) }, nearestIndex(evValues, s.ev), 3)
                autoBtn.isSelected = s.ev == 0f
            }
            Param.FOCUS -> {
                val cur = if (s.focusMode == FocusMode.MANUAL) s.focusDiopters else live?.focusDiopters ?: 0f
                dial.setValues(focusValues.map { focusLabel(it) }, nearestIndex(focusValues, cur), 6)
                autoBtn.isSelected = s.focusMode != FocusMode.MANUAL
            }
            Param.WB -> {
                val cur = if (s.wbMode == WbMode.KELVIN) s.kelvin else live?.estimatedKelvin?.takeIf { it > 0 } ?: 5500
                dial.setValues(kelvinValues.map { "${it}K" }, nearestIndex(kelvinValues.map { it.toFloat() }, cur.toFloat()), 5)
                autoBtn.isSelected = s.wbMode == WbMode.AUTO
            }
            Param.METER -> dialRow.visibility = View.GONE
        }
    }

    private fun onDial(i: Int) {
        val s = getSettings()
        val ns = when (selected) {
            Param.ISO -> isoValues.getOrNull(i)?.let { s.copy(isoAuto = false, iso = it) }
            Param.SHUTTER -> shutterValues.getOrNull(i)?.let { s.copy(shutterAuto = false, exposureNs = it) }
            Param.EV -> evValues.getOrNull(i)?.let { s.copy(ev = it) }
            Param.FOCUS -> focusValues.getOrNull(i)?.let { s.copy(focusMode = FocusMode.MANUAL, focusDiopters = it) }
            Param.WB -> kelvinValues.getOrNull(i)?.let {
                if (caps?.supportsAwbOffManualGains == true) s.copy(wbMode = WbMode.KELVIN, kelvin = it)
                else { toast("Kelvin manual não suportado: use as predefinições (toque longo em WB)"); null }
            }
            else -> null
        } ?: return
        apply(ns)
        autoBtn.isSelected = false
        refresh(null)
    }

    private var lastLive: LiveInfo? = null

    /** Updates button captions with live values (auto) or set values (manual). */
    fun refresh(live: LiveInfo?) {
        if (live != null) lastLive = live
        val l = lastLive
        val s = getSettings()
        val c = caps
        fun set(p: Param, value: String, manual: Boolean, enabled: Boolean = true) {
            val tv = buttons[p] ?: return
            tv.text = "${tv.tag}\n$value"
            val color = when {
                !enabled -> R.color.text_secondary
                p == selected -> R.color.accent
                manual -> R.color.accent
                else -> R.color.text_primary
            }
            tv.setTextColor(ContextCompat.getColor(context, color))
            tv.alpha = if (enabled) 1f else 0.45f
            tv.paint.isUnderlineText = p == selected
        }
        set(Param.ISO, if (s.isoAuto) "A ${l?.iso ?: ""}" else s.iso.toString(), !s.isoAuto, c?.manualSensor == true)
        set(Param.SHUTTER, if (s.shutterAuto) "A ${l?.exposureNs?.takeIf { it > 0 }?.let { ShotExecutor.formatShutter(it) } ?: ""}"
            else ShotExecutor.formatShutter(s.exposureNs), !s.shutterAuto, c?.manualSensor == true)
        set(Param.EV, if (abs(s.ev) < 0.01f) "0.0" else String.format(java.util.Locale.US, "%+.1f", s.ev), abs(s.ev) > 0.01f)
        set(Param.FOCUS, when (s.focusMode) {
            FocusMode.MANUAL -> focusLabel(s.focusDiopters)
            FocusMode.MACRO -> "MACRO"
            FocusMode.SINGLE -> "AF-S"
            else -> if (s.afLocked) "AF-L" else "AF-C"
        }, s.focusMode == FocusMode.MANUAL, c?.hasAutoFocus == true || c?.hasManualFocus == true)
        set(Param.WB, when (s.wbMode) {
            WbMode.AUTO -> "A ${l?.estimatedKelvin?.takeIf { it > 0 }?.let { "${it}K" } ?: ""}"
            WbMode.KELVIN -> "${s.kelvin}K"
            else -> wbName(s.wbMode)
        }, s.wbMode != WbMode.AUTO)
        set(Param.METER, meteringName(s.metering), s.metering != Metering.MATRIX)
    }

    private fun nearestIndex(values: List<Float>, v: Float): Int =
        values.indices.minByOrNull { abs(values[it] - v) } ?: 0

    private fun nearestIndexLog(values: List<Long>, v: Long): Int =
        values.indices.minByOrNull { abs(Math.log(values[it].toDouble()) - Math.log(v.coerceAtLeast(1).toDouble())) } ?: 0

    companion object {
        fun focusLabel(d: Float): String = when {
            d <= 0.01f -> "∞"
            1f / d >= 1f -> String.format(java.util.Locale.US, "%.1fm", 1f / d)
            else -> "${(100f / d).roundToInt()}cm"
        }

        fun meteringName(m: Metering) = when (m) {
            Metering.MATRIX -> "Matriz"
            Metering.CENTER -> "Central"
            Metering.SPOT -> "Pontual"
        }

        fun wbName(m: WbMode) = when (m) {
            WbMode.AUTO -> "Auto"
            WbMode.DAYLIGHT -> "Luz do dia"
            WbMode.CLOUDY -> "Nublado"
            WbMode.SHADE -> "Sombra"
            WbMode.INCANDESCENT -> "Tungstênio"
            WbMode.FLUORESCENT -> "Fluorescente"
            WbMode.KELVIN -> "Kelvin"
        }
    }
}
