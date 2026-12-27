package com.megamaced.nccollectives.ui.screen.page

import androidx.lifecycle.SavedStateHandle
import com.megamaced.nccollectives.R
import com.megamaced.nccollectives.data.api.ApiResult
import com.megamaced.nccollectives.data.api.AppFailure
import com.megamaced.nccollectives.data.api.Failure
import com.megamaced.nccollectives.domain.model.DraftBase
import com.megamaced.nccollectives.domain.model.Page
import com.megamaced.nccollectives.domain.model.SaveOutcome
import com.megamaced.nccollectives.domain.repository.AttachmentRepository
import com.megamaced.nccollectives.domain.repository.PageRepository
import com.megamaced.nccollectives.ui.navigation.Destination
import com.megamaced.nccollectives.util.uiText
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * Issue #57: the native editor saves its draft against what it was seeded
 * from, which it keeps beside the draft — across process death too, when
 * coming back revalidates the page and moves the cache on.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PageEditDraftBaseTest {
    private val dispatcher = StandardTestDispatcher()
    private val repository = mockk<PageRepository>(relaxed = true)
    private val attachments = mockk<AttachmentRepository>(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        coEvery { repository.saveBody(any(), any(), any()) } returns SaveOutcome.Saved
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun cachedAs(
        body: String,
        etag: String,
    ) {
        coEvery { repository.getPage(PAGE_ID) } returns page(body, etag)
    }

    @Test
    fun aDraftRestoredAfterProcessDeathIsSavedAgainstTheVersionItWasWrittenFrom() =
        runTest(dispatcher) {
            cachedAs("A's text", "A")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
            val before = SavedStateHandle(mapOf(Destination.PageEdit.ARG_PAGE_ID to PAGE_ID))
            val first = PageEditViewModel(before, repository, attachments)
            advanceUntilIdle()
            first.onBodyChanged("my edit of A")

            // The process dies; meanwhile someone else saves version B, and
            // coming back revalidates the page onto it.
            val restored = SavedStateHandle(before.keys().associateWith { before.get<Any?>(it) })
            cachedAs("B's text", "B")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(true)
            val editor = PageEditViewModel(restored, repository, attachments)
            advanceUntilIdle()
            editor.save()
            advanceUntilIdle()

            coVerify { repository.saveBody(PAGE_ID, "my edit of A", DraftBase.of("A's text", "A")) }
        }

    @Test
    fun onceASaveLands_theNextIsAgainstTheTextItSent() =
        runTest(dispatcher) {
            cachedAs("A's text", "A")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
            val editor = PageEditViewModel(SavedStateHandle(mapOf(Destination.PageEdit.ARG_PAGE_ID to PAGE_ID)), repository, attachments)
            advanceUntilIdle()
            editor.onBodyChanged("first")
            editor.save()
            advanceUntilIdle()
            editor.onBodyChanged("second")
            editor.save()
            advanceUntilIdle()

            coVerify { repository.saveBody(PAGE_ID, "first", DraftBase.of("A's text", "A")) }
            coVerify { repository.saveBody(PAGE_ID, "second", DraftBase.of("first", null)) }
        }

    @Test
    fun aDraftFilledWithAQueuedEdit_isBasedOnItsTextAndNoServerVersion() =
        runTest(dispatcher) {
            coEvery { repository.getPage(PAGE_ID) } returns page("Queued A", "A", fromQueue = true)
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
            val editor = PageEditViewModel(SavedStateHandle(mapOf(Destination.PageEdit.ARG_PAGE_ID to PAGE_ID)), repository, attachments)
            advanceUntilIdle()
            editor.onBodyChanged("Queued A, edited")
            editor.save()
            advanceUntilIdle()

            coVerify { repository.saveBody(PAGE_ID, "Queued A, edited", DraftBase.of("Queued A", null)) }
        }

    @Test
    fun anEditQueuedDuringRevalidationIsUsedToSeedTheEditor() =
        runTest(dispatcher) {
            cachedAs("A's text", "A")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } coAnswers {
                coEvery { repository.getPage(PAGE_ID) } returns page("Queued A", "A", fromQueue = true)
                ApiResult.Success(false)
            }
            val editor = PageEditViewModel(SavedStateHandle(mapOf(Destination.PageEdit.ARG_PAGE_ID to PAGE_ID)), repository, attachments)
            advanceUntilIdle()

            assertEquals("Queued A", editor.draftBody.value)
        }

    // --- Nothing to edit -----------------------------------------------------------

    private fun editorFor(handle: SavedStateHandle = SavedStateHandle(mapOf(Destination.PageEdit.ARG_PAGE_ID to PAGE_ID))) =
        PageEditViewModel(handle, repository, attachments)

    @Test
    fun aPageWhoseBodyFailedToLoad_isNotEditable_untilARetryGetsIt() =
        runTest(dispatcher) {
            // On the server, never opened here, and the body can't be had.
            coEvery { repository.getPage(PAGE_ID) } returns page(null, null)
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.NetworkError(IOException("offline"))
            val editor = editorFor()
            advanceUntilIdle()

            assertNotNull(editor.uiState.value.loadError)
            editor.save()
            advanceUntilIdle()
            coVerify(exactly = 0) { repository.saveBody(any(), any(), any()) }

            // The retry gets it.
            coEvery { repository.getPage(PAGE_ID) } returns page("Server text", "S")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(true)
            editor.retryLoad()
            advanceUntilIdle()
            assertNull(editor.uiState.value.loadError)
            editor.onBodyChanged("Server text, edited")
            editor.save()
            advanceUntilIdle()
            coVerify { repository.saveBody(PAGE_ID, "Server text, edited", DraftBase.of("Server text", "S")) }
        }

    @Test
    fun aLoadWhoseAnswerWasNotKept_leavingNoBody_isNotEditable() =
        runTest(dispatcher) {
            // The GET succeeded, but a sync moved the page while it was out,
            // so its answer wasn't stored.
            coEvery { repository.getPage(PAGE_ID) } returns page(null, null)
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
            val editor = editorFor()
            advanceUntilIdle()

            assertNotNull(editor.uiState.value.loadError)
            editor.save()
            advanceUntilIdle()
            coVerify(exactly = 0) { repository.saveBody(any(), any(), any()) }
        }

    @Test
    fun aDraftRestoredWithItsBase_staysEditable_whenTheBodyCantBeLoaded() =
        runTest(dispatcher) {
            cachedAs("A's text", "A")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
            val before = SavedStateHandle(mapOf(Destination.PageEdit.ARG_PAGE_ID to PAGE_ID))
            editorFor(before).also { advanceUntilIdle() }.onBodyChanged("my edit of A")

            // The process dies; coming back, the cache has no body and the
            // server can't be reached.
            val restored = SavedStateHandle(before.keys().associateWith { before.get<Any?>(it) })
            coEvery { repository.getPage(PAGE_ID) } returns page(null, null)
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.NetworkError(IOException("offline"))
            val editor = editorFor(restored)
            advanceUntilIdle()

            assertNull(editor.uiState.value.loadError)
            assertTrue("closing would lose it", editor.hasUnsavedChanges.value)
            editor.save()
            advanceUntilIdle()
            coVerify { repository.saveBody(PAGE_ID, "my edit of A", DraftBase.of("A's text", "A")) }
        }

    @Test
    fun afterAConflict_saveStaysEnabled_andIsTriedAgainAgainstTheSameBase_mayReplaceItsDraft() =
        runTest(dispatcher) {
            cachedAs("A's text", "A")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
            coEvery { repository.saveBody(any(), any(), any()) } returns SaveOutcome.Conflict
            val editor = editorFor()
            advanceUntilIdle()
            editor.onBodyChanged("my edit of A")
            editor.save()
            advanceUntilIdle()

            assertTrue(editor.canSave.value)
            coEvery { repository.saveBody(any(), any(), any()) } returns SaveOutcome.Saved
            editor.save()
            advanceUntilIdle()
            val base = DraftBase.of("A's text", "A")
            coVerifyOrder {
                repository.saveBody(PAGE_ID, "my edit of A", base)
                repository.saveBody(PAGE_ID, "my edit of A", base.copy(keptDraftDigest = DraftBase.digestOf("my edit of A")))
            }
        }

    @Test
    fun aConflictAfterALandedSave_isTriedAgainAgainstThatSavesText() =
        runTest(dispatcher) {
            cachedAs("A's text", "A")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
            val editor = editorFor()
            advanceUntilIdle()
            editor.onBodyChanged("first")
            editor.save()
            advanceUntilIdle()
            coEvery { repository.saveBody(any(), any(), any()) } returns SaveOutcome.Conflict
            editor.onBodyChanged("second")
            editor.save()
            advanceUntilIdle()
            editor.save()
            advanceUntilIdle()

            val base = DraftBase.of("first", null)
            coVerifyOrder {
                repository.saveBody(PAGE_ID, "second", base)
                repository.saveBody(PAGE_ID, "second", base.copy(keptDraftDigest = DraftBase.digestOf("second")))
            }
        }

    @Test
    fun textTypedWhileASaveIsOut_keepsTheEditorOpen_unsaved() =
        runTest(dispatcher) {
            cachedAs("A's text", "A")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
            val editor = editorFor()
            advanceUntilIdle()
            editor.onBodyChanged("sent")
            coEvery { repository.saveBody(any(), any(), any()) } coAnswers {
                editor.onBodyChanged("sent, and more")
                SaveOutcome.Saved
            }
            editor.save()
            advanceUntilIdle()

            assertTrue(editor.hasUnsavedChanges.value)
            assertFalse("closing would lose it", editor.uiState.value.saveSucceeded)
            assertFalse(editor.uiState.value.isSaving)

            // Saved in turn, on top of the text already stored, it closes.
            coEvery { repository.saveBody(any(), any(), any()) } returns SaveOutcome.Saved
            editor.save()
            advanceUntilIdle()
            coVerify { repository.saveBody(PAGE_ID, "sent, and more", DraftBase.of("sent", null)) }
            assertTrue(editor.uiState.value.saveSucceeded)
        }

    @Test
    fun aSaveThatConflicted_whileMoreWasTyped_saysSo_andKeepsTheEditorOpen() =
        runTest(dispatcher) {
            cachedAs("A's text", "A")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
            val editor = editorFor()
            advanceUntilIdle()
            editor.onBodyChanged("sent")
            coEvery { repository.saveBody(any(), any(), any()) } coAnswers {
                editor.onBodyChanged("sent, and more")
                SaveOutcome.Conflict
            }
            editor.save()
            advanceUntilIdle()

            assertNotNull(editor.uiState.value.saveNotice)
            assertFalse(editor.uiState.value.saveSucceeded)
        }

    @Test
    fun keepEditing_whileASaveIsOut_keepsTheEditorOpen() =
        runTest(dispatcher) {
            cachedAs("A's text", "A")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
            val editor = editorFor()
            advanceUntilIdle()
            editor.onBodyChanged("sent")
            coEvery { repository.saveBody(any(), any(), any()) } coAnswers {
                editor.keepEditing()
                SaveOutcome.Saved
            }
            editor.save()
            advanceUntilIdle()

            assertFalse(editor.uiState.value.saveSucceeded)
            assertFalse("it is all stored", editor.hasUnsavedChanges.value)
        }

    @Test
    fun aSaveRefusedForAWaitingDraft_keepsTheEditorOpen_andSaysWhy() =
        runTest(dispatcher) {
            cachedAs("A's text", "A")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
            coEvery { repository.saveBody(any(), any(), any()) } returns SaveOutcome.Error(Failure.App(AppFailure.DraftWaiting))
            val editor = editorFor()
            advanceUntilIdle()
            editor.onBodyChanged("my edit of A")
            editor.save()
            advanceUntilIdle()

            assertEquals(uiText(R.string.edit_draft_waiting), editor.uiState.value.saveError)
            assertNull("not reported as kept", editor.uiState.value.saveNotice)
            assertFalse(editor.uiState.value.saveSucceeded)
            assertTrue(editor.hasUnsavedChanges.value)
        }

    @Test
    fun aDraftRestoredAfterItsSaveConflicted_keepsItsBase_andIsSavedAgainstIt() =
        runTest(dispatcher) {
            cachedAs("A's text", "A")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
            coEvery { repository.saveBody(any(), any(), any()) } returns SaveOutcome.Conflict
            val before = SavedStateHandle(mapOf(Destination.PageEdit.ARG_PAGE_ID to PAGE_ID))
            val first = editorFor(before)
            advanceUntilIdle()
            first.onBodyChanged("my edit of A")
            first.save()
            advanceUntilIdle()

            // The process dies while the conflict notice is up. Coming back
            // loads version B; the draft is still written from A.
            val restored = SavedStateHandle(before.keys().associateWith { before.get<Any?>(it) })
            cachedAs("B's text", "B")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(true)
            val editor = editorFor(restored)
            advanceUntilIdle()

            assertEquals("my edit of A", editor.draftBody.value)
            assertFalse(editor.uiState.value.draftWithoutBase)
            assertTrue(editor.canSave.value)
            editor.save()
            advanceUntilIdle()
            val base = DraftBase.of("A's text", "A").copy(keptDraftDigest = DraftBase.digestOf("my edit of A"))
            coVerify { repository.saveBody(PAGE_ID, "my edit of A", base) }
        }

    @Test
    fun aDraftRestoredAfterItsSaveLanded_isShown_andSavedAgainstThatSavesText() =
        runTest(dispatcher) {
            cachedAs("A's text", "A")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
            val before = SavedStateHandle(mapOf(Destination.PageEdit.ARG_PAGE_ID to PAGE_ID))
            val first = editorFor(before)
            advanceUntilIdle()
            first.onBodyChanged("my edit of A")
            first.save()
            advanceUntilIdle()

            // The process dies after the save landed, before the editor
            // closed. Coming back loads version B; what is typed next still
            // carries on from the text saved.
            val restored = SavedStateHandle(before.keys().associateWith { before.get<Any?>(it) })
            cachedAs("B's text", "B")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(true)
            val editor = editorFor(restored)
            advanceUntilIdle()

            assertEquals("the draft is still shown", "my edit of A", editor.draftBody.value)
            assertFalse("it is stored", editor.hasUnsavedChanges.value)
            editor.onBodyChanged("my edit of A, and more")
            editor.save()
            advanceUntilIdle()
            coVerify { repository.saveBody(PAGE_ID, "my edit of A, and more", DraftBase.of("my edit of A", null)) }
        }

    @Test
    fun aDraftRestoredWithoutABase_isShown_butNeverSavedAgainstTheVersionLoadedNow() =
        runTest(dispatcher) {
            cachedAs("B's text", "B")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(true)
            val editor = editorFor(
                SavedStateHandle(
                    mapOf(
                        Destination.PageEdit.ARG_PAGE_ID to PAGE_ID,
                        "pageEdit.draftBody" to "my edit of A",
                        "pageEdit.seeded" to true,
                    ),
                ),
            )
            advanceUntilIdle()

            assertEquals("the draft is still shown", "my edit of A", editor.draftBody.value)
            assertTrue(editor.uiState.value.draftWithoutBase)
            assertNull(editor.uiState.value.loadError)
            assertFalse(editor.canSave.value)
            assertTrue("closing would lose it", editor.hasUnsavedChanges.value)
            editor.save()
            advanceUntilIdle()
            coVerify(exactly = 0) { repository.saveBody(any(), any(), any()) }
        }

    @Test
    fun anUneditedBody_hasNoUnsavedChanges_andAnEditedOneHas() =
        runTest(dispatcher) {
            cachedAs("A's text", "A")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.Success(false)
            val editor = editorFor()
            advanceUntilIdle()

            assertFalse(editor.hasUnsavedChanges.value)
            editor.onBodyChanged("A's text, edited")
            advanceUntilIdle()
            assertTrue(editor.hasUnsavedChanges.value)
            editor.save()
            advanceUntilIdle()
            assertFalse("saved", editor.hasUnsavedChanges.value)
        }

    @Test
    fun aNewPage_isEditable_onceItsEmptyBodyLoads() =
        runTest(dispatcher) {
            // Just created: the row is cached, its body not fetched yet.
            coEvery { repository.getPage(PAGE_ID) } returns page(null, null)
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } coAnswers {
                coEvery { repository.getPage(PAGE_ID) } returns page("", "E")
                ApiResult.Success(true)
            }
            val editor = editorFor()
            advanceUntilIdle()

            assertNull(editor.uiState.value.loadError)
            editor.onBodyChanged("First words")
            editor.save()
            advanceUntilIdle()
            coVerify { repository.saveBody(PAGE_ID, "First words", DraftBase.of("", "E")) }
        }

    @Test
    fun aCachedEmptyPage_staysEditableOffline() =
        runTest(dispatcher) {
            cachedAs("", "E")
            coEvery { repository.refreshBodyIfChanged(PAGE_ID) } returns ApiResult.NetworkError(IOException("offline"))
            val editor = editorFor()
            advanceUntilIdle()

            assertNull(editor.uiState.value.loadError)
            editor.onBodyChanged("Offline words")
            editor.save()
            advanceUntilIdle()
            coVerify { repository.saveBody(PAGE_ID, "Offline words", DraftBase.of("", "E")) }
        }

    private fun page(
        body: String?,
        etag: String?,
        fromQueue: Boolean = false,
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
        bodyFromQueue = fromQueue,
        draftBodyMd = null,
    )

    private companion object {
        const val PAGE_ID = 12L
    }
}
