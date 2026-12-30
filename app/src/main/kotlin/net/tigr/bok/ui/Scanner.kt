package net.tigr.bok.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/**
 * Shows the camera in a square and calls [found] for every picture with a QR code. [failed] is called
 * if there is no usable camera. The caller has made sure that the app may use it.
 */
@Composable
fun QrScanner(modifier: Modifier, found: (String) -> Unit, failed: () -> Unit) {
    val context = LocalContext.current
    val currentFound by rememberUpdatedState(found)
    val currentFailed by rememberUpdatedState(failed)
    val view = remember { TextureView(context) }
    AndroidView({ view }, modifier)
    // Android takes the camera away from an app in the background.
    LifecycleResumeEffect(Unit) {
        val camera = QrCamera(context, view, { currentFound(it) }, { currentFailed() })
        onPauseOrDispose { camera.close() }
    }
}

/** Everything except the constructor and [close] runs on a thread of its own. */
private class QrCamera(
    context: Context, private val view: TextureView, private val found: (String) -> Unit, private val failed: () -> Unit,
) : TextureView.SurfaceTextureListener {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val main = Handler(context.mainLooper)
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile
    private var closed = false
    private var device: CameraDevice? = null
    private var reader: ImageReader? = null
    private var surface: Surface? = null

    /** The size of the picture as the view shows it, before it is stretched to the view. */
    @Volatile
    private var shown: Size? = null

    /** The rotation for which the view was set up, -1 if it has to be done again. */
    @Volatile
    private var shownRotation = -1

    init {
        view.surfaceTextureListener = this
        view.surfaceTexture?.let { texture -> handler.post { open(texture) } }
    }

    fun close() {
        closed = true
        view.surfaceTextureListener = null
        handler.post {
            device?.close()
            reader?.close()
            surface?.release()
            thread.quitSafely()
        }
    }

    private fun fail() {
        main.post { if (!closed) failed() }
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        handler.post { open(texture) }
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
        shownRotation = -1
    }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture) = true

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
        val size = shown ?: return
        val rotation = view.display?.rotation ?: return
        if (rotation == shownRotation) return
        shownRotation = rotation
        // Android has turned the picture for the natural position of the device, and stretched it to
        // the square. This shows its middle without distortion, for the present position.
        val smaller = minOf(size.width, size.height).toFloat()
        val x = view.width / 2f
        val y = view.height / 2f
        view.setTransform(Matrix().apply {
            setScale(size.width / smaller, size.height / smaller, x, y)
            postRotate(-90f * rotation, x, y)
        })
    }

    // The caller has asked for the permission. If it was withdrawn meanwhile, this is a SecurityException.
    @SuppressLint("MissingPermission")
    private fun open(texture: SurfaceTexture) {
        if (closed || device != null) return
        try {
            // One that cannot be read must not hide the others.
            val cameras = manager.cameraIdList.mapNotNull { id ->
                val sizes = properties(id)?.let(::pictureSizes).orEmpty()
                if (sizes.isEmpty()) null else Triple(id, properties(id) ?: return@mapNotNull null, sizes)
            }
            val (id, camera, sizes) = cameras.firstOrNull {
                it.second[CameraCharacteristics.LENS_FACING] == CameraMetadata.LENS_FACING_BACK
            } ?: cameras.firstOrNull() ?: return fail()
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(opened: CameraDevice) {
                    device = opened
                    if (closed) return opened.close()
                    try {
                        start(opened, camera, sizes, texture)
                    } catch (e: CameraAccessException) {
                        fail()
                    } catch (e: RuntimeException) {
                        // Cameras differ in what they throw.
                        fail()
                    }
                }

                override fun onDisconnected(lost: CameraDevice) = end(lost)
                override fun onError(lost: CameraDevice, error: Int) = end(lost)

                private fun end(lost: CameraDevice) {
                    lost.close()
                    fail()
                }
            }, handler)
        } catch (e: CameraAccessException) {
            fail()
        } catch (e: RuntimeException) {
            fail()
        }
    }

    private fun properties(id: String): CameraCharacteristics? = try {
        manager.getCameraCharacteristics(id)
    } catch (e: CameraAccessException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    /** Uses the first one of [sizes], and the next one if the camera refuses it. */
    @Suppress("DEPRECATION") // The replacement needs Android 9.
    private fun start(camera: CameraDevice, properties: CameraCharacteristics, sizes: List<Size>, texture: SurfaceTexture) {
        val size = sizes.first()
        val turned = (properties[CameraCharacteristics.SENSOR_ORIENTATION] ?: 0) % 180 != 0
        shown = if (turned) Size(size.height, size.width) else size
        shownRotation = -1
        texture.setDefaultBufferSize(size.width, size.height)
        val preview = Surface(texture).also { surface = it }
        val pictures = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).also { reader = it }
        pictures.setOnImageAvailableListener({ source ->
            val text = try {
                source.acquireLatestImage()?.use(::readQrCode)
            } catch (e: RuntimeException) {
                // Whatever a picture does to the decoder, it must not end the app.
                null
            }
            if (text != null) main.post { if (!closed) found(text) }
        }, handler)
        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(preview)
            addTarget(pictures.surface)
            val modes = properties[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES] ?: intArrayOf()
            if (CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in modes) {
                set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
        }.build()
        camera.createCaptureSession(listOf(preview, pictures.surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (closed) return
                try {
                    session.setRepeatingRequest(request, null, handler)
                } catch (e: CameraAccessException) {
                    fail()
                } catch (e: RuntimeException) {
                    fail()
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                if (closed) return
                reader?.close()
                surface?.release()
                if (sizes.size == 1) return fail()
                try {
                    start(camera, properties, sizes.drop(1), texture)
                } catch (e: CameraAccessException) {
                    fail()
                } catch (e: RuntimeException) {
                    fail()
                }
            }
        }, handler)
    }
}

/**
 * The sizes to try, the best one first. A code with many modules needs many pixels, but some simple cameras cannot
 * deliver large pictures twice at once.
 */
private fun pictureSizes(camera: CameraCharacteristics): List<Size> {
    val map = camera[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP] ?: return emptyList()
    val preview = map.getOutputSizes(SurfaceTexture::class.java).orEmpty().toSet()
    val sizes = map.getOutputSizes(ImageFormat.YUV_420_888).orEmpty().filter { it in preview }
    val best = listOf(1080, 720, 480).mapNotNull { lines ->
        sizes.filter { it.width <= 1920 && it.height <= lines }.maxWithOrNull(compareBy({ it.height }, { it.width }))
    }
    return best.distinct().ifEmpty { listOfNotNull(sizes.minByOrNull { it.width * it.height }) }
}

/** Reads the square in the middle, which is what the user sees. */
private fun readQrCode(image: Image): String? {
    val plane = image.planes[0]
    // The last line can be shorter than the others.
    val brightness = ByteArray(plane.rowStride * image.height)
    plane.buffer.get(brightness, 0, minOf(plane.buffer.remaining(), brightness.size))
    val side = minOf(image.width, image.height)
    return readQrCode(
        PlanarYUVLuminanceSource(
            brightness, plane.rowStride, image.height, (image.width - side) / 2, (image.height - side) / 2, side, side, false,
        )
    )
}

/** Returns the text of a QR code in the picture, also of a bright one on a dark ground, or null. */
internal fun readQrCode(picture: LuminanceSource): String? {
    // The first way reads small codes from a screen much more often, the second one copes with shadows.
    val ways = sequence {
        yield(GlobalHistogramBinarizer(picture))
        yield(HybridBinarizer(picture))
        yield(GlobalHistogramBinarizer(picture.invert()))
    }
    for (way in ways) {
        try {
            return QRCodeReader().decode(BinaryBitmap(way), mapOf(DecodeHintType.TRY_HARDER to true)).text
        } catch (e: ReaderException) {
            // None in this picture, or not readable.
        }
    }
    return null
}
