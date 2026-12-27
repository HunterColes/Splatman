package com.huntercoles.splatman.splat.gpu.optim

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.huntercoles.splatman.splat.gpu.GlesCompute
import com.huntercoles.splatman.splat.gpu.GpuSupport
import com.huntercoles.splatman.splat.gpu.Ssbo
import com.huntercoles.splatman.splat.gpu.Std430
import com.huntercoles.splatman.splat.gpu.Std430Type
import com.huntercoles.splatman.splat.model.RgbImage
import com.huntercoles.splatman.splat.train.optim.Adam
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.max
import kotlin.random.Random

/**
 * On-device parity of the optimiser kernels with the CPU (ADR 0010 tolerances): one Adam step on 100k seeded params
 * within 1e-6 relative, the L1 loss on 320x240 within 1e-5 relative (dL/dColor exact), the statistics exact.
 * Skips without GLES 3.1. QA: ./gradlew :splat-gpu:connectedDebugAndroidTest, then the `OptimParity` log lines.
 */
@RunWith(AndroidJUnit4::class)
class OptimParityTest {
    private var gl: GlesCompute? = null

    @Before
    fun setUp() {
        val support = GpuSupport.probe()
        assumeTrue("GPU unsupported: $support", support is GpuSupport.Supported)
        gl = GlesCompute.create()
    }

    @After
    fun tearDown() {
        gl?.close()
    }

    /**
     * ADR 0010's bound is one Adam step within 1e-6 relative per element, so each of the 3 steps is judged on its own:
     * the CPU's params are uploaded before the step (the moments and the step count stay on the GPU), and the GPU's
     * result is compared with the CPU's for that step only. Judging the GPU's own 3-step path instead lets a 1-ulp
     * gap from step 1 compound through steps 2 and 3 (#139: 41 ulp at |p| ~ 1e-4, 2.3e-6 on the emulator; #259: 1.0e-6
     * on a phone). That is fp32 rounding drift, not a formula difference: the shader is `Adam.step` term for term
     * (same bias corrections, eps outside the sqrt), only in fp32 where the CPU carries Double.
     */
    @Test
    fun adamStepMatchesCpuWithin1e6Relative() {
        val n = 100_000
        val rnd = Random(42)
        val cpuParams = FloatArray(n) { rnd.nextFloat() * 2f - 1f }
        val cpu = Adam(1)
        var worst = Worst.NONE
        gl!!.run {
            val params = ssbo(Std430.arrayBytes(Std430Type.FLOAT, n))
            val grads = ssbo(Std430.arrayBytes(Std430Type.FLOAT, n))
            GpuAdam(this, 1).use { adam ->
                for (step in 1..3) {
                    val g = FloatArray(n) { rnd.nextFloat() * 0.2f - 0.1f }
                    val before = cpuParams.copyOf()
                    params.upload(before)
                    cpu.step(cpuParams, g, n, LR)
                    grads.upload(g)
                    adam.step(params, grads, n, LR)
                    val out = params.downloadFloats(n)
                    val m = adam.firstMoments(n)
                    val v = adam.secondMoments(n)
                    var stepWorst = worstOf(out, cpuParams, before, step)
                    Log.i(TAG, "adam step $step: ${stepWorst.describe(m, v)} over $n params")
                    if (step == 1) {
                        // After the first step the CPU's moments are (0.1 g).toFloat() and (0.001 g^2).toFloat().
                        val cpuM = FloatArray(n) { j -> ((1 - Adam.BETA1) * g[j].toDouble()).toFloat() }
                        val cpuV = FloatArray(n) { j -> ((1 - Adam.BETA2) * g[j].toDouble() * g[j]).toFloat() }
                        val zeros = FloatArray(n)
                        val mw = worstOf(m, cpuM, zeros, step)
                        val vw = worstOf(v, cpuV, zeros, step)
                        Log.i(TAG, "adam step 1 moments: m $mw; v $vw")
                        stepWorst = maxOf(stepWorst, mw, vw)
                    }
                    worst = maxOf(worst, stepWorst)
                }
                assertEquals(3, adam.steps)
            }
        }
        Log.i(TAG, "adam worst of 3 steps: $worst")
        assertTrue("one Adam step exceeds 1e-6 relative: $worst", worst.relative <= ADAM_BOUND)
    }

    /** Hardening: the comparator reports one element of one step that is 2e-6 relative off, at its index. */
    @Test
    fun adamComparatorReportsOneElementOffBy2e6() {
        val n = 1000
        val rnd = Random(7)
        val before = FloatArray(n) { rnd.nextFloat() * 2f - 1f }
        val cpu = FloatArray(n) { j -> before[j] - 1e-3f * (if (j % 2 == 0) 1f else -1f) }
        val gpu = cpu.copyOf()
        assertEquals(0.0, worstOf(gpu, cpu, before, 2).relative, 0.0)
        val k = 617
        gpu[k] = (cpu[k].toDouble() * (1 + 2e-6)).toFloat()
        val w = worstOf(gpu, cpu, before, 2)
        assertEquals(k, w.index)
        assertEquals(2, w.step)
        assertTrue("$w", w.relative > ADAM_BOUND)
    }

    @Test
    fun l1LossMatchesCpuWithin1e5RelativeAndGradientExactly() {
        val w = 320
        val h = 240
        val size = 3 * w * h
        val rnd = Random(42)
        val rgba = ByteArray(4 * w * h).also { rnd.nextBytes(it) }
        val target = FloatArray(size) { j -> (rgba[4 * (j / 3) + j % 3].toInt() and 0xFF) / 255f }
        // Every seventh channel equals its target exactly, so the zero branch of the sign is exercised.
        val rendered = FloatArray(size) { j -> if (j % 7 == 0) target[j] else rnd.nextFloat() }
        val cpuGrad = FloatArray(size)
        val cpuLoss = cpuL1(rendered, target, cpuGrad)

        val (gpuLoss, gpuGrad) = gl!!.run {
            GpuTargets(this, listOf(RgbImage(4, 4, ByteArray(64)), RgbImage(w, h, rgba))).use { targets ->
                GpuLoss(this).use { loss ->
                    val r = floats(rendered)
                    val d = ssbo(Std430.arrayBytes(Std430Type.FLOAT, size))
                    loss.compute(r, targets[1], d)
                    val first = loss.loss()
                    loss.compute(r, targets[1], d)
                    assertEquals("the reduction is deterministic", first.toRawBits(), loss.loss().toRawBits())
                    first to d.downloadFloats(size)
                }
            }
        }
        val rel = abs(gpuLoss.toDouble() - cpuLoss) / cpuLoss
        var gradMismatches = 0
        for (j in 0 until size) if (gpuGrad[j].toRawBits() != cpuGrad[j].toRawBits()) gradMismatches++
        Log.i(TAG, "loss gpu $gpuLoss cpu $cpuLoss relative $rel; dLdColor mismatches $gradMismatches of $size")
        assertTrue("loss relative error $rel > 1e-5", rel <= 1e-5)
        assertEquals("dLdColor elements that differ", 0, gradMismatches)
    }

    @Test
    fun targetsAreUploadedPacked() {
        val rnd = Random(42)
        val images = listOf(
            RgbImage(3, 2, ByteArray(24).also { rnd.nextBytes(it) }),
            RgbImage(5, 1, ByteArray(20).also { rnd.nextBytes(it) }),
        )
        gl!!.run {
            GpuTargets(this, images).use { targets ->
                assertEquals(2, targets.size)
                for (i in images.indices) {
                    val t = targets[i]
                    assertEquals(images[i].width * images[i].height, t.pixels)
                    assertTrue(GpuTargets.pack(images[i].rgba).contentEquals(t.buffer.downloadInts(t.pixels)))
                }
            }
        }
    }

    @Test
    fun gradStatsMatchCpuExactly() {
        val n = 2000
        val rnd = Random(42)
        val sum = FloatArray(n) { rnd.nextFloat() * 10f }
        val views = IntArray(n) { rnd.nextInt(0, 50) }
        val cpuSum = sum.copyOf()
        val cpuViews = views.copyOf()
        val passes = List(2) {
            IntArray(n) { if (rnd.nextFloat() < 0.3f) 0 else rnd.nextInt(1, 40) } to FloatArray(n) { rnd.nextFloat() * 3f }
        }
        for ((radii, norms) in passes) {
            for (i in 0 until n) {
                if (radii[i] > 0) {
                    cpuSum[i] += norms[i]
                    cpuViews[i]++
                }
            }
        }
        val (gpuSum, gpuViews) = gl!!.run {
            val s = floats(sum)
            val v = ints(views)
            val radii = ssbo(Std430.arrayBytes(Std430Type.INT, n))
            val norms = ssbo(Std430.arrayBytes(Std430Type.FLOAT, n))
            GpuGradStats(this).use { stats ->
                for ((r, g) in passes) {
                    radii.upload(r)
                    norms.upload(g)
                    stats.accumulate(radii, norms, s, v, n)
                }
            }
            s.downloadFloats(n) to v.downloadInts(n)
        }
        var mismatches = 0
        for (i in 0 until n) {
            if (gpuSum[i].toRawBits() != cpuSum[i].toRawBits() || gpuViews[i] != cpuViews[i]) mismatches++
        }
        Log.i(TAG, "grad stats: $mismatches of $n splats differ")
        assertEquals(0, mismatches)
    }

    private companion object {
        const val TAG = "OptimParity"
        const val LR = 1e-3

        /** ADR 0010: one Adam step within 1e-6 relative per element. */
        const val ADAM_BOUND = 1e-6

        fun GlesCompute.floats(a: FloatArray): Ssbo =
            ssbo(Std430.arrayBytes(Std430Type.FLOAT, a.size)).also { it.upload(a) }

        fun GlesCompute.ints(a: IntArray): Ssbo =
            ssbo(Std430.arrayBytes(Std430Type.INT, a.size)).also { it.upload(a) }

        /** `CpuBackend.l1` (private there), line for line: the reference loss and its gradient. */
        fun cpuL1(rendered: FloatArray, target: FloatArray, dLdColor: FloatArray): Double {
            val size = target.size
            val scale = 1f / size
            var sum = 0.0
            for (j in 0 until size) {
                val d = rendered[j] - target[j]
                sum += abs(d)
                dLdColor[j] = when {
                    d > 0f -> scale
                    d < 0f -> -scale
                    else -> 0f
                }
            }
            return (sum / size).toFloat().toDouble()
        }

        /** The element of one step furthest from the CPU, with what the PR quotes about it. */
        data class Worst(
            val relative: Double,
            val index: Int,
            val step: Int,
            val gpu: Float,
            val cpu: Float,
            val before: Float,
        ) : Comparable<Worst> {
            /** Units in the last place between the GPU and CPU values. */
            val ulps: Long get() = ulpDistance(gpu, cpu)

            override fun compareTo(other: Worst): Int = relative.compareTo(other.relative)

            /** This element with the GPU's moments after its step. */
            fun describe(m: FloatArray, v: FloatArray): String =
                "$this m ${m.getOrNull(index)} v ${v.getOrNull(index)}"

            override fun toString(): String =
                "worst relative $relative at j $index step $step: before $before gpu $gpu cpu $cpu ($ulps ulp)"

            companion object {
                val NONE = Worst(0.0, -1, 0, 0f, 0f, 0f)
            }
        }

        /** The element of [gpu] furthest from [cpu] by [relative]. */
        fun worstOf(gpu: FloatArray, cpu: FloatArray, before: FloatArray, step: Int): Worst {
            var w = Worst.NONE
            for (j in cpu.indices) {
                val r = relative(gpu[j], cpu[j], before[j])
                if (r > w.relative) w = Worst(r, j, step, gpu[j], cpu[j], before[j])
            }
            return w
        }

        /** Ulps between two finite floats, across zero too (sign-magnitude bits mapped onto one line). */
        fun ulpDistance(a: Float, b: Float): Long {
            fun line(x: Float): Long = x.toRawBits().toLong().let { if (it < 0) Int.MIN_VALUE.toLong() - it else it }
            return abs(line(a) - line(b))
        }

        /** |gpu - cpu| over max(|cpu|, |before|): a value stepped to near zero is judged against its step's scale. */
        fun relative(gpu: Float, cpu: Float, before: Float): Double {
            val d = abs(gpu.toDouble() - cpu)
            val scale = max(abs(cpu.toDouble()), abs(before.toDouble()))
            return if (scale == 0.0) d else d / scale
        }
    }
}
