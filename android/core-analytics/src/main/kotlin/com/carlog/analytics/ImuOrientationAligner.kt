package com.carlog.analytics

import com.carlog.model.ImuSample
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Projects 3D phone linear acceleration onto the vehicle's true horizontal forward & lateral axes
 * regardless of how the phone sits in a pocket, cupholder, or charger pad.
 */
object ImuOrientationAligner {
    fun alignToGrid(
        imuSamples: List<ImuSample>,
        gridT: DoubleArray,
        refSpeedKmh: DoubleArray,
        dtS: Double,
    ): Pair<DoubleArray, DoubleArray>? {
        if (imuSamples.size < 16 || gridT.size < 8) return null
        val tMin = gridT.first()
        val n = gridT.size

        // Bin IMU readings onto 250 ms grid, rejecting high-gyro phone handling spikes
        val ax = DoubleArray(n)
        val ay = DoubleArray(n)
        val az = DoubleArray(n)
        val gx = DoubleArray(n)
        val gy = DoubleArray(n)
        val gz = DoubleArray(n)
        val counts = IntArray(n)

        for (s in imuSamples) {
            if (s.gyroNormRadS > 1.8f) continue // Phone picked up / rotated in hand
            val idx = ((s.tSec - tMin) / dtS).roundToInt().coerceIn(0, n - 1)
            ax[idx] += s.linAx.toDouble()
            ay[idx] += s.linAy.toDouble()
            az[idx] += s.linAz.toDouble()
            gx[idx] += s.gravX.toDouble()
            gy[idx] += s.gravY.toDouble()
            gz[idx] += s.gravZ.toDouble()
            counts[idx]++
        }

        // Compute horizontal acceleration vectors a_horiz = a_lin - (a_lin . g_hat) * g_hat
        val hx = DoubleArray(n)
        val hy = DoubleArray(n)
        val hz = DoubleArray(n)
        val ux = DoubleArray(n)
        val uy = DoubleArray(n)
        val uz = DoubleArray(n)

        var lastUx = 0.0
        var lastUy = 0.0
        var lastUz = 1.0

        for (i in 0 until n) {
            if (counts[i] > 0) {
                val c = counts[i].toDouble()
                val lax = ax[i] / c
                val lay = ay[i] / c
                val laz = az[i] / c
                val rGx = gx[i] / c
                val rGy = gy[i] / c
                val rGz = gz[i] / c
                val gNorm = sqrt(rGx * rGx + rGy * rGy + rGz * rGz)
                if (gNorm > 4.0) {
                    lastUx = rGx / gNorm
                    lastUy = rGy / gNorm
                    lastUz = rGz / gNorm
                }
                val dot = lax * lastUx + lay * lastUy + laz * lastUz
                hx[i] = lax - dot * lastUx
                hy[i] = lay - dot * lastUy
                hz[i] = laz - dot * lastUz
            }
            ux[i] = lastUx
            uy[i] = lastUy
            uz[i] = lastUz
        }

        // Smooth speed to get reference longitudinal acceleration dv/dt
        val smoothV = SeriesMath.rollingMean(refSpeedKmh, maxOf(1, (1.0 / dtS).roundToInt()))
        var sumFx = 0.0
        var sumFy = 0.0
        var sumFz = 0.0
        var calCount = 0

        for (i in 1 until n) {
            if (counts[i] == 0) continue
            val dvMs2 = ((smoothV[i] - smoothV[i - 1]) / 3.6) / dtS
            if (dvMs2 >= 0.65) {
                sumFx += hx[i] * dvMs2
                sumFy += hy[i] * dvMs2
                sumFz += hz[i] * dvMs2
                calCount++
            } else if (dvMs2 <= -0.85) {
                // Braking points antiparallel to forward vector -> flip sign to align forward!
                sumFx -= hx[i] * (-dvMs2)
                sumFy -= hy[i] * (-dvMs2)
                sumFz -= hz[i] * (-dvMs2)
                calCount++
            }
        }

        val fNorm = sqrt(sumFx * sumFx + sumFy * sumFy + sumFz * sumFz)
        if (calCount < 4 || fNorm < 1e-3) return null

        val fx = sumFx / fNorm
        val fy = sumFy / fNorm
        val fz = sumFz / fNorm

        val aLong = DoubleArray(n)
        val aLat = DoubleArray(n)
        for (i in 0 until n) {
            // Re-project global forward vector perpendicular to per-sample gravity g_hat[i]
            val fgDot = fx * ux[i] + fy * uy[i] + fz * uz[i]
            var pfx = fx - fgDot * ux[i]
            var pfy = fy - fgDot * uy[i]
            var pfz = fz - fgDot * uz[i]
            val pfNorm = sqrt(pfx * pfx + pfy * pfy + pfz * pfz)
            if (pfNorm < 1e-4) {
                aLong[i] = 0.0
                aLat[i] = 0.0
                continue
            }
            pfx /= pfNorm
            pfy /= pfNorm
            pfz /= pfNorm
            aLong[i] = hx[i] * pfx + hy[i] * pfy + hz[i] * pfz
            // Lateral unit vector = normalize(g_hat[i] x pf_hat)
            var lx = uy[i] * pfz - uz[i] * pfy
            var ly = uz[i] * pfx - ux[i] * pfz
            var lz = ux[i] * pfy - uy[i] * pfx
            val lNorm = sqrt(lx * lx + ly * ly + lz * lz)
            if (lNorm > 1e-6) {
                lx /= lNorm
                ly /= lNorm
                lz /= lNorm
                aLat[i] = hx[i] * lx + hy[i] * ly + hz[i] * lz
            } else {
                aLat[i] = 0.0
            }
        }
        return aLong to aLat
    }
}
