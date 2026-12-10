package com.ultracamera.imaging

/**
 * Streaming accumulator for long-exposure simulation: frames are added one by one (globally
 * aligned to the first frame when [align] is set) and discarded, so arbitrarily long exposures use
 * constant memory. Mode AVERAGE gives silky motion (like an ND filter); LIGHTEN keeps light trails.
 */
class FrameAccumulator(private val align: Boolean, private val lighten: Boolean) {
    private var ref: LumaPyramid? = null
    private var w = 0
    private var h = 0
    private var sumY: FloatArray? = null
    private var sumU: FloatArray? = null
    private var sumV: FloatArray? = null
    private var maxFrame: YuvFrame? = null
    var count = 0
        private set
    private val aligner = Aligner()

    @Synchronized
    fun add(frame: YuvFrame) {
        if (count == 0) {
            w = frame.width; h = frame.height
            if (align) ref = LumaPyramid.build(frame.y, w, h)
            if (lighten) maxFrame = frame.copy() else {
                sumY = FloatArray(w * h) { frame.y[it].u8().toFloat() }
                sumU = FloatArray(frame.cw * frame.ch) { frame.u[it].u8().toFloat() }
                sumV = FloatArray(frame.cw * frame.ch) { frame.v[it].u8().toFloat() }
            }
            count = 1
            return
        }
        if (frame.width != w || frame.height != h) return
        val f = ref?.let { r -> Aligner.warp(frame, aligner.align(r, LumaPyramid.build(frame.y, w, h), globalOnly = true)) } ?: frame
        if (lighten) {
            val m = maxFrame!!
            Parallel.forRows(frame.ch) { cy ->
                for (cx in 0 until frame.cw) {
                    var any = false
                    for (j in 0..1) for (i in 0..1) {
                        val p = (2 * cy + j) * w + 2 * cx + i
                        if (f.y[p].u8() > m.y[p].u8()) { m.y[p] = f.y[p]; any = true }
                    }
                    if (any) { val ci = cy * frame.cw + cx; m.u[ci] = f.u[ci]; m.v[ci] = f.v[ci] }
                }
            }
        } else {
            val sy = sumY!!
            val su = sumU!!
            val sv = sumV!!
            Parallel.forChunks(w * h, 65536) { s, e -> for (i in s until e) sy[i] += f.y[i].u8() }
            Parallel.forChunks(su.size, 65536) { s, e -> for (i in s until e) { su[i] += f.u[i].u8(); sv[i] += f.v[i].u8() } }
        }
        count++
    }

    @Synchronized
    fun result(): YuvFrame {
        check(count > 0) { "No frames" }
        if (lighten) return maxFrame!!
        val out = YuvFrame(w, h)
        val inv = 1f / count
        for (i in 0 until w * h) out.y[i] = clampByte(sumY!![i] * inv)
        for (i in sumU!!.indices) { out.u[i] = clampByte(sumU!![i] * inv); out.v[i] = clampByte(sumV!![i] * inv) }
        return out
    }
}
