package com.murshiduk.baseera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * مصدر الصورة. التطبيق كله يتعامل مع هذه الواجهة فقط،
 * فتُضاف كاميرا النظارة لاحقًا صنفًا ثانيًا دون تغيير بقية الشيفرة.
 */
interface ImageSource {
    /** يلتقط صورة عند الطلب ويعيدها JPEG مصغّرة وجاهزة للإرسال. */
    suspend fun capture(maxSide: Int = 1600): ByteArray
    fun setTorch(on: Boolean): Boolean
}

/** كاميرا الهاتف الخلفية عبر CameraX. */
class PhoneCameraSource(
    private val context: Context,
    private val owner: LifecycleOwner,
    private val previewView: PreviewView,
) : ImageSource {

    private var imageCapture: ImageCapture? = null
    private var camera: androidx.camera.core.Camera? = null

    fun start(onError: (Throwable) -> Unit) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                provider.unbindAll()
                camera = provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
                imageCapture = capture
            } catch (t: Throwable) {
                onError(t)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    override fun setTorch(on: Boolean): Boolean {
        val cam = camera ?: return false
        if (!cam.cameraInfo.hasFlashUnit()) return false
        cam.cameraControl.enableTorch(on)
        return true
    }

    override suspend fun capture(maxSide: Int): ByteArray = suspendCancellableCoroutine { cont ->
        val capture = imageCapture
        if (capture == null) {
            cont.resumeWithException(IllegalStateException("الكاميرا غير جاهزة"))
            return@suspendCancellableCoroutine
        }
        capture.takePicture(ContextCompat.getMainExecutor(context), object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                try {
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
                    val rotation = image.imageInfo.rotationDegrees
                    image.close()
                    cont.resume(ImagePrep.prepare(bytes, rotation, maxSide))
                } catch (t: Throwable) {
                    image.close()
                    cont.resumeWithException(t)
                }
            }

            override fun onError(exception: ImageCaptureException) {
                cont.resumeWithException(exception)
            }
        })
    }
}

object ImagePrep {
    private const val QUALITY = 80

    /** يدوّر الصورة حسب اتجاه الهاتف ويصغّرها حتى يسرع الإرسال وتبقى النصوص مقروءة. */
    fun prepare(jpeg: ByteArray, rotationDegrees: Int, maxSide: Int): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
            ?: throw IllegalStateException("تعذر قراءة الصورة")
        val scale = minOf(1f, maxSide.toFloat() / maxOf(decoded.width, decoded.height))
        val m = Matrix().apply {
            postScale(scale, scale)
            if (rotationDegrees != 0) postRotate(rotationDegrees.toFloat())
        }
        val out = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
        val bos = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, QUALITY, bos)
        if (out !== decoded) decoded.recycle()
        out.recycle()
        return bos.toByteArray()
    }
}
