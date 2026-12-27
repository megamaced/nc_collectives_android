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
import kotlinx.coroutines.CompletableDeferred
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
    private fun restoredDraft(): SavedStateHandle {
        coEvery { repository.getPage(PAGE_ID) } returns page("A's text", "A")
        coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
        val before = SavedStateHandle(mapOf(Destination.PageEdit.ARG_PAGE_ID to PAGE_ID))
        val first = editorFor(before)
        compose.waitForIdle()
        // On the main thread, where the screen drives the view model.
        compose.runOnIdle { first.onBodyChanged("my edit of A") }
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
        val handle = SavedStateHandle(
            mapOf(
                Destination.PageEdit.ARG_PAGE_ID to PAGE_ID,
                "pageEdit.draftBody" to "my edit of A",
                "pageEdit.seeded" to true,
            ),
        )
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

    /** An editor on "A's text" with [SaveOutcome.Conflict] waiting for its first save, which leaves the clock stopped on the notice. */
    private fun saveIntoAConflict(): PageEditViewModel {
        coEvery { repository.getPage(PAGE_ID) } returns page("A's text", "A")
        coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
        coEvery { repository.saveBody(any(), any(), any()) } returns SaveOutcome.Conflict
        val editor = editorFor(SavedStateHandle(mapOf(Destination.PageEdit.ARG_PAGE_ID to PAGE_ID)))
        compose.setContent { PageEditScreen(innerPadding = PaddingValues(), onClose = { closed++ }, viewModel = editor) }
        compose.waitForIdle()
        compose.runOnIdle { editor.onBodyChanged("my edit of A") }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        saveButton().performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText(compose.activity.getString(R.string.edit_saved_as_draft)).assertIsDisplayed()
        assertEquals("the notice is seen first", 0, closed)
        return editor
    }

    /** Past a long snackbar's ten seconds. */
    private fun waitOutTheNotice() {
        compose.mainClock.advanceTimeBy(15_000)
        compose.onNodeWithText(compose.activity.getString(R.string.edit_saved_as_draft)).assertDoesNotExist()
    }

    @Test
    fun aConflictedSave_closesOnceItsNoticeHasBeenSeen() {
        saveIntoAConflict()
        waitOutTheNotice()

        assertEquals(1, closed)
    }

    /** The text is kept on the page by then, so there is nothing to discard and nothing to ask. */
    @Test
    fun backUnderAConflictsNotice_closesWithoutAsking() {
        saveIntoAConflict()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.action_back)).performClick()
        compose.mainClock.advanceTimeBy(500)

        compose.onNodeWithText(compose.activity.getString(R.string.edit_discard_title)).assertDoesNotExist()
        assertEquals(1, closed)
    }

    /** More has been typed than the draft holds: that is what the question is about. */
    @Test
    fun backAfterTypingUnderAConflictsNotice_asks_andKeepEditingStays() {
        val editor = saveIntoAConflict()
        compose.runOnUiThread { editor.onBodyChanged("my edit of A, and more") }
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.action_back)).performClick()
        compose.mainClock.advanceTimeBy(500)
        // The dialog's window opens on the looper, not the frame clock.
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText(compose.activity.getString(R.string.edit_keep_editing)).performClick()
        waitOutTheNotice()

        assertEquals(0, closed)
    }

    @Test
    fun typingUnderAConflictsNotice_callsOffTheClose_andKeepsTheNotice() {
        val editor = saveIntoAConflict()
        compose.runOnUiThread { editor.onBodyChanged("my edit of A, and more") }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText(compose.activity.getString(R.string.edit_saved_as_draft)).assertIsDisplayed()
        waitOutTheNotice()

        assertEquals(0, closed)
        assertEquals("my edit of A, and more", editor.draftBody.value)
    }

    @Test
    fun keepEditingUnderAConflictsNotice_callsOffTheClose() {
        coEvery { repository.getPage(PAGE_ID) } returns page("A's text", "A")
        coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
        val answer = CompletableDeferred<SaveOutcome>()
        coEvery { repository.saveBody(any(), any(), any()) } coAnswers { answer.await() }
        val editor = editorFor(SavedStateHandle(mapOf(Destination.PageEdit.ARG_PAGE_ID to PAGE_ID)))
        compose.setContent { PageEditScreen(innerPadding = PaddingValues(), onClose = { closed++ }, viewModel = editor) }
        compose.waitForIdle()
        compose.runOnIdle { editor.onBodyChanged("my edit of A") }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        // Back while the save is out asks; the conflict then arrives under the question.
        compose.runOnUiThread { editor.save() }
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.action_back)).performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.runOnUiThread { answer.complete(SaveOutcome.Conflict) }
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText(compose.activity.getString(R.string.edit_keep_editing)).performClick()
        waitOutTheNotice()

        assertEquals(0, closed)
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
