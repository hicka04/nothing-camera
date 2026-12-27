package dev.hicka04.nothingcamera.hdr

import android.content.Context
import android.util.Log
import androidx.camera.core.Camera
import androidx.camera.core.CameraControl
import androidx.camera.core.CameraEffect
import androidx.core.content.ContextCompat
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 明るい部分の色を残すために下げる露出（EV）。
 *
 * 逆光の室内をプリインのカメラと撮り比べた結果、1〜2EV 分の明部が白飛びしていたことから決めた値。
 * 大きく下げるほど明部は残るが、暗部のノイズが増える。
 */
private const val EXPOSURE_REDUCTION_EV = 1.5f

private const val EXPOSURE_RETRY_INTERVAL_MILLIS = 100L

/**
 * 露出を下げて撮り、暗部をシェーダーで持ち上げることで、明暗差の大きい場面でも色を残す [CameraEffect]。
 *
 * プレビュー・写真・動画のすべてに同じ処理をかける。
 */
class HdrEffect private constructor(
    private val processor: HdrSurfaceProcessor,
) : CameraEffect(
    PREVIEW or VIDEO_CAPTURE or IMAGE_CAPTURE,
    processor.glExecutor,
    processor,
    { error -> Log.e(TAG, "HDR effect failed", error) },
) {
    constructor() : this(HdrSurfaceProcessor())

    /**
     * [camera] の露出を下げ、下げた分だけ暗部を持ち上げる。キャンセルされるまで維持する。
     *
     * カメラが停止すると露出補正は 0 に戻るため、カメラが動き始めるたびに呼び出すこと。
     */
    suspend fun keepExposureReduced(context: Context, camera: Camera) {
        val exposureState = camera.cameraInfo.exposureState
        if (!exposureState.isExposureCompensationSupported) return

        val step = exposureState.exposureCompensationStep.toFloat()
        val index = exposureState.exposureCompensationRange
            .clamp((-EXPOSURE_REDUCTION_EV / step).roundToInt())
        try {
            camera.cameraControl.awaitExposureCompensation(context, index)
            // 端末の範囲や刻みで丸められることがあるため、実際に下げた露出から倍率を求める
            processor.setGain(2f.pow(-index * step))
            awaitCancellation()
        } finally {
            processor.setGain(1f)
        }
    }

    /** OpenGL のリソースを解放する。カメラから unbind した後に呼び出すこと。 */
    fun release() = processor.release()

    private companion object {
        const val TAG = "HdrEffect"
    }
}

/** 露出補正が反映されるまで待つ。カメラの起動前に失敗した場合は、起動するまで設定し直す。 */
private suspend fun CameraControl.awaitExposureCompensation(context: Context, index: Int) {
    while (true) {
        try {
            suspendCancellableCoroutine { continuation ->
                val future = setExposureCompensationIndex(index)
                future.addListener(
                    {
                        try {
                            continuation.resume(future.get())
                        } catch (e: ExecutionException) {
                            continuation.resumeWithException(e.cause ?: e)
                        }
                    },
                    ContextCompat.getMainExecutor(context),
                )
            }
            return
        } catch (e: CameraControl.OperationCanceledException) {
            delay(EXPOSURE_RETRY_INTERVAL_MILLIS)
        }
    }
}
