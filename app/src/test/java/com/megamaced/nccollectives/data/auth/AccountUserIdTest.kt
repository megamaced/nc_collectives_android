package com.megamaced.nccollectives.data.auth

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AccountUserIdTest {
    private val json = Json { ignoreUnknownKeys = true }

    private val bob =
        PersistedAccount(id = "bob@https://cloud.example.com", host = "https://cloud.example.com", loginName = "bob", appPassword = "pw")
    private val carol =
        PersistedAccount(
            id = "carol@https://cloud.example.com",
            host = "https://cloud.example.com",
            loginName = "carol",
            appPassword = "pw2",
        )
    private val store = AccountStore(accounts = listOf(bob, carol), activeId = bob.id)

    @Test
    fun `an account stored before the id was recorded loads with the id unknown`() {
        val stored =
            """{"accounts":[{"id":"bob@https://cloud.example.com","host":"https://cloud.example.com",""" +
                """"loginName":"bob","appPassword":"pw"}],"activeId":"bob@https://cloud.example.com"}"""

        val loaded = json.decodeFromString<AccountStore>(stored)

        assertEquals(AccountStore(accounts = listOf(bob), activeId = bob.id), loaded)
        assertNull(loaded.active?.userId)
    }

    @Test
    fun `a recorded id survives a round trip`() {
        val recorded = store.withUserId(bob.id, "pw", "Bob") { true }!!

        assertEquals(recorded, json.decodeFromString<AccountStore>(json.encodeToString(AccountStore.serializer(), recorded)))
    }

    @Test
    fun `the id is recorded on its own account only`() {
        val recorded = store.withUserId(bob.id, "pw", "Bob") { true }!!

        assertEquals("Bob", recorded.accounts.single { it.id == bob.id }.userId)
        assertNull(recorded.accounts.single { it.id == carol.id }.userId)
        assertEquals(bob.id, recorded.activeId)
    }

    @Test
    fun `an id for a record that has since been replaced is not recorded`() {
        // Signed in again, or removed and added back: same id, new password.
        assertNull(store.withUserId(bob.id, "old-pw", "Bob") { true })
    }

    @Test
    fun `an id from a lookup the account has changed since is not recorded`() {
        assertNull(store.withUserId(bob.id, "pw", "Bob") { false })
    }

    @Test
    fun `an id for an account that is gone is not recorded`() {
        assertNull(store.withUserId("dave@https://cloud.example.com", "pw", "Dave") { true })
    }

    @Test
    fun `signing in again clears the id, and leaves other accounts' ids alone`() {
        val recorded = store
            .withUserId(bob.id, "pw", "Bob") { true }!!
            .withUserId(carol.id, "pw2", "Carol") { true }!!

        val again = recorded.signedIn(bob.host, "bob", "new-pw")

        assertNull(again.active?.userId)
        assertEquals("new-pw", again.active?.appPassword)
        assertEquals("Carol", again.accounts.single { it.id == carol.id }.userId)
    }
}
