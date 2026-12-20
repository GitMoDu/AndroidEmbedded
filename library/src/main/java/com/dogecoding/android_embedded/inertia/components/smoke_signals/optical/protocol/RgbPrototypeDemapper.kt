package com.dogecoding.android_embedded.inertia.components.smoke_signals.optical.protocol

import kotlin.math.sqrt

/**
 * Per-region 8-state RGB color prototype calibrator and soft bit demapper for SmokeSignals Optical
 * v1 RGB profiles (`0x08..0x0E`).
 *
 * During RGB discovery (`1 0 1 0 1 1 0` + 5-cell Profile + 100 ms LOW handover), HIGH cells cycle
 * `W(7), Y(6), C(3), M(5), G(2), R(4), B(1)`, guaranteeing at least `{000, W(7), Y(6), C(3), M(5), G(2), R(4)}`
 * on every RGB profile (and all 8 states including `B(1)` on weight-3 profiles).
 *
 * Missing non-white lit prototypes (`R`, `B`, etc.) are synthesized first via exact affine
 * 3-term combinations within the observed non-white lit subspace (`m in 1..6`, e.g.
 * `B = M + G - Y` and `C + R - Y`, `R = M + G - C`), which cancels any dark-vs-lit baseline shift
 * (such as nonzero `LowBrightness` `000` vs focused lit-die core sampling on SK6812 strips) while
 * keeping empirical `W(7)` untouched for non-linear RGBW white extraction. If insufficient lit
 * states are present (e.g. a dropped discovery cell), falls back to linear superposition relative
 * to `000`.
 */
internal class RgbPrototypeDemapper {

    var regionCount: Int = 0
        private set

    var isCalibrated: Boolean = false
        private set

    // Flat arrays indexed by `region * 8 + mask` (`mask in 0..7`).
    private var protoR = FloatArray(0)
    private var protoG = FloatArray(0)
    private var protoB = FloatArray(0)

    // Scratch buffers reused per region inside `demap()` to avoid per-frame allocations.
    private val tmpD2Euc = FloatArray(8)
    private val tmpOrthoSq = FloatArray(8)

    fun reset() {
        regionCount = 0
        isCalibrated = false
    }

    /**
     * Calibrates per-region 8-color prototypes from observed RGB sums/counts per `(region, mask)`.
     * Arrays are indexed by `region * 8 + mask`. Returns `true` if all regions have valid,
     * non-degenerate R/G/B separation.
     */
    fun calibrate(
        regions: Int,
        sumR: FloatArray,
        sumG: FloatArray,
        sumB: FloatArray,
        counts: IntArray,
    ): Boolean {
        if (regions <= 0 || sumR.size < regions * 8 || counts.size < regions * 8) {
            reset()
            return false
        }
        val needed = regions * 8
        if (protoR.size < needed) {
            protoR = FloatArray(needed)
            protoG = FloatArray(needed)
            protoB = FloatArray(needed)
        }
        val obsR = FloatArray(8)
        val obsG = FloatArray(8)
        val obsB = FloatArray(8)
        val hasObs = BooleanArray(8)

        for (r in 0 until regions) {
            val base = r * 8
            var observedCount = 0
            for (m in 0 until 8) {
                val c = counts[base + m]
                if (c > 0) {
                    val inv = 1f / c.toFloat()
                    obsR[m] = (sumR[base + m] * inv).coerceIn(0f, 1f)
                    obsG[m] = (sumG[base + m] * inv).coerceIn(0f, 1f)
                    obsB[m] = (sumB[base + m] * inv).coerceIn(0f, 1f)
                    hasObs[m] = true
                    observedCount++
                } else {
                    obsR[m] = 0f
                    obsG[m] = 0f
                    obsB[m] = 0f
                    hasObs[m] = false
                }
            }

            // Need at least mask 0 (OFF) and 3 other observations to define the 3 color axes.
            if (!hasObs[0] || observedCount < 4) {
                reset()
                return false
            }

            if (observedCount < 8) {
                // 1. Prefer lit-subspace affine synthesis (`a + b - c = m` with `a,b,c in 1..6`).
                //    This uses weights summing to +1 strictly within non-white lit states, so
                //    neither nonzero `000` baseline shifts nor RGBW white extraction contaminate
                //    synthesized `R(4)` or `B(1)`.
                observedCount += synthesizeMissingFromLitAffine(obsR, obsG, obsB, hasObs)
            }

            if (observedCount < 8) {
                // 2. Fallback: linear superposition relative to `000` (e.g. if a discovery cell
                //    like `G(2)` dropped out, leaving `{0, C, M, Y, W}`).
                val basisR = estimateChannelBasis(obsR, obsG, obsB, hasObs, bitMask = 4)
                val basisG = estimateChannelBasis(obsR, obsG, obsB, hasObs, bitMask = 2)
                val basisB = estimateChannelBasis(obsR, obsG, obsB, hasObs, bitMask = 1)
                if (basisR == null || basisG == null || basisB == null) {
                    reset()
                    return false
                }
                for (m in 0 until 8) {
                    if (!hasObs[m]) {
                        var pr = obsR[0]
                        var pg = obsG[0]
                        var pb = obsB[0]
                        if ((m and 4) != 0) { pr += basisR[0]; pg += basisR[1]; pb += basisR[2] }
                        if ((m and 2) != 0) { pr += basisG[0]; pg += basisG[1]; pb += basisG[2] }
                        if ((m and 1) != 0) { pr += basisB[0]; pg += basisB[1]; pb += basisB[2] }
                        obsR[m] = pr.coerceIn(0f, 1f)
                        obsG[m] = pg.coerceIn(0f, 1f)
                        obsB[m] = pb.coerceIn(0f, 1f)
                        hasObs[m] = true
                    }
                }
            }

            // Verify non-degenerate separation across all 3 bit planes (R, G, B).
            if (!hasMinimumBitSeparation(obsR, obsG, obsB)) {
                reset()
                return false
            }

            for (m in 0 until 8) {
                protoR[base + m] = obsR[m]
                protoG[base + m] = obsG[m]
                protoB[base + m] = obsB[m]
            }
        }

        regionCount = regions
        isCalibrated = true
        return true
    }

    /**
     * Maps per-region `(regR[r], regG[r], regB[r])` into `3 * regionCount` soft stream values
     * in `[0f, 1f]` written to [outStreams] (`3*r = R`, `3*r+1 = G`, `3*r+2 = B`).
     */
    fun demap(
        regR: FloatArray,
        regG: FloatArray,
        regB: FloatArray,
        outStreams: FloatArray,
    ) {
        val regions = regionCount
        for (r in 0 until regions) {
            val base = r * 8
            val rx = regR[r]
            val gx = regG[r]
            val bx = regB[r]

            var dOnR = Float.MAX_VALUE
            var dOffR = Float.MAX_VALUE
            var dOnG = Float.MAX_VALUE
            var dOffG = Float.MAX_VALUE
            var dOnB = Float.MAX_VALUE
            var dOffB = Float.MAX_VALUE

            val p0r = protoR[base]
            val p0g = protoG[base]
            val p0b = protoB[base]
            val dxr = rx - p0r
            val dxg = gx - p0g
            val dxb = bx - p0b

            var minLitOrtho = Float.MAX_VALUE
            for (m in 0 until 8) {
                val dr = rx - protoR[base + m]
                val dg = gx - protoG[base + m]
                val db = bx - protoB[base + m]
                tmpD2Euc[m] = dr * dr + dg * dg + db * db
                if (m != 0) {
                    val vr = protoR[base + m] - p0r
                    val vg = protoG[base + m] - p0g
                    val vb = protoB[base + m] - p0b
                    val vNormSq = vr * vr + vg * vg + vb * vb
                    val orthoSq = if (vNormSq > EPS) {
                        val proj = ((dxr * vr + dxg * vg + dxb * vb) / vNormSq).coerceAtLeast(0f)
                        val pr = dxr - proj * vr
                        val pg = dxg - proj * vg
                        val pb = dxb - proj * vb
                        pr * pr + pg * pg + pb * pb
                    } else {
                        0f
                    }
                    tmpOrthoSq[m] = orthoSq
                    if (orthoSq < minLitOrtho) minLitOrtho = orthoSq
                } else {
                    tmpOrthoSq[0] = 0f
                }
            }
            if (minLitOrtho == Float.MAX_VALUE) minLitOrtho = 0f

            for (m in 0 until 8) {
                // Weight excess orthogonal chromatic error relative to the best lit-ray match so:
                // 1) Uniformly dimmed colors (e.g. 75%-bright neutral White) stay cleanly separated
                //    from lower-norm crosstalk colors (like Yellow), AND
                // 2) The best-matching lit prototype (including synthesized R/B with slight hue
                //    shift) competes symmetrically against `000` (OFF) without a 4x penalty bias,
                //    preserving an unbiased 0.50 OFF<->LIT midpoint for the PLL.
                val d2 = if (m != 0) {
                    tmpD2Euc[m] + CHROMA_ORTHO_WEIGHT * (tmpOrthoSq[m] - minLitOrtho)
                } else {
                    tmpD2Euc[0]
                }
                if ((m and 4) != 0) {
                    if (d2 < dOnR) dOnR = d2
                } else {
                    if (d2 < dOffR) dOffR = d2
                }
                if ((m and 2) != 0) {
                    if (d2 < dOnG) dOnG = d2
                } else {
                    if (d2 < dOffG) dOffG = d2
                }
                if ((m and 1) != 0) {
                    if (d2 < dOnB) dOnB = d2
                } else {
                    if (d2 < dOffB) dOffB = d2
                }
            }

            val sBase = r * 3
            outStreams[sBase] = (dOffR / (dOnR + dOffR + EPS)).coerceIn(0f, 1f)
            outStreams[sBase + 1] = (dOffG / (dOnG + dOffG + EPS)).coerceIn(0f, 1f)
            outStreams[sBase + 2] = (dOffB / (dOnB + dOffB + EPS)).coerceIn(0f, 1f)
        }
    }

    /** Returns the calibrated prototype `(R, G, B)` for diagnostics/tests. */
    fun prototypeOf(region: Int, mask: Int): Triple<Float, Float, Float> {
        val idx = region * 8 + (mask and 7)
        return Triple(protoR[idx], protoG[idx], protoB[idx])
    }

    /**
     * Synthesizes missing lit prototypes `m in 1..7` using exact 3-term affine combinations
     * `obs[a] + obs[b] - obs[c]` strictly from observed non-white lit states `a, b, c in 1..6`
     * whose 3-bit coordinates satisfy `bits(a) + bits(b) - bits(c) == bits(m)`.
     *
     * Runs up to two passes (using only states present at the start of each pass so primary
     * empirical observations are always preferred over chained estimates).
     */
    private fun synthesizeMissingFromLitAffine(
        obsR: FloatArray,
        obsG: FloatArray,
        obsB: FloatArray,
        hasObs: BooleanArray,
    ): Int {
        var addedTotal = 0
        repeat(2) {
            val snapshot = hasObs.copyOf()
            var addedThisPass = 0
            for (m in 1..7) {
                if (snapshot[m]) continue
                val mr = (m ushr 2) and 1
                val mg = (m ushr 1) and 1
                val mb = m and 1
                var sumR = 0f
                var sumG = 0f
                var sumB = 0f
                var tripleCount = 0
                for (a in 1..6) {
                    if (!snapshot[a] || a == m) continue
                    val ar = (a ushr 2) and 1
                    val ag = (a ushr 1) and 1
                    val ab = a and 1
                    for (b in (a + 1)..6) {
                        if (!snapshot[b] || b == m) continue
                        val cr = ar + ((b ushr 2) and 1) - mr
                        val cg = ag + ((b ushr 1) and 1) - mg
                        val cb = ab + (b and 1) - mb
                        if (cr !in 0..1 || cg !in 0..1 || cb !in 0..1) continue
                        val c = (cr shl 2) or (cg shl 1) or cb
                        if (c !in 1..6 || c == a || c == b || c == m || !snapshot[c]) continue
                        sumR += obsR[a] + obsR[b] - obsR[c]
                        sumG += obsG[a] + obsG[b] - obsG[c]
                        sumB += obsB[a] + obsB[b] - obsB[c]
                        tripleCount++
                    }
                }
                if (tripleCount > 0) {
                    val inv = 1f / tripleCount.toFloat()
                    obsR[m] = (sumR * inv).coerceIn(0f, 1f)
                    obsG[m] = (sumG * inv).coerceIn(0f, 1f)
                    obsB[m] = (sumB * inv).coerceIn(0f, 1f)
                    hasObs[m] = true
                    addedThisPass++
                }
            }
            addedTotal += addedThisPass
            if (addedThisPass == 0) return addedTotal
        }
        return addedTotal
    }

    private fun estimateChannelBasis(
        obsR: FloatArray,
        obsG: FloatArray,
        obsB: FloatArray,
        hasObs: BooleanArray,
        bitMask: Int,
    ): FloatArray? {
        // 1. Prefer direct pure single-channel measurement (bitMask vs 0).
        if (hasObs[bitMask] && hasObs[0]) {
            return floatArrayOf(
                obsR[bitMask] - obsR[0],
                obsG[bitMask] - obsG[0],
                obsB[bitMask] - obsB[0],
            )
        }
        // 2. Average non-white single-bit pairs `(m | bitMask, m)` so RGBW white extraction at
        //    mask 7 never contaminates linear R/G/B basis estimation.
        var sumDr = 0f
        var sumDg = 0f
        var sumDb = 0f
        var pairCount = 0
        for (m in 0 until 8) {
            if ((m and bitMask) == 0) {
                val mHi = m or bitMask
                if (mHi == 7) continue
                if (hasObs[m] && hasObs[mHi]) {
                    sumDr += obsR[mHi] - obsR[m]
                    sumDg += obsG[mHi] - obsG[m]
                    sumDb += obsB[mHi] - obsB[m]
                    pairCount++
                }
            }
        }
        if (pairCount > 0) {
            val inv = 1f / pairCount.toFloat()
            return floatArrayOf(sumDr * inv, sumDg * inv, sumDb * inv)
        }
        // 3. Exact 3x3 linear basis solve from `{Y(6), C(3), M(5)}` relative to `000`:
        //    R = (Y + M - C - O) / 2, G = (Y + C - M - O) / 2, B = (C + M - Y - O) / 2.
        if (hasObs[0] && hasObs[6] && hasObs[3] && hasObs[5]) {
            val yr = obsR[6] - obsR[0]; val yg = obsG[6] - obsG[0]; val yb = obsB[6] - obsB[0]
            val cr = obsR[3] - obsR[0]; val cg = obsG[3] - obsG[0]; val cb = obsB[3] - obsB[0]
            val mr = obsR[5] - obsR[0]; val mg = obsG[5] - obsG[0]; val mb = obsB[5] - obsB[0]
            return when (bitMask) {
                4 -> floatArrayOf((yr + mr - cr) * 0.5f, (yg + mg - cg) * 0.5f, (yb + mb - cb) * 0.5f)
                2 -> floatArrayOf((yr + cr - mr) * 0.5f, (yg + cg - mg) * 0.5f, (yb + cb - mb) * 0.5f)
                1 -> floatArrayOf((cr + mr - yr) * 0.5f, (cg + mg - yg) * 0.5f, (cb + mb - yb) * 0.5f)
                else -> null
            }
        }
        // 4. Last resort: include white (mask 7) difference pair if nothing else is observed.
        val mLo = 7 and bitMask.inv()
        if (hasObs[mLo] && hasObs[7]) {
            return floatArrayOf(
                obsR[7] - obsR[mLo],
                obsG[7] - obsG[mLo],
                obsB[7] - obsB[mLo],
            )
        }
        return null
    }

    private fun hasMinimumBitSeparation(
        obsR: FloatArray,
        obsG: FloatArray,
        obsB: FloatArray,
    ): Boolean {
        val bitMasks = intArrayOf(4, 2, 1)
        for (bitMask in bitMasks) {
            var minDistSq = Float.MAX_VALUE
            for (m in 0 until 8) {
                if ((m and bitMask) != 0) continue
                val mHi = m or bitMask
                val dr = obsR[mHi] - obsR[m]
                val dg = obsG[mHi] - obsG[m]
                val db = obsB[mHi] - obsB[m]
                val d2 = dr * dr + dg * dg + db * db
                if (d2 < minDistSq) minDistSq = d2
            }
            if (sqrt(minDistSq) < MIN_CHANNEL_SEPARATION) {
                return false
            }
        }
        return true
    }

    companion object {
        private const val EPS = 1e-6f
        private const val MIN_CHANNEL_SEPARATION = 0.05f
        private const val CHROMA_ORTHO_WEIGHT = 3.0f
    }
}
