package com.ultracamera.pro.sensors

import android.content.Context
import android.os.PowerManager
import com.ultracamera.imaging.Parallel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Follows the platform thermal status and scales computational work down before the system
 * throttles: fewer burst frames and fewer worker threads when hot, single-frame only when critical.
 */
class ThermalGovernor(context: Context, private val enabled: () -> Boolean) {
    private val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val cores = Runtime.getRuntime().availableProcessors()
    private val _status = MutableStateFlow(PowerManager.THERMAL_STATUS_NONE)
    val status: StateFlow<Int> = _status

    private val listener = PowerManager.OnThermalStatusChangedListener { s ->
        _status.value = s
        apply(s)
    }

    fun start() {
        _status.value = pm.currentThermalStatus
        apply(_status.value)
        pm.addThermalStatusListener(listener)
    }

    fun stop() = pm.removeThermalStatusListener(listener)

    private fun apply(s: Int) {
        if (!enabled()) { Parallel.setMaxThreads(cores); return }
        Parallel.setMaxThreads(
            when {
                s >= PowerManager.THERMAL_STATUS_CRITICAL -> maxOf(1, cores / 4)
                s >= PowerManager.THERMAL_STATUS_SEVERE -> maxOf(2, cores / 2)
                s >= PowerManager.THERMAL_STATUS_MODERATE -> maxOf(2, cores * 3 / 4)
                else -> cores
            },
        )
    }

    val isHot get() = enabled() && _status.value >= PowerManager.THERMAL_STATUS_SEVERE
    val isCritical get() = enabled() && _status.value >= PowerManager.THERMAL_STATUS_CRITICAL

    /** Scales a requested burst length to the current thermal headroom. */
    fun scaleFrames(n: Int): Int = when {
        !enabled() -> n
        isCritical -> 1
        isHot -> maxOf(2, n / 2)
        _status.value >= PowerManager.THERMAL_STATUS_MODERATE -> maxOf(2, n * 3 / 4)
        else -> n
    }
}
