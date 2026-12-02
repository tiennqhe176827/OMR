package com.example.orm

import android.util.Size
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import java.nio.ByteBuffer

data class YPlaneSample(val bytes: ByteArray, val width: Int, val height: Int)

/** A full 4:3 sensor stream retains enough pixels to read an A4 sheet directly. */
object CameraScanConfig {
    const val A4_ASPECT = 210f / 297f
    const val PREVIEW_ASPECT = 3f / 4f
    const val GUIDE_FILL = .96f
    const val PREVIEW_DETECT_MAX_DIM = 768

    fun analysis(): ImageAnalysis = ImageAnalysis.Builder()
        .setResolutionSelector(ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy(Size(2560, 1920),
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
            .build())
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        .build()

    fun packFullYPlane(frame: ImageProxy, reuse: ByteArray? = null): ByteArray {
        val plane = frame.planes[0]
        val crop = frame.cropRect
        return sampleYPlane(
            plane.buffer, plane.rowStride, plane.pixelStride,
            crop.left, crop.top, crop.width(), crop.height(),
            step = 1, reuse = reuse,
        ).bytes
    }

    fun downsampleYPlane(
        frame: ImageProxy,
        targetMaxDim: Int = PREVIEW_DETECT_MAX_DIM,
        reuse: ByteArray? = null,
        rowScratch: ByteArray? = null,
    ): Pair<YPlaneSample, ByteArray?> {
        val plane = frame.planes[0]
        val crop = frame.cropRect
        val cropWidth = crop.width()
        val cropHeight = crop.height()
        val step = maxOf(1, maxOf(cropWidth, cropHeight) / targetMaxDim)
        val outW = maxOf(1, cropWidth / step)
        val rowSpan = (outW - 1) * step * plane.pixelStride + 1
        val scratch = if (step > 1 && (rowScratch == null || rowScratch.size < rowSpan)) {
            ByteArray(rowSpan)
        } else rowScratch
        val sample = sampleYPlane(
            plane.buffer, plane.rowStride, plane.pixelStride,
            crop.left, crop.top, cropWidth, cropHeight,
            step = step, reuse = reuse, rowScratch = scratch,
        )
        return sample to scratch
    }

    internal fun sampleYPlane(
        source: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        cropLeft: Int,
        cropTop: Int,
        cropWidth: Int,
        cropHeight: Int,
        step: Int = 1,
        reuse: ByteArray? = null,
        rowScratch: ByteArray? = null,
    ): YPlaneSample {
        val buffer = source.duplicate()
        val base = buffer.position()
        if (step <= 1) {
            val size = cropWidth * cropHeight
            val packed = if (reuse != null && reuse.size == size) reuse else ByteArray(size)
            for (y in 0 until cropHeight) {
                val row = base + (cropTop + y) * rowStride + cropLeft * pixelStride
                if (pixelStride == 1) {
                    buffer.position(row)
                    buffer.get(packed, y * cropWidth, cropWidth)
                } else {
                    for (x in 0 until cropWidth) packed[y * cropWidth + x] = buffer.get(row + x * pixelStride)
                }
            }
            return YPlaneSample(packed, cropWidth, cropHeight)
        }

        val outW = maxOf(1, cropWidth / step)
        val outH = maxOf(1, cropHeight / step)
        val outSize = outW * outH
        val out = if (reuse != null && reuse.size == outSize) reuse else ByteArray(outSize)
        val colStep = step * pixelStride
        val rowSpan = (outW - 1) * colStep + 1
        val scratch = if (rowScratch != null && rowScratch.size >= rowSpan) rowScratch else ByteArray(rowSpan)
        for (y in 0 until outH) {
            buffer.position(base + (cropTop + y * step) * rowStride + cropLeft * pixelStride)
            buffer.get(scratch, 0, rowSpan)
            val dstRow = y * outW
            var srcIdx = 0
            for (x in 0 until outW) {
                out[dstRow + x] = scratch[srcIdx]
                srcIdx += colStep
            }
        }
        return YPlaneSample(out, outW, outH)
    }
}
