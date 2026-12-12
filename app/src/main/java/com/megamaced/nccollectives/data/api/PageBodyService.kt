package com.megamaced.nccollectives.data.api

import com.megamaced.nccollectives.data.ServerStringValidation
import com.megamaced.nccollectives.data.auth.AccountBoundCallFactory
import com.megamaced.nccollectives.data.auth.AccountChangedException
import com.megamaced.nccollectives.data.auth.TokenStore
import com.megamaced.nccollectives.data.auth.UserIdResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resumeWithException

/**
 * A page body along with the WebDAV ETag the server returned for it, and its
 * `Last-Modified` in epoch seconds — the same file mtime the Collectives page
 * list reports as the page's `timestamp`. Null if the server sent none.
 */
data class PageBody(
    val markdown: String,
    val etag: String?,
    val lastModified: Long?,
)

/**
 * Outcome of a conditional body fetch ([PageBodyService.fetchBodyIfChanged]).
 *
 * [NotModified] is the common case on a revalidation — the server answered
 * `304` and sent no body, which is what makes "check for changes every time
 * a page is opened" affordable on mobile data.
 */
sealed interface ConditionalBody {
    data object NotModified : ConditionalBody

    data class Modified(
        val body: PageBody,
    ) : ConditionalBody
}

/**
 * Fetches and saves a page's markdown body over WebDAV. The Collectives REST
 * API only returns metadata — the markdown itself lives as a plain file in
 * the user's Files area under `{collectivePath}/{filePath}/{fileName}` and
 * is accessed via `GET`/`PUT` on `/remote.php/dav/files/{userId}/...`.
 *
 * `{userId}` is the account's user id on the server, which can differ from
 * the login name the credentials carry. Every entry point asks
 * [userIdResolver] for it first and sends nothing without it: the call
 * comes back an [ApiResult.NetworkError], which queued work retries as it
 * does offline.
 *
 * Uses the shared authenticated client, through [AccountBoundCallFactory],
 * so the [AuthInterceptor] attaches Basic auth; [HostInterceptor] rewrites
 * the placeholder URL we build to the real Nextcloud host at request time.
 */
@Singleton
class PageBodyService
    @Inject
    constructor(
        private val callFactory: AccountBoundCallFactory,
        private val tokenStore: TokenStore,
        private val userIdResolver: UserIdResolver,
    ) {
        /**
         * The page's body and the version it is.
         *
         * [uncompressed] asks for it as stored rather than gzipped, which is
         * what a validator to write against needs (issue #34). A proxy that
         * compresses a response on the way out may rewrite its ETag — Apache
         * appends `-gzip`, nginx weakens it — and the origin then refuses
         * that form in `If-Match`. One sent uncompressed is the origin's own.
         */
        suspend fun fetchBody(
            collectivePath: String,
            filePath: String,
            fileName: String,
            uncompressed: Boolean = false,
        ): ApiResult<PageBody> {
            val userId = userIdResolver.requireUserId() ?: return userIdUnknown()
            val url = buildWebDavUrl(userId, collectivePath, filePath, fileName) ?: return unbuildableUrl()
            val builder = Request
                .Builder()
                .url(url)
                .get()
            // Set explicitly, so OkHttp doesn't ask for gzip on our behalf.
            if (uncompressed) builder.header("Accept-Encoding", "identity")
            val request = builder.build()
            return webDavCall(request, cancellableRead = true) { response ->
                PageBody(
                    markdown = response.body?.string().orEmpty(),
                    etag = normaliseEtag(response.header("ETag")),
                    lastModified = lastModifiedSeconds(response),
                )
            }
        }

        /**
         * Revalidating variant of [fetchBody]. Sends [knownEtag] as
         * `If-None-Match`, so an unchanged page costs a bare `304` with no
         * body rather than a full re-download (B-58).
         *
         * The quoting mirrors [saveBody]'s `If-Match`: [normaliseEtag]
         * stripped the quotes and any weak-validator prefix on the way in,
         * so they go back on here. A server that answers a normalised strong
         * form with `W/"…"` still matches — RFC 7232 mandates the *weak*
         * comparison function for `If-None-Match`, which ignores the prefix.
         */
        suspend fun fetchBodyIfChanged(
            collectivePath: String,
            filePath: String,
            fileName: String,
            knownEtag: String,
        ): ApiResult<ConditionalBody> {
            val userId = userIdResolver.requireUserId() ?: return userIdUnknown()
            val url = buildWebDavUrl(userId, collectivePath, filePath, fileName) ?: return unbuildableUrl()
            val request = Request
                .Builder()
                .url(url)
                .header("If-None-Match", "\"$knownEtag\"")
                .get()
                .build()
            return webDavCall(request, extraSuccessCodes = setOf(304), cancellableRead = true) { response ->
                if (response.code == 304) {
                    ConditionalBody.NotModified
                } else {
                    ConditionalBody.Modified(
                        PageBody(
                            markdown = response.body?.string().orEmpty(),
                            etag = normaliseEtag(response.header("ETag")),
                            lastModified = lastModifiedSeconds(response),
                        ),
                    )
                }
            }
        }

        /**
         * Writes [body] to the page's WebDAV path. If [baseEtag] is non-null
         * it is sent as `If-Match`, so a 412 fires when the server-side body
         * has changed since [baseEtag] was captured. Returns the new ETag.
         */
        suspend fun saveBody(
            collectivePath: String,
            filePath: String,
            fileName: String,
            body: String,
            baseEtag: String?,
        ): ApiResult<String?> {
            val userId = userIdResolver.requireUserId() ?: return userIdUnknown()
            val url = buildWebDavUrl(userId, collectivePath, filePath, fileName) ?: return unbuildableUrl()
            val builder = Request
                .Builder()
                .url(url)
                .put(body.toRequestBody(MARKDOWN.toMediaType()))
            if (baseEtag != null) {
                builder.header("If-Match", "\"$baseEtag\"")
            }
            return webDavCall(builder.build()) { response -> normaliseEtag(response.header("ETag")) }
        }

        /**
         * Creates a WebDAV collection (directory). Returns success if the
         * directory was created (`201`) or already exists (`405`). Used to
         * lazily materialise `.attachments.<pageId>` before the first upload.
         */
        suspend fun ensureCollection(
            collectivePath: String,
            filePath: String,
            directoryName: String,
        ): ApiResult<Unit> {
            val userId = userIdResolver.requireUserId() ?: return userIdUnknown()
            val url = buildWebDavUrl(userId, collectivePath, filePath, directoryName, asCollection = true)
                ?: return unbuildableUrl()
            val request = Request
                .Builder()
                .url(url)
                .method("MKCOL", null)
                .build()
            return webDavCall(request, extraSuccessCodes = setOf(405)) { }
        }

        /**
         * Creates a binary file at `(collectivePath, filePath, fileName)`.
         *
         * `If-None-Match: *` makes it a *create*, not a write: the server
         * refuses with 412 — which [webDavCall] folds into
         * [ApiResult.Conflict] — if anything is already at that path.
         *
         * Issue #24: this used to be an unconditional PUT, with the
         * disambiguation left entirely to the caller's
         * `resolveCollisionFreeName`, which probes only the *local*
         * attachments table. So a name that looked free locally because the
         * cache was stale, incomplete, or predated another client's upload
         * was written over. Note the asymmetry it leaves behind: page bodies
         * have guarded writes with `If-Match` and revalidated reads with
         * `If-None-Match` since the beginning, and attachment uploads carried
         * no precondition at all. Only the server can settle this — a
         * pre-upload refresh narrows the window and cannot close it.
         */
        suspend fun uploadFile(
            collectivePath: String,
            filePath: String,
            fileName: String,
            body: RequestBody,
        ): ApiResult<String?> {
            val userId = userIdResolver.requireUserId() ?: return userIdUnknown()
            val url = buildWebDavUrl(userId, collectivePath, filePath, fileName) ?: return unbuildableUrl()
            val request = Request
                .Builder()
                .url(url)
                .header("If-None-Match", "*")
                .put(body)
                .build()
            return webDavCall(request) { response -> normaliseEtag(response.header("ETag")) }
        }

        /**
         * Removes the file at `(collectivePath, filePath, fileName)`.
         *
         * Issue #35: used to undo an upload the user cancelled while its PUT
         * was already on the wire. `404` counts as success — the object not
         * being there is the outcome asked for, and the tombstone that drives
         * this is retried, so a second attempt against an already-deleted
         * file must settle rather than loop.
         *
         * WebDAV rather than the OCS `deleteAttachment` endpoint because that
         * one needs the server-assigned attachment id, which only arrives on
         * the next listing — and the whole point here is to remove the object
         * before any listing sees it.
         *
         * [ifMatch] is the ETag the upload was answered with, sent as
         * `If-Match` so only those bytes are removed: a file replaced since
         * comes back `412`, as [ApiResult.Conflict] (issue #56).
         */
        suspend fun deleteFile(
            collectivePath: String,
            filePath: String,
            fileName: String,
            ifMatch: String? = null,
        ): ApiResult<Unit> {
            val userId = userIdResolver.requireUserId() ?: return userIdUnknown()
            val url = buildWebDavUrl(userId, collectivePath, filePath, fileName) ?: return unbuildableUrl()
            val builder = Request
                .Builder()
                .url(url)
                .delete()
            if (ifMatch != null) builder.header("If-Match", "\"$ifMatch\"")
            return webDavCall(builder.build(), extraSuccessCodes = setOf(404)) { }
        }

        /**
         * Streams the file at `(collectivePath, filePath, fileName)` into
         * [target], returning the `Content-Type` the server reported (which
         * is more trustworthy than guessing from the extension). Used to
         * stage a non-image attachment in the app cache before handing it to
         * another app via `ACTION_VIEW`.
         *
         * Streamed rather than buffered: attachments are arbitrary user
         * files, and a multi-MB PDF read into a `ByteArray` first would be a
         * needless allocation spike on the exact devices least able to
         * absorb one. Partial writes are cleaned up by the caller.
         */
        suspend fun downloadTo(
            collectivePath: String,
            filePath: String,
            fileName: String,
            target: java.io.File,
        ): ApiResult<String?> {
            val userId = userIdResolver.requireUserId() ?: return userIdUnknown()
            val url = buildWebDavUrl(userId, collectivePath, filePath, fileName) ?: return unbuildableUrl()
            val request = Request
                .Builder()
                .url(url)
                .get()
                .build()
            return webDavCall(request) { response ->
                response.body.byteStream().use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
                response
                    .header("Content-Type")
                    ?.substringBefore(';')
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            }
        }

        /**
         * R-20: shared WebDAV call boilerplate. Dispatches the call on the
         * IO pool, maps response codes into [ApiResult] (200..299 + any
         * [extraSuccessCodes] → Success via [onSuccess]; 401 → Unauthorised;
         * 412 → Conflict; rest → HttpError) and routes IOException →
         * NetworkError, except a refusal for a changed account, + anything
         * else → Unexpected. Eliminates four
         * identical try/withContext/use blocks that previously diverged
         * subtly (e.g. ensureCollection accepted 405; only some sites
         * normalised the ETag).
         */
        private suspend fun <T> webDavCall(
            request: Request,
            extraSuccessCodes: Set<Int> = emptySet(),
            cancellableRead: Boolean = false,
            onSuccess: (Response) -> T,
        ): ApiResult<T> {
            val readResponse: (Response) -> ApiResult<T> = { response ->
                response.use {
                    when {
                        response.code in 200..299 || response.code in extraSuccessCodes -> ApiResult.Success(onSuccess(response))
                        response.code == 401 -> ApiResult.Unauthorised
                        response.code == 412 -> ApiResult.Conflict
                        else -> ApiResult.HttpError(response.code, response.message)
                    }
                }
            }
            return try {
                if (cancellableRead) {
                    callFactory.newCall(request).awaitRead(readResponse)
                } else {
                    withContext(Dispatchers.IO) { readResponse(callFactory.newCall(request).execute()) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AccountChangedException) {
                ApiResult.Unexpected(e)
            } catch (e: IOException) {
                ApiResult.NetworkError(e)
            } catch (e: Exception) {
                ApiResult.Unexpected(e)
            }
        }

        /** Keep cancellation attached to the call until the response body has been read and closed. */
        private suspend fun <T> Call.awaitRead(readResponse: (Response) -> T): T =
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { cancel() }
                enqueue(
                    object : Callback {
                        override fun onFailure(
                            call: Call,
                            e: IOException,
                        ) {
                            continuation.resumeWithException(e)
                        }

                        override fun onResponse(
                            call: Call,
                            response: Response,
                        ) {
                            continuation.resumeWith(runCatching { readResponse(response) })
                        }
                    },
                )
            }

        /**
         * A fully-qualified WebDAV URL string for `(collectivePath,
         * filePath, fileName)`, for the UI to hand attachment URLs to Coil.
         * `HostInterceptor` rewrites the host at request time anyway, but
         * the real host here keeps the cache key stable.
         *
         * Built from the user id the account's record already holds, without
         * asking the server for it. Until [webDavUserId] has one, and for
         * inputs that fail validation, there is no URL and this throws. Its
         * callers, `AttachmentRepositoryImpl.remoteUrlFor` and
         * `AttachmentRepositoryImpl.attachmentsBaseUrl`, catch that as "no
         * URL", and build again when [webDavUserId] changes.
         */
        fun resourceUrl(
            collectivePath: String,
            filePath: String,
            fileName: String,
        ): String =
            buildWebDavUrl(tokenStore.getCredentials()?.userId, collectivePath, filePath, fileName)
                ?: throw IllegalStateException("No WebDAV URL: no user id yet, or unvalidated inputs") // i18n-ignore: caught

        /**
         * B-68: every WebDAV entry point maps an unbuildable URL to this
         * instead of throwing.
         *
         * The URL is assembled from server-supplied strings and the stored
         * credentials, so it can legitimately fail: signed out mid-call, a
         * stored host that no longer parses, or a `PageDto.fileName` that
         * fails S-14′ validation (it defaults to `""`, and
         * `cleanPathSegment("")` returns null — so this is reachable from
         * ordinary bad data, not just a hostile server). Because every call
         * site built its `Request` *before* [webDavCall]'s try block, the
         * previous `IllegalStateException` sailed past all of the
         * `ApiResult` error handling and out through
         * `PageRepositoryImpl.fetchBody`/`refreshBodyIfChanged`/`saveBody`,
         * neither of which wraps in `apiCall` — i.e. straight into
         * `viewModelScope` and a process crash. Same posture as
         * `AttachmentRepositoryImpl.remoteUrlFor` and
         * `DirectEditingRepositoryImpl.serverPathFor`, which already treat
         * this failure as data rather than an exception.
         */
        private fun unbuildableUrl(): ApiResult<Nothing> = appFailure(AppFailure.UnsafePath)

        /**
         * Null once the account's user id can be had, asking for it if need
         * be, as every entry point here does first; otherwise the retryable
         * error they return without it. For work that has to know its
         * WebDAV calls can be made before it does something it can't take
         * back.
         */
        suspend fun missingUserId(): ApiResult<Nothing>? = if (userIdResolver.requireUserId() == null) userIdUnknown() else null

        /** Retryable, as an unreachable server is: the id comes from that server. */
        private fun userIdUnknown(): ApiResult<Nothing> =
            ApiResult.NetworkError(IOException("The account's user id isn't known yet")) // i18n-ignore: never shown

        /**
         * The account's user id as its record holds it, following every
         * change; URLs built from [resourceUrl] are built again from it.
         */
        val webDavUserId: Flow<String?> get() = userIdResolver.id

        /**
         * Null without a [userId], or when the URL can't be built: see
         * [unbuildableUrl]. The entry points that send pass the id
         * [userIdResolver] gave them; [resourceUrl] passes the record's.
         */
        private fun buildWebDavUrl(
            userId: String?,
            collectivePath: String,
            filePath: String,
            fileName: String,
            asCollection: Boolean = false,
        ): String? {
            val credentials = tokenStore.getCredentials() ?: return null
            val base = credentials.host.toHttpUrlOrNull() ?: return null
            if (userId == null) return null
            val builder = base
                .newBuilder()
                .addPathSegment("remote.php")
                .addPathSegment("dav")
                .addPathSegment("files")
                .addPathSegment(userId)
            // S-14′: every server-supplied segment is validated before
            // being spliced into the URL. `addPathSegment` percent-encodes
            // an embedded `/` but leaves `..` intact — without this gate a
            // compromised server returning `collectivePath="../../"` would
            // walk the WebDAV request up the user's Files tree.
            if (!appendSegments(builder, collectivePath)) return null
            if (filePath.isNotEmpty() && !appendSegments(builder, filePath)) return null
            val finalSegment = ServerStringValidation.cleanPathSegment(fileName) ?: return null
            builder.addPathSegment(finalSegment)
            val result = builder.build().toString()
            // OkHttp's HttpUrl trims trailing slashes; WebDAV PROPFIND/MKCOL
            // on a directory benefits from the trailing slash so the server
            // never returns a 301 redirect to the canonical form.
            return if (asCollection && !result.endsWith('/')) "$result/" else result
        }

        /** False when any segment of [raw] fails validation; [builder] is then unusable. */
        private fun appendSegments(
            builder: okhttp3.HttpUrl.Builder,
            raw: String,
        ): Boolean {
            raw
                .trim('/')
                .split('/')
                .filter { it.isNotEmpty() }
                .forEach { segment ->
                    val clean = ServerStringValidation.cleanPathSegment(segment) ?: return false
                    builder.addPathSegment(clean)
                }
            return true
        }

        /**
         * B-40: strip the RFC 9110 weak-validator prefix and surrounding
         * quotes, so what is stored is the opaque tag and every header this
         * class writes re-quotes it as a strong validator.
         *
         * Issue #34 argues this is invalid validator handling, and on the
         * letter of the RFC it is: `W/"abc"` and `"abc"` are unequal under
         * the strong comparison `If-Match` requires, so an origin whose *own*
         * ETag is weak must reject `If-Match: "abc"`. Deliberately kept
         * anyway, because the case B-40 was written for is the other one —
         * a proxy weakening the header on the way out while the origin's
         * stored ETag stays strong, which is what "a mix of Apache configs in
         * the wild, some emitting weak, some strong, sometimes for the same
         * file" meant. There, stripping is what makes the save work, and
         * sending `W/"abc"` verbatim would 412 every time.
         *
         * The client cannot tell the two apart from a response header. And
         * against an origin that really holds a weak validator, neither form
         * can strong-compare, so no `If-Match` value saves. A save refused
         * that way re-reads the page uncompressed, which no proxy has
         * rewritten, and if it is still the text the edit started from,
         * writes again against the version just read
         * (`PageRepositoryImpl.saveBodyBound`) — still conditional, so an
         * edit landing in between is not overwritten. When that version is
         * the one already refused, the 412 stands: the conflict branch keeps
         * the user's text as a draft and offers "Replace with my draft".
         *
         * What is worth doing is not hiding it: a weak validator is logged,
         * so "every save on my server conflicts" is diagnosable from a log
         * rather than only from a packet capture.
         */
        private fun normaliseEtag(raw: String?): String? {
            if (raw != null && raw.trimStart().startsWith("W/")) {
                Timber.d(
                    "Server sent a weak ETag (%s); If-Match cannot guarantee lost-update prevention against it",
                    raw,
                )
            }
            return raw?.removePrefix("W/")?.trim('"')
        }

        private companion object {
            const val MARKDOWN = "text/markdown; charset=utf-8"
        }
    }

/** `Last-Modified` as epoch seconds, or null if absent or unparseable. */
private fun lastModifiedSeconds(response: okhttp3.Response): Long? =
    response.headers
        .getDate("Last-Modified")
        ?.time
        ?.div(1_000L)
