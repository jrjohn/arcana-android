package com.example.arcana.ui.screens

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.example.arcana.domain.model.ChangeType
import com.example.arcana.domain.model.UserChange
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UnsentChangesCardTest {

    @get:Rule
    val compose = createComposeRule()

    private val clicks = mutableListOf<String>()

    private fun show(waiting: Int, refused: List<UserChange> = emptyList()) = compose.setContent {
        UnsentChangesCard(waiting, refused, onRetry = { clicks += "retry" }, onDiscard = { clicks += "discard" })
    }

    @Test
    fun `nothing is shown when the server has everything`() {
        show(waiting = 0)
        compose.onNodeWithText("waiting to sync", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test
    fun `waiting changes are counted and need no decision`() {
        show(waiting = 2)
        compose.onNodeWithText("2 changes waiting to sync").assertIsDisplayed()
        compose.onNodeWithText("Discard").assertDoesNotExist()
    }

    @Test
    fun `refused changes are listed with the status and both choices`() {
        show(
            waiting = 0,
            refused = listOf(
                UserChange(userId = 1, type = ChangeType.UPDATE, name = "Ada Lovelace", refusedCode = 422),
                UserChange(userId = 7, type = ChangeType.DELETE, refusedCode = 403)
            )
        )
        compose.onNodeWithText("The server refused 2 changes").assertIsDisplayed()
        compose.onNodeWithText("Update Ada Lovelace · HTTP 422").assertIsDisplayed()
        compose.onNodeWithText("Delete 7 · HTTP 403").assertIsDisplayed()

        compose.onNodeWithText("Retry").performClick()
        compose.onNodeWithText("Discard").performClick()
        assertEquals(listOf("retry", "discard"), clicks)
    }
}
