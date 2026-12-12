package com.megamaced.nccollectives.integration

import android.content.Context
import androidx.core.content.FileProvider
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.megamaced.nccollectives.data.api.AuthInterceptor
import com.megamaced.nccollectives.data.api.CollectivesApiService
import com.megamaced.nccollectives.data.api.HostInterceptor
import com.megamaced.nccollectives.data.api.NotificationsApiService
import com.megamaced.nccollectives.data.api.PageBodyService
import com.megamaced.nccollectives.data.api.SearchApiService
import com.megamaced.nccollectives.data.auth.AccountBindingInterceptor
import com.megamaced.nccollectives.data.auth.AccountBoundCallFactory
import com.megamaced.nccollectives.data.auth.AccountGeneration
import com.megamaced.nccollectives.data.auth.SessionManager
import com.megamaced.nccollectives.data.auth.StoredCredentials
import com.megamaced.nccollectives.data.auth.TokenStore
import com.megamaced.nccollectives.data.auth.UserIdResolver
import com.megamaced.nccollectives.data.db.NcCollectivesDatabase
import com.megamaced.nccollectives.data.db.entity.AttachmentEntity
import com.megamaced.nccollectives.data.db.entity.CollectiveEntity
import com.megamaced.nccollectives.data.db.entity.PageEntity
import com.megamaced.nccollectives.data.prefs.UserPreferences
import com.megamaced.nccollectives.data.repository.AlertRepositoryImpl
import com.megamaced.nccollectives.data.repository.AttachmentRepositoryImpl
import com.megamaced.nccollectives.data.repository.PageRepositoryImpl
import com.megamaced.nccollectives.data.repository.SearchRepositoryImpl
import com.megamaced.nccollectives.di.NetworkModule
import com.megamaced.nccollectives.domain.repository.AttachmentRepository
import com.megamaced.nccollectives.sync.SyncScheduler
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.io.File

/**
 * Everything an integration test needs to exercise a real code path: a real
 * Room database, the real OkHttp interceptor chain, real Retrofit service
 * proxies, and the real repositories built over them, with a
 * [MockWebServer] standing in for Nextcloud.
 *
 * Why this exists, and why it is shaped like this:
 *
 * Two rounds of audits found bugs almost exclusively in *seams* — a response
 * landing after an account switch, an upload's 412 racing the body that
 * references it, a queue row settled by one path and read by another. None of
 * those are reachable from a pure function, so the suite could only ever pin
 * the decision points and leave the wiring between them untested. This puts
 * the wiring under test.
 *
 * It runs under Robolectric in the ordinary JVM `test` task rather than in
 * `androidTest`, deliberately. The emulator step is this project's least
 * reliable CI surface — it has already cost a 27-minute hang and three
 * commits of cache-key archaeology — and an integration suite is the last
 * thing that should inherit that. `androidTest` keeps the one thing that
 * genuinely needs a device: `MigrationTest`, which validates the exported
 * schemas against real SQLite upgrades.
 *
 * The pieces that are *not* real, and why:
 *
 *  - [TokenStore] is a mock. It is `EncryptedSharedPreferences` over the
 *    Android keystore, which Robolectric does not implement; the real one
 *    silently reads back empty. Everything downstream only ever asks it for
 *    [StoredCredentials], so a mock is a faithful stand-in.
 *  - [SessionManager] is relaxed-mocked. Tests that care about session
 *    transitions assert on it directly.
 *  - TLS is a self-signed certificate for `localhost`, because
 *    `HostInterceptor` enforces https (S-21) and would refuse MockWebServer's
 *    cleartext default. Keeping the enforcement in the chain is the point.
 */
internal class IntegrationEnvironment private constructor(
    val context: Context,
    val server: MockWebServer,
    val db: NcCollectivesDatabase,
    val tokenStore: TokenStore,
    val sessionManager: SessionManager,
    val client: OkHttpClient,
    val api: CollectivesApiService,
    val bodyService: PageBodyService,
    val accountGeneration: AccountGeneration,
    val syncScheduler: SyncScheduler,
    val notificationsApi: NotificationsApiService,
    val searchApi: SearchApiService,
    val userPreferences: UserPreferences,
) : AutoCloseable {
    val attachmentRepository: AttachmentRepositoryImpl =
        AttachmentRepositoryImpl(
            context = context,
            api = api,
            pageDao = db.pageDao(),
            attachmentDao = db.attachmentDao(),
            bodyService = bodyService,
            syncScheduler = syncScheduler,
            database = db,
            accountGeneration = accountGeneration,
        )

    val pageRepository: PageRepositoryImpl =
        PageRepositoryImpl(
            api = api,
            bodyService = bodyService,
            pageDao = db.pageDao(),
            editQueueDao = db.editQueueDao(),
            attachmentDao = db.attachmentDao(),
            pageViewDao = db.pageViewDao(),
            syncScheduler = syncScheduler,
            database = db,
            accountGeneration = accountGeneration,
            attachmentRepository = { attachmentRepository as AttachmentRepository },
        )

    val searchRepository: SearchRepositoryImpl = SearchRepositoryImpl(searchApi, db.pageDao(), accountGeneration)

    val alertRepository: AlertRepositoryImpl =
        AlertRepositoryImpl(
            api = notificationsApi,
            alertDao = db.alertDao(),
            database = db,
            accountGeneration = accountGeneration,
            userPreferences = userPreferences,
            json = NetworkModule.provideJson(),
        )

    /** The `https://host:port` the mocked credential names. */
    val host: String get() = server.url("/").toString().trimEnd('/')

    /** Insert a live collective row, which the cross-collective page lists require. */
    suspend fun seedCollective(
        id: Long = COLLECTIVE_ID,
        userNotify: Int? = null,
    ) {
        db.collectiveDao().upsert(
            CollectiveEntity(
                id = id,
                name = "Collective $id",
                slug = null,
                emoji = null,
                circleId = null,
                canEdit = true,
                canShare = true,
                level = 0,
                userShowMembers = true,
                userPageOrder = 0,
                userNotify = userNotify,
                isPageShare = false,
                trashTimestamp = null,
                userFavoritePagesCsv = "",
                lastSyncedAt = 0,
            ),
        )
    }

    /**
     * Insert a page row directly, bypassing the network. [bodyMd] is the
     * *server's* copy of the body — the invariant issue #18 rests on — and
     * [draftBodyMd] is a parked conflict draft.
     */
    suspend fun seedPage(
        id: Long,
        collectiveId: Long = COLLECTIVE_ID,
        parentId: Long = 0,
        title: String = "Page $id",
        fileName: String = "$title.md",
        filePath: String = "",
        collectivePath: String = COLLECTIVE_PATH,
        bodyMd: String? = null,
        bodyEtag: String? = null,
        bodyTimestamp: Long? = null,
        draftBodyMd: String? = null,
        serverTimestamp: Long = 0,
        lastUserId: String = "",
        tagsCsv: String = "",
    ): PageEntity {
        val entity = PageEntity(
            id = id,
            collectiveId = collectiveId,
            parentId = parentId,
            title = title,
            emoji = null,
            tagsCsv = tagsCsv,
            subpageOrderCsv = "",
            isFullWidth = false,
            trashTimestamp = null,
            serverTimestamp = serverTimestamp,
            size = 0,
            fileName = fileName,
            filePath = filePath,
            collectivePath = collectivePath,
            linkedPageIdsCsv = "",
            lastUserId = lastUserId,
            lastUserDisplayName = "",
            bodyMd = bodyMd,
            bodyEtag = bodyEtag,
            bodyTimestamp = bodyTimestamp,
            draftBodyMd = draftBodyMd,
            lastSyncedAt = 0,
        )
        db.pageDao().upsertAll(listOf(entity))
        return entity
    }

    /**
     * A staged upload as `enqueueUpload` would have left it: a row plus the
     * bytes it points at, in the cache directory the repository reads from.
     */
    suspend fun seedStagedUpload(
        pageId: Long,
        fileName: String,
        bytes: ByteArray = "staged".toByteArray(),
        status: String = AttachmentEntity.STATUS_PENDING,
        attempts: Int = 0,
        etag: String? = null,
    ): AttachmentEntity {
        val key = AttachmentEntity.key(pageId, fileName)
        val staged = File(File(context.cacheDir, "attachments-pending"), key.replace('/', '_'))
        staged.parentFile?.mkdirs()
        staged.writeBytes(bytes)
        val entity = AttachmentEntity(
            id = key,
            pageId = pageId,
            fileName = fileName,
            contentType = "image/jpeg",
            size = bytes.size.toLong(),
            lastModifiedMs = 0,
            etag = etag,
            status = status,
            localUriString = android.net.Uri
                .fromFile(staged)
                .toString(),
            lastSyncedAt = 0,
            attempts = attempts,
        )
        db.attachmentDao().upsert(entity)
        return entity
    }

    /** The staging file behind an attachment row, whether or not it exists. */
    fun stagedFile(
        pageId: Long,
        fileName: String,
    ): File =
        File(
            File(context.cacheDir, "attachments-pending"),
            AttachmentEntity.key(pageId, fileName).replace('/', '_'),
        )

    override fun close() {
        db.close()
        server.shutdown()
    }

    companion object {
        const val COLLECTIVE_ID = 7L
        const val COLLECTIVE_PATH = ".Collectives/Wiki"

        /**
         * [sessionManagerFor] builds the session the client reports 401s to:
         * a relaxed mock unless a test needs the real streak.
         */
        fun create(
            sessionManagerFor: (TokenStore, AccountGeneration) -> SessionManager = { _, _ -> mockk(relaxed = true) },
            configureClient: OkHttpClient.Builder.() -> Unit = {},
        ): IntegrationEnvironment {
            val context = ApplicationProvider.getApplicationContext<Context>()
            forgetFileProviderRoots()
            // Synchronous executor so `SyncScheduler`'s enqueues settle
            // before the assertion that follows them, rather than on a
            // background thread the test cannot see.
            WorkManagerTestInitHelper.initializeTestWorkManager(
                context,
                Configuration
                    .Builder()
                    .setExecutor(SynchronousExecutor())
                    .setTaskExecutor(SynchronousExecutor())
                    .build(),
            )

            val certificate = HeldCertificate
                .Builder()
                .addSubjectAlternativeName("localhost")
                .build()
            val serverCertificates = HandshakeCertificates
                .Builder()
                .heldCertificate(certificate)
                .build()
            val clientCertificates = HandshakeCertificates
                .Builder()
                .addTrustedCertificate(certificate.certificate)
                .build()
            val server = MockWebServer()
            server.useHttps(serverCertificates.sslSocketFactory(), false)
            server.start()

            val tokenStore = mockk<TokenStore>()
            every { tokenStore.getCredentials() } returns
                StoredCredentials(
                    host = server.url("/").toString().trimEnd('/'),
                    loginName = LOGIN_NAME,
                    appPassword = "app-password",
                    // Resolved, and the same as the login: the account shape
                    // most tests mean. `DavUserIdIntegrationTest` covers the rest.
                    userId = LOGIN_NAME,
                )
            val accountGeneration = AccountGeneration()
            val sessionManager = sessionManagerFor(tokenStore, accountGeneration)

            val client = NetworkModule
                .provideOkHttpClient(
                    hostInterceptor = HostInterceptor(tokenStore),
                    authInterceptor = AuthInterceptor(tokenStore, sessionManager),
                    accountBindingInterceptor = AccountBindingInterceptor(accountGeneration),
                ).newBuilder()
                .sslSocketFactory(
                    clientCertificates.sslSocketFactory(),
                    clientCertificates.trustManager,
                ).apply(configureClient)
                .build()

            val json = NetworkModule.provideJson()
            val callFactory = AccountBoundCallFactory(client, accountGeneration)
            val retrofit = NetworkModule.provideRetrofit(callFactory, json)
            val api = NetworkModule.provideCollectivesApi(retrofit)
            val userPreferences = UserPreferences(context)
            val db = Room
                .inMemoryDatabaseBuilder(context, NcCollectivesDatabase::class.java)
                .build()

            return IntegrationEnvironment(
                context = context,
                server = server,
                db = db,
                tokenStore = tokenStore,
                sessionManager = sessionManager,
                client = client,
                api = api,
                bodyService = PageBodyService(callFactory, tokenStore, StoredUserIdOnly(tokenStore)),
                accountGeneration = accountGeneration,
                syncScheduler = SyncScheduler(context, userPreferences),
                notificationsApi = NetworkModule.provideNotificationsApi(retrofit),
                searchApi = NetworkModule.provideSearchApi(retrofit),
                userPreferences = userPreferences,
            )
        }

        /**
         * androidx `FileProvider` resolves each authority's roots once and
         * keeps them in a static map, while Robolectric gives every test a
         * fresh data directory inside a sandbox that outlives the test. Left
         * alone, every test after the first in a JVM that hands a downloaded
         * file out fails with "Failed to find configured root" — the roots
         * are still the first test's directories.
         */
        private fun forgetFileProviderRoots() {
            val roots = FileProvider::class.java
                .getDeclaredField("sCache")
                .apply { isAccessible = true }
                .get(null) as MutableMap<*, *>
            synchronized(roots) { roots.clear() }
        }

        const val LOGIN_NAME = "alice"
    }
}

/** A [UserIdResolver] that never asks: the account's stored id is all there is. */
internal class StoredUserIdOnly(
    private val tokenStore: TokenStore,
) : UserIdResolver {
    override suspend fun requireUserId(): String? = tokenStore.getCredentials()?.userId

    override val id: Flow<String?> = flow { emit(tokenStore.getCredentials()?.userId) }
}
