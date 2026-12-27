package com.megamaced.nccollectives.ui.screen.page

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.megamaced.nccollectives.R
import com.megamaced.nccollectives.data.api.AppFailure
import com.megamaced.nccollectives.data.api.Failure
import com.megamaced.nccollectives.data.api.userMessage
import com.megamaced.nccollectives.domain.model.DraftBase
import com.megamaced.nccollectives.domain.model.SaveOutcome
import com.megamaced.nccollectives.domain.repository.AttachmentRepository
import com.megamaced.nccollectives.domain.repository.PageRepository
import com.megamaced.nccollectives.ui.navigation.Destination
import com.megamaced.nccollectives.util.UiText
import com.megamaced.nccollectives.util.uiText
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class PageEditUiState(
    val title: String = "",
    val initialBody: String? = null,
    val isLoadingBody: Boolean = false,
    val isSaving: Boolean = false,
    val saveError: UiText? = null,
    /**
     * The text in the editor is stored, so the editor should close, once
     * [saveNotice] has been seen. Withdrawn when the user carries on editing.
     */
    val saveSucceeded: Boolean = false,
    /**
     * Message that has to be seen *before* the editor closes — currently
     * only the conflict-became-a-draft case. The screen holds the close
     * until [PageEditViewModel.noticeShown] clears it (B-79).
     */
    val saveNotice: UiText? = null,
    /**
     * Why there is nothing to edit: the page's body couldn't be loaded, and
     * no draft with its base was kept. Shown in place of the editor, with a
     * retry.
     */
    val loadError: UiText? = null,
    /**
     * The editor holds a draft kept across a restart with nothing to save it
     * against: the version it was written from is unknown, so it can't be
     * saved over the page. Shown, and copyable, but not saveable.
     */
    val draftWithoutBase: Boolean = false,
)

@HiltViewModel
class PageEditViewModel
    @Inject
    constructor(
        private val savedStateHandle: SavedStateHandle,
        private val repository: PageRepository,
        private val attachmentRepository: AttachmentRepository,
    ) : ViewModel() {
        private val pageId: Long = checkNotNull(
            savedStateHandle.get<Long>(Destination.PageEdit.ARG_PAGE_ID),
        )

        private val _uiState = MutableStateFlow(PageEditUiState())
        val uiState: StateFlow<PageEditUiState> = _uiState.asStateFlow()

        private val _imageBaseUrl = MutableStateFlow<String?>(null)
        val imageBaseUrl: StateFlow<String?> = _imageBaseUrl.asStateFlow()

        /**
         * The editor's live text — the authoritative copy of what the user
         * has typed.
         *
         * B-71: it used to be a `remember { mutableStateOf(TextFieldValue()) }`
         * inside `PageEditScreen`. `MainActivity` declares no
         * `android:configChanges`, so a rotation — or a dark-mode toggle, a
         * font-size change, a multi-window resize — destroyed the activity and
         * reset the field to "", while this ViewModel (scoped to the nav
         * entry) survived holding the original `initialBody`; the seeding pass
         * then re-applied the *pre-edit* body over the top. The user's typing
         * was gone silently, and because the field matched `initialBody`
         * again, `hasUnsavedChanges` reported nothing to discard.
         *
         * `SavedStateHandle` rather than a plain `MutableStateFlow` so the
         * draft also survives process death, which is routine while the
         * camera app is in front.
         */
        val draftBody: StateFlow<String> = savedStateHandle.getStateFlow(KEY_DRAFT, "")

        private val baseDigest: StateFlow<String?> = savedStateHandle.getStateFlow<String?>(KEY_BASE_DIGEST, null)

        /**
         * Whether the buffer has something to be saved against: a body as
         * loaded or cached, "" included, a draft restored with its base, or
         * the text of a save that landed. Without one, a save would pair the
         * buffer with a version it never saw.
         */
        val canSave: StateFlow<Boolean> =
            baseDigest
                .map { it != null }
                .stateIn(viewModelScope, SharingStarted.Eagerly, false)

        /**
         * Whether closing would lose text: measured against the base the
         * buffer was seeded from, which a draft restored across a restart
         * keeps even when the cache has no body to compare with.
         */
        val hasUnsavedChanges: StateFlow<Boolean> =
            combine(draftBody, baseDigest, savedStateHandle.getStateFlow(KEY_SEEDED, false)) { draft, base, seeded ->
                // Filled, with nothing to save it against: the text is only here.
                if (base == null) seeded else DraftBase.digestOf(draft) != base
            }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

        /** Whether the save under way should close the editor; see [keepEditing]. */
        private var closeAfterSave = true

        init {
            // Its own coroutine, so loading the body never waits on it. A
            // state flow drops an unchanged value, so the preview only
            // re-renders when the base actually changes.
            viewModelScope.launch {
                attachmentRepository.attachmentsBaseUrl(pageId).collect { _imageBaseUrl.value = it }
            }
            loadBody()
        }

        /** Load the body again, after [PageEditUiState.loadError]. */
        fun retryLoad() {
            if (_uiState.value.isLoadingBody) return
            loadBody()
        }

        private fun loadBody() {
            viewModelScope.launch {
                // R-37: keep the spinner up across both getPage AND fetchBody,
                // and stage `initialBody` exactly once at the end. The
                // previous shape staged a null body first (no spinner up
                // yet) and then overwrote it when fetchBody returned — a
                // user typing in that brief gap would see their text vanish
                // when the body arrived.
                _uiState.update { it.copy(isLoadingBody = true, loadError = null) }
                val pageExists = repository.getPage(pageId) != null
                // B-58: revalidate rather than fetching only when the body is
                // missing. Editing a stale body is worse than viewing one —
                // the save carries the stale etag, the server rejects it on
                // `If-Match`, and the user's work lands in a conflict draft
                // they then have to resolve by hand. Cheap: an unchanged page
                // is a 304.
                val refreshed = if (pageExists) repository.refreshBodyIfChanged(pageId) else null
                // A save or queued edit can change what is editable even if this GET didn't write the cache.
                val current = if (pageExists) repository.getPage(pageId) else null
                seedDraft(current?.bodyMd, current?.takeUnless { it.bodyFromQueue }?.bodyEtag)
                // A failed revalidation over a cached body is the offline
                // case, and the editor still works there: the save path
                // queues the edit for `EditFlushWorker`. Without a body, a
                // GET that failed and one whose answer wasn't kept (a sync
                // moved the page while it was out) leave nothing to edit.
                // A draft kept across a restart is never re-seeded, so it is
                // saveable only with the base it was written from; one
                // without is shown, not saved.
                val hasBase = savedStateHandle.get<String>(KEY_BASE_DIGEST) != null
                val withoutBase = !hasBase && savedStateHandle.get<Boolean>(KEY_SEEDED) == true
                _uiState.update {
                    it.copy(
                        title = current?.title.orEmpty(),
                        initialBody = current?.bodyMd,
                        isLoadingBody = false,
                        loadError = if (hasBase || withoutBase) null else refreshed?.userMessage() ?: uiText(R.string.edit_body_not_loaded),
                        draftWithoutBase = withoutBase,
                    )
                }
            }
        }

        /**
         * Fill the editor with the loaded body, once.
         *
         * The old guard was `fieldValue.text.isEmpty()`, which isn't a
         * seeded/not-seeded test at all: a user who selected everything and
         * deleted it looks exactly like a screen that has never been seeded,
         * and got the pre-edit body poured back in. Only an explicit flag can
         * tell the two apart, and it is persisted next to the draft so it
         * survives the same restarts the draft does.
         *
         * Nothing is seeded until there is a body to seed with — a failed
         * fetch with no cached copy leaves the editor untouched, as before.
         */
        private fun seedDraft(
            body: String?,
            etag: String?,
        ) {
            if (body == null) return
            if (savedStateHandle.get<Boolean>(KEY_SEEDED) == true) return
            val base = DraftBase.of(body, etag)
            savedStateHandle[KEY_DRAFT] = body
            savedStateHandle[KEY_BASE_ETAG] = base.etag
            savedStateHandle[KEY_BASE_DIGEST] = base.textDigest
            savedStateHandle[KEY_SEEDED] = true
        }

        /**
         * Stage an attachment captured or picked from the editor. The transfer
         * itself is `AttachmentUploadWorker`'s job; the row appears in the
         * picker sheet as PENDING straight away.
         *
         * B-73: this lives here rather than being reached through
         * `AttachmentsViewModel` so that `PageEditScreen` can register its
         * activity-result launchers unconditionally without constructing that
         * ViewModel — which refreshes the attachment list over the network in
         * its `init` — on every editor open. The sheet still builds it, lazily,
         * for the listing.
         */
        fun enqueueAttachment(
            uri: Uri,
            suggestedName: String,
            contentType: String?,
        ) {
            viewModelScope.launch {
                attachmentRepository.enqueueUpload(pageId, uri, suggestedName, contentType)
            }
        }

        /** The user edited the buffer (typing, or a toolbar action). */
        fun onBodyChanged(body: String) {
            // Typing is itself proof the editor is live, so latch the flag: if
            // the body fetch is still in flight it must not overwrite what the
            // user has already put in.
            savedStateHandle[KEY_SEEDED] = true
            // Text typed after a save was sent isn't in what it stored, so
            // closing on that save would lose it.
            if (body != draftBody.value) keepEditing()
            savedStateHandle[KEY_DRAFT] = body
        }

        /** The user is carrying on: a save on its way, or just stored, no longer closes the editor. */
        fun keepEditing() {
            closeAfterSave = false
            _uiState.update { it.copy(saveSucceeded = false) }
        }

        fun save() {
            if (_uiState.value.isSaving || savedStateHandle.get<String>(KEY_BASE_DIGEST) == null) return
            closeAfterSave = true
            _uiState.update { it.copy(isSaving = true, saveError = null, saveNotice = null, saveSucceeded = false) }
            viewModelScope.launch {
                // The draft is the single source of truth — the screen no
                // longer passes a copy of the text in, so there is nothing to
                // drift out of sync with a toolbar action that forgot to
                // report its result.
                // Issue #57: against what the draft was seeded from, kept
                // beside it. The cache can move on to a version the draft
                // never saw — revalidated after a restart, or the queued edit
                // it was filled with sent and overtaken — and saving against
                // that one would overwrite it.
                val base = savedStateHandle.get<String>(KEY_BASE_DIGEST)?.let {
                    DraftBase(savedStateHandle.get<String>(KEY_BASE_ETAG), it, savedStateHandle.get<String>(KEY_KEPT_DRAFT))
                }
                val sent = draftBody.value
                val outcome = repository.saveBody(pageId, sent, base)
                when (outcome) {
                    // The text sent is what the buffer now carries on from.
                    // The repository finds the version holding it, in the
                    // cache or the queue; when neither does any more, someone
                    // else's has replaced it, and that is a conflict.
                    SaveOutcome.Saved, SaveOutcome.Queued -> {
                        savedStateHandle[KEY_BASE_ETAG] = null
                        savedStateHandle[KEY_BASE_DIGEST] = DraftBase.digestOf(sent)
                        savedStateHandle[KEY_KEPT_DRAFT] = null
                    }

                    // The buffer is still written from the version it was
                    // sent against, so that stays its base, and a save can
                    // be tried again: the repository writes it only while
                    // the page still holds that text (a 412 that was only
                    // the server rewriting its ETag), and reports a conflict
                    // again otherwise.
                    SaveOutcome.Conflict -> {
                        savedStateHandle[KEY_KEPT_DRAFT] = DraftBase.digestOf(sent)
                    }

                    is SaveOutcome.Error -> {
                        Unit
                    }
                }
                _uiState.update {
                    when (outcome) {
                        SaveOutcome.Saved, SaveOutcome.Queued -> {
                            it.copy(isSaving = false, saveSucceeded = closeAfterSave)
                        }

                        SaveOutcome.Conflict -> {
                            it.copy(
                                isSaving = false,
                                saveNotice = uiText(R.string.edit_saved_as_draft),
                                saveSucceeded = closeAfterSave,
                            )
                        }

                        is SaveOutcome.Error -> {
                            // The text is only here, and resolving the draft
                            // means leaving, so say to copy it first.
                            val draftWaiting = outcome.failure == Failure.App(AppFailure.DraftWaiting)
                            it.copy(
                                isSaving = false,
                                saveError = if (draftWaiting) uiText(R.string.edit_draft_waiting) else outcome.message,
                            )
                        }
                    }
                }
            }
        }

        fun noticeShown() {
            _uiState.update { it.copy(saveNotice = null) }
        }

        fun dismissError() {
            _uiState.update { it.copy(saveError = null) }
        }

        private companion object {
            /** Editor text, persisted across configuration change + process death. */
            const val KEY_DRAFT = "pageEdit.draftBody"

            /** Whether [KEY_DRAFT] has been filled from the loaded body yet. */
            const val KEY_SEEDED = "pageEdit.seeded"

            /**
             * What [KEY_DRAFT] was seeded from — the [DraftBase] — kept beside
             * it so it survives what the draft survives: the ETag of the
             * server version, null when the text was a queued edit or the
             * version is unknown, and a digest of the text. Once a save has
             * landed, the text it sent, with no ETag.
             */
            const val KEY_BASE_ETAG = "pageEdit.baseEtag"
            const val KEY_BASE_DIGEST = "pageEdit.baseDigest"

            /** [DraftBase.keptDraftDigest]: the draft this editor's last save left on the page, if it conflicted. */
            const val KEY_KEPT_DRAFT = "pageEdit.keptDraftDigest"
        }
    }
