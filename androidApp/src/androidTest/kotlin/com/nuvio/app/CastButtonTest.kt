package com.nuvio.app

import android.content.Intent
import android.view.ContextThemeWrapper
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.mediarouter.app.MediaRouteButton
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastContext
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CastButtonTest {
    /** Built the way PlatformCastButton builds it, over the app's own activity and theme. */
    @Test
    fun castButtonOpensTheDevicePicker() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext
        val activity = instrumentation.startActivitySync(
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as AppCompatActivity
        Thread.sleep(5_000)
        instrumentation.runOnMainSync {
            assertNotNull(CastContext.getSharedInstance(app))
            val themed = ContextThemeWrapper(activity, androidx.appcompat.R.style.Theme_AppCompat_NoActionBar)
            val button = MediaRouteButton(themed)
            CastButtonFactory.setUpMediaRouteButton(app, button)
            activity.addContentView(button, ViewGroup.LayoutParams(150, 150))
            button.post { assertTrue(button.showDialog()) }
        }
        Thread.sleep(3_000)
        instrumentation.runOnMainSync {
            assertTrue(activity.supportFragmentManager.fragments.isNotEmpty())
        }
    }
}
