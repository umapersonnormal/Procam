package com.ultracamera.pro

import android.Manifest
import android.app.Application
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Looper
import android.util.Range
import android.util.Rational
import android.util.Size
import android.util.SizeF
import android.view.TextureView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.ultracamera.pro.capture.ShootingMode
import com.ultracamera.pro.ui.CameraActivity
import com.ultracamera.pro.ui.views.ModeSelectorView
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowCameraCharacteristics
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.StreamConfigurationMapBuilder

/**
 * Drives the viewfinder with simulated cameras shaped like a Galaxy S24 FE as seen by third-party
 * apps (logical back camera with zoom-ratio lens switching, 12 MP default streams, front camera):
 * opens the camera, walks through every mode, flips camera and pauses/resumes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34, 35])
class CameraFlowTest {

    private fun chars(back: Boolean): CameraCharacteristics {
        val c = ShadowCameraCharacteristics.newCameraCharacteristics()
        val s = Shadow.extract<ShadowCameraCharacteristics>(c)
        val map = StreamConfigurationMapBuilder.newBuilder()
            .addOutputSize(0x21, Size(4000, 3000))
            .addOutputSize(0x21, Size(4000, 2252))
            .addOutputSize(0x21, Size(3000, 3000))
            .addOutputSize(ImageFormat.YUV_420_888, Size(4000, 3000))
            .addOutputSize(ImageFormat.YUV_420_888, Size(1920, 1080))
            .addOutputSize(ImageFormat.YUV_420_888, Size(1440, 1080))
            .addOutputSize(ImageFormat.RAW_SENSOR, Size(4000, 3000))
            .addOutputSize(Size(1920, 1080))
            .addOutputSize(Size(1440, 1080))
            .addOutputSize(Size(1280, 720))
            .build()
        s.set(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP, map)
        s.set(CameraCharacteristics.LENS_FACING, if (back) CameraMetadata.LENS_FACING_BACK else CameraMetadata.LENS_FACING_FRONT)
        s.set(CameraCharacteristics.SENSOR_ORIENTATION, if (back) 90 else 270)
        s.set(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL, CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL)
        s.set(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES, intArrayOf(0, 1, 2, 3, 5, 6))
        s.set(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE, Rect(0, 0, 4000, 3000))
        s.set(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE, Size(4000, 3000))
        s.set(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE, SizeF(8.16f, 6.12f))
        s.set(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS, floatArrayOf(5.4f))
        s.set(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES, floatArrayOf(1.8f))
        s.set(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE, Range(50, 3200))
        s.set(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE, Range(60_000L, 500_000_000L))
        s.set(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION, 500_000_000L)
        s.set(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE, if (back) 10f else 0f)
        s.set(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, if (back) intArrayOf(0, 1, 2, 3, 4) else intArrayOf(0))
        s.set(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES, intArrayOf(0, 1, 2, 3))
        s.set(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES, intArrayOf(0, 1, 2, 3, 5, 6, 8))
        s.set(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE, Range(-20, 20))
        s.set(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP, Rational(1, 10))
        s.set(CameraCharacteristics.CONTROL_MAX_REGIONS_AE, 1)
        s.set(CameraCharacteristics.CONTROL_MAX_REGIONS_AF, 1)
        s.set(CameraCharacteristics.FLASH_INFO_AVAILABLE, back)
        s.set(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, intArrayOf(0, 1))
        s.set(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM, 10f)
        if (back) s.set(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE, Range(0.6f, 30f))
        s.set(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL, 1023)
        s.set(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_PROC, 3)
        s.set(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_RAW, 1)
        s.set(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_PROC_STALLING, 1)
        return c
    }

    private fun pump(ms: Long = 400) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }

    @Test fun openWalkModesFlipAndResume() {
        ShadowLog.stream = System.out
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        val cm = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        shadowOf(cm).addCamera("0", chars(true))
        shadowOf(cm).addCamera("1", chars(false))

        val controller = Robolectric.buildActivity(CameraActivity::class.java).setup()
        val act = controller.get()
        val tv = act.findViewById<TextureView>(R.id.preview)
        tv.setSurfaceTexture(SurfaceTexture(false))
        tv.surfaceTextureListener?.onSurfaceTextureAvailable(tv.surfaceTexture!!, 1080, 1440)
        pump()
        val modes = act.findViewById<ModeSelectorView>(R.id.mode_selector)
        for (i in ShootingMode.entries.indices) {
            modes.onSelected!!.invoke(i)
            pump(250)
        }
        act.findViewById<android.view.View>(R.id.btn_flip).performClick(); pump()
        act.findViewById<android.view.View>(R.id.btn_flip).performClick(); pump()
        for (id in listOf(R.id.btn_flash, R.id.btn_timer, R.id.btn_grid, R.id.chip_hdr, R.id.chip_ai)) {
            act.findViewById<android.view.View>(id).performClick(); pump(50)
        }
        controller.pause().stop(); pump()
        controller.start().resume(); pump()
        val msg = act.findViewById<TextView>(R.id.tv_message).text.toString()
        println("Last message: $msg")
        println("Mode hint: " + act.findViewById<TextView>(R.id.tv_mode_hint).text)
        assertTrue(!act.isFinishing)
        controller.pause().stop().destroy()
    }
}
