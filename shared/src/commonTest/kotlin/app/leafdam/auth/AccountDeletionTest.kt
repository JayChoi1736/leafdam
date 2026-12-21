package app.leafdam.auth

import io.github.jan.supabase.auth.auth
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.io.IOException

private const val S1 = "5e550000-0000-4000-8000-000000000001"
private const val S2 = "5e550000-0000-4000-8000-000000000002"
private val deletedA = AccountState.Deleted(ReauthAccount(A, "a@example.com"))

/**
 * Deleting the account at once and learning that it was deleted (docs/withdrawal.md, TW-2) against
 * a fake server: the account signs in again first, the server function deletes it with that fresh
 * session, and the device keeps a deletion marker until the user has seen it. A device whose
 * session the server refuses asks whether its account was deleted, by the ended session's id only.
 */
class AccountDeletionTest {
    private val secrets = MemorySecrets()
    private val server = FakeServer()

    private fun accounts() = Accounts(config, secrets, server.engine, lifecycleCallbacks = false)

    /** A signed in with session [S1]. */
    private suspend fun signedInA(): Accounts {
        server.handler = { json(sessionJson(A, "a@example.com", sessionId = S1)) }
        val accounts = accounts()
        accounts.awaitReady()
        assertEquals(AuthOutcome.SignedIn, accounts.signIn("a@example.com", "secret1"))
        accounts.awaitState { it is AccountState.SignedIn }
        server.seen.value = emptyList()
        return accounts
    }

    /** The server: a password sign-in gives A session [S2]; delete-account and session_withdrawn answer as given. */
    private fun answer(deleteStatus: HttpStatusCode? = HttpStatusCode.OK, deleteBody: String = """{"status":"deleted"}""", withdrawn: String? = "true") {
        server.handler = { request ->
            when (request.url.encodedPath) {
                "/auth/v1/token" -> json(sessionJson(A, "a@example.com", refresh = "refresh-fresh", sessionId = S2))
                "/functions/v1/delete-account" -> deleteStatus?.let { json(deleteBody, it) } ?: throw IOException("answer lost")
                "/rest/v1/rpc/session_withdrawn" -> withdrawn?.let { json(it) } ?: throw IOException("offline")
                else -> error("unexpected ${request.url}")
            }
        }
    }

    @Test
    fun withdrawSignsInAgainThenDeletesWithTheFreshSessionAndKeepsTheDeletionUntilSeen() = realTime {
        val accounts = signedInA()
        val google = FakeGoogleClear()
        answer()
        assertEquals(AuthOutcome.Deleted, accounts.withdraw("secret1", google))
        assertEquals(listOf("/auth/v1/token?password", "/functions/v1/delete-account"), server.paths)
        val reauth = server.seen.value[0]
        assertTrue("\"email\":\"a@example.com\"" in reauth.body && "\"password\":\"secret1\"" in reauth.body, reauth.body)
        assertEquals("Bearer ${jwt(A, S2)}", server.seen.value[1].authorization, "the fresh session asks for the deletion")
        assertEquals(deletedA, accounts.state.value)
        assertNull(accounts.supabase.auth.currentSessionOrNull())
        assertEquals(mapOf(StoredSessions.DELETED to "$A\na@example.com"), secrets.values, "no session or re-auth marker, only the deletion")
        assertEquals(1, google.cleared)
        accounts.close()

        val restarted = accounts()
        assertEquals(deletedA, restarted.awaitReady(), "a restart still shows the deletion")
        restarted.acknowledgeDeleted()
        assertEquals(AccountState.SignedOut, restarted.state.value)
        assertTrue(secrets.values.isEmpty())
        restarted.close()
        assertEquals(AccountState.SignedOut, accounts().awaitReady())
    }

    @Test
    fun aDeletionTheServerAcceptedButHasNotFinishedIsADeletion() = realTime {
        val accounts = signedInA()
        answer(HttpStatusCode.Accepted, """{"status":"withdrawn"}""")
        assertEquals(AuthOutcome.Deleted, accounts.withdraw("secret1", null))
        assertEquals(deletedA, accounts.state.value)
        accounts.close()
    }

    @Test
    fun aWrongPasswordOrNoConnectionDeletesNothing() = realTime {
        val accounts = signedInA()
        server.handler = { authError("invalid_credentials") }
        assertEquals(AuthOutcome.Failed(AuthProblem.WrongCredentials), accounts.withdraw("wrong-1", null))
        server.handler = { throw IOException("offline") }
        assertEquals(AuthOutcome.Failed(AuthProblem.Network), accounts.withdraw("secret1", null))
        assertEquals(listOf("/auth/v1/token?password", "/auth/v1/token?password"), server.paths, "no deletion was asked")
        assertEquals(AccountState.SignedIn(A, "a@example.com"), accounts.state.value)
        assertNotNull(secrets.values[StoredSessions.SESSION])
        assertNull(secrets.values[StoredSessions.DELETED])
        accounts.close()
    }

    @Test
    fun aDeletionTheServerRefusesChangesNothingHere() = realTime {
        val accounts = signedInA()
        answer(HttpStatusCode.InternalServerError, """{"message":"boom"}""")
        assertEquals(AuthOutcome.Failed(AuthProblem.Server), accounts.withdraw("secret1", null))
        answer(HttpStatusCode.Forbidden, """{"code":"PT403","message":"reauthentication_required"}""")
        assertEquals(AuthOutcome.Failed(AuthProblem.Unknown), accounts.withdraw("secret1", null))
        assertEquals(AccountState.SignedIn(A, "a@example.com"), accounts.awaitState { it is AccountState.SignedIn })
        assertNull(secrets.values[StoredSessions.DELETED])
        assertTrue(server.paths.none { it.startsWith("/rest/v1/rpc/session_withdrawn") }, "an answer that came is not asked again")
        accounts.close()
    }

    @Test
    fun aLostAnswerIsCheckedWithTheServer() = realTime {
        val accounts = signedInA()
        answer(deleteStatus = null, withdrawn = "false")
        assertEquals(AuthOutcome.Failed(AuthProblem.Network), accounts.withdraw("secret1", null))
        assertEquals(AccountState.SignedIn(A, "a@example.com"), accounts.awaitState { it is AccountState.SignedIn })

        answer(deleteStatus = null, withdrawn = "true")
        assertEquals(AuthOutcome.Deleted, accounts.withdraw("secret1", null))
        val check = server.seen.value.last()
        assertEquals("/rest/v1/rpc/session_withdrawn", check.path)
        assertEquals("""{"session_id":"$S2"}""", check.body, "asked by the id of the session that asked for the deletion")
        assertNull(check.authorization, "the check carries no session")
        assertEquals(deletedA, accounts.state.value)
        accounts.close()
    }

    @Test
    fun anotherGoogleAccountCannotDeleteThisOne() = realTime {
        val accounts = signedInA()
        server.handler = { request ->
            if (request.url.encodedPath.endsWith("/logout")) respond("", HttpStatusCode.NoContent) else json(sessionJson(B, "b@gmail.com"))
        }
        val outcome = accounts.withdraw(null, FakeGoogleClear(GoogleIdResult.Token("google-id-token", "raw-nonce")))
        assertEquals(AuthOutcome.Failed(AuthProblem.OtherAccount), outcome)
        assertEquals(listOf("/auth/v1/token?id_token", "/auth/v1/logout"), server.paths, "B's session is ended, nothing is deleted")
        assertEquals(AccountState.SignedIn(A, "a@example.com"), accounts.state.value)
        assertTrue(secrets.written.value.none { B in it }, "B's session never reached the device store")
        assertEquals(AuthOutcome.Failed(AuthProblem.GoogleCanceled), accounts.withdraw(null, FakeGoogleClear(GoogleIdResult.Canceled)))
        accounts.close()
    }

    @Test
    fun aRefusedRefreshOfADeletedAccountShowsTheDeletion() = realTime {
        secrets.values[StoredSessions.SESSION] = expiredStoredSession(A, "a@example.com", sessionId = S1)
        server.handler = { request ->
            if (request.url.encodedPath == "/rest/v1/rpc/session_withdrawn") json("true") else authError("refresh_token_not_found")
        }
        val accounts = accounts()
        assertEquals(deletedA, accounts.awaitReady())
        assertEquals(listOf("/auth/v1/token?refresh_token", "/rest/v1/rpc/session_withdrawn"), server.paths)
        assertEquals("""{"session_id":"$S1"}""", server.seen.value.last().body)
        assertNull(server.seen.value.last().authorization, "the ended session is not sent")
        assertEquals(mapOf(StoredSessions.DELETED to "$A\na@example.com"), secrets.values)
        accounts.close()
        assertEquals(deletedA, accounts().awaitReady())
        assertEquals(2, server.seen.value.size, "a restart asks nothing again")
    }

    @Test
    fun aSessionEndedElsewhereStillAsksToSignInAgainAndIsAskedAgainOnTheNextStart() = realTime {
        secrets.values[StoredSessions.SESSION] = expiredStoredSession(A, "a@example.com", sessionId = S1)
        server.handler = { request ->
            if (request.url.encodedPath == "/rest/v1/rpc/session_withdrawn") json("false") else authError("refresh_token_not_found")
        }
        val reauthA = AccountState.ReauthRequired(ReauthAccount(A, "a@example.com"))
        val accounts = accounts()
        assertEquals(reauthA, accounts.awaitReady())
        assertEquals(mapOf(StoredSessions.REAUTH to "$A\na@example.com\n$S1"), secrets.values)
        accounts.close()

        server.handler = { throw IOException("offline") }
        assertEquals(reauthA, accounts().awaitReady(), "without an answer the device keeps waiting for A")

        server.handler = { json("true") } // meanwhile A was deleted on another device
        assertEquals(deletedA, accounts().awaitReady())
    }

    @Test
    fun aRequestRefusedForTheSessionRefreshesAtOnce() = realTime {
        val accounts = signedInA()
        server.handler = { json(sessionJson(A, "a@example.com", refresh = "refresh-2", sessionId = S1)) }
        accounts.sessionRefused()
        assertEquals(listOf("/auth/v1/token?refresh_token"), server.paths, "a token that only expired is refreshed")
        assertEquals(AccountState.SignedIn(A, "a@example.com"), accounts.state.value)

        server.handler = { request ->
            if (request.url.encodedPath == "/rest/v1/rpc/session_withdrawn") json("true") else authError("refresh_token_not_found")
        }
        accounts.sessionRefused()
        assertEquals(deletedA, accounts.awaitState { it is AccountState.Deleted })
        assertEquals(mapOf(StoredSessions.DELETED to "$A\na@example.com"), secrets.values)
        accounts.close()
    }

    @Test
    fun aRefusedRequestWithoutAConnectionChangesNothing() = realTime {
        val accounts = signedInA()
        server.handler = { throw IOException("offline") }
        accounts.sessionRefused()
        assertEquals(AccountState.SignedIn(A, "a@example.com"), accounts.state.value)
        assertNotNull(secrets.values[StoredSessions.SESSION])
        accounts.close()
    }
}

private class FakeGoogleClear(private val result: GoogleIdResult = GoogleIdResult.Canceled) : GoogleIdTokens {
    var cleared = 0

    override suspend fun request() = result

    override suspend fun clear() {
        cleared++
    }
}
