package com.nuvio.app.features.player.cast

import android.app.Application
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.features.streams.EpisodesButton
import com.nuvio.app.navigation.DetailRoute
import com.nuvio.app.navigation.NuvioNavigator
import com.nuvio.app.navigation.StreamRoute
import com.nuvio.app.navigation.TabsRoute
import com.nuvio.app.openEpisodes
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OpenEpisodesTest {
    @get:Rule
    val compose = createComposeRule()

    private val streams = StreamRoute(launchId = 5, title = "Show")
    private val show = DetailRoute(type = "series", id = "tt1", title = "Show")

    @Test
    fun buttonIsShownAndCanBePressed() {
        var presses = 0
        compose.setContent { NuvioTheme { EpisodesButton(onClick = { presses++ }) } }
        compose.onNodeWithText("Episodes").assertIsDisplayed().assertHasClickAction().performClick()
        assertEquals(1, presses)
    }

    @Test
    fun fromContinueWatchingTheShowTakesThePlaceOfTheStreams() {
        val stack = NavBackStack<NavKey>(TabsRoute, streams)
        val navigator = NuvioNavigator(stack)
        navigator.openEpisodes(streams, show)
        // A second press during the change must do nothing.
        navigator.openEpisodes(streams, show)
        assertEquals(listOf<NavKey>(TabsRoute, show), stack.toList())
    }

    @Test
    fun fromTheShowItGoesBackToIt() {
        val stack = NavBackStack<NavKey>(TabsRoute, show, streams)
        NuvioNavigator(stack).openEpisodes(streams, show.copy(title = "Other name"))
        assertEquals(listOf<NavKey>(TabsRoute, show), stack.toList())
    }
}
