package com.megamaced.nccollectives.integration

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.megamaced.nccollectives.data.api.ApiResult
import com.megamaced.nccollectives.data.api.apiCall
import com.megamaced.nccollectives.data.auth.AccountBoundCallFactory
import com.megamaced.nccollectives.data.auth.CurrentUser
import com.megamaced.nccollectives.data.auth.ExpiredSessionHandler
import com.megamaced.nccollectives.data.auth.SessionManager
import com.megamaced.nccollectives.data.auth.StoredCredentials
import com.megamaced.nccollectives.di.NetworkModule
import dagger.Lazy
import io.mockk.every
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The user id lookup's 401s are left out of the streak that expires an
 * account, through the real [SessionManager] rather than the relaxed mock
 * the other integration tests use: a 401 on that one endpoint alone doesn't
 * show the credential is dead, and expiring wipes the account.
 */
@RunWith(AndroidJUnit4::class)
class ProfileLookupSessionIntegrationTest {
    private lateinit var env: IntegrationEnvironment
    private lateinit var dispatcher: RoutingDispatcher
    private lateinit var currentUser: CurrentUser
    private val expired = mutableListOf<String>()

    @Before
    fun setUp() {
        env =
            IntegrationEnvironment.create(
                sessionManagerFor = { tokenStore, generation ->
                    every { tokenStore.accounts() } returns emptyList()
                    every { tokenStore.activeAccountId() } returns ACCOUNT
                    SessionManager(
                        tokenStore,
                        Lazy {
                            object : ExpiredSessionHandler {
                                override fun onSessionExpired(accountId: String) {
                                    expired += accountId
                                }
                            }
                        },
                        generation,
                    )
                },
            )
        dispatcher = RoutingDispatcher()
        env.server.dispatcher = dispatcher
        // An account whose id isn't known yet, so asking for it goes to the server.
        every { env.tokenStore.getCredentials() } returns
            StoredCredentials(env.host, IntegrationEnvironment.LOGIN_NAME, "app-password", userId = null)
        val callFactory = AccountBoundCallFactory(env.client, env.accountGeneration)
        val userApi = NetworkModule.provideUserApi(NetworkModule.provideRetrofit(callFactory, NetworkModule.provideJson()))
        currentUser = CurrentUser(userApi, env.tokenStore, env.accountGeneration)
    }

    @After
    fun tearDown() {
        env.close()
    }

    @Test
    fun lookup401sAlone_doNotExpireTheAccount_whileTheCollectivesCalls401sStillDo() =
        runTest {
            dispatcher
                .on("/cloud/user", MockResponse().setResponseCode(401), method = "GET")
                .on("/collectives", MockResponse().setResponseCode(401), method = "GET")

            assertNull(currentUser.requireUserId())
            assertNull(currentUser.requireUserId())

            assertEquals(2, dispatcher.requestsTo("/cloud/user").size)
            assertTrue("still signed in", expired.isEmpty())

            // A Collectives call's 401s count as they always have: the
            // lookups' didn't start a streak for the first to complete.
            assertEquals(ApiResult.Unauthorised, apiCall { env.api.listCollectives() })
            assertTrue("one 401 is not a streak", expired.isEmpty())
            assertEquals(ApiResult.Unauthorised, apiCall { env.api.listCollectives() })
            assertEquals(listOf(ACCOUNT), expired)
        }

    @Test
    fun aLookupThatWorks_breaksAStreak_asAnyAnswerThatWorksDoes() =
        runTest {
            dispatcher
                .on("/cloud/user", OcsResponses.envelope("""{"id":"alice"}"""), method = "GET")
                .on("/collectives", MockResponse().setResponseCode(401), method = "GET")
            every { env.tokenStore.recordUserId(any(), any(), any(), any()) } returns true

            assertEquals(ApiResult.Unauthorised, apiCall { env.api.listCollectives() })
            assertEquals("alice", currentUser.requireUserId())
            assertEquals(ApiResult.Unauthorised, apiCall { env.api.listCollectives() })

            assertTrue("the lookup's success ended the first streak", expired.isEmpty())
        }

    private companion object {
        const val ACCOUNT = "alice-account"
    }
}
