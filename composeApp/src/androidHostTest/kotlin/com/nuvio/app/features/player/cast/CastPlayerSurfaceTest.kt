package com.nuvio.app.features.player.cast

import android.app.Application
import android.os.Looper
import android.view.ContextThemeWrapper
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.mediarouter.app.MediaRouteButton
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.features.player.PlayerToolbar
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w640dp-h360dp-land")
class CastPlayerSurfaceTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun toolbarWithCastButtonDraws() {
        compose.setContent { NuvioTheme { PlayerToolbar(isLocked = false, onLockToggle = {}, onBack = {}) } }
        compose.waitForIdle()
    }

    @Test
    fun surfaceNamesTheTv() {
        compose.setContent {
            NuvioTheme {
                CastPlayerSurface(
                    request = CastRequest("https://example.com/a.mp4", emptyMap(), null, null, "Film", null, null, 0L),
                    subtitleUrl = null,
                    playWhenReady = true,
                    modifier = Modifier.fillMaxSize(),
                    onControllerReady = {},
                    onSnapshot = {},
                )
            }
        }
        compose.onNodeWithText("Playing on your TV").assertIsDisplayed()
    }

    @Test
    fun castButtonOpensTheDevicePicker() {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).create()
        val activity = controller.get()
        activity.setTheme(androidx.appcompat.R.style.Theme_AppCompat_DayNight_NoActionBar)
        val button = MediaRouteButton(ContextThemeWrapper(activity, androidx.appcompat.R.style.Theme_AppCompat_NoActionBar))
        activity.setContentView(button)
        controller.start().postCreate(null).resume().visible()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(button.showDialog())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(activity.supportFragmentManager.fragments.isNotEmpty())
    }

    @Test
    fun contentTypeFollowsTheFileName() {
        assertEquals("video/x-matroska", castContentType("http://127.0.0.1:9/stream", null, "Film.2024.mkv"))
        assertEquals("application/x-mpegURL", castContentType("https://example.com/a/index.m3u8?t=1", null, null))
        assertEquals("video/mp4", castContentType("https://example.com/dl/abc", null, null))
    }

    @Test
    fun onlyPhoneAddressesNeedThePhone() {
        assertTrue(isPhoneOnlySource("http://127.0.0.1:8080/stream"))
        assertTrue(isPhoneOnlySource("file:///data/film.mp4"))
        assertFalse(isPhoneOnlySource("https://example.com/film.mp4"))
    }
}
