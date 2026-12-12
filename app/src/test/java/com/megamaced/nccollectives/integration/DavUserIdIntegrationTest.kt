package com.megamaced.nccollectives.integration

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import app.cash.turbine.test
import com.megamaced.nccollectives.data.api.ApiResult
import com.megamaced.nccollectives.data.api.PageBodyService
import com.megamaced.nccollectives.data.auth.AccountBinding
import com.megamaced.nccollectives.data.auth.AccountBoundCallFactory
import com.megamaced.nccollectives.data.auth.AccountStore
import com.megamaced.nccollectives.data.auth.CurrentUser
import com.megamaced.nccollectives.data.auth.StoredCredentials
import com.megamaced.nccollectives.data.auth.UserIdResolver
import com.megamaced.nccollectives.data.auth.accountIdOf
import com.megamaced.nccollectives.data.db.entity.AttachmentEntity
import com.megamaced.nccollectives.data.repository.AttachmentRepositoryImpl
import com.megamaced.nccollectives.data.repository.PageRepositoryImpl
import com.megamaced.nccollectives.di.NetworkModule
import com.megamaced.nccollectives.domain.model.SaveOutcome
import com.megamaced.nccollectives.domain.repository.AttachmentRepository
import com.megamaced.nccollectives.sync.AttachmentUploadWorker
import com.megamaced.nccollectives.sync.EditFlushWorker
import com.megamaced.nccollectives.sync.FlushFailureAction
import com.megamaced.nccollectives.sync.UploadFailureAction
import com.megamaced.nccollectives.sync.flushFailureAction
import com.megamaced.nccollectives.sync.httpStatusOf
import com.megamaced.nccollectives.sync.uploadFailureAction
import io.mockk.every
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * Issue #101: WebDAV paths are keyed on the server's user id, which can
 * differ from the login name the account signed in with. No WebDAV request
 * goes out until the id is known: it is looked up from OCS `/cloud/user`,
 * kept on the account's record, and a call made while it can't be had sends
 * nothing and comes back retryable.
 *
 * The account store is the real one's logic ([AccountStore.signedIn],
 * [AccountStore.withUserId]) over a plain value, without the encryption
 * underneath it, which Robolectric can't provide.
 */
@RunWith(AndroidJUnit4::class)
class DavUserIdIntegrationTest {
    private lateinit var env: IntegrationEnvironment
    private lateinit var dispatcher: RoutingDispatcher
    private lateinit var currentUser: CurrentUser
    private lateinit var bodyService: PageBodyService

    /** What the store holds. Tests change it to sign in, switch or re-authenticate. */
    @Volatile private var store = AccountStore()

    @Before
    fun setUp() {
        env = IntegrationEnvironment.create()
        dispatcher = RoutingDispatcher()
        env.server.dispatcher = dispatcher
        signIn(EMAIL_LOGIN, "app-password")
        every { env.tokenStore.getCredentials() } answers {
            store.active?.let { StoredCredentials(it.host, it.loginName, it.appPassword, it.userId) }
        }
        every { env.tokenStore.recordUserId(any(), any(), any(), any()) } answers {
            synchronized(this@DavUserIdIntegrationTest) {
                val updated = store.withUserId(arg(0), arg(1), arg(2), arg(3)) ?: return@answers false
                store = updated
                true
            }
        }
        val callFactory = AccountBoundCallFactory(env.client, env.accountGeneration)
        val userApi = NetworkModule.provideUserApi(NetworkModule.provideRetrofit(callFactory, NetworkModule.provideJson()))
        currentUser = CurrentUser(userApi, env.tokenStore, env.accountGeneration)
        bodyService = PageBodyService(callFactory, env.tokenStore, currentUser)
    }

    @After
    fun tearDown() {
        env.close()
    }

    /** Sign in as `TokenStore.upsertAndActivate` does: the record is replaced, other accounts kept. */
    private fun signIn(
        login: String,
        appPassword: String,
    ) {
        store = store.signedIn(env.host, login, appPassword)
    }

    /** What `SessionManager.land` does to the generation when a sign-in or switch lands. */
    private fun land() {
        env.accountGeneration.invalidate()
        env.accountGeneration.settle()
    }

    private fun switchTo(login: String) {
        env.accountGeneration.invalidate()
        store = store.copy(activeId = accountIdOf(env.host, login))
        env.accountGeneration.settle()
    }

    private fun userIdOf(login: String): String? = store.accounts.single { it.loginName == login }.userId

    private fun userIs(id: String): MockResponse = OcsResponses.envelope("""{"id":"$id"}""")

    private fun unavailable(): MockResponse = MockResponse().setResponseCode(503)

    private suspend fun fetch() = bodyService.fetchBody(IntegrationEnvironment.COLLECTIVE_PATH, "", "Page.md")

    private suspend fun upload() =
        bodyService.uploadFile(
            IntegrationEnvironment.COLLECTIVE_PATH,
            ".attachments.12",
            "a.png",
            "x".toRequestBody("image/png".toMediaType()),
        )

    private fun davPaths(): List<String> = dispatcher.requestsTo("/remote.php/dav/").map { it.path!! }

    private fun lookups(): Int = dispatcher.requestsTo("/cloud/user").size

    private fun attachments() =
        AttachmentRepositoryImpl(
            context = env.context,
            api = env.api,
            pageDao = env.db.pageDao(),
            attachmentDao = env.db.attachmentDao(),
            bodyService = bodyService,
            syncScheduler = env.syncScheduler,
            database = env.db,
            accountGeneration = env.accountGeneration,
        )

    private fun worker(
        attachments: AttachmentRepositoryImpl,
        service: PageBodyService = bodyService,
    ): AttachmentUploadWorker =
        TestListenableWorkerBuilder<AttachmentUploadWorker>(env.context)
            .setWorkerFactory(
                object : WorkerFactory() {
                    override fun createWorker(
                        appContext: Context,
                        workerClassName: String,
                        workerParameters: WorkerParameters,
                    ): ListenableWorker =
                        AttachmentUploadWorker(
                            appContext,
                            workerParameters,
                            env.db.pageDao(),
                            env.db.attachmentDao(),
                            service,
                            attachments,
                            env.pageRepository,
                            env.db,
                            env.accountGeneration,
                        )
                },
            ).build()

    private fun pages() =
        PageRepositoryImpl(
            api = env.api,
            bodyService = bodyService,
            pageDao = env.db.pageDao(),
            editQueueDao = env.db.editQueueDao(),
            attachmentDao = env.db.attachmentDao(),
            pageViewDao = env.db.pageViewDao(),
            syncScheduler = env.syncScheduler,
            database = env.db,
            accountGeneration = env.accountGeneration,
            attachmentRepository = { env.attachmentRepository as AttachmentRepository },
        )

    private fun flushWorker(): EditFlushWorker =
        TestListenableWorkerBuilder<EditFlushWorker>(env.context)
            .setWorkerFactory(
                object : WorkerFactory() {
                    override fun createWorker(
                        appContext: Context,
                        workerClassName: String,
                        workerParameters: WorkerParameters,
                    ): ListenableWorker =
                        EditFlushWorker(
                            appContext = appContext,
                            params = workerParameters,
                            pageDao = env.db.pageDao(),
                            editQueueDao = env.db.editQueueDao(),
                            bodyService = bodyService,
                            database = env.db,
                            accountGeneration = env.accountGeneration,
                        )
                },
            ).build()

    // --- The id in paths -------------------------------------------------------

    @Test
    fun anAccountWithoutAnId_looksItUpOnItsFirstWebDavCall_andPathsUseIt() =
        runTest {
            dispatcher
                .on("/cloud/user", userIs(USER_ID), method = "GET")
                .on("/remote.php/dav/", MockResponse().setBody("body"), method = "GET")

            assertTrue(fetch() is ApiResult.Success)
            assertTrue(fetch() is ApiResult.Success)

            assertEquals(List(2) { "/remote.php/dav/files/$USER_ID/.Collectives/Wiki/Page.md" }, davPaths())
            assertEquals("asked once", 1, lookups())
            assertEquals("kept on the account", USER_ID, userIdOf(EMAIL_LOGIN))
            assertEquals("and shown", USER_ID, currentUser.id.first())
            // Basic auth is still the login name's.
            val auth = dispatcher.requestsTo("/remote.php/dav/").first().getHeader("Authorization")
            assertEquals(okhttp3.Credentials.basic(EMAIL_LOGIN, "app-password"), auth)
        }

    @Test
    fun anAccountWhoseLoginIsItsId_behavesAsBefore_afterOneLookup() =
        runTest {
            signIn(LOGIN, "app-password")
            dispatcher
                .on("/cloud/user", userIs(LOGIN), method = "GET")
                .on("/remote.php/dav/", MockResponse().setBody("body"), method = "GET")

            fetch()
            fetch()

            assertEquals(List(2) { "/remote.php/dav/files/$LOGIN/.Collectives/Wiki/Page.md" }, davPaths())
            assertEquals(1, lookups())
        }

    @Test
    fun anIdTheServerSendsThatFailsTheSegmentCheck_isNeitherUsedNorKept() =
        runTest {
            dispatcher.on("/cloud/user", userIs(".."), method = "GET")

            assertTrue(fetch() is ApiResult.NetworkError)

            assertEquals(emptyList<String>(), davPaths())
            assertNull(userIdOf(EMAIL_LOGIN))
        }

    // --- Without the id ----------------------------------------------------------

    @Test
    fun whileTheIdCantBeHad_nothingIsSent_andQueuedWorkStaysRetryable() =
        runTest {
            env.seedPage(id = 12, bodyMd = "server body", bodyEtag = "etag-1")
            val pages =
                PageRepositoryImpl(
                    api = env.api,
                    bodyService = bodyService,
                    pageDao = env.db.pageDao(),
                    editQueueDao = env.db.editQueueDao(),
                    attachmentDao = env.db.attachmentDao(),
                    pageViewDao = env.db.pageViewDao(),
                    syncScheduler = env.syncScheduler,
                    database = env.db,
                    accountGeneration = env.accountGeneration,
                    attachmentRepository = { env.attachmentRepository as AttachmentRepository },
                )
            dispatcher.on("/cloud/user", unavailable(), method = "GET")

            val fetched = fetch()
            val upload = upload()
            val delete = bodyService.deleteFile(IntegrationEnvironment.COLLECTIVE_PATH, ".attachments.12", "a.png", ifMatch = "e1")
            val save = pages.saveBody(12, "an edit")

            assertEquals("nothing went to WebDAV", emptyList<String>(), davPaths())
            assertTrue("was $fetched", fetched is ApiResult.NetworkError)
            assertTrue("was $upload", upload is ApiResult.NetworkError)
            assertEquals(UploadFailureAction.RetryLater, uploadFailureAction(upload, attemptsSoFar = 0))
            assertEquals(FlushFailureAction.RetryLater, flushFailureAction(httpStatusOf(upload), runAttemptCount = 0))
            assertTrue("a delete isn't taken as done: was $delete", delete is ApiResult.NetworkError)
            assertEquals(SaveOutcome.Queued, save)
            assertEquals("an edit", env.db.editQueueDao().pendingBody(12))
            assertEquals("each call asked again", 4, lookups())
        }

    @Test
    fun aPageWithAnInitialBody_isNotCreatedUntilTheIdCanBeHad_soItsBodyIsNeverAFalseConflict() =
        runTest {
            env.seedPage(id = 1, title = "Landing")
            val pages = pages()
            dispatcher
                .on("/cloud/user", unavailable(), userIs(USER_ID), method = "GET")
                .on("/pages/1", OcsResponses.singlePage(id = 50, title = "New", parentId = 1), method = "POST")
                .on("/tags", OcsResponses.emptyTagList(), method = "GET")
                .on(
                    "/pages",
                    OcsResponses.pageList(
                        OcsResponses.page(id = 1, title = "Landing"),
                        OcsResponses.page(id = 50, title = "New", parentId = 1),
                    ),
                    method = "GET",
                )
                // The created page's file, as the server has it.
                .on("/remote.php/dav/", MockResponse().setBody("").setHeader("ETag", "\"e0\""), method = "GET")
                .on("/remote.php/dav/", MockResponse().setResponseCode(204).setHeader("ETag", "\"e1\""), method = "PUT")

            val first = pages.createPage(IntegrationEnvironment.COLLECTIVE_ID, 1, "New", "shared text")

            assertTrue("retryable, was $first", first is ApiResult.NetworkError)
            assertEquals("no page was created", 0, dispatcher.requestsWithMethod("POST").size)
            assertNull("and no body queued for one", env.db.editQueueDao().forPage(50))
            assertEquals(ListenableWorker.Result.success(), flushWorker().doWork())

            // Asked again once the id can be had.
            val second = pages.createPage(IntegrationEnvironment.COLLECTIVE_ID, 1, "New", "shared text")
            assertEquals(SaveOutcome.Saved, (second as ApiResult.Success).data.bodyOutcome)
            assertEquals(
                listOf("/remote.php/dav/files/$USER_ID/.Collectives/Wiki/New.md"),
                dispatcher.requestsWithMethod("PUT").map { it.path },
            )
            assertEquals(ListenableWorker.Result.success(), flushWorker().doWork())
            val page = env.db.pageDao().getById(50)!!
            assertEquals("shared text", page.bodyMd)
            assertNull("no conflict draft", page.draftBodyMd)
            assertNull(env.db.editQueueDao().forPage(50))
        }

    @Test
    fun workRetriedOnceTheIdCanBeHad_goesUnderIt() =
        runTest {
            dispatcher
                .on("/cloud/user", unavailable(), userIs(USER_ID), method = "GET")
                .on("/remote.php/dav/", MockResponse().setResponseCode(201).setHeader("ETag", "\"e1\""), method = "PUT")

            assertTrue(upload() is ApiResult.NetworkError)
            assertEquals(ApiResult.Success("e1"), upload())

            assertEquals(listOf("/remote.php/dav/files/$USER_ID/.Collectives/Wiki/.attachments.12/a.png"), davPaths())
        }

    // --- Asking ------------------------------------------------------------------

    @Test
    fun concurrentWebDavCallsShareOneLookup() =
        runTest {
            dispatcher
                .on("/cloud/user", userIs(USER_ID).setBodyDelay(200, TimeUnit.MILLISECONDS), method = "GET")
                .on("/remote.php/dav/", MockResponse().setBody("body"), method = "GET")

            List(4) { async { fetch() } }.awaitAll()

            assertEquals(1, lookups())
            assertEquals(4, davPaths().count { it.startsWith("/remote.php/dav/files/$USER_ID/") })
        }

    @Test
    fun callersWaitingOnAFailedLookup_takeItsOutcomeRatherThanAskingAgain() =
        runTest {
            dispatcher.on("/cloud/user", unavailable().setBodyDelay(200, TimeUnit.MILLISECONDS), method = "GET")

            val results = List(3) { async { fetch() } }.awaitAll()

            assertEquals(1, lookups())
            assertTrue(results.all { it is ApiResult.NetworkError })
        }

    @Test
    fun aLookupCancelledWithItsPage_isAskedAgainByTheCallerWaitingOnIt() =
        runTest {
            val asked = CompletableDeferred<Unit>()
            dispatcher
                .on("/cloud/user", userIs(USER_ID).setHeadersDelay(3, TimeUnit.SECONDS), userIs(USER_ID), method = "GET")
                .on("/remote.php/dav/", MockResponse().setBody("body"), method = "GET")
                .whileInFlight("/cloud/user") { asked.complete(Unit) }

            // The page is left while its lookup is out, and a sync is waiting on it.
            val page = launch { fetch() }
            asked.await()
            val waiting = async { fetch() }
            page.cancel()
            page.join()

            assertTrue(waiting.await() is ApiResult.Success)
            assertEquals(2, lookups())
            assertEquals(listOf("/remote.php/dav/files/$USER_ID/.Collectives/Wiki/Page.md"), davPaths())
        }

    // --- Account changes ------------------------------------------------------------

    @Test
    fun anIdArrivingAfterASwitch_stampsNeitherAccount() =
        runTest {
            signIn("carol", "carols-password")
            signIn(EMAIL_LOGIN, "app-password")
            dispatcher
                .on("/cloud/user", userIs(USER_ID), method = "GET")
                .on("/remote.php/dav/", MockResponse().setBody("body"), method = "GET")
                // Both records stay, so only the generation guard keeps the
                // late answer off the outgoing one.
                .whileInFlight("/cloud/user") { switchTo("carol") }

            val fetched = fetch()

            assertTrue("was $fetched", fetched is ApiResult.NetworkError)
            assertEquals(emptyList<String>(), davPaths())
            assertNull("the outgoing account is not stamped", userIdOf(EMAIL_LOGIN))
            assertNull("nor is the incoming one", userIdOf("carol"))
        }

    @Test
    fun workBoundToTheOutgoingAccount_isNotHandedTheIncomingAccountsId() =
        runTest {
            // Carol's id is already on her record, so no lookup is needed to get it.
            signIn("carol", "carols-password")
            store = store.withUserId(accountIdOf(env.host, "carol"), "carols-password", "Carol") { true }!!
            signIn(EMAIL_LOGIN, "app-password")
            val bound = env.accountGeneration.current()

            // A sync bound to the outgoing account is still running when the switch lands.
            switchTo("carol")
            val seen = withContext(AccountBinding(bound)) { currentUser.requireUserId() }

            assertNull(seen)
            assertEquals("the incoming account's own calls get it", "Carol", currentUser.requireUserId())
            assertEquals(0, lookups())
        }

    @Test
    fun anIdArrivingAfterTheAccountWasSignedIntoAgain_doesNotStampTheNewRecord() =
        runTest {
            dispatcher
                .on("/cloud/user", userIs(USER_ID), method = "GET")
                // Signing in again to the active account replaces its record,
                // and the answer lands before the session settles.
                .whileInFlight("/cloud/user") { signIn(EMAIL_LOGIN, "new-app-password") }

            currentUser.refreshIfUnknown()

            assertNull(userIdOf(EMAIL_LOGIN))
        }

    @Test
    fun signingInAgain_clearsTheId_andTheNewCredentialAsks() =
        runTest {
            dispatcher
                .on("/cloud/user", userIs(USER_ID), method = "GET")
                .on("/remote.php/dav/", MockResponse().setBody("body"), method = "GET")
            fetch()

            currentUser.id.test {
                assertEquals(USER_ID, awaitItem())
                signIn(EMAIL_LOGIN, "new-app-password")
                land()
                assertNull("none shown until the server answers for it", awaitItem())

                fetch()
                assertEquals(USER_ID, awaitItem())
                cancelAndIgnoreRemainingEvents()
            }
            assertEquals(2, lookups())
        }

    @Test
    fun theShownIdIsTheActiveAccounts_acrossASwitchAndBack() =
        runTest {
            signIn("carol", "carols-password")
            signIn(EMAIL_LOGIN, "app-password")
            dispatcher.on("/cloud/user", userIs(USER_ID), method = "GET")
            currentUser.refreshIfUnknown()

            currentUser.id.test {
                assertEquals(USER_ID, awaitItem())
                switchTo("carol")
                assertNull(awaitItem())
                switchTo(EMAIL_LOGIN)
                assertEquals(USER_ID, awaitItem())
                cancelAndIgnoreRemainingEvents()
            }
        }

    // --- Images and uploads ------------------------------------------------------------

    @Test
    fun imageAndAttachmentUrls_waitForTheId_andAreBuiltFromIt() =
        runTest {
            env.seedPage(id = 12)
            env.db.attachmentDao().upsert(
                AttachmentEntity(
                    id = AttachmentEntity.key(12, "a.png"),
                    pageId = 12,
                    fileName = "a.png",
                    contentType = "image/png",
                    size = 1,
                    lastModifiedMs = 0,
                    etag = null,
                    status = AttachmentEntity.STATUS_REMOTE,
                    localUriString = null,
                    lastSyncedAt = 0,
                ),
            )
            dispatcher.on("/cloud/user", userIs(USER_ID), method = "GET")
            val attachments = attachments()

            attachments.attachmentsBaseUrl(12).test {
                assertNull("no base until the id is known", awaitItem())
                attachments.observeForPage(12).test {
                    assertNull("the row shows, without a URL", awaitItem().single().remoteUrl)

                    currentUser.refreshIfUnknown()

                    assertTrue(awaitItem().single().remoteUrl!!.contains("/remote.php/dav/files/$USER_ID/"))
                    cancelAndIgnoreRemainingEvents()
                }
                assertTrue(awaitItem()!!.contains("/remote.php/dav/files/$USER_ID/"))
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun theImageBase_followsAPageRowThatArrivesAfterTheEditorOpens() =
        runTest {
            // The id is already known; the page row isn't cached yet.
            store = store.withUserId(accountIdOf(env.host, EMAIL_LOGIN), "app-password", USER_ID) { true }!!
            val attachments = attachments()

            attachments.attachmentsBaseUrl(12).test {
                assertNull("no row, no base", awaitItem())

                // A sync brings the row in.
                env.seedPage(id = 12)

                val base = awaitItem()!!
                assertTrue(base, base.contains("/remote.php/dav/files/$USER_ID/.Collectives/Wiki/"))
                cancelAndIgnoreRemainingEvents()
            }
            assertEquals(0, lookups())
        }

    @Test
    fun anUploadCancelledWhileTheWorkerWaitsForTheId_isNotSent() =
        runTest {
            env.seedPage(id = 12)
            env.seedStagedUpload(12, "a.png")
            val attachments = attachments()
            dispatcher
                .on("/cloud/user", userIs(USER_ID).setHeadersDelay(500, TimeUnit.MILLISECONDS), method = "GET")
                .on("/remote.php/dav/", MockResponse().setResponseCode(201), method = "MKCOL")
                .on("/remote.php/dav/", MockResponse().setResponseCode(201).setHeader("ETag", "\"e1\""), method = "PUT")
                // The user cancels while the lookup is out.
                .whileInFlight("/cloud/user") { runBlocking { attachments.delete(12, "a.png") } }

            worker(attachments).doWork()

            assertEquals("not sent", 0, dispatcher.requestsWithMethod("PUT").size)
        }

    @Test
    fun anUploadCancelledWhileItsIdIsHadForThePut_isNotSent() =
        runTest {
            env.seedPage(id = 12)
            env.seedStagedUpload(12, "a.png")
            val attachments = attachments()
            // The worker has the id for the PUT itself, rather than relying on
            // the MKCOL before it to have waited for it: here, only the second
            // ask waits, and the user cancels then.
            var asked = 0
            val resolver =
                object : UserIdResolver {
                    override suspend fun requireUserId(): String {
                        if (++asked == 2) attachments.delete(12, "a.png")
                        return USER_ID
                    }

                    override val id = flowOf(USER_ID)
                }
            dispatcher
                .on("/remote.php/dav/", MockResponse().setResponseCode(201), method = "MKCOL")
                .on("/remote.php/dav/", MockResponse().setResponseCode(201).setHeader("ETag", "\"e1\""), method = "PUT")

            worker(
                attachments,
                PageBodyService(AccountBoundCallFactory(env.client, env.accountGeneration), env.tokenStore, resolver),
            ).doWork()

            assertEquals("not sent", 0, dispatcher.requestsWithMethod("PUT").size)
        }

    private companion object {
        const val LOGIN = "bob"
        const val EMAIL_LOGIN = "bob@example.com"
        const val USER_ID = "Bob"
    }
}
