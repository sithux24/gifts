package com.sithux24.handcontrol

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max

/**
 * One Euro filter: steady when the hand is still, quick when it moves.
 * Values are in screen pixels, time in seconds.
 */
class OneEuroFilter(private var minCutoff: Double, private var beta: Double) {
    private val dCutoff = 1.0
    private var xPrev = 0.0
    private var dxPrev = 0.0
    private var tPrev = -1.0

    fun setParams(minCutoff: Double, beta: Double) {
        this.minCutoff = minCutoff
        this.beta = beta
    }

    fun reset() {
        tPrev = -1.0
    }

    fun filter(x: Double, tSec: Double): Double {
        if (tPrev < 0.0) {
            tPrev = tSec
            xPrev = x
            dxPrev = 0.0
            return x
        }
        val dt = max(tSec - tPrev, 1e-3)
        tPrev = tSec
        val dx = (x - xPrev) / dt
        val aD = alpha(dt, dCutoff)
        val dxHat = aD * dx + (1.0 - aD) * dxPrev
        val cutoff = minCutoff + beta * abs(dxHat)
        val a = alpha(dt, cutoff)
        val xHat = a * x + (1.0 - a) * xPrev
        xPrev = xHat
        dxPrev = dxHat
        return xHat
    }

    private fun alpha(dt: Double, cutoff: Double): Double {
        val tau = 1.0 / (2.0 * PI * cutoff)
        return 1.0 / (1.0 + tau / dt)
    }
}
