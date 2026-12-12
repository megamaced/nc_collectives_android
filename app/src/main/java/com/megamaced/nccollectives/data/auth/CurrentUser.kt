package com.megamaced.nccollectives.data.auth

import com.megamaced.nccollectives.data.ServerStringValidation
import com.megamaced.nccollectives.data.api.ApiResult
import com.megamaced.nccollectives.data.api.UserApiService
import com.megamaced.nccollectives.data.api.apiCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** The active account's server user id, which every WebDAV path is built from. */
interface UserIdResolver {
    /**
     * The id, asking the server for it if the account's record doesn't hold
     * it yet. Null when it can't be had now: signed out, the account changed
     * since this call began, or the server couldn't be asked.
     */
    suspend fun requireUserId(): String?

    /** The id the active account's record holds, following every change to it. */
    val id: Flow<String?>
}

/**
 * Who the signed-in user is to the server: their internal user id, which is
 * what Collectives records as a page's last editor, and what WebDAV paths
 * (`/remote.php/dav/files/<user id>/…`) are built from.
 *
 * Not the login name. Login Flow v2 hands back the name the user typed,
 * which may be an email address, or differ from the id in case; and an OIDC
 * account's internal id may be a hash. Comparing a page's last editor against
 * the login name would claim pages that aren't the user's, or miss ones that
 * are; a WebDAV path built from it answers 404. So nothing that needs the id
 * goes ahead without it.
 *
 * Asked for from OCS `/cloud/user` and kept on the account's record in
 * [TokenStore]: the id never changes, so it is asked for once per
 * credential. Signing in again replaces the record, and with it the id.
 */
@Singleton
class CurrentUser
    @Inject
    constructor(
        private val api: UserApiService,
        private val tokenStore: TokenStore,
        private val accountGeneration: AccountGeneration,
    ) : UserIdResolver {
        /** Bumped whenever an id is recorded, so [id] reads the record again. */
        private val recorded = MutableStateFlow(0L)

        override val id: Flow<String?> = combine(accountGeneration.changes, recorded) { _, _ -> tokenStore.getCredentials()?.userId }
            .distinctUntilChanged()

        /** One lookup at a time: callers that arrive during one take its outcome. */
        private val lookupLock = Mutex()

        /**
         * Lookups that ran to the end under the account still active. Read
         * before waiting for [lookupLock], to tell whether one finished
         * meanwhile.
         */
        @Volatile private var finishedLookups = 0L

        /** Best effort, for a sync: Home shows the user's own edits once the id is known. */
        suspend fun refreshIfUnknown() {
            requireUserId()
        }

        override suspend fun requireUserId(): String? =
            // Captured before the first suspension, and the outer one when
            // there is one (a sync, an upload run): a switch landing while
            // this waits would otherwise hand it the incoming account.
            accountGeneration.bound { generation ->
                // Checked after the read, as below: a held id read while the
                // bound account is no longer current is the incoming one's.
                val held = tokenStore.getCredentials()?.userId
                if (!accountGeneration.isCurrent(generation)) return@bound null
                held?.let { return@bound it }
                val seen = finishedLookups
                lookupLock.withLock {
                    // Checked after the read: a switch moves the generation on
                    // before it changes anything, so credentials read while it
                    // is still current are the bound account's.
                    val credentials = tokenStore.getCredentials()
                    if (credentials == null || !accountGeneration.isCurrent(generation)) return@withLock null
                    credentials.userId?.let { return@withLock it }
                    // One finished while this waited, and didn't learn it.
                    if (finishedLookups != seen) return@withLock null
                    // A cancelled lookup throws past the count: it found
                    // nothing out.
                    val userId = try {
                        lookUp(credentials, generation)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e, "Couldn't resolve the current user's id")
                        null
                    }
                    if (accountGeneration.isCurrent(generation)) finishedLookups++
                    userId
                }
            }

        /** The id the server reports, once it is recorded against [credentials]. */
        private suspend fun lookUp(
            credentials: StoredCredentials,
            generation: Long,
        ): String? {
            val result = apiCall { api.currentUser() }
            if (result !is ApiResult.Success) {
                Timber.i("Couldn't look up the current user: %s", result)
                return null
            }
            val userId = result.data.ocs.data.id
            if (!isUsableDavUserId(userId)) {
                Timber.w("The server sent a user id that can't be a path segment")
                return null
            }
            // Only onto the record it was asked for with, and only while that
            // account is still the active one.
            val kept = tokenStore.recordUserId(
                accountId = accountIdOf(credentials.host, credentials.loginName),
                appPassword = credentials.appPassword,
                userId = userId,
            ) { accountGeneration.isCurrent(generation) }
            if (!kept) return null
            recorded.update { it + 1 }
            return userId
        }
    }

/** Whether [userId] can be spliced into a WebDAV path as it is (S-14′). */
internal fun isUsableDavUserId(userId: String): Boolean = ServerStringValidation.cleanPathSegment(userId) == userId
