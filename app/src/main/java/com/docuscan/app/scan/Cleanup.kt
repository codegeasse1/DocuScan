package com.docuscan.app.scan

import android.graphics.Bitmap
import android.graphics.PointF
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.core.TermCriteria
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min

/**
 * OpenCV-based document cleanup filters and corner detection, ported from
 * MakeACopy (Apache 2.0) so the "Natural / Enhanced / Clean Text" presets and
 * the auto-crop behavior match exactly. Runs fully offline on-device.
 */
object Cleanup {

    const val KERNEL_FRACTION_BW = 0.08
    const val KERNEL_FRACTION_OCR = 0.03
    private const val DETECTION_MAX_EDGE = 960

    @Volatile
    private var loaded = false

    fun ensureLoaded(): Boolean {
        if (loaded) return true
        synchronized(this) {
            if (loaded) return true
            return try {
                System.loadLibrary("opencv_java4")
                runCatching { Core.setNumThreads(2) }
                loaded = true
                true
            } catch (e: Throwable) {
                false
            }
        }
    }

    /**
     * Applies a professional document-scanner cleanup preset.
     * [mode] is one of "natural", "enhanced", "cleantext", "magic", "bw", "grayscan".
     * User [brightness] (-1..1) and [contrast] (0.5..1.6) are honored consistently.
     * Returns a new bitmap, or [src] unchanged on failure.
     */
    fun apply(
        src: Bitmap,
        mode: String,
        brightness: Float = 0f,
        contrast: Float = 1f
    ): Bitmap {
        if (src.width < 8 || src.height < 8) return src
        if (!ensureLoaded()) return src
        val argb = if (src.config == Bitmap.Config.ARGB_8888) src else src.copy(Bitmap.Config.ARGB_8888, false)
        return try {
            val out = when (mode) {
                "natural" -> applyDocumentScan(argb, ScanStyle.NATURAL, brightness, contrast)
                "enhanced" -> applyDocumentScan(argb, ScanStyle.ENHANCED, brightness, contrast)
                "cleantext" -> applyDocumentScan(argb, ScanStyle.CLEAN_TEXT, brightness, contrast)
                "magic" -> applyDocumentScan(argb, ScanStyle.MAGIC_COLOR, brightness, contrast)
                "grayscan" -> applyGrayScan(argb, brightness, contrast)
                "bw" -> applySauvolaBw(argb, brightness, contrast)
                else -> null
            }
            out ?: src
        } catch (_: Throwable) {
            src
        } finally {
            if (argb !== src) runCatching { argb.recycle() }
        }
    }

    private enum class ScanStyle { NATURAL, ENHANCED, CLEAN_TEXT, MAGIC_COLOR }

    // ---------------------------------------------------------------- cleanup

    /**
     * Office-scanner grade document pipeline:
     * 1. Multi-scale morphological illumination surface estimation (removes shadows,
     *    folds, and uneven lighting without dark halos around bold text).
     * 2. Illumination normalization blended according to preset strength.
     * 3. Paper white-balance & background chroma suppression (makes paper uniform white
     *    while preserving stamps, signatures, highlighters, and embedded photos).
     * 4. Adaptive black/white tone curve LUT + detail coring (denoises flat paper while
     *    sharpening small text strokes).
     */
    private fun applyDocumentScan(
        src: Bitmap,
        style: ScanStyle,
        brightness: Float,
        contrast: Float
    ): Bitmap? {
        val rgba = Mat()
        val bgr = Mat()
        val lab = Mat()
        val channels = mutableListOf<Mat>()
        val lOrig = Mat()
        val lNorm = Mat()
        val lWork = Mat()
        val bg = Mat()
        val lCored = Mat()
        val lutMat = Mat(1, 256, CvType.CV_8UC1)
        val outRgba = Mat()

        try {
            Utils.bitmapToMat(src, rgba)
            Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
            Imgproc.cvtColor(bgr, lab, Imgproc.COLOR_BGR2Lab)
            Core.split(lab, channels)
            if (channels.size < 3) return null

            channels[0].copyTo(lOrig)

            // 1. Estimate smooth paper illumination surface via downscaled morphological closing.
            estimatePaperBackground(lOrig, bg)
            divideByBackground(lOrig, bg, lNorm)

            // 2. Blend normalized luminance with original luminance based on style.
            val normWeight = when (style) {
                ScanStyle.NATURAL -> 0.70
                ScanStyle.ENHANCED -> 0.92
                ScanStyle.CLEAN_TEXT -> 1.0
                ScanStyle.MAGIC_COLOR -> 0.88
            }
            if (normWeight >= 0.999) {
                lNorm.copyTo(lWork)
            } else {
                Core.addWeighted(lNorm, normWeight, lOrig, 1.0 - normWeight, 0.0, lWork)
            }

            // 3. Measure paper white-point & ink black-point on normalized luminance.
            val (inkPt, paperPt) = estimateToneAnchors(lWork)

            // 4. Neutralize ambient lighting tint on paper while keeping stamps/photos vivid.
            neutralizePaperChroma(
                lNorm = lWork,
                aChan = channels[1],
                bChan = channels[2],
                style = style
            )

            // 5. Detail coring: suppress flat paper grain, sharpen crisp text edges.
            val (noiseThresh, edgeBoost) = when (style) {
                ScanStyle.NATURAL -> 4.0 to 1.28
                ScanStyle.ENHANCED -> 5.0 to 1.42
                ScanStyle.CLEAN_TEXT -> 6.5 to 1.58
                ScanStyle.MAGIC_COLOR -> 4.5 to 1.45
            }
            applyDetailCoring(lWork, lCored, noiseThresh, edgeBoost)

            // 6. Build and apply smooth scanner tone curve LUT (includes user brightness/contrast).
            val lut = buildScannerLut(
                inkPt = inkPt,
                paperPt = paperPt,
                style = style,
                brightness = brightness,
                contrast = contrast
            )
            lutMat.put(0, 0, lut)
            Core.LUT(lCored, lutMat, channels[0])

            // Slight saturation boost for Magic Color so highlights/stamps/charts pop cleanly.
            if (style == ScanStyle.MAGIC_COLOR || style == ScanStyle.ENHANCED) {
                val satGain = if (style == ScanStyle.MAGIC_COLOR) 1.24 else 1.08
                scaleChroma(channels[1], satGain)
                scaleChroma(channels[2], satGain)
            }

            Core.merge(channels, lab)
            Imgproc.cvtColor(lab, bgr, Imgproc.COLOR_Lab2BGR)
            Imgproc.cvtColor(bgr, outRgba, Imgproc.COLOR_BGR2RGBA)
            return matToBitmap(outRgba)
        } finally {
            channels.forEach { it.release() }
            rgba.release(); bgr.release(); lab.release()
            lOrig.release(); lNorm.release(); lWork.release(); bg.release()
            lCored.release(); lutMat.release(); outRgba.release()
        }
    }

    /** Clean, illumination-normalized grayscale scanner output (no sepia/color cast). */
    private fun applyGrayScan(src: Bitmap, brightness: Float, contrast: Float): Bitmap? {
        val rgba = Mat()
        val gray = Mat()
        val bg = Mat()
        val norm = Mat()
        val cored = Mat()
        val finalGray = Mat()
        val lutMat = Mat(1, 256, CvType.CV_8UC1)
        val outRgba = Mat()
        try {
            Utils.bitmapToMat(src, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            estimatePaperBackground(gray, bg)
            divideByBackground(gray, bg, norm)
            val (inkPt, paperPt) = estimateToneAnchors(norm)
            applyDetailCoring(norm, cored, noiseThresh = 5.5, edgeBoost = 1.48)
            val lut = buildScannerLut(
                inkPt = inkPt,
                paperPt = paperPt,
                style = ScanStyle.CLEAN_TEXT,
                brightness = brightness,
                contrast = contrast
            )
            lutMat.put(0, 0, lut)
            Core.LUT(cored, lutMat, finalGray)
            Imgproc.cvtColor(finalGray, outRgba, Imgproc.COLOR_GRAY2RGBA)
            return matToBitmap(outRgba)
        } finally {
            rgba.release(); gray.release(); bg.release(); norm.release()
            cored.release(); finalGray.release(); lutMat.release(); outRgba.release()
        }
    }

    /**
     * Illumination-normalized Sauvola adaptive local thresholding for B&W scans.
     * Eliminates shadows and uneven lighting so text stays crisp black on pure white paper
     * even across dark shadows, folds, or faint ink.
     */
    private fun applySauvolaBw(src: Bitmap, brightness: Float, contrast: Float): Bitmap? {
        val rgba = Mat()
        val gray = Mat()
        val bg = Mat()
        val norm = Mat()
        val cored = Mat()
        val normF = Mat()
        val sqF = Mat()
        val mean = Mat()
        val meanSq = Mat()
        val varMat = Mat()
        val stdMat = Mat()
        val thresh = Mat()
        val bw = Mat()
        val outRgba = Mat()

        try {
            Utils.bitmapToMat(src, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)

            // 1. Flatten uneven lighting and shadows first.
            estimatePaperBackground(gray, bg)
            divideByBackground(gray, bg, norm)
            applyDetailCoring(norm, cored, noiseThresh = 5.0, edgeBoost = 1.45)

            // 2. Sauvola local threshold via integral/box filters:
            //    T(x,y) = m(x,y) * (1 + k * (s(x,y)/128 - 1))
            cored.convertTo(normF, CvType.CV_32F)
            Core.multiply(normF, normF, sqF)

            var win = max(15, min(cored.cols(), cored.rows()) / 24)
            if (win % 2 == 0) win++
            val kSize = Size(win.toDouble(), win.toDouble())
            Imgproc.boxFilter(normF, mean, CvType.CV_32F, kSize, Point(-1.0, -1.0), true, Core.BORDER_REPLICATE)
            Imgproc.boxFilter(sqF, meanSq, CvType.CV_32F, kSize, Point(-1.0, -1.0), true, Core.BORDER_REPLICATE)

            val mean2 = Mat()
            try {
                Core.multiply(mean, mean, mean2)
                Core.subtract(meanSq, mean2, varMat)
                Core.max(varMat, Scalar(0.0), varMat)
                Core.sqrt(varMat, stdMat)
            } finally {
                mean2.release()
            }

            // Map user brightness (-1..1) & contrast (0.5..1.6) to Sauvola sensitivity.
            // Lower k -> darker/thicker ink; higher brightness -> higher threshold -> cleaner white.
            val kVal = (0.20 - brightness * 0.14) / contrast.coerceIn(0.6f, 1.6f)
            val kSafe = kVal.coerceIn(0.04, 0.45)
            val bias = (brightness * 14.0)

            // thresh = mean * (1 + kSafe * (std/128 - 1)) + bias
            val factor = Mat()
            try {
                stdMat.convertTo(factor, CvType.CV_32F, kSafe / 128.0, 1.0 - kSafe)
                Core.multiply(mean, factor, thresh)
                if (abs(bias) > 0.01) {
                    Core.add(thresh, Scalar(bias), thresh)
                }
            } finally {
                factor.release()
            }

            // Prevent speckles in empty white regions where local std is tiny and brightness is high:
            // cap threshold at <= 218 unless local mean itself is dark.
            val cap = Mat()
            try {
                Core.min(thresh, Scalar(218.0 - brightness * 10.0), cap)
                // If local area is genuinely dark (bold fill / dark patch), allow standard threshold
                // by blending with a minimum contrast floor of 175.
                val darkMask = Mat()
                Imgproc.threshold(mean, darkMask, 145.0, 1.0, Imgproc.THRESH_BINARY_INV)
                Core.multiply(thresh, darkMask, thresh)
                val lightMask = Mat()
                val ones = Mat.ones(darkMask.size(), CvType.CV_32F)
                Core.subtract(ones, darkMask, lightMask)
                ones.release()
                Core.multiply(cap, lightMask, cap)
                Core.add(thresh, cap, thresh)
                darkMask.release()
                lightMask.release()
            } finally {
                cap.release()
            }

            Core.compare(normF, thresh, bw, Core.CMP_GT)
            Imgproc.cvtColor(bw, outRgba, Imgproc.COLOR_GRAY2RGBA)
            return matToBitmap(outRgba)
        } finally {
            rgba.release(); gray.release(); bg.release(); norm.release(); cored.release()
            normF.release(); sqF.release(); mean.release(); meanSq.release()
            varMat.release(); stdMat.release(); thresh.release(); bw.release(); outRgba.release()
        }
    }

    /**
     * Estimates the smooth paper illumination field by downscaling, applying morphological
     * closing (erasing text strokes without dragging down around dark headings), smoothing
     * with Gaussian blur, and upscaling cleanly.
     */
    private fun estimatePaperBackground(gray: Mat, dstBg: Mat) {
        val w = gray.cols()
        val h = gray.rows()
        val maxDim = max(w, h)
        val targetMax = 480.0
        val scale = if (maxDim > targetMax) targetMax / maxDim else 1.0
        val sw = max(16, (w * scale).toInt())
        val sh = max(16, (h * scale).toInt())

        val small = Mat()
        val closed = Mat()
        val blurred = Mat()
        try {
            if (scale < 1.0) {
                Imgproc.resize(gray, small, Size(sw.toDouble(), sh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            } else {
                gray.copyTo(small)
            }

            val minS = min(sw, sh)
            var kMorph = max(9, (minS * 0.045).toInt())
            if (kMorph % 2 == 0) kMorph++
            val kernel = Imgproc.getStructuringElement(
                Imgproc.MORPH_ELLIPSE,
                Size(kMorph.toDouble(), kMorph.toDouble())
            )
            try {
                Imgproc.morphologyEx(small, closed, Imgproc.MORPH_CLOSE, kernel, Point(-1.0, -1.0), 1, Core.BORDER_REPLICATE, Imgproc.morphologyDefaultBorderValue())
            } finally {
                kernel.release()
            }

            var kBlur = max(15, (minS * 0.07).toInt())
            if (kBlur % 2 == 0) kBlur++
            Imgproc.GaussianBlur(closed, blurred, Size(kBlur.toDouble(), kBlur.toDouble()), 0.0, 0.0, Core.BORDER_REPLICATE)

            if (sw != w || sh != h) {
                Imgproc.resize(blurred, dstBg, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
            } else {
                blurred.copyTo(dstBg)
            }
        } finally {
            small.release(); closed.release(); blurred.release()
        }
    }

    private fun divideByBackground(gray: Mat, bg: Mat, dst: Mat) {
        val gf = Mat()
        val bgf = Mat()
        val norm = Mat()
        try {
            gray.convertTo(gf, CvType.CV_32F)
            bg.convertTo(bgf, CvType.CV_32F)
            Core.max(bgf, Scalar(16.0), bgf)
            Core.divide(gf, bgf, norm, 248.0)
            norm.convertTo(dst, CvType.CV_8U)
        } finally {
            gf.release(); bgf.release(); norm.release()
        }
    }

    /**
     * Estimates (inkBlackPoint, paperWhitePoint) from a strided sample of normalized luminance.
     */
    private fun estimateToneAnchors(lMat: Mat): Pair<Double, Double> {
        val w = lMat.cols()
        val h = lMat.rows()
        val small = Mat()
        try {
            val scale = min(1.0, 320.0 / max(w, h))
            val sw = max(8, (w * scale).toInt())
            val sh = max(8, (h * scale).toInt())
            if (scale < 1.0) {
                Imgproc.resize(lMat, small, Size(sw.toDouble(), sh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            } else {
                lMat.copyTo(small)
            }
            val total = small.rows() * small.cols()
            val buf = ByteArray(total)
            small.get(0, 0, buf)
            val hist = IntArray(256)
            for (b in buf) hist[b.toInt() and 0xFF]++

            fun percentile(frac: Double): Int {
                val target = (total * frac).toInt().coerceIn(0, total - 1)
                var acc = 0
                for (i in 0 until 256) {
                    acc += hist[i]
                    if (acc >= target) return i
                }
                return 255
            }

            val p2 = percentile(0.015).toDouble()
            val p15 = percentile(0.15).toDouble()
            val p85 = percentile(0.85).toDouble()
            // Guard against nearly-blank pages where p2 is already light paper.
            val inkPt = if (p15 > 185.0) min(p2, 55.0) else p2.coerceIn(8.0, 115.0)
            val paperPt = p85.coerceIn(max(inkPt + 55.0, 195.0), 252.0)
            return inkPt to paperPt
        } finally {
            small.release()
        }
    }

    /**
     * Builds a smooth 256-byte tone-curve LUT:
     * - Gently deepens text ink below midtones
     * - Smoothly lifts near-white paper values to pure uniform white (255)
     * - Applies user [brightness] (-1..1) and [contrast] (0.5..1.6)
     */
    private fun buildScannerLut(
        inkPt: Double,
        paperPt: Double,
        style: ScanStyle,
        brightness: Float,
        contrast: Float
    ): ByteArray {
        val lut = ByteArray(256)
        val whiteCutoff = when (style) {
            ScanStyle.NATURAL -> 0.94
            ScanStyle.ENHANCED -> 0.90
            ScanStyle.CLEAN_TEXT -> 0.85
            ScanStyle.MAGIC_COLOR -> 0.91
        }
        val blackFloor = when (style) {
            ScanStyle.NATURAL -> 0.03
            ScanStyle.ENHANCED -> 0.05
            ScanStyle.CLEAN_TEXT -> 0.08
            ScanStyle.MAGIC_COLOR -> 0.04
        }
        val gamma = when (style) {
            ScanStyle.NATURAL -> 1.06
            ScanStyle.ENHANCED -> 1.15
            ScanStyle.CLEAN_TEXT -> 1.26
            ScanStyle.MAGIC_COLOR -> 1.14
        }

        val effectivePaper = (paperPt - brightness * 28.0).coerceIn(inkPt + 40.0, 255.0)
        val effectiveInk = (inkPt - brightness * 18.0).coerceIn(0.0, effectivePaper - 35.0)
        val span = max(1.0, effectivePaper - effectiveInk)

        for (i in 0 until 256) {
            var t = ((i - effectiveInk) / span).coerceIn(0.0, 1.0)
            if (t >= whiteCutoff) {
                t = 1.0
            } else if (t <= blackFloor) {
                t = 0.0
            } else {
                t = ((t - blackFloor) / (whiteCutoff - blackFloor)).coerceIn(0.0, 1.0)
                // Asymmetric scanner curve: darken text strokes while preserving midtone gradation.
                t = Math.pow(t, gamma)
                // Smoothstep highlight roll-off so background transitions cleanly without harsh banding.
                val s = t * t * (3.0 - 2.0 * t)
                val blend = when (style) {
                    ScanStyle.NATURAL -> 0.25
                    ScanStyle.ENHANCED -> 0.45
                    ScanStyle.CLEAN_TEXT -> 0.65
                    ScanStyle.MAGIC_COLOR -> 0.40
                }
                t = t * (1.0 - blend) + s * blend
            }

            // Apply user contrast around 0.5 and subtle brightness lift.
            var out = ((t - 0.5) * contrast.toDouble() + 0.5) * 255.0 + brightness * 20.0
            out = out.coerceIn(0.0, 255.0)
            lut[i] = out.toInt().toByte()
        }
        return lut
    }

    /**
     * Suppresses ambient color casts on paper background while keeping colorful stamps,
     * highlighters, pen ink, and embedded images intact.
     */
    private fun neutralizePaperChroma(
        lNorm: Mat,
        aChan: Mat,
        bChan: Mat,
        style: ScanStyle
    ) {
        // Sample median a/b of bright pixels (paper) to estimate ambient cast.
        val w = lNorm.cols()
        val h = lNorm.rows()
        val scale = min(1.0, 240.0 / max(w, h))
        val sw = max(8, (w * scale).toInt())
        val sh = max(8, (h * scale).toInt())
        val lSmall = Mat(); val aSmall = Mat(); val bSmall = Mat()
        var castA = 0.0
        var castB = 0.0
        try {
            Imgproc.resize(lNorm, lSmall, Size(sw.toDouble(), sh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.resize(aChan, aSmall, Size(sw.toDouble(), sh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.resize(bChan, bSmall, Size(sw.toDouble(), sh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            val n = sw * sh
            val lb = ByteArray(n); val ab = ByteArray(n); val bb = ByteArray(n)
            lSmall.get(0, 0, lb); aSmall.get(0, 0, ab); bSmall.get(0, 0, bb)
            var sumA = 0L; var sumB = 0L; var cnt = 0
            for (i in 0 until n) {
                val lv = lb[i].toInt() and 0xFF
                val av = ab[i].toInt() and 0xFF
                val bv = bb[i].toInt() and 0xFF
                // Only neutral-ish bright pixels contribute to paper cast estimation.
                if (lv >= 205 && abs(av - 128) < 28 && abs(bv - 128) < 28) {
                    sumA += (av - 128)
                    sumB += (bv - 128)
                    cnt++
                }
            }
            if (cnt >= 32) {
                castA = (sumA.toDouble() / cnt).coerceIn(-18.0, 18.0)
                castB = (sumB.toDouble() / cnt).coerceIn(-22.0, 22.0)
            }
        } finally {
            lSmall.release(); aSmall.release(); bSmall.release()
        }

        val wbStrength = when (style) {
            ScanStyle.NATURAL -> 0.72
            ScanStyle.ENHANCED -> 0.88
            ScanStyle.CLEAN_TEXT -> 0.95
            ScanStyle.MAGIC_COLOR -> 0.85
        }

        val af = Mat(); val bf = Mat(); val lf = Mat()
        val ca = Mat(); val cb = Mat(); val chromaSq = Mat()
        val whiteMask = Mat(); val lowChromaMask = Mat(); val bgWeight = Mat()
        try {
            aChan.convertTo(af, CvType.CV_32F, 1.0, -128.0 - castA * wbStrength)
            bChan.convertTo(bf, CvType.CV_32F, 1.0, -128.0 - castB * wbStrength)
            lNorm.convertTo(lf, CvType.CV_32F)

            // White paper weight: ramps 0 -> 1 between L = 205..238
            val lThresh = when (style) {
                ScanStyle.NATURAL -> 215.0
                ScanStyle.ENHANCED -> 208.0
                ScanStyle.CLEAN_TEXT -> 196.0
                ScanStyle.MAGIC_COLOR -> 210.0
            }
            Core.subtract(lf, Scalar(lThresh), whiteMask)
            Core.multiply(whiteMask, Scalar(1.0 / 32.0), whiteMask)
            Core.max(whiteMask, Scalar(0.0), whiteMask)
            Core.min(whiteMask, Scalar(1.0), whiteMask)

            // Low-chroma weight: keeps saturated highlighters/stamps even on bright paper!
            Core.multiply(af, af, ca)
            Core.multiply(bf, bf, cb)
            Core.add(ca, cb, chromaSq)
            val maxChromaSq = when (style) {
                ScanStyle.CLEAN_TEXT -> 28.0 * 28.0
                else -> 18.0 * 18.0
            }
            // lowChroma = clamp(1 - chromaSq / maxChromaSq, 0, 1)
            Core.multiply(chromaSq, Scalar(-1.0 / maxChromaSq), lowChromaMask)
            Core.add(lowChromaMask, Scalar(1.0), lowChromaMask)
            Core.max(lowChromaMask, Scalar(0.0), lowChromaMask)

            Core.multiply(whiteMask, lowChromaMask, bgWeight)
            // attenuate = 1 - bgWeight * suppressFactor
            val suppressFactor = when (style) {
                ScanStyle.NATURAL -> 0.78
                ScanStyle.ENHANCED -> 0.92
                ScanStyle.CLEAN_TEXT -> 1.0
                ScanStyle.MAGIC_COLOR -> 0.90
            }
            Core.multiply(bgWeight, Scalar(-suppressFactor), bgWeight)
            Core.add(bgWeight, Scalar(1.0), bgWeight)

            Core.multiply(af, bgWeight, af)
            Core.multiply(bf, bgWeight, bf)
            af.convertTo(aChan, CvType.CV_8U, 1.0, 128.0)
            bf.convertTo(bChan, CvType.CV_8U, 1.0, 128.0)
        } finally {
            af.release(); bf.release(); lf.release()
            ca.release(); cb.release(); chromaSq.release()
            whiteMask.release(); lowChromaMask.release(); bgWeight.release()
        }
    }

    private fun scaleChroma(chan: Mat, gain: Double) {
        val f = Mat()
        try {
            chan.convertTo(f, CvType.CV_32F, gain, 128.0 * (1.0 - gain))
            f.convertTo(chan, CvType.CV_8U)
        } finally {
            f.release()
        }
    }

    /**
     * Detail-preserving coring + unsharp mask:
     * Suppresses high-frequency sensor/paper noise below [noiseThresh] while boosting
     * real text & line strokes above [noiseThresh] by [edgeBoost].
     */
    private fun applyDetailCoring(src: Mat, dst: Mat, noiseThresh: Double, edgeBoost: Double) {
        val blur = Mat()
        val srcF = Mat()
        val blurF = Mat()
        val detail = Mat()
        val absDet = Mat()
        val edgeWeight = Mat()
        val outF = Mat()
        try {
            Imgproc.GaussianBlur(src, blur, Size(0.0, 0.0), 1.05, 1.05, Core.BORDER_REPLICATE)
            src.convertTo(srcF, CvType.CV_32F)
            blur.convertTo(blurF, CvType.CV_32F)
            Core.subtract(srcF, blurF, detail)
            Core.absdiff(srcF, blurF, absDet)

            // Smooth gain ramp from 0.2 (noise) to edgeBoost (text stroke)
            val span = max(2.0, noiseThresh)
            Core.subtract(absDet, Scalar(noiseThresh * 0.4), edgeWeight)
            Core.multiply(edgeWeight, Scalar(1.0 / span), edgeWeight)
            Core.max(edgeWeight, Scalar(0.0), edgeWeight)
            Core.min(edgeWeight, Scalar(1.0), edgeWeight)

            // gain = 0.25 + edgeWeight * (edgeBoost - 0.25)
            Core.multiply(edgeWeight, Scalar(edgeBoost - 0.25), edgeWeight)
            Core.add(edgeWeight, Scalar(0.25), edgeWeight)

            Core.multiply(detail, edgeWeight, detail)
            Core.add(blurF, detail, outF)
            outF.convertTo(dst, CvType.CV_8U)
        } finally {
            blur.release(); srcF.release(); blurF.release()
            detail.release(); absDet.release(); edgeWeight.release(); outF.release()
        }
    }

    /** Grayscale OCR-preprocessing path (illumination-normalized, crisp text). */
    fun prepareForOcr(src: Bitmap): Bitmap? {
        if (!ensureLoaded()) return null
        return applyGrayScan(src, 0f, 1f)
    }

    private fun matToBitmap(m: Mat): Bitmap? {
        return try {
            val out = Bitmap.createBitmap(m.cols(), m.rows(), Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(m, out)
            out
        } catch (_: Throwable) {
            null
        }
    }

    // ------------------------------------------------------- warp & straighten

    /**
     * High-precision OpenCV perspective warp from [quad] ([TL, TR, BR, BL] in [src] pixels)
     * into an upright [outW] x [outH] bitmap using INTER_CUBIC / INTER_AREA resampling.
     */
    fun warpPerspective(
        src: Bitmap,
        quad: List<PointF>,
        outW: Int,
        outH: Int
    ): Bitmap? {
        if (quad.size != 4 || outW < 2 || outH < 2) return null
        if (!ensureLoaded()) return null
        val argb = if (src.config == Bitmap.Config.ARGB_8888) src else src.copy(Bitmap.Config.ARGB_8888, false)
        val rgba = Mat()
        val dst = Mat()
        val srcPts = MatOfPoint2f(
            Point(quad[0].x.toDouble(), quad[0].y.toDouble()),
            Point(quad[1].x.toDouble(), quad[1].y.toDouble()),
            Point(quad[2].x.toDouble(), quad[2].y.toDouble()),
            Point(quad[3].x.toDouble(), quad[3].y.toDouble())
        )
        val dstPts = MatOfPoint2f(
            Point(0.0, 0.0),
            Point((outW - 1).toDouble(), 0.0),
            Point((outW - 1).toDouble(), (outH - 1).toDouble()),
            Point(0.0, (outH - 1).toDouble())
        )
        var transform: Mat? = null
        return try {
            Utils.bitmapToMat(argb, rgba)
            transform = Imgproc.getPerspectiveTransform(srcPts, dstPts)
            val quadAreaPx = quadArea(
                arrayOf(
                    Point(quad[0].x.toDouble(), quad[0].y.toDouble()),
                    Point(quad[1].x.toDouble(), quad[1].y.toDouble()),
                    Point(quad[2].x.toDouble(), quad[2].y.toDouble()),
                    Point(quad[3].x.toDouble(), quad[3].y.toDouble())
                )
            )
            val targetAreaPx = outW.toDouble() * outH.toDouble()
            val interp = if (targetAreaPx >= quadAreaPx * 0.65) Imgproc.INTER_CUBIC else Imgproc.INTER_LINEAR
            Imgproc.warpPerspective(
                rgba,
                dst,
                transform,
                Size(outW.toDouble(), outH.toDouble()),
                interp,
                Core.BORDER_REPLICATE,
                Scalar(255.0, 255.0, 255.0, 255.0)
            )
            matToBitmap(dst)
        } catch (_: Throwable) {
            null
        } finally {
            if (argb !== src) runCatching { argb.recycle() }
            rgba.release(); dst.release(); srcPts.release(); dstPts.release()
            transform?.release()
        }
    }

    /**
     * Automatically straightens subtle residual tilt (up to ±6°) by measuring dominant
     * near-horizontal text/line baselines. Returns [src] untouched if tilt is < 0.35°
     * or no reliable baseline consensus exists.
     */
    fun autoStraighten(src: Bitmap): Bitmap {
        if (src.width < 120 || src.height < 120 || !ensureLoaded()) return src
        val scaled = BitmapUtil.fitMax(src, 900)
        val rgbaS = Mat()
        val gray = Mat()
        val gradY = Mat()
        val absY = Mat()
        val bin = Mat()
        val lines = Mat()
        var skewDeg = 0.0
        var confident = false

        try {
            Utils.bitmapToMat(scaled, rgbaS)
            Imgproc.cvtColor(rgbaS, gray, Imgproc.COLOR_RGBA2GRAY)
            Imgproc.GaussianBlur(gray, gray, Size(3.0, 3.0), 0.0)
            // Horizontal text baselines have strong vertical gradient.
            Imgproc.Sobel(gray, gradY, CvType.CV_16S, 0, 1, 3)
            Core.convertScaleAbs(gradY, absY)
            Imgproc.threshold(absY, bin, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)

            val minLen = max(28.0, scaled.width * 0.09)
            Imgproc.HoughLinesP(bin, lines, 1.0, Math.PI / 180.0, max(24, scaled.width / 16), minLen, max(10.0, scaled.width * 0.02))

            val samples = mutableListOf<Pair<Double, Double>>() // (angleDeg, weight)
            var totalLen = 0.0
            for (i in 0 until lines.rows()) {
                val v = lines.get(i, 0) ?: continue
                var dx = v[2] - v[0]
                var dy = v[3] - v[1]
                if (dx < 0.0) { dx = -dx; dy = -dy }
                val len = Math.hypot(dx, dy)
                if (len < minLen) continue
                val deg = Math.toDegrees(atan2(dy, dx))
                if (abs(deg) <= 6.5) {
                    samples += deg to len
                    totalLen += len
                }
            }

            if (samples.size >= 4 && totalLen >= scaled.width * 0.45) {
                samples.sortBy { it.first }
                var acc = 0.0
                var medianDeg = 0.0
                for ((deg, w) in samples) {
                    acc += w
                    if (acc >= totalLen * 0.5) {
                        medianDeg = deg
                        break
                    }
                }
                var nearLen = 0.0
                for ((deg, w) in samples) {
                    if (abs(deg - medianDeg) <= 1.2) nearLen += w
                }
                if (nearLen >= totalLen * 0.55 && abs(medianDeg) in 0.35..6.0) {
                    skewDeg = medianDeg
                    confident = true
                }
            }
        } catch (_: Throwable) {
            confident = false
        } finally {
            if (scaled !== src) runCatching { scaled.recycle() }
            rgbaS.release(); gray.release(); gradY.release(); absY.release(); bin.release(); lines.release()
        }

        if (!confident) return src

        val argb = if (src.config == Bitmap.Config.ARGB_8888) src else src.copy(Bitmap.Config.ARGB_8888, false)
        val rgba = Mat()
        val dst = Mat()
        var rotMat: Mat? = null
        return try {
            Utils.bitmapToMat(argb, rgba)
            rotMat = Imgproc.getRotationMatrix2D(Point(src.width * 0.5, src.height * 0.5), skewDeg, 1.0)
            Imgproc.warpAffine(
                rgba,
                dst,
                rotMat,
                rgba.size(),
                Imgproc.INTER_CUBIC,
                Core.BORDER_REPLICATE,
                Scalar(255.0, 255.0, 255.0, 255.0)
            )
            matToBitmap(dst) ?: src
        } catch (_: Throwable) {
            src
        } finally {
            if (argb !== src) runCatching { argb.recycle() }
            rgba.release(); dst.release(); rotMat?.release()
        }
    }

    // ------------------------------------------------------- corner detection

    /**
     * Fast corner detection for live camera preview overlay (downscaled to 480px,
     * skips expensive sub-pixel passes while staying reliable).
     */
    fun detectCornersFast(src: Bitmap): List<PointF>? {
        if (!ensureLoaded()) return null
        val w0 = src.width
        val h0 = src.height
        val scaled = BitmapUtil.fitMax(src, 480)
        val pts = detectCornersDetailed(scaled, refineEdges = false) ?: run {
            if (scaled !== src) scaled.recycle()
            return null
        }
        val sx = w0.toFloat() / scaled.width
        val sy = h0.toFloat() / scaled.height
        if (scaled !== src) scaled.recycle()
        return pts.map { PointF(it.x * sx, it.y * sy) }
    }

    /**
     * Detects the four document corners using multi-channel (Lab + text-suppressed gray)
     * edge detection, contour + Hough line quad scoring, and sub-pixel edge-line
     * intersection refinement. Returns [TL, TR, BR, BL] in [src] coordinates, or null.
     */
    fun detectCorners(src: Bitmap): List<PointF>? {
        if (!ensureLoaded()) return null
        val w0 = src.width
        val h0 = src.height
        val scaled = BitmapUtil.fitMax(src, DETECTION_MAX_EDGE)
        val pts = detectCornersDetailed(scaled, refineEdges = true) ?: run {
            if (scaled !== src) scaled.recycle()
            return null
        }
        val sx = w0.toFloat() / scaled.width
        val sy = h0.toFloat() / scaled.height
        if (scaled !== src) scaled.recycle()
        return pts.map { PointF(it.x * sx, it.y * sy) }
    }

    private fun detectCornersDetailed(bitmap: Bitmap, refineEdges: Boolean): List<PointF>? {
        val rgba = Mat()
        val bgr = Mat()
        val lab = Mat()
        val labChannels = mutableListOf<Mat>()
        val gray = Mat()
        val textSuppressed = Mat()
        val normalized = Mat()
        val gradMag = Mat()
        val edges = Mat()
        val edgesSuppressed = Mat()
        val edgesAlt = Mat()
        val colorEdges = Mat()
        val threshold = Mat()
        val thresholdInv = Mat()
        val closed = Mat()
        val binaryEdges = Mat()
        val binaryEdgesInv = Mat()
        val gradBin = Mat()
        val paperEdges = Mat()

        try {
            Utils.bitmapToMat(bitmap, rgba)
            val imgW = rgba.width()
            val imgH = rgba.height()
            Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
            Imgproc.cvtColor(bgr, lab, Imgproc.COLOR_BGR2Lab)
            Core.split(lab, labChannels)

            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            Imgproc.GaussianBlur(gray, gray, Size(5.0, 5.0), 0.0)
            Core.normalize(gray, normalized, 0.0, 255.0, Core.NORM_MINMAX)

            // Suppress interior dark text strokes via morphological closing so page contours
            // stay unbroken even when text or tables sit close to the margins.
            val textK = max(9, min(imgW, imgH) / 52).let { if (it % 2 == 0) it + 1 else it }
            val textKernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(textK.toDouble(), textK.toDouble()))
            Imgproc.morphologyEx(normalized, textSuppressed, Imgproc.MORPH_CLOSE, textKernel, Point(-1.0, -1.0), 1, Core.BORDER_REPLICATE, Imgproc.morphologyDefaultBorderValue())
            textKernel.release()
            Imgproc.GaussianBlur(textSuppressed, textSuppressed, Size(5.0, 5.0), 0.0)

            // Multi-channel Lab gradient magnitude (detects white paper on beige/colored desks).
            computeMultiChannelGradMag(labChannels, gradMag)

            val meanValue = Core.mean(gray).`val`[0]
            Imgproc.Canny(gray, edges, max(8.0, 0.45 * meanValue), min(255.0, max(38.0, 1.35 * meanValue)))
            edgesAdaptive(textSuppressed, edgesSuppressed)
            Core.bitwise_or(edges, edgesSuppressed, edgesAlt)

            // Color/gradient edges from Lab channels
            val gradMean = Core.mean(gradMag).`val`[0]
            Imgproc.Canny(gradMag, colorEdges, max(10.0, gradMean * 0.8), min(255.0, max(45.0, gradMean * 2.3)))

            Imgproc.threshold(textSuppressed, threshold, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)
            Imgproc.threshold(textSuppressed, thresholdInv, 0.0, 255.0, Imgproc.THRESH_BINARY_INV + Imgproc.THRESH_OTSU)

            val k = max(5, min(imgW, imgH) / 55).let { if (it % 2 == 0) it + 1 else it }
            val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(k.toDouble(), k.toDouble()))
            Imgproc.morphologyEx(edgesAlt, closed, Imgproc.MORPH_CLOSE, kernel)
            Imgproc.morphologyEx(threshold, threshold, Imgproc.MORPH_CLOSE, kernel)
            Imgproc.morphologyEx(thresholdInv, thresholdInv, Imgproc.MORPH_CLOSE, kernel)
            kernel.release()

            // Zero outer 1px border so pages touching the image frame still produce closed contours.
            zeroBorder(threshold)
            zeroBorder(thresholdInv)
            Imgproc.Canny(threshold, binaryEdges, 30.0, 120.0)
            Imgproc.Canny(thresholdInv, binaryEdgesInv, 30.0, 120.0)

            // Gradient-magnitude Otsu map catches low-contrast boundaries where intensity Canny drops.
            Imgproc.threshold(gradMag, gradBin, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)
            val gk = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
            Imgproc.morphologyEx(gradBin, gradBin, Imgproc.MORPH_CLOSE, gk)
            gk.release()
            zeroBorder(gradBin)

            val hasPaperMask = buildPaperMaskEdges(labChannels, paperEdges, imgW, imgH)

            val maps = buildList {
                if (hasPaperMask) add(paperEdges)
                add(edgesSuppressed)
                add(edgesAlt)
                add(closed)
                add(colorEdges)
                add(gradBin)
                add(binaryEdges)
                add(binaryEdgesInv)
            }

            data class QuadCandidate(
                val quad: Array<Point>,
                val baseScore: Double,
                val mapIndex: Int
            )

            val imgArea = imgW * imgH.toDouble()
            val candidates = mutableListOf<QuadCandidate>()

            fun evaluatePolygon(pts: Array<Point>, mapIndex: Int, edgeMap: Mat) {
                val convexMat = MatOfPoint(*pts)
                val convex = Imgproc.isContourConvex(convexMat)
                convexMat.release()
                if (!convex) return

                val quad = sortPointsRobust(pts)
                if (!quadIsUsable(quad, imgW, imgH)) return

                val areaRatio = quadArea(quad) / imgArea
                if (areaRatio < 0.04 || areaRatio > 0.992) return

                val rectangularity = rectangularityScore(quad)
                val edgeSupport = quadEdgeSupport(quad, edgeMap)
                val gradSupport = quadEdgeSupport(quad, colorEdges)
                val combinedSupport = max(edgeSupport, gradSupport * 0.95)
                val parallelism = quadParallelismScore(quad)
                val perspectiveConsistency = perspectiveConsistencyScore(quad)
                val frameContact = edgeContactScore(quad, imgW, imgH)

                if (combinedSupport < 0.22 || parallelism < 0.35) return

                val baseScore =
                    areaRatio.coerceIn(0.0, 1.0) * 0.30 +
                    rectangularity * 0.18 +
                    combinedSupport * 0.28 +
                    parallelism * 0.10 +
                    perspectiveConsistency * 0.10 +
                    frameContact * 0.02 +
                    quadCenterScore(quad, imgW, imgH) * 0.02

                candidates += QuadCandidate(quad, baseScore, mapIndex)
            }

            for ((mapIndex, edgeMap) in maps.withIndex()) {
                val contours = mutableListOf<MatOfPoint>()
                val hierarchy = Mat()
                try {
                    // Use RETR_LIST (not RETR_EXTERNAL) so a desk/shadow contour touching the
                    // frame border never hides the inner document page contour!
                    Imgproc.findContours(edgeMap, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)

                    val sortedContours = contours
                        .map { it to Imgproc.contourArea(it) }
                        .filter { (_, area) -> area >= imgArea * 0.04 && area <= imgArea * 0.992 }
                        .sortedByDescending { it.second }
                        .take(18)

                    for ((contour, _) in sortedContours) {
                        val contourPts = contour.toArray()
                        val curve = MatOfPoint2f(*contourPts)
                        val hullIdx = MatOfInt()
                        try {
                            val perimeter = Imgproc.arcLength(curve, true)
                            for (epsilon in doubleArrayOf(0.008, 0.015, 0.024, 0.036)) {
                                val approx = MatOfPoint2f()
                                try {
                                    Imgproc.approxPolyDP(curve, approx, perimeter * epsilon, true)
                                    if (approx.total() == 4L) {
                                        evaluatePolygon(approx.toArray(), mapIndex, edgeMap)
                                    }
                                } finally {
                                    approx.release()
                                }
                            }

                            // Also approximate the convex hull so fingers, shadows, or small
                            // edge dents on a page edge still produce a crisp 4-corner quad!
                            Imgproc.convexHull(contour, hullIdx)
                            val idxArr = hullIdx.toArray()
                            if (idxArr.size >= 4) {
                                val hullPts = Array(idxArr.size) { kIdx -> contourPts[idxArr[kIdx]] }
                                val hullCurve = MatOfPoint2f(*hullPts)
                                try {
                                    val hullPerim = Imgproc.arcLength(hullCurve, true)
                                    for (epsilon in doubleArrayOf(0.012, 0.022, 0.035)) {
                                        val approx = MatOfPoint2f()
                                        try {
                                            Imgproc.approxPolyDP(hullCurve, approx, hullPerim * epsilon, true)
                                            if (approx.total() == 4L) {
                                                evaluatePolygon(approx.toArray(), mapIndex, edgeMap)
                                            }
                                        } finally {
                                            approx.release()
                                        }
                                    }
                                } finally {
                                    hullCurve.release()
                                }
                            }
                        } finally {
                            curve.release()
                            hullIdx.release()
                        }
                    }
                } finally {
                    contours.forEach { it.release() }
                    hierarchy.release()
                }
            }

            // Also run collinear-merged Hough line quad detection as a first-class candidate
            // so partially occluded/shadowed corners or near-frame pages still compete cleanly.
            val houghMaps = buildList {
                if (hasPaperMask) add(paperEdges)
                add(edgesSuppressed)
                add(colorEdges)
                add(edgesAlt)
            }
            for ((idx, map) in houghMaps.withIndex()) {
                val hq = detectQuadFromHoughLines(map, imgW, imgH, gradMag)
                if (hq != null) {
                    val areaNorm = (quadArea(hq) / imgArea).coerceIn(0.0, 1.0)
                    val score = areaNorm * 0.30 +
                        rectangularityScore(hq) * 0.18 +
                        max(quadEdgeSupport(hq, map), quadEdgeSupport(hq, colorEdges)) * 0.28 +
                        quadParallelismScore(hq) * 0.10 +
                        perspectiveConsistencyScore(hq) * 0.10 +
                        0.04
                    candidates += QuadCandidate(hq, score, maps.size + idx)
                }
            }

            var bestScore = -1.0
            var bestQuad: Array<Point>? = null

            for (candidate in candidates) {
                val agreeingMaps = mutableSetOf<Int>()
                for (other in candidates) {
                    if (quadDistance(candidate.quad, other.quad, imgW, imgH) <= 0.075) {
                        agreeingMaps += other.mapIndex
                    }
                }
                val mapConsensus = (agreeingMaps.size.toDouble() / maps.size.coerceAtLeast(1)).coerceIn(0.0, 1.0)
                val score = candidate.baseScore + mapConsensus * 0.18

                if (score > bestScore) {
                    bestScore = score
                    bestQuad = candidate.quad
                }
            }

            var finalQuad = if (bestQuad != null && bestScore >= 0.40) bestQuad else null
            if (finalQuad == null) {
                for (map in listOf(edgesAlt, closed, colorEdges, edges, binaryEdges, binaryEdgesInv)) {
                    val q = detectQuadFromHoughLines(map, imgW, imgH, gradMag)
                    if (q != null) {
                        finalQuad = q
                        break
                    }
                }
            }
            if (finalQuad == null) return null

            if (refineEdges) {
                finalQuad = refineQuadByEdgeLines(finalQuad, gradMag, edgesAlt, imgW, imgH)
            }
            return finalQuad.map { PointF(it.x.toFloat(), it.y.toFloat()) }
        } finally {
            labChannels.forEach { it.release() }
            rgba.release(); bgr.release(); lab.release()
            gray.release(); textSuppressed.release(); normalized.release(); gradMag.release()
            edges.release(); edgesSuppressed.release(); edgesAlt.release(); colorEdges.release()
            threshold.release(); thresholdInv.release(); closed.release()
            binaryEdges.release(); binaryEdgesInv.release(); gradBin.release(); paperEdges.release()
        }
    }

    private fun zeroBorder(mat: Mat) {
        if (mat.cols() < 4 || mat.rows() < 4) return
        Imgproc.rectangle(
            mat,
            Point(0.0, 0.0),
            Point((mat.cols() - 1).toDouble(), (mat.rows() - 1).toDouble()),
            Scalar(0.0),
            2
        )
    }

    /**
     * Foreground-paper vs background segmentation in Lab space.
     * Isolates a document sheet cleanly even on textured wood, marble, or patterned desks.
     */
    private fun buildPaperMaskEdges(labChannels: List<Mat>, outEdges: Mat, imgW: Int, imgH: Int): Boolean {
        if (labChannels.size < 3 || imgW < 32 || imgH < 32) return false
        val n = imgW * imgH
        val lb = ByteArray(n)
        val ab = ByteArray(n)
        val bb = ByteArray(n)
        labChannels[0].get(0, 0, lb)
        labChannels[1].get(0, 0, ab)
        labChannels[2].get(0, 0, bb)

        // Sample outer 6% ring as background reference and bright 75th-percentile center as paper reference.
        var bgL = 0.0; var bgA = 0.0; var bgB = 0.0; var bgCnt = 0
        val borderX = max(2, (imgW * 0.06).toInt())
        val borderY = max(2, (imgH * 0.06).toInt())
        for (y in 0 until imgH step 3) {
            val row = y * imgW
            for (x in 0 until imgW step 3) {
                if (x < borderX || x >= imgW - borderX || y < borderY || y >= imgH - borderY) {
                    val idx = row + x
                    bgL += (lb[idx].toInt() and 0xFF)
                    bgA += (ab[idx].toInt() and 0xFF)
                    bgB += (bb[idx].toInt() and 0xFF)
                    bgCnt++
                }
            }
        }
        if (bgCnt < 16) return false
        bgL /= bgCnt; bgA /= bgCnt; bgB /= bgCnt

        // Collect center samples and pick top 45% brightest (representing paper rather than black text).
        val cSamples = ArrayList<Triple<Int, Int, Int>>(512)
        val x0 = (imgW * 0.30).toInt(); val x1 = (imgW * 0.70).toInt()
        val y0 = (imgH * 0.30).toInt(); val y1 = (imgH * 0.70).toInt()
        for (y in y0 until y1 step 4) {
            val row = y * imgW
            for (x in x0 until x1 step 4) {
                val idx = row + x
                cSamples.add(Triple(lb[idx].toInt() and 0xFF, ab[idx].toInt() and 0xFF, bb[idx].toInt() and 0xFF))
            }
        }
        if (cSamples.size < 16) return false
        cSamples.sortBy { it.first }
        val startBright = (cSamples.size * 0.55).toInt()
        var pL = 0.0; var pA = 0.0; var pB = 0.0
        val pCnt = cSamples.size - startBright
        for (i in startBright until cSamples.size) {
            pL += cSamples[i].first
            pA += cSamples[i].second
            pB += cSamples[i].third
        }
        pL /= pCnt; pA /= pCnt; pB /= pCnt

        val sep = Math.hypot(pL - bgL, Math.hypot(pA - bgA, pB - bgB))
        if (sep < 14.0) return false

        val scoreBytes = ByteArray(n)
        for (i in 0 until n) {
            val l = (lb[i].toInt() and 0xFF).toDouble()
            val a = (ab[i].toInt() and 0xFF).toDouble()
            val b = (bb[i].toInt() and 0xFF).toDouble()
            val dPaper = (l - pL) * (l - pL) + 1.5 * ((a - pA) * (a - pA) + (b - pB) * (b - pB))
            val dBg = (l - bgL) * (l - bgL) + 1.5 * ((a - bgA) * (a - bgA) + (b - bgB) * (b - bgB))
            val v = (128.0 + (Math.sqrt(dBg) - Math.sqrt(dPaper)) * 2.2).coerceIn(0.0, 255.0)
            scoreBytes[i] = v.toInt().toByte()
        }

        val mask = Mat(imgH, imgW, CvType.CV_8UC1)
        try {
            mask.put(0, 0, scoreBytes)
            Imgproc.threshold(mask, mask, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)
            val kClose = max(9, min(imgW, imgH) / 40).let { if (it % 2 == 0) it + 1 else it }
            val kc = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(kClose.toDouble(), kClose.toDouble()))
            Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, kc)
            kc.release()
            val kOpen = max(5, min(imgW, imgH) / 80).let { if (it % 2 == 0) it + 1 else it }
            val ko = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(kOpen.toDouble(), kOpen.toDouble()))
            Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_OPEN, ko)
            ko.release()
            zeroBorder(mask)
            Imgproc.Canny(mask, outEdges, 30.0, 120.0)
            return true
        } finally {
            mask.release()
        }
    }

    /**
     * Combines gradient magnitudes from Lab (L, a, b) channels so white paper against
     * low-luminance-contrast colored desks (wood, tan, fabric) yields crisp boundaries.
     */
    private fun computeMultiChannelGradMag(labChannels: List<Mat>, dstMag: Mat) {
        if (labChannels.isEmpty()) return
        val gx = Mat(); val gy = Mat(); val ax = Mat(); val ay = Mat(); val mag = Mat()
        try {
            dstMag.create(labChannels[0].size(), CvType.CV_8UC1)
            dstMag.setTo(Scalar(0.0))
            for ((idx, ch) in labChannels.take(3).withIndex()) {
                val blurred = Mat()
                Imgproc.GaussianBlur(ch, blurred, Size(3.0, 3.0), 0.0)
                Imgproc.Sobel(blurred, gx, CvType.CV_16S, 1, 0, 3)
                Imgproc.Sobel(blurred, gy, CvType.CV_16S, 0, 1, 3)
                blurred.release()
                Core.convertScaleAbs(gx, ax)
                Core.convertScaleAbs(gy, ay)
                Core.addWeighted(ax, 0.5, ay, 0.5, 0.0, mag)
                // Boost chroma channels slightly because a/b range is tighter than L.
                if (idx > 0) Core.multiply(mag, Scalar(1.6), mag)
                Core.max(dstMag, mag, dstMag)
            }
        } finally {
            gx.release(); gy.release(); ax.release(); ay.release(); mag.release()
        }
    }

    /**
     * Refines a coarse 4-corner quad by fitting straight lines (Huber M-estimator) to
     * strongest gradient peaks along each of the 4 sides and intersecting them.
     * Eliminates clipped-corner / trapezoidal skew from approxPolyDP!
     */
    private fun refineQuadByEdgeLines(
        coarse: Array<Point>,
        gradMag: Mat,
        edgeMap: Mat,
        imgW: Int,
        imgH: Int
    ): Array<Point> {
        val minDim = min(imgW, imgH).toDouble()
        val band = max(8, (minDim * 0.045).toInt())
        val fittedLines = arrayOfNulls<DoubleArray>(4)

        val totalPx = imgW * imgH
        val gradBuf = ByteArray(totalPx)
        val edgeBuf = ByteArray(totalPx)
        gradMag.get(0, 0, gradBuf)
        edgeMap.get(0, 0, edgeBuf)

        for (edgeIdx in 0..3) {
            val a = coarse[edgeIdx]
            val b = coarse[(edgeIdx + 1) % 4]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len = Math.hypot(dx, dy)
            if (len < 20.0) continue

            val ux = dx / len
            val uy = dy / len
            val nx = -uy
            val ny = ux

            val samples = max(28, min(72, (len / 7.0).toInt()))
            val pts = mutableListOf<Point>()

            for (s in 0 until samples) {
                // Skip outer 8% near corners to avoid rounded corner / finger pull.
                val t = 0.08 + 0.84 * (s.toDouble() / max(1, samples - 1))
                val sx = a.x + dx * t
                val sy = a.y + dy * t

                var bestVal = 0.0
                var bestPt: Point? = null
                for (d in -band..band) {
                    val px = (sx + nx * d).toInt()
                    val py = (sy + ny * d).toInt()
                    if (px !in 0 until imgW || py !in 0 until imgH) continue
                    val idx = py * imgW + px
                    val g = (gradBuf[idx].toInt() and 0xFF).toDouble()
                    val e = (edgeBuf[idx].toInt() and 0xFF).toDouble()
                    val score = g + (if (e > 0.0) 40.0 else 0.0) - abs(d) * 0.9
                    if (score > bestVal && (g >= 12.0 || e > 0.0)) {
                        bestVal = score
                        bestPt = Point(px.toDouble(), py.toDouble())
                    }
                }
                if (bestPt != null) pts += bestPt
            }

            if (pts.size >= 10) {
                val ptsMat = MatOfPoint2f(*pts.toTypedArray())
                val lineMat = Mat()
                try {
                    Imgproc.fitLine(ptsMat, lineMat, Imgproc.DIST_HUBER, 0.0, 0.01, 0.01)
                    val v = FloatArray(4)
                    lineMat.get(0, 0, v)
                    val vx = v[0].toDouble()
                    val vy = v[1].toDouble()
                    val x0 = v[2].toDouble()
                    val y0 = v[3].toDouble()
                    val dot = abs(vx * ux + vy * uy).coerceIn(0.0, 1.0)
                    val devDeg = Math.toDegrees(Math.acos(dot))
                    if (devDeg <= 12.0) {
                        fittedLines[edgeIdx] = doubleArrayOf(x0 - vx * 2000.0, y0 - vy * 2000.0, x0 + vx * 2000.0, y0 + vy * 2000.0)
                    }
                } finally {
                    ptsMat.release()
                    lineMat.release()
                }
            }
        }

        val lines = Array(4) { i ->
            fittedLines[i] ?: doubleArrayOf(
                coarse[i].x, coarse[i].y,
                coarse[(i + 1) % 4].x, coarse[(i + 1) % 4].y
            )
        }

        val tl = lineIntersection(lines[3], lines[0]) ?: return coarse
        val tr = lineIntersection(lines[0], lines[1]) ?: return coarse
        val br = lineIntersection(lines[1], lines[2]) ?: return coarse
        val bl = lineIntersection(lines[2], lines[3]) ?: return coarse

        val candidate = arrayOf(
            clampPoint(tl, imgW, imgH),
            clampPoint(tr, imgW, imgH),
            clampPoint(br, imgW, imgH),
            clampPoint(bl, imgW, imgH)
        )
        val maxShift = minDim * 0.14
        for (i in 0..3) {
            if (distance(candidate[i], coarse[i]) > maxShift) return coarse
        }
        val convexMat = MatOfPoint(*candidate)
        val isConvex = Imgproc.isContourConvex(convexMat)
        convexMat.release()
        if (!isConvex || !quadIsUsable(candidate, imgW, imgH)) return coarse
        return sortPointsRobust(candidate)
    }

    private fun perspectiveConsistencyScore(q: Array<Point>): Double {
        if (q.size != 4) return 0.0
        val top = distance(q[0], q[1])
        val bottom = distance(q[3], q[2])
        val left = distance(q[0], q[3])
        val right = distance(q[1], q[2])
        if (minOf(top, bottom, left, right) < 1.0) return 0.0

        fun ratioScore(a: Double, b: Double): Double {
            val ratio = max(a, b) / min(a, b)
            return (1.0 - ((ratio - 1.0) / 2.5)).coerceIn(0.0, 1.0)
        }

        return ((ratioScore(top, bottom) + ratioScore(left, right)) * 0.5)
            .coerceIn(0.0, 1.0)
    }

    private fun quadDistance(
        a: Array<Point>,
        b: Array<Point>,
        width: Int,
        height: Int
    ): Double {
        if (a.size != 4 || b.size != 4) return Double.POSITIVE_INFINITY
        val diagonal = Math.hypot(width.toDouble(), height.toDouble()).coerceAtLeast(1.0)
        var total = 0.0
        for (i in 0..3) {
            total += distance(a[i], b[i]) / diagonal
        }
        return total / 4.0
    }

    private fun quadEdgeSupport(q: Array<Point>, edges: Mat): Double {
        if (q.size != 4 || edges.empty()) return 0.0
        var total = 0
        var hit = 0
        val w = edges.cols()
        val h = edges.rows()
        for (i in 0..3) {
            val a = q[i]
            val b = q[(i + 1) % 4]
            val len = distance(a, b)
            val samples = max(24, min(160, (len / 4.0).toInt()))
            for (s in 0..samples) {
                val t = s.toDouble() / samples.toDouble()
                val x = (a.x + (b.x - a.x) * t).toInt()
                val y = (a.y + (b.y - a.y) * t).toInt()
                var supported = false
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        val xx = (x + dx).coerceIn(0, w - 1)
                        val yy = (y + dy).coerceIn(0, h - 1)
                        val pixel = edges.get(yy, xx)
                        if (pixel != null && pixel.isNotEmpty() && pixel[0] > 0.0) {
                            supported = true
                            break
                        }
                    }
                    if (supported) break
                }
                total++
                if (supported) hit++
            }
        }
        return if (total == 0) 0.0 else (hit.toDouble() / total).coerceIn(0.0, 1.0)
    }

    private fun quadCenterScore(q: Array<Point>, width: Int, height: Int): Double {
        val cx = q.map { it.x }.average()
        val cy = q.map { it.y }.average()
        val dx = abs(cx - width / 2.0) / (width / 2.0)
        val dy = abs(cy - height / 2.0) / (height / 2.0)
        return (1.0 - ((dx + dy) / 2.0)).coerceIn(0.0, 1.0)
    }

    private fun quadIsUsable(q: Array<Point>, width: Int, height: Int): Boolean {
        if (q.size != 4) return false
        val imageArea = width.toDouble() * height.toDouble()
        if (quadArea(q) < imageArea * 0.03) return false

        for (i in 0..3) {
            val a = q[i]
            val b = q[(i + 1) % 4]
            if (distance(a, b) < min(width, height) * 0.03) return false
            val prev = q[(i + 3) % 4]
            val next = q[(i + 1) % 4]
            val cornerAngle = angle(prev, a, next)
            if (cornerAngle.isNaN() || cornerAngle < 24.0 || cornerAngle > 156.0) return false
        }
        return true
    }

    private fun rectangularityScore(q: Array<Point>): Double {
        if (q.size != 4) return 0.0
        var total = 0.0
        for (i in 0..3) {
            val angleValue = angle(q[(i + 3) % 4], q[i], q[(i + 1) % 4])
            total += (1.0 - min(90.0, abs(angleValue - 90.0)) / 90.0)
        }
        return (total / 4.0).coerceIn(0.0, 1.0)
    }


    private fun quadParallelismScore(q: Array<Point>): Double {
        if (q.size != 4) return 0.0

        fun lineAngle(a: Point, b: Point): Double {
            var deg = Math.toDegrees(atan2(b.y - a.y, b.x - a.x))
            deg = ((deg % 180.0) + 180.0) % 180.0
            return deg
        }

        fun parallelPairScore(a: Point, b: Point, c: Point, d: Point): Double {
            var delta = abs(lineAngle(a, b) - lineAngle(c, d))
            if (delta > 90.0) delta = 180.0 - delta
            return (1.0 - delta / 45.0).coerceIn(0.0, 1.0)
        }

        val topBottom = parallelPairScore(q[0], q[1], q[2], q[3])
        val rightLeft = parallelPairScore(q[1], q[2], q[3], q[0])
        return ((topBottom + rightLeft) * 0.5).coerceIn(0.0, 1.0)
    }

    private fun edgeContactScore(q: Array<Point>, width: Int, height: Int): Double {
        val toleranceX = width * 0.08
        val toleranceY = height * 0.08
        var contacts = 0
        for (p in q) {
            if (p.x <= toleranceX || p.x >= width - toleranceX) contacts++
            if (p.y <= toleranceY || p.y >= height - toleranceY) contacts++
        }
        return if (contacts == 0) 0.55 else (0.55 + contacts * 0.075).coerceAtMost(1.0)
    }

    private fun edgesAdaptive(srcGray: Mat, out: Mat) {
        val med = Mat()
        try {
            Imgproc.medianBlur(srcGray, med, 3)
            val v = Core.mean(med).`val`[0]
            val lower = max(0.0, (1.0 - 0.33) * v)
            val upper = min(255.0, (1.0 + 0.33) * v)
            Imgproc.Canny(med, out, lower, upper, 3, true)
        } finally {
            med.release()
        }
    }

    private fun detectQuadFromHoughLines(edges: Mat, imgW: Int, imgH: Int, gradMag: Mat? = null): Array<Point>? {
        val lines = Mat()
        try {
            val minDim = min(imgW, imgH).toDouble()
            val minLineLength = max(28, (minDim * 0.11).toInt())
            val threshold = max(24, (minDim * 0.045).toInt())
            Imgproc.HoughLinesP(
                edges,
                lines,
                1.0,
                Math.PI / 180.0,
                threshold,
                minLineLength.toDouble(),
                max(14.0, minDim * 0.025)
            )
            if (lines.rows() < 4) return null

            data class HLine(
                val raw: DoubleArray,
                val angle: Double,
                val length: Double,
                val mx: Double,
                val my: Double
            )

            val all = mutableListOf<HLine>()
            for (i in 0 until lines.rows()) {
                val v = lines.get(i, 0) ?: continue
                val dx = v[2] - v[0]
                val dy = v[3] - v[1]
                val length = Math.hypot(dx, dy)
                if (length < minLineLength) continue
                var angle = Math.toDegrees(atan2(dy, dx))
                angle = ((angle % 180.0) + 180.0) % 180.0
                all += HLine(
                    v,
                    angle,
                    length,
                    (v[0] + v[2]) * 0.5,
                    (v[1] + v[3]) * 0.5
                )
            }

            if (all.size < 4) return null

            fun angleDelta(a: Double, b: Double): Double {
                var d = abs(a - b)
                if (d > 90.0) d = 180.0 - d
                return d
            }

            fun separation(a: HLine, b: HLine): Double {
                val theta = Math.toRadians(a.angle)
                val nx = -Math.sin(theta)
                val ny = Math.cos(theta)
                return abs((b.mx - a.mx) * nx + (b.my - a.my) * ny)
            }

            // Merge collinear broken edge segments so shadowed/dashed borders become full page edges.
            val sortedRaw = all.sortedByDescending { it.length }
            val merged = mutableListOf<HLine>()
            val used = BooleanArray(sortedRaw.size)
            val perpTol = max(8.0, minDim * 0.018)
            for (i in sortedRaw.indices) {
                if (used[i]) continue
                used[i] = true
                var cur = sortedRaw[i]
                val rad = Math.toRadians(cur.angle)
                val ux = Math.cos(rad)
                val uy = Math.sin(rad)
                var minProj = (cur.raw[0] - cur.mx) * ux + (cur.raw[1] - cur.my) * uy
                var maxProj = (cur.raw[2] - cur.mx) * ux + (cur.raw[3] - cur.my) * uy
                if (minProj > maxProj) { val tmp = minProj; minProj = maxProj; maxProj = tmp }
                var totalLen = cur.length

                for (j in i + 1 until sortedRaw.size) {
                    if (used[j]) continue
                    val other = sortedRaw[j]
                    if (angleDelta(cur.angle, other.angle) <= 4.5 && separation(cur, other) <= perpTol) {
                        val p0 = (other.raw[0] - cur.mx) * ux + (other.raw[1] - cur.my) * uy
                        val p1 = (other.raw[2] - cur.mx) * ux + (other.raw[3] - cur.my) * uy
                        val lo = min(p0, p1)
                        val hi = max(p0, p1)
                        if (lo <= maxProj + minDim * 0.14 && hi >= minProj - minDim * 0.14) {
                            minProj = min(minProj, lo)
                            maxProj = max(maxProj, hi)
                            totalLen += other.length
                            used[j] = true
                        }
                    }
                }
                val x1 = cur.mx + ux * minProj
                val y1 = cur.my + uy * minProj
                val x2 = cur.mx + ux * maxProj
                val y2 = cur.my + uy * maxProj
                merged += HLine(
                    doubleArrayOf(x1, y1, x2, y2),
                    cur.angle,
                    Math.hypot(x2 - x1, y2 - y1),
                    (x1 + x2) * 0.5,
                    (y1 + y2) * 0.5
                )
            }

            val strongest = merged.sortedByDescending { it.length }.take(34)

            var best: Array<Point>? = null
            var bestScore = -1.0

            for (i in strongest.indices) {
                for (j in i + 1 until strongest.size) {
                    val a = strongest[i]
                    val b = strongest[j]
                    val parallelA = angleDelta(a.angle, b.angle)
                    if (parallelA > 16.0) continue
                    if (separation(a, b) < minDim * 0.14) continue

                    for (k in strongest.indices) {
                        if (k == i || k == j) continue
                        for (l in k + 1 until strongest.size) {
                            if (l == i || l == j) continue
                            val c = strongest[k]
                            val d = strongest[l]
                            if (angleDelta(c.angle, d.angle) > 16.0) continue

                            val cross1 = angleDelta(a.angle, c.angle)
                            val cross2 = angleDelta(a.angle, d.angle)
                            if (cross1 < 60.0 || cross1 > 120.0) continue
                            if (cross2 < 60.0 || cross2 > 120.0) continue
                            if (separation(c, d) < minDim * 0.14) continue

                            val tl = lineIntersection(a.raw, c.raw) ?: continue
                            val tr = lineIntersection(a.raw, d.raw) ?: continue
                            val br = lineIntersection(b.raw, d.raw) ?: continue
                            val bl = lineIntersection(b.raw, c.raw) ?: continue

                            val quad = sortPointsRobust(
                                arrayOf(
                                    clampPoint(tl, imgW, imgH),
                                    clampPoint(tr, imgW, imgH),
                                    clampPoint(br, imgW, imgH),
                                    clampPoint(bl, imgW, imgH)
                                )
                            )

                            if (!quadIsUsable(quad, imgW, imgH)) continue
                            val areaNorm = quadArea(quad) / (imgW * imgH.toDouble())
                            if (areaNorm < 0.06) continue

                            val rect = rectangularityScore(quad)
                            val parallel = quadParallelismScore(quad)
                            val perspective = perspectiveConsistencyScore(quad)
                            val edgeSupport = quadEdgeSupport(quad, edges)
                            val gradSupport = if (gradMag != null) quadEdgeSupport(quad, gradMag) else edgeSupport
                            val lineStrength =
                                (a.length + b.length + c.length + d.length) /
                                    (4.0 * Math.hypot(imgW.toDouble(), imgH.toDouble()))

                            val score =
                                areaNorm.coerceIn(0.0, 1.0) * 0.26 +
                                rect * 0.18 +
                                parallel * 0.14 +
                                perspective * 0.10 +
                                max(edgeSupport, gradSupport * 0.9) * 0.18 +
                                lineStrength.coerceIn(0.0, 1.0) * 0.14

                            if (score > bestScore) {
                                bestScore = score
                                best = quad
                            }
                        }
                    }
                }
            }

            return if (bestScore >= 0.44) best else null
        } finally {
            lines.release()
        }
    }

    private fun lineIntersection(line1: DoubleArray, line2: DoubleArray): Point? {
        val x1 = line1[0]; val y1 = line1[1]; val x2 = line1[2]; val y2 = line1[3]
        val x3 = line2[0]; val y3 = line2[1]; val x4 = line2[2]; val y4 = line2[3]
        val denom = (x1 - x2) * (y3 - y4) - (y1 - y2) * (x3 - x4)
        if (abs(denom) < 1e-10) return null
        val t = ((x1 - x3) * (y3 - y4) - (y1 - y3) * (x3 - x4)) / denom
        return Point(x1 + t * (x2 - x1), y1 + t * (y2 - y1))
    }

    private fun clampPoint(p: Point, w: Int, h: Int): Point {
        return Point(p.x.coerceIn(0.0, w.toDouble()), p.y.coerceIn(0.0, h.toDouble()))
    }

    /**
     * Orders four corners cyclically clockwise as [TL, TR, BR, BL], normalizing
     * by quad bounding span so tall narrow documents still pick true Top-Left.
     */
    private fun sortPointsRobust(src: Array<Point>): Array<Point> {
        if (src.size != 4) return src
        val pts = src.toMutableList()
        val cx = pts.sumOf { it.x } / 4.0
        val cy = pts.sumOf { it.y } / 4.0
        // atan2(y-cy, x-cx) in screen coords (y down) increases clockwise:
        // -3pi/4 (TL) -> -pi/4 (TR) -> +pi/4 (BR) -> +3pi/4 (BL)
        pts.sortBy { atan2(it.y - cy, it.x - cx) }
        val spanX = max(1.0, pts.maxOf { it.x } - pts.minOf { it.x })
        val spanY = max(1.0, pts.maxOf { it.y } - pts.minOf { it.y })
        var start = 0
        var best = Double.MAX_VALUE
        for (i in 0 until 4) {
            val nx = (pts[i].x - cx) / spanX
            val ny = (pts[i].y - cy) / spanY
            val s = nx + ny
            if (s < best) {
                best = s
                start = i
            }
        }
        return Array(4) { i -> pts[(start + i) % 4] }
    }

    private fun angle(b: Point, a: Point, c: Point): Double {
        val abx = b.x - a.x; val aby = b.y - a.y
        val acx = c.x - a.x; val acy = c.y - a.y
        val num = abx * acx + aby * acy
        val den = Math.hypot(abx, aby) * Math.hypot(acx, acy) + 1e-9
        return Math.toDegrees(Math.acos(max(-1.0, min(1.0, num / den))))
    }

    private fun quadArea(q: Array<Point>): Double {
        var area = 0.0
        for (i in 0 until 4) {
            val a = q[i]
            val b = q[(i + 1) % 4]
            area += a.x * b.y - b.x * a.y
        }
        return abs(area) / 2.0
    }

    private fun distance(a: Point, b: Point): Double = Math.hypot(a.x - b.x, a.y - b.y)

    /**
     * Finds the page corner nearest a user-guided point by combining local Canny/Hough
     * line intersections with sub-pixel Shi-Tomasi corners.
     */
    fun refineCornerNear(src: Bitmap, tapX: Float, tapY: Float, radiusPx: Float = 520f): PointF? {
        if (!ensureLoaded()) return null
        if (tapX !in 0f..src.width.toFloat() || tapY !in 0f..src.height.toFloat()) return null

        val rgba = Mat(); val gray = Mat(); val roi = Mat(); val edges = Mat(); val lines = Mat()
        try {
            Utils.bitmapToMat(src, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)

            val maxRadius = max(src.width, src.height) * 0.32f
            val radius = radiusPx.coerceIn(140f, 720f).coerceAtMost(maxRadius.coerceAtLeast(140f))
            val left = max(0, (tapX - radius).toInt())
            val top = max(0, (tapY - radius).toInt())
            val right = min(gray.cols(), (tapX + radius).toInt() + 1)
            val bottom = min(gray.rows(), (tapY + radius).toInt() + 1)
            if (right - left < 48 || bottom - top < 48) return null

            gray.submat(top, bottom, left, right).copyTo(roi)
            Imgproc.GaussianBlur(roi, roi, Size(3.0, 3.0), 0.0)

            val canny = Mat()
            try {
                Imgproc.Canny(roi, canny, 18.0, 75.0)
                val adaptive = Mat()
                try {
                    edgesAdaptive(roi, adaptive)
                    Core.bitwise_or(canny, adaptive, edges)
                } finally { adaptive.release() }
            } finally { canny.release() }

            val k = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
            Imgproc.morphologyEx(edges, edges, Imgproc.MORPH_CLOSE, k); k.release()

            val minLine = max(16, min(roi.cols(), roi.rows()) / 12)
            Imgproc.HoughLinesP(edges, lines, 1.0, Math.PI / 180.0, max(10, minLine / 2), minLine.toDouble(), 14.0)

            data class L(val x1: Double, val y1: Double, val x2: Double, val y2: Double, val angle: Double, val len: Double)
            val all = mutableListOf<L>()
            for (i in 0 until lines.rows()) {
                val v = lines.get(i, 0) ?: continue
                val dx = v[2] - v[0]; val dy = v[3] - v[1]
                val len = Math.hypot(dx, dy); if (len < minLine) continue
                var a = Math.toDegrees(atan2(dy, dx)); a = ((a % 180.0) + 180.0) % 180.0
                all.add(L(v[0], v[1], v[2], v[3], a, len))
            }

            fun angleDelta(a: Double, b: Double): Double {
                var d = abs(a - b); if (d > 90.0) d = 180.0 - d; return d
            }
            fun intersect(a: L, b: L): Point? {
                val den = (a.x1 - a.x2) * (b.y1 - b.y2) - (a.y1 - a.y2) * (b.x1 - b.x2)
                if (abs(den) < 1e-8) return null
                val t = ((a.x1 - b.x1) * (b.y1 - b.y2) - (a.y1 - b.y1) * (b.x1 - b.x2)) / den
                return Point(a.x1 + t * (a.x2 - a.x1), a.y1 + t * (a.y2 - a.y1))
            }
            fun lineDistance(p: Point, l: L): Double {
                val cross = abs((p.x - l.x1) * (l.y2 - l.y1) - (p.y - l.y1) * (l.x2 - l.x1))
                return cross / (l.len + 1e-6)
            }
            fun extensionPenalty(p: Point, l: L): Double {
                val dx = l.x2 - l.x1; val dy = l.y2 - l.y1; val len2 = dx * dx + dy * dy
                if (len2 < 1e-8) return 100.0
                val t = ((p.x - l.x1) * dx + (p.y - l.y1) * dy) / len2
                return when {
                    t < 0.0 -> min(100.0, -t * l.len)
                    t > 1.0 -> min(100.0, (t - 1.0) * l.len)
                    else -> 0.0
                }
            }

            var best: Point? = null; var bestScore = Double.POSITIVE_INFINITY
            val tapLocalX = tapX - left; val tapLocalY = tapY - top

            for (i in 0 until all.size) {
                val a = all[i]
                for (j in i + 1 until all.size) {
                    val b = all[j]
                    val delta = angleDelta(a.angle, b.angle)
                    if (delta < 50.0 || delta > 90.0) continue
                    val p = intersect(a, b) ?: continue
                    if (p.x < -40 || p.x > roi.cols() + 40 || p.y < -40 || p.y > roi.rows() + 40) continue
                    val dist = Math.hypot(p.x - tapLocalX, p.y - tapLocalY)
                    if (dist > radius * 0.80) continue
                    val lineError = lineDistance(p, a) + lineDistance(p, b)
                    val extension = extensionPenalty(p, a) + extensionPenalty(p, b)
                    val lengthBonus = min(80.0, (a.len + b.len) * 0.10)
                    val score = dist + lineError * 2.0 + extension * 0.75 - lengthBonus
                    if (score < bestScore) { bestScore = score; best = Point(p.x + left, p.y + top) }
                }
            }

            if (best == null) {
                val corners = MatOfPoint()
                try {
                    Imgproc.goodFeaturesToTrack(roi, corners, 160, 0.0015, 5.0, Mat(), 7, true, 0.02)
                    if (!corners.empty()) {
                        val p2 = MatOfPoint2f(*corners.toArray().map { Point(it.x, it.y) }.toTypedArray())
                        try {
                            Imgproc.cornerSubPix(
                                roi, p2, Size(7.0, 7.0), Size(-1.0, -1.0),
                                TermCriteria(TermCriteria.EPS + TermCriteria.MAX_ITER, 50, 0.01)
                            )
                            for (p in p2.toArray()) {
                                val d = Math.hypot(p.x - tapLocalX, p.y - tapLocalY)
                                if (d <= radius * 0.80 && d < bestScore) { bestScore = d; best = Point(p.x + left, p.y + top) }
                            }
                        } finally { p2.release() }
                    }
                } finally { corners.release() }
            }
            return best?.let { PointF(it.x.toFloat(), it.y.toFloat()) }
        } catch (_: Throwable) {
            return null
        } finally {
            rgba.release(); gray.release(); roi.release(); edges.release(); lines.release()
        }
    }
}
