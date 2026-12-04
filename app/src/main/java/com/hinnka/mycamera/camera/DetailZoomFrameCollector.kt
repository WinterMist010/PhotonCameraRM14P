package com.hinnka.mycamera.camera

import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import com.hinnka.mycamera.model.SafeImage

/**
 * 细节变焦取帧参数。
 */
internal object DetailZoomCaptureConfig {
    /** 丢弃的稳定帧数: 采帧前等待 AF/AE 收敛。 */
    const val SETTLE_FRAME_COUNT = 30

    /** 取帧超时(毫秒)。超时后中止本次拍摄, 交由既有失败路径收尾。 */
    const val CAPTURE_TIMEOUT_MS = 12_000L

    /** 触发细节变焦取帧的最小变焦倍率。 */
    const val MIN_ZOOM_RATIO = 2f
}

/**
 * 一帧细节变焦采集结果: 图像租赁与其采集结果。
 */
internal class DetailZoomFrame(val image: SafeImage, val result: TotalCaptureResult)

/**
 * 细节变焦取帧状态机。
 *
 * 重复请求交付的帧先丢弃 [settleFrameCount] 帧等待 AE/AF 稳定, 再保留 [frameCount] 帧;
 * 每帧的 Image 与 TotalCaptureResult 到达顺序不确定, 因此按时间戳配对。
 * 所有方法都必须在相机 Handler 线程调用。帧所有权在 [onCollected] 交付时整体移交调用方,
 * 交付后采集器不再持有任何帧, 因此其后的 [cancel] 不会关闭已交付的帧。
 */
internal class DetailZoomFrameCollector(
    private val frameCount: Int,
    private val settleFrameCount: Int,
    private val trackImage: (Image) -> SafeImage?,
) {
    private var active = false
    private var settleRemaining = 0
    private val pendingImages = LinkedHashMap<Long, SafeImage>()
    private val pendingResults = LinkedHashMap<Long, TotalCaptureResult>()
    private val paired = ArrayList<DetailZoomFrame>()

    /** 采集完成回调, 在相机 Handler 线程同步触发。 */
    var onCollected: ((List<DetailZoomFrame>) -> Unit)? = null

    /** 是否正在采集; 采集期间交付的图像必须交给 [onDeliveredImage]。 */
    val isActive: Boolean
        get() = active

    /** 开始采集, 并复位上一次的残留状态。 */
    fun begin() {
        cancel()
        settleRemaining = settleFrameCount
        active = true
    }

    /** 交付一帧图像: 稳定期的帧立即关闭, 其余帧等待与采集结果配对。 */
    fun onDeliveredImage(image: Image) {
        if (!active) {
            image.close()
            return
        }
        if (settleRemaining > 0) {
            settleRemaining--
            image.close()
            return
        }
        val lease = trackImage(image)
        if (lease == null) {
            image.close()
            return
        }
        pendingImages.put(lease.timestamp, lease)?.close()
        trimImages()
        pairFrames()
    }

    /** 交付一帧采集结果, 与已保留的图像按时间戳配对。 */
    fun onCaptureResult(result: TotalCaptureResult) {
        if (!active) return
        val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
        pendingResults[timestamp] = result
        trimResults()
        pairFrames()
    }

    /** 放弃本次采集并关闭所有仍持有的帧。 */
    fun cancel() {
        active = false
        settleRemaining = 0
        paired.forEach { it.image.close() }
        paired.clear()
        pendingImages.values.forEach { it.close() }
        pendingImages.clear()
        pendingResults.clear()
    }

    private fun pairFrames() {
        if (pendingImages.isEmpty() || pendingResults.isEmpty()) return
        val iterator = pendingImages.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val result = pendingResults.remove(entry.key) ?: continue
            iterator.remove()
            paired.add(DetailZoomFrame(entry.value, result))
        }
        if (paired.size >= frameCount) complete()
    }

    private fun complete() {
        val sorted = paired.sortedBy { it.image.timestamp }
        paired.clear()
        val collected = sorted.take(frameCount)
        sorted.drop(frameCount).forEach { it.image.close() }
        // 未被配对的多余帧不属于本次结果, 立即释放。
        pendingImages.values.forEach { it.close() }
        pendingImages.clear()
        pendingResults.clear()
        active = false
        onCollected?.invoke(collected)
    }

    private fun trimImages() {
        while (pendingImages.size > frameCount * 2) {
            pendingImages.remove(pendingImages.keys.first())?.close()
        }
    }

    private fun trimResults() {
        while (pendingResults.size > frameCount * 2) {
            pendingResults.remove(pendingResults.keys.first())
        }
    }
}
