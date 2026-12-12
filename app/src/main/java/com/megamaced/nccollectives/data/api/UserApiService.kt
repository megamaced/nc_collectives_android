package com.megamaced.nccollectives.data.api

import kotlinx.serialization.Serializable
import retrofit2.http.GET
import retrofit2.http.Tag

interface UserApiService {
    /**
     * The signed-in user, as the server knows them. [CurrentUserDto.id] is
     * the internal user id — what Collectives records as a page's last
     * editor — which is not necessarily the login name the app signed in
     * with: an email login, a name that differs in case, or an OIDC account
     * whose id is a hash.
     */
    @GET("ocs/v2.php/cloud/user")
    suspend fun currentUser(
        @Tag lookup: ProfileLookup = ProfileLookup,
    ): Envelope<CurrentUserDto>
}

/**
 * Tags the user id lookup. `AuthInterceptor` leaves its 401s out of the
 * streak that expires an account, and counts its other answers as usual: a
 * 401 on this one endpoint alone doesn't show the credential is dead, and
 * expiring wipes the account's cache and queued work. Without the id, WebDAV work waits and stays
 * retryable; the Collectives calls that use the credential are the ones
 * that decide whether it still works.
 */
object ProfileLookup

@Serializable
data class CurrentUserDto(
    val id: String,
)
