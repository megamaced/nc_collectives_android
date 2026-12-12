package com.megamaced.nccollectives.ui.screen.page

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.megamaced.nccollectives.R
import com.megamaced.nccollectives.data.api.ApiResult
import com.megamaced.nccollectives.domain.model.Page
import com.megamaced.nccollectives.domain.model.SaveOutcome
import com.megamaced.nccollectives.domain.repository.AttachmentRepository
import com.megamaced.nccollectives.domain.repository.PageRepository
import com.megamaced.nccollectives.ui.navigation.Destination
import io.mockk.coEvery
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

/**
 * Back in the plain editor asks before closing over text that would be lost,
 * measured against the base the draft was seeded from rather than the body
 * loaded this time: a draft restored across a restart, offline, has a base
 * but no loaded body.
 */
@RunWith(AndroidJUnit4::class)
class PageEditBackTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val repository = mockk<PageRepository>(relaxed = true)
    private val attachments = mockk<AttachmentRepository>(relaxed = true)
    private var closed = 0

    private fun editorFor(handle: SavedStateHandle) = PageEditViewModel(handle, repository, attachments)

    /** A draft of "A's text", edited, as the handle holds it after process death. */
    private fun restoredDraft(saveOutcome: SaveOutcome? = null): SavedStateHandle {
        coEvery { repository.getPage(PAGE_ID) } returns page("A's text", "A")
        coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
        val before = SavedStateHandle(mapOf(Destination.PageEdit.ARG_PAGE_ID to PAGE_ID))
        val first = editorFor(before)
        compose.waitForIdle()
        // On the main thread, where the screen drives the view model.
        compose.runOnIdle { first.onBodyChanged("my edit of A") }
        if (saveOutcome != null) {
            coEvery { repository.saveBody(any(), any(), any()) } returns saveOutcome
            compose.runOnIdle { first.save() }
            compose.waitForIdle()
        }
        return compose.runOnIdle { SavedStateHandle(before.keys().associateWith { before.get<Any?>(it) }) }
    }

    private fun show(handle: SavedStateHandle) {
        val editor = editorFor(handle)
        compose.setContent { PageEditScreen(innerPadding = PaddingValues(), onClose = { closed++ }, viewModel = editor) }
        compose.waitForIdle()
    }

    private fun saveButton() = compose.onNodeWithContentDescription(compose.activity.getString(R.string.action_save))

    private fun pressBack() {
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.action_back)).performClick()
        compose.waitForIdle()
    }

    @Test
    fun aDraftRestoredOfflineWithItsBase_asksBeforeClosing() {
        val handle = restoredDraft()
        // Offline, and the cache has no body to compare the draft with.
        coEvery { repository.getPage(PAGE_ID) } returns page(null, null)
        coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.NetworkError(IOException("offline"))

        show(handle)
        saveButton().assertIsEnabled()
        pressBack()

        compose.onNodeWithText(compose.activity.getString(R.string.edit_discard_title)).assertIsDisplayed()
        assertEquals(0, closed)
    }

    @Test
    fun aDraftRestoredWithoutABase_asksBeforeClosing_andCantBeSaved() {
        val handle = restoredDraft(saveOutcome = SaveOutcome.Saved)
        coEvery { repository.getPage(PAGE_ID) } returns page("B's text", "B")
        coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(true)

        show(handle)
        saveButton().assertIsNotEnabled()
        pressBack()

        compose.onNodeWithText(compose.activity.getString(R.string.edit_discard_title)).assertIsDisplayed()
        assertEquals(0, closed)
    }

    @Test
    fun anUneditedPage_closesOnBack() {
        coEvery { repository.getPage(PAGE_ID) } returns page("A's text", "A")
        coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)

        show(SavedStateHandle(mapOf(Destination.PageEdit.ARG_PAGE_ID to PAGE_ID)))
        pressBack()

        assertEquals(1, closed)
    }

    private fun page(
        body: String?,
        etag: String?,
    ) = Page(
        id = PAGE_ID,
        collectiveId = 1,
        parentId = 0,
        title = "Page",
        emoji = null,
        tags = emptyList(),
        subpageOrder = emptyList(),
        isFullWidth = false,
        trashed = false,
        serverTimestamp = 0,
        size = 0,
        fileName = "Page.md",
        filePath = "",
        collectivePath = "",
        linkedPageIds = emptyList(),
        lastUserDisplayName = "",
        bodyMd = body,
        bodyTimestamp = 100L,
        bodyEtag = etag,
        bodyFromQueue = false,
        draftBodyMd = null,
    )

    private companion object {
        const val PAGE_ID = 12L
    }
}
