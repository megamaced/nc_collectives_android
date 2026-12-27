package com.megamaced.nccollectives.data.repository

import androidx.room.withTransaction
import com.megamaced.nccollectives.data.ServerStringValidation
import com.megamaced.nccollectives.data.TAG_SEP_STRING
import com.megamaced.nccollectives.data.api.ApiResult
import com.megamaced.nccollectives.data.api.AppFailure
import com.megamaced.nccollectives.data.api.AppFailureException
import com.megamaced.nccollectives.data.api.CollectivesApiService
import com.megamaced.nccollectives.data.api.ConditionalBody
import com.megamaced.nccollectives.data.api.Failure
import com.megamaced.nccollectives.data.api.PageBody
import com.megamaced.nccollectives.data.api.PageBodyService
import com.megamaced.nccollectives.data.api.apiCall
import com.megamaced.nccollectives.data.api.appFailure
import com.megamaced.nccollectives.data.api.dto.PageDto
import com.megamaced.nccollectives.data.api.failure
import com.megamaced.nccollectives.data.api.mapSuccess
import com.megamaced.nccollectives.data.auth.AccountBinding
import com.megamaced.nccollectives.data.auth.AccountGeneration
import com.megamaced.nccollectives.data.auth.bound
import com.megamaced.nccollectives.data.db.NcCollectivesDatabase
import com.megamaced.nccollectives.data.db.dao.AttachmentDao
import com.megamaced.nccollectives.data.db.dao.EditQueueDao
import com.megamaced.nccollectives.data.db.dao.PageDao
import com.megamaced.nccollectives.data.db.dao.PageViewDao
import com.megamaced.nccollectives.data.db.entity.BODY_TIMESTAMP_UNAVAILABLE
import com.megamaced.nccollectives.data.db.entity.EditQueueEntity
import com.megamaced.nccollectives.data.db.entity.PageEntity
import com.megamaced.nccollectives.data.db.entity.PageViewEntity
import com.megamaced.nccollectives.data.joinTags
import com.megamaced.nccollectives.data.mapper.toDomain
import com.megamaced.nccollectives.data.mapper.toEntity
import com.megamaced.nccollectives.data.splitTags
import com.megamaced.nccollectives.data.toJsonLongArray
import com.megamaced.nccollectives.data.toLongCsv
import com.megamaced.nccollectives.data.toLongCsvList
import com.megamaced.nccollectives.domain.model.DraftBase
import com.megamaced.nccollectives.domain.model.Page
import com.megamaced.nccollectives.domain.model.PageAttention
import com.megamaced.nccollectives.domain.model.PageCreation
import com.megamaced.nccollectives.domain.model.PageListItem
import com.megamaced.nccollectives.domain.model.PageTag
import com.megamaced.nccollectives.domain.model.SaveOutcome
import com.megamaced.nccollectives.domain.model.TagCount
import com.megamaced.nccollectives.domain.repository.AttachmentRepository
import com.megamaced.nccollectives.domain.repository.PageRepository
import com.megamaced.nccollectives.sync.SyncScheduler
import com.megamaced.nccollectives.util.retargetAttachmentRefs
import dagger.Lazy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PageRepositoryImpl
    @Inject
    constructor(
        private val api: CollectivesApiService,
        private val bodyService: PageBodyService,
        private val pageDao: PageDao,
        private val editQueueDao: EditQueueDao,
        private val attachmentDao: AttachmentDao,
        private val pageViewDao: PageViewDao,
        private val syncScheduler: SyncScheduler,
        private val database: NcCollectivesDatabase,
        private val accountGeneration: AccountGeneration,
        // Issue #39: a rename or move can reissue the page's file id, and the
        // attachment rows keyed on the old one have to travel with it —
        // including the staged bytes, which only this repository knows how to
        // move. `dagger.Lazy` because it is used on one branch of two methods
        // and the graph should not pay to build it for every page read.
        private val attachmentRepository: Lazy<AttachmentRepository>,
    ) : PageRepository {
        override fun observePageList(collectiveId: Long): Flow<List<PageListItem>> =
            pageDao
                .observeForCollective(collectiveId)
                // R-55: Room invalidates per *table*, so every `updateBody`
                // — one per page open, via the B-58 revalidation — re-runs
                // this query and re-emits the whole collective. None of
                // those emissions differ in a single list-visible field.
                // Filtering on the projection rather than after the mapper
                // also skips re-mapping every row.
                .distinctUntilChanged()
                .map { rows -> rows.map { it.toDomain() } }

        override fun observePages(collectiveId: Long): Flow<List<Page>> =
            pageDao
                .observeDetailForCollective(collectiveId)
                // Deliberately *not* distinct-until-changed: these rows
                // carry bodies, so holding the previous emission to compare
                // against would pin a second copy of every cached body in
                // the collective. R-55's filter belongs on the projection.
                .map { rows -> rows.map { it.toDomain() } }

        override fun observeRecentPages(
            collectiveId: Long,
            limit: Int,
        ): Flow<List<PageListItem>> =
            pageDao
                .observeRecentInCollective(collectiveId, limit)
                .distinctUntilChanged()
                .map { rows -> rows.map { it.toDomain() } }

        override fun observeRecentPagesAcrossCollectives(limit: Int): Flow<List<PageListItem>> =
            pageDao
                .observeRecentAcrossCollectives(limit)
                .distinctUntilChanged()
                .map { rows -> rows.map { it.toDomain() } }

        override suspend fun recordView(
            pageId: Long,
            shownVersion: Long?,
            generation: Long,
        ) {
            val now = System.currentTimeMillis()
            database.withTransaction {
                // An insert, so the same guard as the refresh, checked
                // against the account the page was opened under: a view must
                // never land in another account's cache.
                if (!accountGeneration.isCurrent(generation)) return@withTransaction
                if (!pageDao.exists(pageId)) return@withTransaction
                val seen = pageViewDao.get(pageId)?.seenTimestamp ?: 0L
                pageViewDao.upsert(
                    PageViewEntity(
                        pageId = pageId,
                        lastViewedAt = now,
                        seenTimestamp = maxOf(seen, shownVersion ?: 0L),
                    ),
                )
            }
        }

        // R-55, for each of the Home lists below: Room invalidates per table,
        // so every body write re-runs these, and none of what they return
        // depends on a body. Filter before mapping.
        override fun observeRecentlyViewed(limit: Int): Flow<List<PageListItem>> =
            pageDao
                .observeRecentlyViewed(limit)
                .distinctUntilChanged()
                .map { rows -> rows.map { it.toDomain() } }

        override fun observeUpdatedSinceViewed(
            userId: String,
            limit: Int,
        ): Flow<List<PageListItem>> =
            pageDao
                .observeUpdatedSinceViewed(userId, limit)
                .distinctUntilChanged()
                .map { rows -> rows.map { it.toDomain() } }

        override fun observeLastEditedBy(
            userId: String,
            limit: Int,
        ): Flow<List<PageListItem>> =
            pageDao
                .observeLastEditedBy(userId, limit)
                .distinctUntilChanged()
                .map { rows -> rows.map { it.toDomain() } }

        override fun observeAttention(): Flow<PageAttention> =
            combine(
                pageDao.observeWithDrafts().distinctUntilChanged(),
                pageDao.observeWithQueuedEdits().distinctUntilChanged(),
            ) { conflicts, queued ->
                PageAttention(
                    conflicts = conflicts.map { it.toDomain() },
                    queued = queued.map { it.toDomain() },
                )
            }

        override fun observeTagCounts(): Flow<List<TagCount>> =
            pageDao
                .observeTagsCsv()
                .map { csvs -> tagCounts(csvs) }
                .distinctUntilChanged()

        override fun observePagesWithTag(tagName: String): Flow<List<PageListItem>> =
            pageDao
                .observePagesWithTag(TAG_SEP_STRING, tagLikePattern(tagName))
                .distinctUntilChanged()
                .map { rows ->
                    // As in `observePagesWithTagInCollective`.
                    rows
                        .filter { tagName in splitTags(it.tagsCsv) }
                        .map { it.toDomain() }
                }

        override fun observeSubpages(
            collectiveId: Long,
            parentId: Long,
        ): Flow<List<PageListItem>> =
            pageDao
                .observeChildren(collectiveId, parentId)
                .distinctUntilChanged()
                .map { rows -> rows.map { it.toDomain() } }

        override fun observeLastEditedByCollective(): Flow<Map<Long, Long>> =
            pageDao
                .observeLastEditedByCollective()
                .distinctUntilChanged()
                .map { rows -> rows.associate { it.collectiveId to it.lastEditedAt } }

        /**
         * Issue #18: a queued offline edit is the local truth for the body,
         * so the page row's cached server markdown is overlaid with it. The
         * two flows are combined rather than joined in SQL so `pages` keeps
         * its plain `SELECT *` and the ETag on the row keeps meaning "the
         * version the server has".
         */
        override fun observePage(pageId: Long): Flow<Page?> =
            combine(
                pageDao.observeById(pageId),
                editQueueDao.observePendingBody(pageId),
            ) { entity, pendingBody -> entity?.toDomain(pendingBody) }

        /**
         * The landing card renders a snippet of this body, so it needs the
         * same overlay as [observePage] — otherwise a collective whose
         * landing page was edited offline advertises the pre-edit text.
         *
         * `flatMapLatest` because the page id isn't known until the row
         * arrives. The re-subscription it costs per emission is one indexed
         * single-row lookup on a table with at most one row per unsynced
         * page, against an upstream that already re-reads a whole markdown
         * body each time.
         */
        @OptIn(ExperimentalCoroutinesApi::class)
        override fun observeLandingPage(collectiveId: Long): Flow<Page?> =
            pageDao
                .observeLandingPage(collectiveId)
                .flatMapLatest { entity ->
                    if (entity == null) {
                        flowOf(null)
                    } else {
                        editQueueDao.observePendingBody(entity.id).map { entity.toDomain(it) }
                    }
                }

        // Issue #20: captured before the requests go out, checked inside the
        // transaction that writes their response. A wipe landing in between
        // abandons the write rather than resurrecting the outgoing account's
        // pages under the incoming one — which matters more here than
        // anywhere, because `PageEntity` keys on the raw *server* id and two
        // servers will happily both have a page 17.
        override suspend fun refresh(collectiveId: Long): ApiResult<Unit> =
            accountGeneration.bound { generation -> refreshUnder(collectiveId, generation) }

        /**
         * [refresh], committing only while [generation] is current. A caller
         * that has already written under a generation passes its own, so a
         * follow-up refresh can't capture the next account's instead.
         */
        private suspend fun refreshUnder(
            collectiveId: Long,
            generation: Long,
        ): ApiResult<Unit> = withContext(AccountBinding(generation)) { refreshBound(collectiveId, generation) }

        private suspend fun refreshBound(
            collectiveId: Long,
            generation: Long,
        ): ApiResult<Unit> =
            apiCall {
                val now = System.currentTimeMillis()
                // R-48: the tag lookup and the page list are independent
                // requests, so they go out together. Sequentially they
                // doubled the latency of a path `FullSync` walks once per
                // collective and that every create / move / rename / copy /
                // restore triggers again.
                val (tagNames, response) = coroutineScope {
                    val tags = async { fetchTagNamesById(collectiveId) }
                    val pages = async { api.listPages(collectiveId) }
                    tags.await() to pages.await()
                }
                // B-43: upsert + reconcile in one transaction. A parallel
                // refresh (e.g. SyncWorker overlapping the foreground caller)
                // can otherwise observe the intermediate "upserted but not
                // yet reconciled" state, causing flicker or — worse — wipe
                // rows the parallel run just inserted. B-42: avoid the
                // `WHERE id NOT IN ()` SQL syntax error by short-circuiting
                // on an empty keep-list to `deleteForCollective`.
                database.withTransaction {
                    if (!accountGeneration.isCurrent(generation)) {
                        Timber.i("Account changed mid-sync; abandoning the page refresh")
                        return@withTransaction
                    }
                    // Read the body and draft fields in the same transaction as the upsert.
                    // A foreground GET or a save can update them while the metadata request runs.
                    // R-27: bulk-load existing rows for the collective in one
                    // query, then look up locally in the map. The previous
                    // `pageDao.getById(dto.id)` per DTO was a Room round-trip
                    // per page — for a 200-page collective that's 200 queries
                    // on every refresh.
                    val existingById = pageDao.listForCollective(collectiveId).associateBy { it.id }
                    val entities = response.ocs.data.pages.map { dto ->
                        val existing = existingById[dto.id]
                        dto.toEntity(
                            collectiveId = collectiveId,
                            now = now,
                            existingBody = existing?.bodyMd,
                            existingEtag = existing?.bodyEtag,
                            existingDraft = existing?.draftBodyMd,
                            existingBodyTimestamp = existing?.bodyTimestamp,
                            existingTagsCsv = existing?.tagsCsv,
                            tagNamesById = tagNames,
                        )
                    }
                    pageDao.upsertAll(entities)
                    val keepIds = entities.map { it.id }
                    val keepSet = keepIds.toSet()
                    // B-66: the rows about to be dropped have to be cascaded
                    // by hand — see [cascadeForPages]. Read the ids after the
                    // upsert so a page the server just added isn't mistaken
                    // for one going away.
                    cascadeForPages(pageDao.idsForCollective(collectiveId).filterNot { it in keepSet })
                    if (keepIds.isEmpty()) {
                        pageDao.deleteForCollective(collectiveId)
                    } else {
                        pageDao.deleteMissingForCollective(collectiveId, keepIds)
                    }
                }
            }

        /** [NcCollectivesDatabase.writeUnder] on this repository's cache. */
        private suspend fun writeUnder(
            generation: Long,
            writes: suspend () -> Unit,
        ): Boolean = database.writeUnder(accountGeneration, generation, writes)

        /**
         * Server returns `PageDto.tags` as numeric IDs; we resolve them to
         * names at mapping time by pulling the per-collective tag list. A
         * failure here doesn't break the page list — the refresh carries on
         * against the tags already cached.
         *
         * B-69: null, not an empty map, on failure. `PageDto.toEntity` writes
         * whatever it resolves straight into `tagsCsv`, so the old empty-map
         * fallback meant one 500 from the tags endpoint blanked the tags on
         * every page of the collective — and Tag Browse with them — until a
         * later refresh happened to succeed. Null lets the mapper tell "no
         * tags" from "don't know".
         */
        private suspend fun fetchTagNamesById(collectiveId: Long): Map<Long, String>? {
            val result = apiCall {
                api
                    .listTags(collectiveId)
                    .ocs.data.tags
            }
            return if (result is ApiResult.Success) {
                result.data.associate { it.id to it.name }
            } else {
                Timber.w("Tag lookup failed for collective %d; keeping the cached tags", collectiveId)
                null
            }
        }

        /**
         * Carry [old]'s local-only state onto the id [moved] came back with —
         * issue #39.
         *
         * `PUT /pages/{id}` can hand a page a *new* Nextcloud file id
         * (`CollectivesApiService.updatePage`, spec gotcha #16), and both
         * `renamePage` and `movePage` used to throw the response away and let
         * `refresh` sort it out. Refresh maps local state onto server pages
         * strictly by numeric id, so a reissued id arrived as a page with no
         * history; the old id then looked like a page the server had deleted,
         * and [cascadeForPages] removed its attachment and edit-queue rows.
         * A rename could therefore discard a conflict draft, an offline edit
         * waiting for the network, or the only database pointers to staged
         * upload bytes — silently, on a operation the user thinks of as
         * cosmetic.
         *
         * One transaction, so the row never exists under both ids and never
         * under neither. Built from the response rather than `old.copy` so
         * the title, path and parent are the server's own answer: `refresh`
         * follows and would correct them, but it needs the network and this
         * must not depend on it.
         *
         * A no-op — the overwhelmingly common case — when the id came back
         * unchanged. Under [generation], and false if it has gone: the rows
         * under both ids would then be the next account's.
         */
        private suspend fun carryLocalStateToNewId(
            old: PageEntity,
            moved: PageDto,
            generation: Long,
        ): Boolean {
            if (moved.id == old.id) return true
            Timber.i("Page %d was reissued as %d; carrying local state across", old.id, moved.id)
            return writeUnder(generation) {
                val current = pageDao.getById(old.id) ?: old
                pageDao.upsertAll(
                    listOf(
                        moved.toEntity(
                            collectiveId = old.collectiveId,
                            now = System.currentTimeMillis(),
                            existingBody = current.bodyMd,
                            existingEtag = current.bodyEtag,
                            existingDraft = current.draftBodyMd,
                            existingBodyTimestamp = current.bodyTimestamp,
                            existingTagsCsv = current.tagsCsv,
                            // B-69: null is "we didn't resolve the tag list",
                            // which is right — `existingTagsCsv` above is what
                            // this page's tags are until `refresh` says
                            // otherwise. An empty map would blank them.
                            tagNamesById = null,
                        ),
                    ),
                )
                // `pageId` is the queue's primary key, so repointing onto an
                // id that already has a row is a constraint failure, and one
                // that would abort this transaction and take the migration
                // with it. A row sitting at a reissued id can only be a stale
                // cache entry for a page the server no longer has there —
                // flushing it would write the renamed page's file with some
                // other page's body — so it goes.
                editQueueDao.deleteForPage(moved.id)
                editQueueDao.repointPage(old.id, moved.id)
                // Same primary-key reasoning for the view history.
                pageViewDao.deleteForPage(moved.id)
                pageViewDao.repointPage(old.id, moved.id)
                attachmentRepository.get().rekeyForPage(old.id, moved.id)
                pageDao.deleteById(old.id)
            }
        }

        /**
         * Delete everything keyed to [pageIds] that Room won't.
         *
         * B-66: no entity in this schema declares a foreign key (verified
         * against `app/schemas/…/7.json`), so `ON DELETE CASCADE` doesn't
         * exist here — a dropped `pages` row leaves its `attachments` rows
         * behind for good, including staged-upload rows that
         * `AttachmentUploadWorker.pendingUploads()` keeps selecting, and its
         * `edit_queue` row, which the flush worker only clears the next time
         * it happens to run.
         *
         * Caller must already hold a transaction.
         */
        private suspend fun cascadeForPages(pageIds: List<Long>) {
            if (pageIds.isEmpty()) return
            attachmentDao.deleteForPageIds(pageIds)
            editQueueDao.deleteForPageIds(pageIds)
            pageViewDao.deleteForPageIds(pageIds)
        }

        override suspend fun getPage(pageId: Long): Page? = pageDao.getById(pageId)?.toDomain(editQueueDao.pendingBody(pageId))

        // Bound from before the row is read, as everything here that reads
        // the cache and then sends or writes what it read: see
        // `AccountGeneration.bound`.
        override suspend fun fetchBody(pageId: Long): ApiResult<String> =
            accountGeneration.bound { generation -> fetchBodyBound(pageId, generation) }

        private suspend fun fetchBodyBound(
            pageId: Long,
            generation: Long,
        ): ApiResult<String> {
            val entity = pageDao.getById(pageId)
                ?: return appFailure(AppFailure.NotOnDevice)
            return fetchPageBody(entity).mapSuccess { body ->
                if (storeFetchedBody(entity, body, generation) !is ApiResult.Success) return accountChanged()
                body.markdown
            }
        }

        private suspend fun fetchPageBody(entity: PageEntity): ApiResult<PageBody> =
            bodyService.fetchBody(
                collectivePath = entity.collectivePath,
                filePath = entity.filePath,
                fileName = entity.fileName,
            )

        override suspend fun refreshBodyIfChanged(pageId: Long): ApiResult<Boolean> =
            accountGeneration.bound { generation -> refreshBodyIfChangedBound(pageId, generation) }

        private suspend fun refreshBodyIfChangedBound(
            pageId: Long,
            generation: Long,
        ): ApiResult<Boolean> {
            val entity = pageDao.getById(pageId)
                ?: return appFailure(AppFailure.NotOnDevice)
            val result = when (val plan = bodyFetchPlan(entity.bodyMd, entity.bodyEtag, entity.bodyTimestamp)) {
                BodyFetchPlan.FetchWhole -> fetchPageBody(entity).mapSuccess { ConditionalBody.Modified(it) }

                is BodyFetchPlan.Revalidate -> bodyService.fetchBodyIfChanged(
                    collectivePath = entity.collectivePath,
                    filePath = entity.filePath,
                    fileName = entity.fileName,
                    knownEtag = plan.etag,
                )
            }
            return result.mapSuccess { response ->
                when (response) {
                    ConditionalBody.NotModified -> false
                    is ConditionalBody.Modified -> return storeFetchedBody(entity, response.body, generation)
                }
            }
        }

        /** Store the GET only if the cached body and WebDAV path still match its starting point. */
        private suspend fun storeFetchedBody(
            requested: PageEntity,
            body: PageBody,
            generation: Long,
        ): ApiResult<Boolean> {
            var updated = false
            val recorded = writeUnder(generation) {
                val current = pageDao.getById(requested.id) ?: return@writeUnder
                if (current.bodyEtag != requested.bodyEtag || current.bodyTimestamp != requested.bodyTimestamp ||
                    current.bodyMd != requested.bodyMd || current.fileName != requested.fileName ||
                    current.filePath != requested.filePath || current.collectivePath != requested.collectivePath ||
                    current.trashTimestamp != requested.trashTimestamp
                ) {
                    return@writeUnder
                }
                // The edit queue keeps its own text and base ETag, including edits queued during this GET.
                pageDao.updateBody(
                    requested.id,
                    body.markdown,
                    body.etag,
                    body.lastModified ?: BODY_TIMESTAMP_UNAVAILABLE,
                    System.currentTimeMillis(),
                )
                updated = true
            }
            return if (recorded) ApiResult.Success(updated) else accountChanged()
        }

        override suspend fun saveBody(
            pageId: Long,
            newBody: String,
            basedOn: DraftBase?,
        ): SaveOutcome = accountGeneration.bound { generation -> saveBodyUnder(pageId, newBody, generation, basedOn) }

        /**
         * [saveBody], recording its outcome only while [generation] is
         * current. The queue rows written here are inserts, which are what
         * would carry a save into the next account's cache (issue #20).
         */
        private suspend fun saveBodyUnder(
            pageId: Long,
            newBody: String,
            generation: Long,
            basedOn: DraftBase? = null,
        ): SaveOutcome =
            // Checked before the cache is read, not just before it's written:
            // after a switch the page row under this id is the next
            // account's, and its path would aim the PUT at their file.
            if (!accountGeneration.isCurrent(generation)) {
                SaveOutcome.Error(Failure.App(AppFailure.AccountChanged))
            } else {
                withContext(AccountBinding(generation)) { saveBodyBound(pageId, newBody, generation, basedOn) }
            }

        private suspend fun saveBodyBound(
            pageId: Long,
            newBody: String,
            generation: Long,
            basedOn: DraftBase?,
        ): SaveOutcome {
            val entity = pageDao.getById(pageId)
                ?: return SaveOutcome.Error(Failure.App(AppFailure.NotOnDevice))
            // Issue #29: the precondition comes from the queue row when there
            // is one, not from the page row. See `savePrecondition`.
            val existing = editQueueDao.forPage(pageId)
            // Issue #57: the text is written against the version holding the
            // text it started from. That is the cached version when the
            // caller didn't say, or when the cache still holds that text;
            // otherwise the version the caller started from, which the server
            // has moved on from, so the save comes back a conflict and the
            // text is kept.
            val cacheIsBase = basedOn == null || entity.bodyMd?.let(DraftBase::digestOf) == basedOn.textDigest
            val writtenFrom = if (cacheIsBase) entity.bodyEtag else basedOn?.etag
            if (writtenFrom == null && !cacheIsBase && (existing == null || existing.status == "CONFLICTED")) {
                // Written from text no known version holds — a queued edit
                // since sent and overtaken, or set aside as a conflict — and
                // the server no longer has it. The cache's version must not
                // stand in: that would overwrite whatever overtook the text.
                return keepAsConflict(entity, newBody, generation, fetchToResolve(entity), basedOn, existing)
            }
            val precondition = savePrecondition(existing, writtenFrom)
            // Issue #34: the text this edit started from, when that is the
            // cached body and no queued edit is in between. See the 412 arm.
            val startedFrom = entity.bodyMd.takeIf { existing == null && cacheIsBase }
            val result = bodyService.saveBody(
                collectivePath = entity.collectivePath,
                filePath = entity.filePath,
                fileName = entity.fileName,
                body = newBody,
                baseEtag = precondition.baseEtag,
            )
            return when (result) {
                is ApiResult.Success -> {
                    // The user's own text, at an mtime the server doesn't
                    // report: an unknown version. See `PageEntity.bodyTimestamp`.
                    writeUnder(generation) {
                        pageDao.updateBody(pageId, newBody, result.data, null, System.currentTimeMillis())
                        settleDraft(pageId, newBody, basedOn, existing)
                    }
                    SaveOutcome.Saved
                }

                is ApiResult.NetworkError -> {
                    // The page has one queue row, and the `@Upsert` replaces
                    // it: over a conflict draft's it would clobber the
                    // conflict marker (B-19), after which a flush would drop
                    // the draft, and over one queued while the request was
                    // out it would drop that edit. The text goes where a
                    // conflict's does, or is refused.
                    var noRoom = false
                    val recorded = writeUnder(generation) {
                        noRoom = isDraftWaiting(pageId) || isOtherWorkWaiting(pageId, newBody, basedOn, existing)
                        if (!noRoom) {
                            // Issue #18: `newBody` already contains whatever was
                            // queued before, because the editor and the append
                            // path both read the queued body back. What must not
                            // be lost in the replacement is the metadata saying
                            // what the edit chain is written against — see
                            // `coalesceQueuedEdit`.
                            editQueueDao.upsert(
                                coalesceQueuedEdit(
                                    existing = editQueueDao.forPage(pageId) ?: existing?.takeIf { it.status != "CONFLICTED" },
                                    pageId = pageId,
                                    serverEtag = writtenFrom,
                                    newBody = newBody,
                                    now = System.currentTimeMillis(),
                                ),
                            )
                        }
                    }
                    when {
                        !recorded -> {
                            SaveOutcome.Error(Failure.App(AppFailure.AccountChanged))
                        }

                        noRoom -> {
                            keepAsConflict(entity, newBody, generation, fresh = null, basedOn, existing)
                        }

                        else -> {
                            syncScheduler.flushEditsWhenOnline()
                            SaveOutcome.Queued
                        }
                    }
                }

                ApiResult.Conflict -> {
                    var fresh = fetchToResolve(entity)
                    // Issue #34: a 412 over a page still exactly the text this
                    // edit started from changed nothing. The precondition
                    // failed on the validator's form — weakened, or rewritten
                    // as Apache's `-gzip` does, by a proxy compressing the
                    // response it came in — and would fail every save the
                    // same way. The version just read came uncompressed, as
                    // the origin has it, so the write is tried again against
                    // that: still conditional, so an edit landing in between
                    // is refused rather than overwritten. The same validator
                    // as before would only be refused again.
                    val sameText = fresh != null && startedFrom != null && fresh.markdown == startedFrom
                    val freshEtag = fresh?.etag
                    if (sameText && freshEtag != null && freshEtag != precondition.baseEtag) {
                        val retried = bodyService.saveBody(
                            collectivePath = entity.collectivePath,
                            filePath = entity.filePath,
                            fileName = entity.fileName,
                            body = newBody,
                            baseEtag = freshEtag,
                        )
                        if (retried is ApiResult.Success) {
                            val saved = writeUnder(generation) {
                                pageDao.updateBody(pageId, newBody, retried.data, null, System.currentTimeMillis())
                                settleDraft(pageId, newBody, basedOn, existing)
                            }
                            return if (saved) SaveOutcome.Saved else SaveOutcome.Error(Failure.App(AppFailure.AccountChanged))
                        }
                        // Changed in between: record it as it is now.
                        if (retried == ApiResult.Conflict) fresh = fetchToResolve(entity)
                    }
                    keepAsConflict(entity, newBody, generation, fresh, basedOn, existing)
                }

                ApiResult.Unauthorised -> {
                    SaveOutcome.Error(result.failure() ?: Failure.Unexpected(null))
                }

                is ApiResult.HttpError -> {
                    SaveOutcome.Error(result.failure() ?: Failure.Unexpected(null))
                }

                is ApiResult.Unexpected -> {
                    SaveOutcome.Error(result.failure() ?: Failure.Unexpected(null))
                }
            }
        }

        /**
         * Whether the page holds a conflict draft nobody has resolved. A
         * draft beside a queued row is `replaceWithDraft`'s, already on its
         * way to the server, and isn't waiting for anyone. Read under the
         * transaction that acts on it: another save can park a draft while a
         * request is out.
         */
        private suspend fun isDraftWaiting(pageId: Long): Boolean =
            when (val queued = editQueueDao.forPage(pageId)) {
                null -> pageDao.getById(pageId)?.draftBodyMd != null
                else -> queued.status == "CONFLICTED"
            }

        /**
         * Whether the page holds work of the user's that [newBody] doesn't:
         * a draft waiting on it, or an edit queued since this save read
         * [readRow] — "Replace page", chosen while the request was out. Text
         * that is the same, or that [newBody] carries on from, is in it. The
         * page is the only place such work is kept, so it must stay.
         */
        private suspend fun isOtherWorkWaiting(
            pageId: Long,
            newBody: String,
            basedOn: DraftBase?,
            readRow: EditQueueEntity?,
        ): Boolean {
            val queued = editQueueDao.forPage(pageId)?.takeIf { it.status != "CONFLICTED" }
            val waiting = when {
                queued == null -> pageDao.getById(pageId)?.draftBodyMd ?: return false

                // The queued edit this save was written on top of.
                readRow != null && readRow.status != "CONFLICTED" && readRow.newBodyMd == queued.newBodyMd -> return false

                else -> queued.newBodyMd
            }
            return waiting != newBody && basedOn?.carriesOnFrom(waiting) != true
        }

        /**
         * [newBody] is on the server: clear the draft and queue row it
         * settles. Other work stays, to be resolved or sent.
         */
        private suspend fun settleDraft(
            pageId: Long,
            newBody: String,
            basedOn: DraftBase?,
            readRow: EditQueueEntity?,
        ) {
            if (isOtherWorkWaiting(pageId, newBody, basedOn, readRow)) return
            pageDao.updateDraft(pageId, null)
            editQueueDao.deleteForPage(pageId)
        }

        /**
         * The page as the server has it now, for resolving a save it refused,
         * or null when it can't be read. Uncompressed, so its ETag is the
         * origin's own and can be written against (issue #34).
         */
        private suspend fun fetchToResolve(entity: PageEntity): PageBody? =
            when (
                val server = bodyService.fetchBody(
                    collectivePath = entity.collectivePath,
                    filePath = entity.filePath,
                    fileName = entity.fileName,
                    uncompressed = true,
                )
            ) {
                is ApiResult.Success -> server.data

                // Offline again already, or the refetch failed: the draft
                // and the conflict marker still land, and the next
                // revalidation on open advances the body.
                else -> null
            }

        /**
         * Keep [newBody] as a draft beside the server's version, [fresh]
         * when it could be read.
         *
         * The draft and a `CONFLICTED` queue row go together, as
         * `EditFlushWorker` leaves them (B-67): the row takes any queued edit
         * for the page out of the flush. The server's version replaces the
         * cached one, whose ETag it has just rejected, and is what the user
         * compares the draft with.
         *
         * Refused when other work is waiting ([isOtherWorkWaiting]): the page
         * has room for one, and neither text may be lost for the other.
         * The caller still holds [newBody].
         */
        private suspend fun keepAsConflict(
            entity: PageEntity,
            newBody: String,
            generation: Long,
            fresh: PageBody?,
            basedOn: DraftBase?,
            readRow: EditQueueEntity?,
        ): SaveOutcome {
            val pageId = entity.id
            var refused = false
            val recorded = writeUnder(generation) {
                if (fresh != null) {
                    pageDao.updateBody(
                        pageId,
                        fresh.markdown,
                        fresh.etag,
                        fresh.lastModified ?: BODY_TIMESTAMP_UNAVAILABLE,
                        System.currentTimeMillis(),
                    )
                }
                refused = isOtherWorkWaiting(pageId, newBody, basedOn, readRow)
                if (refused) return@writeUnder
                pageDao.updateDraft(pageId, newBody)
                editQueueDao.upsert(
                    EditQueueEntity(
                        pageId = pageId,
                        // The etag the draft would have to be written
                        // against, as far as we know it. Only used if
                        // the row is ever re-armed — a CONFLICTED row
                        // is never picked up by `pendingEntries`.
                        baseEtag = fresh?.etag ?: entity.bodyEtag,
                        newBodyMd = newBody,
                        queuedAt = System.currentTimeMillis(),
                        status = "CONFLICTED",
                    ),
                )
            }
            return when {
                !recorded -> SaveOutcome.Error(Failure.App(AppFailure.AccountChanged))
                refused -> SaveOutcome.Error(Failure.App(AppFailure.DraftWaiting))
                else -> SaveOutcome.Conflict
            }
        }

        override suspend fun replaceWithDraft(
            pageId: Long,
            newBody: String,
        ): SaveOutcome {
            // As in [saveBodyUnder]: the queue row below is an insert, and the
            // force-write must not be retargeted at the next account.
            return accountGeneration.bound { generation -> replaceWithDraftBound(pageId, newBody, generation) }
        }

        private suspend fun replaceWithDraftBound(
            pageId: Long,
            newBody: String,
            generation: Long,
        ): SaveOutcome {
            val entity = pageDao.getById(pageId)
                ?: return SaveOutcome.Error(Failure.App(AppFailure.NotOnDevice))
            // Force the write through by skipping the If-Match precondition.
            val result = bodyService.saveBody(
                collectivePath = entity.collectivePath,
                filePath = entity.filePath,
                fileName = entity.fileName,
                body = newBody,
                baseEtag = null,
            )
            return when (result) {
                is ApiResult.Success -> {
                    // The user's own text, at an mtime the server doesn't
                    // report: an unknown version. See `PageEntity.bodyTimestamp`.
                    writeUnder(generation) {
                        pageDao.updateBody(pageId, newBody, result.data, null, System.currentTimeMillis())
                        pageDao.updateDraft(pageId, null)
                        editQueueDao.deleteForPage(pageId)
                    }
                    SaveOutcome.Saved
                }

                is ApiResult.NetworkError -> {
                    // B-38: the previous "return Queued without queuing"
                    // path left the draft sitting on the page row indefinitely.
                    // Mirror saveBody's offline branch but mark the entry as
                    // a force-write so the flush worker doesn't second-guess
                    // the user's explicit "Replace with my draft" intent on
                    // a 412 (B-46).
                    val queued = writeUnder(generation) {
                        editQueueDao.upsert(
                            EditQueueEntity(
                                pageId = pageId,
                                baseEtag = null,
                                newBodyMd = newBody,
                                queuedAt = System.currentTimeMillis(),
                                status = "PENDING",
                                forceWrite = true,
                            ),
                        )
                    }
                    if (queued) {
                        syncScheduler.flushEditsWhenOnline()
                        SaveOutcome.Queued
                    } else {
                        SaveOutcome.Error(Failure.App(AppFailure.AccountChanged))
                    }
                }

                ApiResult.Conflict -> {
                    SaveOutcome.Conflict
                }

                ApiResult.Unauthorised -> {
                    SaveOutcome.Error(result.failure() ?: Failure.Unexpected(null))
                }

                is ApiResult.HttpError -> {
                    SaveOutcome.Error(result.failure() ?: Failure.Unexpected(null))
                }

                is ApiResult.Unexpected -> {
                    SaveOutcome.Error(result.failure() ?: Failure.Unexpected(null))
                }
            }
        }

        override suspend fun discardDraft(pageId: Long) {
            // B-67: the queue row goes with the draft. The user has thrown
            // the text away, and a `CONFLICTED` row left behind would keep
            // the B-19 guard armed forever — every later offline save on this
            // page would report a conflict for a draft that no longer exists.
            // Under the account it was asked on: after a switch the row and
            // queue entry under this id are the next account's.
            accountGeneration.bound { generation ->
                writeUnder(generation) {
                    pageDao.updateDraft(pageId, null)
                    editQueueDao.deleteForPage(pageId)
                }
            }
        }

        override suspend fun setEmoji(
            pageId: Long,
            emoji: String,
        ): ApiResult<Unit> = accountGeneration.bound { generation -> setEmojiBound(pageId, emoji, generation) }

        private suspend fun setEmojiBound(
            pageId: Long,
            emoji: String,
            generation: Long,
        ): ApiResult<Unit> {
            val entity = pageDao.getById(pageId)
                ?: return appFailure(AppFailure.NotOnDevice)
            val previous = entity.emoji
            // Optimistic local update. The rollback is under the same
            // generation: a request refused because the account changed
            // must not then roll back a row that is now the next account's.
            if (!writeUnder(generation) { pageDao.updateEmoji(pageId, emoji.ifBlank { null }) }) return accountChanged()
            val result = apiCall { api.setPageEmoji(entity.collectiveId, pageId, emoji) }
            if (result !is ApiResult.Success) {
                writeUnder(generation) { pageDao.updateEmoji(pageId, previous) }
            }
            return result
        }

        // The operations below read no cache, but the ids they are handed are
        // still one account's: bound at entry, like the rest.
        override suspend fun listTagsForCollective(collectiveId: Long): ApiResult<List<PageTag>> =
            accountGeneration.bound { listTagsBound(collectiveId) }

        private suspend fun listTagsBound(collectiveId: Long): ApiResult<List<PageTag>> =
            apiCall {
                api
                    .listTags(collectiveId)
                    .ocs.data.tags
            }.mapSuccess { tags ->
                // S-18: sanitise + drop tags that come back nameless after
                // sanitisation. A nameless tag is unusable as a route arg
                // and would lose its identity in the LIKE post-filter
                // anyway, so emit nothing rather than a bare empty chip.
                tags.mapNotNull { dto ->
                    val clean = ServerStringValidation.sanitiseDisplay(dto.name)
                    if (clean.isEmpty()) null else PageTag(id = dto.id, name = clean)
                }
            }

        override suspend fun createTag(
            collectiveId: Long,
            name: String,
            color: String,
        ): ApiResult<PageTag> = accountGeneration.bound { createTagBound(collectiveId, name, color) }

        private suspend fun createTagBound(
            collectiveId: Long,
            name: String,
            color: String,
        ): ApiResult<PageTag> =
            apiCall {
                api
                    .createTag(collectiveId, name, color)
                    .ocs.data.tag
            }.mapSuccess { dto ->
                // S-18: same gate as listTagsForCollective. If the server
                // accepts a tag with only control characters, fail
                // explicitly rather than minting a nameless PageTag.
                val clean = ServerStringValidation.sanitiseDisplay(dto.name)
                PageTag(id = dto.id, name = clean.ifEmpty { dto.name })
            }

        override suspend fun togglePageTag(
            pageId: Long,
            tagId: Long,
            tagName: String,
            add: Boolean,
        ): ApiResult<Unit> = accountGeneration.bound { generation -> togglePageTagBound(pageId, tagId, tagName, add, generation) }

        private suspend fun togglePageTagBound(
            pageId: Long,
            tagId: Long,
            tagName: String,
            add: Boolean,
            generation: Long,
        ): ApiResult<Unit> {
            val entity = pageDao.getById(pageId)
                ?: return appFailure(AppFailure.NotOnDevice)
            val current = splitTags(entity.tagsCsv)
            val next = if (add) {
                if (tagName in current) current else current + tagName
            } else {
                current - tagName
            }
            if (next == current) return ApiResult.Success(Unit)
            // Optimistic update; the rollback as in [setEmojiBound].
            if (!writeUnder(generation) { pageDao.updateTagsCsv(pageId, joinTags(next)) }) return accountChanged()
            val result = apiCall {
                if (add) {
                    api.addPageTag(entity.collectiveId, pageId, tagId)
                } else {
                    api.removePageTag(entity.collectiveId, pageId, tagId)
                }
            }
            if (result !is ApiResult.Success) {
                writeUnder(generation) { pageDao.updateTagsCsv(pageId, entity.tagsCsv) }
            }
            return result
        }

        override suspend fun renamePage(
            pageId: Long,
            newTitle: String,
        ): ApiResult<Unit> = accountGeneration.bound { generation -> renamePageBound(pageId, newTitle, generation) }

        private suspend fun renamePageBound(
            pageId: Long,
            newTitle: String,
            generation: Long,
        ): ApiResult<Unit> {
            val entity = pageDao.getById(pageId)
                ?: return appFailure(AppFailure.NotOnDevice)
            val cleaned = try {
                sanitiseTitleForFilename(newTitle)
            } catch (e: AppFailureException) {
                return appFailure(e.reason)
            }
            if (cleaned == entity.title) return ApiResult.Success(Unit)
            // OCS-2: `PUT /pages/{id}` body `{title}` renames atomically,
            // including the directory in the folder-page case. Replaces
            // the previous WebDAV MOVE + manual Room repath, lifts the
            // folder-page refusal, and surfaces structured server errors
            // for the rename-collision case (B-20).
            val result = apiCall {
                api.updatePage(entity.collectiveId, pageId, mapOf("title" to cleaned))
            }
            if (result is ApiResult.Success) {
                if (!carryLocalStateToNewId(entity, result.data.ocs.data.page, generation)) return accountChanged()
                // Refresh the collective to pick up any cascading filePath
                // changes on descendants (folder rename moves the whole
                // directory) and to reconcile whatever else moved.
                refreshUnder(entity.collectiveId, generation)
            }
            return result.mapSuccess { }.unlessAccountChanged(accountGeneration, generation)
        }

        override suspend fun createPage(
            collectiveId: Long,
            parentPageId: Long,
            title: String,
            body: String,
        ): ApiResult<PageCreation> {
            // Issue #20, as in [refresh]: captured before the first
            // suspension, checked inside the transaction that inserts the
            // created page, and binding every request the chain makes, so
            // none of it reaches the next account's cache or server.
            return accountGeneration.bound { generation -> createPageBound(collectiveId, parentPageId, title, body, generation) }
        }

        private suspend fun createPageBound(
            collectiveId: Long,
            parentPageId: Long,
            title: String,
            body: String,
            generation: Long,
        ): ApiResult<PageCreation> {
            val parent = pageDao.getById(parentPageId)
                ?: return appFailure(AppFailure.NotOnDevice)
            if (parent.collectiveId != collectiveId) {
                return appFailure(AppFailure.OtherCollective)
            }
            val cleaned = try {
                sanitiseTitleForFilename(title)
            } catch (e: AppFailureException) {
                return appFailure(e.reason)
            }
            // The initial body is a WebDAV write, which needs the user id.
            // Asked for before the page exists: a body queued for want of it
            // would be based on no version, while the created page already
            // has one, and the flush would take that for someone else's edit.
            if (body.isNotEmpty()) bodyService.missingUserId()?.let { return it }
            // OCS-1: `POST /pages/{parentId}` handles indexing, naming, and
            // folder promotion atomically on the server. Replaces the
            // previous WebDAV PUT + refresh-poll dance — which raced under
            // a cold cache (B-3) and refused leaf parents because we didn't
            // know how to promote them. The server promotes a leaf parent
            // to a folder transparently, so the previous `isFolderPage()`
            // guard is gone.
            val createResult = apiCall {
                api.createPage(collectiveId, parentPageId, cleaned)
            }
            val createdDto = when (createResult) {
                is ApiResult.Success -> createResult.data.ocs.data.page
                is ApiResult.NetworkError -> return createResult
                is ApiResult.HttpError -> return createResult
                ApiResult.Unauthorised -> return ApiResult.Unauthorised
                ApiResult.Conflict -> return ApiResult.Conflict
                is ApiResult.Unexpected -> return createResult
            }
            // Persist the created page locally. Refresh the collective so
            // any side-effect of folder promotion (parent's `filePath` may
            // change, parent's `subpageOrder` updates) lands too.
            val now = System.currentTimeMillis()
            val recorded = writeUnder(generation) {
                pageDao.upsertAll(
                    listOf(
                        createdDto.toEntity(
                            collectiveId = collectiveId,
                            now = now,
                            existingBody = null,
                            existingEtag = null,
                            existingDraft = null,
                            existingBodyTimestamp = null,
                            // B-69: explicitly "resolved against no tags", not
                            // "lookup failed" — a page the server just created
                            // has none. The `refresh` below re-resolves anyway.
                            tagNamesById = emptyMap(),
                        ),
                    ),
                )
            }
            if (!recorded) {
                Timber.i("Account changed mid-create; not recording page %d", createdDto.id)
                return accountChanged()
            }
            // Everything after the insert stays under the same generation.
            // A switch can land the moment the insert commits, and a refresh
            // or save that captured its own would capture the next account's
            // and write this one's responses into it.
            refreshUnder(collectiveId, generation)
            // A switch during the refresh ends the chain here, before the body
            // save reads a cache that is now the next account's.
            if (!accountGeneration.isCurrent(generation)) {
                return accountChanged()
            }
            // The OCS POST creates an empty page; its markdown is a separate
            // WebDAV write. Issue #25: that write goes through `saveBody`
            // now, so a failure *queues* the body instead of being handed
            // back as an error.
            //
            // The old shape returned only the error and dropped the created
            // page's id with it, so the caller — a share capture, typically
            // — had a page on the server it could no longer name, and its
            // retry created a second one. Queueing means the body is
            // durably the user's, `EditFlushWorker` carries it, and the
            // caller gets the page either way. It also gives the initial
            // body the same offline story every other save in the app has.
            val bodyOutcome = if (body.isEmpty()) {
                SaveOutcome.Saved
            } else {
                // Issue #31: whatever this says is handed back rather than
                // logged. `saveBody` queues a dropped network, but a 408, a
                // 5xx or a permission failure comes back as an Error — and
                // swallowing that left an empty remote page while the caller
                // reported a clean capture.
                saveBodyUnder(createdDto.id, body, generation)
            }
            val saved = pageDao.getById(createdDto.id)
            // Checked after the read, so a row the next account has under
            // the same id is never handed back as this page.
            if (!accountGeneration.isCurrent(generation)) {
                return accountChanged()
            }
            if (saved == null) {
                return appFailure(AppFailure.NotOnDevice)
            }
            return ApiResult.Success(PageCreation(page = saved.toDomain(), bodyOutcome = bodyOutcome))
        }

        override suspend fun trashPage(pageId: Long): ApiResult<Unit> =
            accountGeneration.bound { generation -> trashPageBound(pageId, generation) }

        private suspend fun trashPageBound(
            pageId: Long,
            generation: Long,
        ): ApiResult<Unit> {
            val entity = pageDao.getById(pageId)
                ?: return appFailure(AppFailure.NotOnDevice)
            if (entity.parentId == 0L) {
                return appFailure(AppFailure.LandingPage)
            }
            val result = apiCall { api.trashPage(entity.collectiveId, pageId) }
            if (result is ApiResult.Success) {
                // Drop the local row directly. The previous keep-list dance
                // (observe → first → filter → deleteMissingForCollective)
                // raced against parallel syncs and could drop unrelated rows
                // — see B-9 in the audit findings. B-66: with the page row
                // gone, its attachments and any queued edit are unreachable
                // rows nothing will ever clean up, so cascade by hand. The
                // page is recoverable from the server-side trash; a queued
                // local edit to it isn't, but it couldn't have been flushed
                // either — the file has moved out from under its WebDAV path.
                val recorded = writeUnder(generation) {
                    cascadeForPages(listOf(pageId))
                    pageDao.deleteById(pageId)
                }
                if (!recorded) return accountChanged()
            }
            return result
        }

        // One operation, though it makes two requests.
        override suspend fun listTrashedPages(collectiveId: Long): ApiResult<List<Page>> =
            accountGeneration.bound { listTrashedPagesBound(collectiveId) }

        private suspend fun listTrashedPagesBound(collectiveId: Long): ApiResult<List<Page>> =
            apiCall {
                // R-48: same two independent requests as `refresh`, same fix.
                val (tagNames, envelope) = coroutineScope {
                    val tags = async { fetchTagNamesById(collectiveId) }
                    val pages = async { api.listTrashedPages(collectiveId) }
                    tags.await() to pages.await()
                }
                val now = System.currentTimeMillis()
                envelope.ocs.data.pages.map { dto ->
                    dto
                        .toEntity(
                            collectiveId = collectiveId,
                            now = now,
                            existingBody = null,
                            existingEtag = null,
                            existingDraft = null,
                            existingBodyTimestamp = null,
                            // These rows are never cached — they exist to
                            // render the trash screen — so there is no
                            // existing `tagsCsv` to preserve. A failed tag
                            // lookup shows the entries without chips.
                            tagNamesById = tagNames,
                        ).toDomain()
                }
            }

        override suspend fun restorePage(
            collectiveId: Long,
            pageId: Long,
        ): ApiResult<Unit> =
            accountGeneration.bound { generation ->
                val result = apiCall { api.restoreTrashedPage(collectiveId, pageId) }
                if (result is ApiResult.Success) {
                    refreshUnder(collectiveId, generation)
                }
                // The restored page is only in the cache if the refresh after
                // it landed on this account.
                result.unlessAccountChanged(accountGeneration, generation)
            }

        override suspend fun purgePage(
            collectiveId: Long,
            pageId: Long,
        ): ApiResult<Unit> = accountGeneration.bound { apiCall { api.purgeTrashedPage(collectiveId, pageId) } }

        override fun observeBacklinksFor(
            collectiveId: Long,
            pageId: Long,
        ): Flow<List<Page>> {
            // R-57: narrow to the rows that mention the id in SQL instead
            // of walking the whole collective in Kotlin. `linkedPageIdsCsv`
            // is only ever written by `toLongCsv`, so it is bare digits and
            // commas — wrapping the column in separators on both sides lets
            // one LIKE match the id whether it sits first, last, alone or
            // in the middle, and can't confuse `5` with `15`.
            val likePattern = "%$ID_CSV_SEP$pageId$ID_CSV_SEP%"
            return pageDao.observeBacklinksIn(collectiveId, ID_CSV_SEP, likePattern).map { rows ->
                // Same exact-match filter as before, over the parsed ids:
                // the LIKE only has to narrow, and a page that links to
                // itself still mustn't appear in its own backlinks.
                rows
                    .asSequence()
                    .filter { row -> row.id != pageId && pageId in row.linkedPageIdsCsv.toLongCsvList() }
                    .map { it.toDomain() }
                    .toList()
            }
        }

        override fun observePagesWithTagInCollective(
            collectiveId: Long,
            tagName: String,
        ): Flow<List<PageListItem>> {
            // B-53: escape `%`/`_`/`\\` in the tag name so they don't act
            // as LIKE wildcards. Worst case before this fix was
            // `tagName = "%"` matching every tagged row and loading the
            // whole collective into the post-filter. The DAO query carries
            // `ESCAPE '\\'` to pair with this escaper.
            return pageDao
                .observePagesWithTagInCollective(collectiveId, TAG_SEP_STRING, tagLikePattern(tagName))
                // R-55: as in `observePageList` — a body write re-runs this
                // query too, and nothing it returns depends on a body.
                .distinctUntilChanged()
                .map { rows ->
                    // Defence in depth: exact-match filter against the
                    // unescaped name absorbs any LIKE corner case we
                    // missed and the (rare) case where a tag was
                    // reordered into a different CSV slot mid-query.
                    rows
                        .filter { tagName in splitTags(it.tagsCsv) }
                        .map { it.toDomain() }
                }
        }

        override suspend fun resolvePageByTitle(
            collectiveId: Long,
            title: String,
        ): Long? {
            // R-32: case-insensitive `.md` strip (previous double
            // `removeSuffix` only caught `.md` and `.MD`, slipping `.Md`).
            val trimmed = title.trim()
            val withoutMd = if (trimmed.endsWith(".md", ignoreCase = true)) {
                trimmed.dropLast(3)
            } else {
                trimmed
            }
            val cleaned = withoutMd.trim()
            if (cleaned.isEmpty()) return null
            return pageDao.findIdByTitleInCollective(collectiveId, cleaned)
        }

        override suspend fun appendToPage(
            pageId: Long,
            text: String,
        ): SaveOutcome = accountGeneration.bound { generation -> appendToPageBound(pageId, text, generation) }

        private suspend fun appendToPageBound(
            pageId: Long,
            text: String,
            generation: Long,
        ): SaveOutcome {
            val entity = pageDao.getById(pageId)
                ?: return SaveOutcome.Error(Failure.App(AppFailure.NotOnDevice))
            // Make sure we have the current body before appending, otherwise
            // we'd overwrite the page with just the appended snippet.
            //
            // Issue #18: a queued edit outranks the row's cached body, which
            // is the server's. Appending to the row instead meant a share
            // into a page edited offline dropped that edit — and it must not
            // fall through to `fetchBody` either, since the queue only holds
            // anything when the network already refused us.
            val baseBody = editQueueDao.pendingBody(pageId)
                ?: entity.bodyMd
                ?: run {
                    val fetched = fetchBodyBound(pageId, generation)
                    if (fetched !is ApiResult.Success) {
                        return SaveOutcome.Error(fetched.failure() ?: Failure.Unexpected(null))
                    }
                    fetched.data
                }
            return saveBodyUnder(pageId, appendedBody(baseBody, text), generation)
        }

        override suspend fun retargetAttachmentRef(
            pageId: Long,
            oldName: String,
            newName: String,
        ): SaveOutcome = accountGeneration.bound { generation -> retargetAttachmentRefBound(pageId, oldName, newName, generation) }

        private suspend fun retargetAttachmentRefBound(
            pageId: Long,
            oldName: String,
            newName: String,
            generation: Long,
        ): SaveOutcome {
            val outcome = retargetInCachedBody(pageId, oldName, newName, generation)
            // The page had changed on the server, and a draft waiting on it
            // left no room to keep this as another. The cache holds the
            // changed page now, so the reference is repointed in that.
            return if (outcome == SaveOutcome.Error(Failure.App(AppFailure.DraftWaiting))) {
                retargetInCachedBody(pageId, oldName, newName, generation)
            } else {
                outcome
            }
        }

        private suspend fun retargetInCachedBody(
            pageId: Long,
            oldName: String,
            newName: String,
            generation: Long,
        ): SaveOutcome {
            if (oldName == newName) return SaveOutcome.Saved
            val entity = pageDao.getById(pageId) ?: return SaveOutcome.Error(Failure.App(AppFailure.NotOnDevice))
            // Same precedence as `appendToPage`: a queued edit is the local
            // truth about this body, the row's cached copy is the server's,
            // and only a page we have never held the body of needs fetching.
            // Unlike append, a failure to get one is not worth reporting —
            // nothing the user did is waiting on it, and the next refresh of
            // a body that has no local copy will carry the server's own
            // reference anyway.
            val baseBody = editQueueDao.pendingBody(pageId)
                ?: entity.bodyMd
                ?: return SaveOutcome.Error(Failure.App(AppFailure.NotOnDevice))
            val retargeted = retargetAttachmentRefs(baseBody, pageId, oldName, newName)
            if (retargeted == baseBody) return SaveOutcome.Saved
            return saveBodyUnder(pageId, retargeted, generation)
        }

        override suspend fun movePage(
            pageId: Long,
            newParentPageId: Long,
        ): ApiResult<Unit> = accountGeneration.bound { generation -> movePageBound(pageId, newParentPageId, generation) }

        private suspend fun movePageBound(
            pageId: Long,
            newParentPageId: Long,
            generation: Long,
        ): ApiResult<Unit> {
            val entity = pageDao.getById(pageId)
                ?: return appFailure(AppFailure.NotOnDevice)
            val newParent = pageDao.getById(newParentPageId) ?: return appFailure(AppFailure.NotOnDevice)
            if (newParent.collectiveId != entity.collectiveId) {
                // Cross-collective moves use a separate `PUT /pages/{id}/to/{newCollectiveId}`
                // endpoint. Out of scope for now.
                return appFailure(AppFailure.CrossCollectiveMove)
            }
            if (entity.parentId == newParentPageId) return ApiResult.Success(Unit)
            // OCS-2: `PUT /pages/{id}` body `{parentId}` moves the page
            // (and its directory, if it's a folder page) atomically.
            // Server handles leaf-to-folder promotion of the new parent,
            // so the previous `isFolderPage()` guard on the target is
            // gone — same as createPage in 18h.
            val result = apiCall {
                api.updatePage(entity.collectiveId, pageId, mapOf("parentId" to newParentPageId.toString()))
            }
            if (result is ApiResult.Success) {
                if (!carryLocalStateToNewId(entity, result.data.ocs.data.page, generation)) return accountChanged()
                refreshUnder(entity.collectiveId, generation)
            }
            return result.mapSuccess { }.unlessAccountChanged(accountGeneration, generation)
        }

        override suspend fun copyPage(
            collectiveId: Long,
            pageId: Long,
        ): ApiResult<Page> = accountGeneration.bound { generation -> copyPageBound(collectiveId, pageId, generation) }

        private suspend fun copyPageBound(
            collectiveId: Long,
            pageId: Long,
            generation: Long,
        ): ApiResult<Page> {
            val now = System.currentTimeMillis()
            val result = apiCall { api.copyPage(collectiveId, pageId, copy = true) }
            return result
                .mapSuccess { envelope ->
                    val createdDto = envelope.ocs.data.page
                    val entity = createdDto.toEntity(
                        collectiveId = collectiveId,
                        now = now,
                        existingBody = null,
                        existingEtag = null,
                        existingDraft = null,
                        existingBodyTimestamp = null,
                        // B-69: as in `createPage` — the copy carries no resolved
                        // tags yet, which is different from an unknown tag list.
                        // The `refresh` below picks up whatever the server copied.
                        tagNamesById = emptyMap(),
                    )
                    if (!writeUnder(generation) { pageDao.upsertAll(listOf(entity)) }) return accountChanged()
                    // Refresh the collective so the parent's `subpageOrder` and
                    // any other side-effects of duplication (folder promotion if
                    // the source was a folder) land too.
                    refreshUnder(collectiveId, generation)
                    entity.toDomain()
                }.unlessAccountChanged(accountGeneration, generation)
        }

        override suspend fun setSubpageOrder(
            collectiveId: Long,
            parentPageId: Long,
            subpageOrderIds: List<Long>,
        ): ApiResult<Unit> =
            accountGeneration.bound { generation ->
                setSubpageOrderBound(collectiveId, parentPageId, subpageOrderIds, generation)
            }

        private suspend fun setSubpageOrderBound(
            collectiveId: Long,
            parentPageId: Long,
            subpageOrderIds: List<Long>,
            generation: Long,
        ): ApiResult<Unit> {
            val parent = pageDao.getById(parentPageId)
                ?: return appFailure(AppFailure.NotOnDevice)
            val previousCsv = parent.subpageOrderCsv
            val nextCsv = subpageOrderIds.toLongCsv()
            if (nextCsv == previousCsv) return ApiResult.Success(Unit)

            // Optimistic local write — the tree's order is driven by the
            // parent's `subpageOrderCsv` (Batch 23), so the row reshuffles
            // before the network call returns.
            if (!writeUnder(generation) { pageDao.updateSubpageOrderCsv(parentPageId, nextCsv) }) return accountChanged()
            val result = apiCall {
                api.setSubpageOrder(collectiveId, parentPageId, subpageOrderIds.toJsonLongArray())
            }
            if (result !is ApiResult.Success) {
                writeUnder(generation) { pageDao.updateSubpageOrderCsv(parentPageId, previousCsv) }
            }
            return result.mapSuccess { }
        }
    }

/**
 * Separator `toLongCsv` writes id columns with. Named here because R-57's
 * backlink LIKE pattern has to be built out of the same character the
 * column was written with, and a silent mismatch would just quietly return
 * no backlinks.
 */
private const val ID_CSV_SEP = ","

/**
 * What opening a page should do about its markdown body.
 *
 * Note what isn't here: a "leave it alone" arm. Before B-58 the page screen
 * fetched a body only when it had none cached, which meant a page's content
 * was pulled exactly once per install and then never checked again — nothing
 * else in the app re-fetches markdown, so an edit made anywhere else was
 * invisible forever. Every open now either revalidates or fetches.
 */
internal sealed interface BodyFetchPlan {
    /** Nothing cached to validate against — ask for the whole body. */
    data object FetchWhole : BodyFetchPlan

    /** Ask the server whether [etag] is still current. */
    data class Revalidate(
        val etag: String,
    ) : BodyFetchPlan
}

/**
 * A cached body with no ETag can't be revalidated — the etag column only
 * populates on a fetch, so a body without one predates that or came from a
 * server that didn't send one. Fetch it whole and pick up an ETag for next
 * time.
 *
 * Likewise a body of unknown version ([bodyTimestamp] null): one from before
 * that column existed, or the user's own save. A `304` carries no
 * `Last-Modified`, so only a whole fetch can say which version it is — what
 * Home's "Updated since you read it" compares against.
 * [BODY_TIMESTAMP_UNAVAILABLE] is a known answer (the server sends none), so
 * it revalidates as normal.
 */
internal fun bodyFetchPlan(
    bodyMd: String?,
    bodyEtag: String?,
    bodyTimestamp: Long?,
): BodyFetchPlan =
    if (bodyMd != null && bodyEtag != null && bodyTimestamp != null) {
        BodyFetchPlan.Revalidate(bodyEtag)
    } else {
        BodyFetchPlan.FetchWhole
    }

/** What a foreground save should write against. See [savePrecondition]. */
internal data class SavePrecondition(
    val baseEtag: String?,
    val forceWrite: Boolean,
)

/**
 * The `If-Match` value a foreground save should carry.
 *
 * Issue #29, and a regression the reader-side overlay in #18 introduced. The
 * precondition used to come straight off the page row, which is wrong as soon
 * as a queued edit exists, because the two describe different things: the
 * page row's ETag is *the server's current version*, and the queued body was
 * written against whatever the chain started from.
 *
 * The sequence that lost data: fetch at ETag A, go offline, edit and save
 * (queued with baseEtag A), another client writes and the server moves to
 * ETag B, come back online and reopen the page. Revalidation advances the row
 * to B — deliberately, and #18 made the editor keep showing the *queued*
 * body over it. Press Save and the queued body went out with `If-Match: B`,
 * which succeeds, silently discarding the other client's edit and deleting
 * the queue row that held the only evidence. Before #18 the editor had shown
 * the server's text instead, so the same keypress wrote B back over B and the
 * flush worker later reported the conflict properly.
 *
 * So a non-conflicted queue row's own metadata wins, exactly as
 * `EditFlushWorker` uses it: its `baseEtag`, and `forceWrite` collapsing the
 * precondition to none because the user has already chosen to override it
 * (B-46). A 412 then routes into the conflict branch, which parks the text as
 * a draft — recoverable, and visible.
 *
 * A `CONFLICTED` row is deliberately not used. Its draft is already on the
 * page row beside the server's body, the user has been shown both, and the
 * page's ETag is the version they were shown.
 */
internal fun savePrecondition(
    queued: EditQueueEntity?,
    pageEtag: String?,
): SavePrecondition =
    when {
        queued == null || queued.status == "CONFLICTED" -> SavePrecondition(pageEtag, forceWrite = false)
        queued.forceWrite -> SavePrecondition(baseEtag = null, forceWrite = true)
        else -> SavePrecondition(queued.baseEtag, forceWrite = false)
    }

/**
 * The queue row a fresh offline save should leave behind, given the row
 * already there (if any).
 *
 * `EditQueueEntity.pageId` is the primary key and the write is an `@Upsert`,
 * so a second offline save *replaces* the first row rather than adding one.
 * That is the right shape — every reader overlays the queued body, so
 * [newBody] already contains the earlier edit — but only if the metadata
 * describing what the edit is written *against* survives the replacement.
 * Issue #18:
 *
 *  - [EditQueueEntity.baseEtag] stays the ETag the chain started from rather
 *    than being re-read off the page row. A null on an existing row is
 *    meaningful — a force-write, or a server that sends no `ETag` — and
 *    healing it back to the page's ETag would re-arm an `If-Match` the user
 *    has already overridden.
 *  - [EditQueueEntity.forceWrite] is sticky. Once the user has chosen
 *    "replace with my draft", the edits they go on to make are still theirs
 *    to force; dropping the flag hands the next flush a precondition to fail
 *    and turns their override back into a conflict (B-46).
 *  - [EditQueueEntity.queuedAt] keeps the earliest time, so one page being
 *    edited over and over can't keep pushing itself behind older pages in
 *    `pendingEntries`' ordering.
 *
 * `status` is deliberately reset to `PENDING`: the caller has already
 * refused to queue on top of a `CONFLICTED` row, so the only status this can
 * overwrite is `IN_FLIGHT` — a row whose PUT is in progress, which the
 * worker re-reads before settling (`settledQueueRow`).
 */
internal fun coalesceQueuedEdit(
    existing: EditQueueEntity?,
    pageId: Long,
    serverEtag: String?,
    newBody: String,
    now: Long,
): EditQueueEntity =
    EditQueueEntity(
        pageId = pageId,
        baseEtag = if (existing != null) existing.baseEtag else serverEtag,
        newBodyMd = newBody,
        queuedAt = existing?.queuedAt ?: now,
        status = "PENDING",
        forceWrite = existing?.forceWrite ?: false,
    )

/**
 * [text] appended to [base] as a fresh markdown block.
 *
 * Two newlines, not one: an append to a body ending in `# Heading` would
 * otherwise produce `# Heading\nshared text`, which parses *inside* the
 * heading (B-16). The blank line forces a new block.
 */
internal fun appendedBody(
    base: String,
    text: String,
): String =
    when {
        base.isEmpty() -> text
        base.endsWith("\n\n") -> base + text
        base.endsWith("\n") -> base + "\n" + text
        else -> base + "\n\n" + text
    }

/**
 * B-53: the LIKE pattern for a tag in a `tagsCsv`, with `%`, `_` and `\\`
 * escaped so a tag name can't act as a wildcard — `tagName = "%"` once
 * matched every tagged row. The DAO queries carry `ESCAPE '\\'` to pair with
 * this.
 */
internal fun tagLikePattern(tagName: String): String {
    val escapedTag = tagName
        .replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_")
    return "%$TAG_SEP_STRING$escapedTag$TAG_SEP_STRING%"
}

/** Tags across [tagsCsvs], counted per page; most used first, then by name. */
internal fun tagCounts(tagsCsvs: List<String>): List<TagCount> =
    tagsCsvs
        .flatMap { splitTags(it).distinct() }
        .groupingBy { it }
        .eachCount()
        .map { (name, count) -> TagCount(name, count) }
        .sortedWith(compareByDescending<TagCount> { it.pageCount }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
