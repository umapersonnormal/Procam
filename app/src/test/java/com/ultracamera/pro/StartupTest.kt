package com.ultracamera.pro

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.ultracamera.pro.ui.CameraActivity
import com.ultracamera.pro.ui.gallery.GalleryActivity
import com.ultracamera.pro.ui.settings.HardwareReportActivity
import com.ultracamera.pro.ui.settings.SettingsActivity
import com.ultracamera.pro.ui.settings.TextAssetActivity
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Launches each screen through its full lifecycle to catch startup crashes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StartupTest {
    private fun grant() {
        shadowOf(ApplicationProvider.getApplicationContext<Application>())
            .grantPermissions(Manifest.permission.CAMERA, Manifest.permission.READ_MEDIA_IMAGES)
    }

    @Test fun cameraActivityStarts() {
        grant()
        val c = Robolectric.buildActivity(CameraActivity::class.java).setup()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        c.pause().stop().destroy()
    }

    @Test fun cameraActivityStartsWithoutPermission() {
        Robolectric.buildActivity(CameraActivity::class.java).setup().pause().stop().destroy()
    }

    @Test fun galleryStarts() { grant(); Robolectric.buildActivity(GalleryActivity::class.java).setup().destroy() }
    @Test fun settingsStarts() { Robolectric.buildActivity(SettingsActivity::class.java).setup().destroy() }
    @Test fun licensesStart() { Robolectric.buildActivity(TextAssetActivity::class.java).setup().destroy() }
    @Test fun hardwareReportStarts() { Robolectric.buildActivity(HardwareReportActivity::class.java).setup().destroy() }
}
