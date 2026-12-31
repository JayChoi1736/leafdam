package app.leafdam.auth

import io.github.jan.supabase.auth.auth
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.io.IOException

private const val S1 = "5e550000-0000-4000-8000-000000000001"
private const val S2 = "5e550000-0000-4000-8000-000000000002"
private val deletedA = AccountState.Deleted(ReauthAccount(A, "a@example.com"))

private fun signedInAs(userId: String) = AccountState.SignedIn(userId, "a@example.com")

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
        assertEquals(signedInAs(A), accounts.state.value)
        assertNotNull(secrets.values[StoredSessions.SESSION])
        assertNull(secrets.values[StoredSessions.DELETED])
        accounts.close()
    }

    @Test
    fun aRefusalBeforeAnythingWasDeletedEndsTheWithdrawalAndTheNextOneStartsAnew() = realTime {
        for ((status, body) in listOf(
            HttpStatusCode.Forbidden to """{"code":"PT403","message":"reauthentication_required"}""",
            HttpStatusCode.Unauthorized to """{"code":"PT401","message":"session_revoked"}""",
        )) {
            val accounts = signedInA()
            answer(status, body)
            assertEquals(AuthOutcome.DeletionSent, accounts.withdraw("secret1", null))
            assertEquals(mapOf<String, Withdrawal>(A to Withdrawal.Refused), accounts.withdrawals.value)
            assertEquals(signedInAs(A), accounts.awaitState { it is AccountState.SignedIn })
            assertNull(secrets.values[StoredSessions.DELETED])
            assertNull(secrets.values[StoredSessions.SENT_WITHDRAWALS], "a restart has nothing to ask about")
            assertTrue(server.paths.none { it.startsWith("/rest/v1/rpc/session_withdrawn") }, "a clear answer is not asked again")

            accounts.dismissRefusedWithdrawal(A)
            assertTrue(accounts.withdrawals.value.isEmpty())
            answer()
            assertEquals(AuthOutcome.Deleted, accounts.withdraw("secret1", null))
            accounts.close()
            secrets.values.clear()
        }
    }

    @Test
    fun anAnswerThatDoesNotSayWhetherItDeletedLeavesTheResultOpen() = realTime {
        val unclear = listOf(
            HttpStatusCode.InternalServerError to """{"message":"boom"}""",
            HttpStatusCode.TooManyRequests to """{"message":"slow down"}""",
            HttpStatusCode.Unauthorized to """{"message":"Invalid JWT"}""",
            HttpStatusCode.Forbidden to "<html>proxy</html>",
            HttpStatusCode.NotFound to "",
            HttpStatusCode.OK to "<html>sign in to this network</html>",
            null to "",
        )
        for ((status, body) in unclear) for (withdrawn in listOf("false", "null", null)) {
            val accounts = signedInA()
            answer(status, body, withdrawn)
            assertEquals(AuthOutcome.DeletionSent, accounts.withdraw("secret1", null), "$status $withdrawn")
            assertEquals(mapOf<String, Withdrawal>(A to Withdrawal.Unconfirmed(S2)), accounts.withdrawals.value)
            assertEquals(signedInAs(A), accounts.awaitState { it is AccountState.SignedIn })
            assertEquals("$A $S2", secrets.values[StoredSessions.SENT_WITHDRAWALS])
            accounts.close()
            secrets.values.clear()
        }
    }

    @Test
    fun aLostAnswerIsCheckedByTheSessionThatAskedForTheDeletion() = realTime {
        val accounts = signedInA()
        answer(deleteStatus = null, withdrawn = "true")
        assertEquals(AuthOutcome.Deleted, accounts.withdraw("secret1", null))
        val check = server.seen.value.last()
        assertEquals("/rest/v1/rpc/session_withdrawn", check.path)
        assertEquals("""{"session_id":"$S2"}""", check.body)
        assertNull(check.authorization, "the check carries no session")
        assertEquals(deletedA, accounts.state.value)
        assertEquals(mapOf(StoredSessions.DELETED to "$A\na@example.com"), secrets.values)
        accounts.close()
    }

    @Test
    fun anOpenResultIsOnlyAskedForAndNeverSentAgainAlsoAfterRestarts() = realTime {
        signedInA().run {
            answer(deleteStatus = null, withdrawn = "false")
            withdraw("secret1", null)
            close()
        }
        val open = mapOf<String, Withdrawal>(A to Withdrawal.Unconfirmed(S2))
        for (withdrawn in listOf("false", null)) {
            answer(withdrawn = withdrawn)
            server.seen.value = emptyList()
            val restarted = accounts()
            restarted.awaitReady()
            assertEquals(open, restarted.withdrawals.value, "known as soon as the account is")
            repeat(2) { assertFalse(restarted.checkWithdrawal(null)) }
            assertEquals(AuthOutcome.DeletionSent, restarted.withdraw("secret1", null))
            assertFalse(restarted.stopWithdrawal(A))
            assertEquals(listOf("/rest/v1/rpc/session_withdrawn", "/rest/v1/rpc/session_withdrawn"), server.paths, "no sign-in, no deletion")
            assertEquals(open, restarted.withdrawals.value)
            restarted.close()
        }

        answer(withdrawn = "true")
        val last = accounts()
        last.awaitReady()
        val google = FakeGoogleClear()
        assertTrue(last.checkWithdrawal(google))
        assertEquals(deletedA, last.state.value)
        assertTrue(last.withdrawals.value.isEmpty())
        assertEquals(1, google.cleared)
        assertEquals(mapOf(StoredSessions.DELETED to "$A\na@example.com"), secrets.values)
        last.close()
    }

    @Test
    fun anOpenResultOutlivesTheSessionAndStaysWithItsAccount() = realTime {
        val accounts = signedInA()
        answer(deleteStatus = null, withdrawn = "false")
        accounts.withdraw("secret1", null)
        val open = mapOf<String, Withdrawal>(A to Withdrawal.Unconfirmed(S2))
        server.handler = { request -> if (request.url.encodedPath.endsWith("session_withdrawn")) json("false") else authError("refresh_token_not_found") }
        accounts.sessionRefused()
        assertEquals(reauthA, accounts.awaitState { it is AccountState.ReauthRequired })
        assertEquals(open, accounts.withdrawals.value)
        assertFalse(accounts.checkWithdrawal(null), "can be asked without a session")

        server.seen.value = emptyList()
        accounts.forgetExpiredAccount()
        server.seen.first { it.isNotEmpty() } // signed out, the device asks once by itself
        assertEquals(open, accounts.withdrawals.value)
        server.handler = { json(sessionJson(B, "b@example.com", sessionId = S1)) }
        accounts.signIn("b@example.com", "secret1")
        accounts.awaitState { it is AccountState.SignedIn }
        server.seen.value = emptyList()
        assertFalse(accounts.checkWithdrawal(null))
        assertEquals(emptyList(), server.paths, "B has nothing to ask about")
        server.handler = { request ->
            if (request.url.encodedPath == "/auth/v1/token") json(sessionJson(B, "b@example.com", sessionId = S1)) else json("""{"status":"deleted"}""")
        }
        assertEquals(AuthOutcome.Deleted, accounts.withdraw("secret1", null), "and can be deleted")
        assertEquals("$A $S2", secrets.values[StoredSessions.SENT_WITHDRAWALS], "A's result is still open")
        accounts.close()
    }

    @Test
    fun stoppingBeforeTheDeletionIsSentWinsOverALateAnswer() = realTime {
        val accounts = signedInA()
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.handler = { request ->
            if (request.url.encodedPath == "/auth/v1/token") {
                asked.complete(Unit)
                answer.await()
                json(sessionJson(A, "a@example.com", refresh = "refresh-late", sessionId = S2))
            } else {
                respond("", HttpStatusCode.NoContent)
            }
        }
        coroutineScope {
            val withdrawing = async { accounts.withdraw("secret1", null) }
            asked.await()
            assertIs<Withdrawal.Confirming>(accounts.withdrawals.value[A])
            assertTrue(accounts.stopWithdrawal(A))
            answer.complete(Unit)
            assertIs<AuthOutcome.Failed>(withdrawing.await())
        }
        server.seen.first { requests -> requests.any { it.path == "/auth/v1/logout" } }
        assertEquals(listOf("/auth/v1/token?password", "/auth/v1/logout"), server.paths, "the late session is ended, nothing is deleted")
        assertEquals("Bearer ${jwt(A, S2)}", server.seen.value.last().authorization)
        assertTrue(accounts.withdrawals.value.isEmpty())
        assertTrue("refresh-late" !in secrets.values.getValue(StoredSessions.SESSION))
        assertTrue(secrets.written.value.none { S2 in it }, "nothing was noted as sent")
        accounts.close()
    }

    @Test
    fun aSentDeletionGoesOnWithoutThePageAndCannotBeStopped() = realTime {
        val accounts = signedInA()
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.handler = { request ->
            if (request.url.encodedPath == "/auth/v1/token") {
                json(sessionJson(A, "a@example.com", sessionId = S2))
            } else {
                assertEquals("$A $S2", secrets.values[StoredSessions.SENT_WITHDRAWALS], "noted before it goes out")
                asked.complete(Unit)
                answer.await()
                json("""{"status":"deleted"}""")
            }
        }
        coroutineScope {
            val page = launch { accounts.withdraw("secret1", null) }
            asked.await()
            assertEquals(Withdrawal.Sending(S2), accounts.withdrawals.value[A])
            assertFalse(accounts.stopWithdrawal(A))
            page.cancelAndJoin()
            assertEquals(Withdrawal.Sending(S2), accounts.withdrawals.value[A])
            assertEquals(AuthOutcome.DeletionSent, accounts.withdraw("secret1", null), "a second page sends nothing")
            answer.complete(Unit)
        }
        assertEquals(deletedA, accounts.awaitState { it is AccountState.Deleted })
        assertEquals(listOf("/auth/v1/token?password", "/functions/v1/delete-account"), server.paths)
        accounts.close()
    }

    @Test
    fun aDeletionThatCannotBeNotedIsNotSent() = realTime {
        for (name in listOf(StoredSessions.SENT_WITHDRAWALS, StoredSessions.SESSION)) {
            val accounts = signedInA()
            secrets.refuses = name
            answer()
            assertEquals(AuthOutcome.Failed(AuthProblem.Unknown), accounts.withdraw("secret1", null), name)
            assertEquals(listOf("/auth/v1/token?password"), server.paths, name)
            assertTrue(accounts.withdrawals.value.isEmpty(), name)
            assertNull(secrets.values[StoredSessions.SENT_WITHDRAWALS], "$name: a restart must not ask about a deletion that never went out")
            assertIs<AccountState.SignedIn>(accounts.state.value, name)
            accounts.close()
            secrets.refuses = null
            secrets.values.clear()
        }
    }

    /** The records of the deleted account wait on this device, so signing out must not end the question. */
    @Test
    fun signingOutWithAnOpenResultStillFindsOutThatTheAccountWasDeleted() = realTime {
        val gone = AccountState.Deleted(ReauthAccount(A, null))
        signedInA().run {
            answer(deleteStatus = null, withdrawn = null)
            withdraw("secret1", null)
            server.seen.value = emptyList()
            signOut()
            assertEquals(AccountState.SignedOut, state.value)
            server.seen.first { requests -> requests.any { it.path.endsWith("session_withdrawn") } }
            assertEquals("$A $S2", secrets.values[StoredSessions.SENT_WITHDRAWALS], "no answer leaves it open")
            close()
        }

        answer(withdrawn = "true")
        val restarted = accounts()
        assertEquals(gone, restarted.awaitState { it is AccountState.Deleted })
        restarted.withdrawals.first { it.isEmpty() }
        restarted.close()
        val again = accounts()
        assertEquals(gone, again.awaitReady())
        assertEquals(setOf(StoredSessions.DELETED), secrets.values.keys)
        again.acknowledgeDeleted()
        assertEquals(AccountState.SignedOut, again.state.value)
        assertTrue(secrets.values.isEmpty())
        again.close()
    }

    /** The session is gone before signing out is through, so the server's answer can be there first. */
    @Test
    fun theRestOfASignOutDoesNotHideThatTheAccountWasDeleted() = realTime {
        val accounts = signedInA()
        answer(deleteStatus = null, withdrawn = null)
        accounts.withdraw("secret1", null)
        answer(withdrawn = "true")
        secrets.beforeDelete = { name -> if (name == StoredSessions.REAUTH) accounts.state.first { it is AccountState.Deleted } }
        accounts.signOut()
        assertEquals(AccountState.Deleted(ReauthAccount(A, null)), accounts.state.value)
        accounts.close()
    }

    @Test
    fun anAnswerThatComesAfterSigningOutStillRemovesTheAccountHere() = realTime {
        val accounts = signedInA()
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.handler = { request ->
            when (request.url.encodedPath) {
                "/auth/v1/token" -> json(sessionJson(A, "a@example.com", sessionId = S2))
                "/functions/v1/delete-account" -> {
                    asked.complete(Unit)
                    answer.await()
                    json("""{"status":"deleted"}""")
                }
                "/rest/v1/rpc/session_withdrawn" -> json("true")
                else -> respond("", HttpStatusCode.NoContent)
            }
        }
        coroutineScope {
            val withdrawing = launch { accounts.withdraw("secret1", null) }
            asked.await()
            accounts.signOut()
            assertEquals(AccountState.SignedOut, accounts.state.value)
            answer.complete(Unit)
            withdrawing.join()
        }
        assertEquals(AccountState.Deleted(ReauthAccount(A, null)), accounts.awaitState { it is AccountState.Deleted })
        accounts.close()
    }

    /** The server ends every session first and may take long over the photos; by then the user may have gone on. */
    @Test
    fun aLateAnswerDoesNotTouchTheAccountThatIsSignedInByThen() = realTime {
        val accounts = signedInA()
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.handler = { request ->
            if (request.url.encodedPath == "/auth/v1/token") {
                json(sessionJson(A, "a@example.com", sessionId = S2))
            } else {
                asked.complete(Unit)
                answer.await()
                json("""{"status":"deleted"}""")
            }
        }
        coroutineScope {
            val withdrawing = async { accounts.withdraw("secret1", null) }
            asked.await()
            server.handler = { request -> if (request.url.encodedPath.endsWith("session_withdrawn")) json("true") else authError("refresh_token_not_found") }
            accounts.sessionRefused()
            assertEquals(deletedA, accounts.awaitState { it is AccountState.Deleted })
            accounts.acknowledgeDeleted()
            server.handler = { json(sessionJson(B, "b@example.com", sessionId = S1)) }
            assertEquals(AuthOutcome.SignedIn, accounts.signIn("b@example.com", "secret1"))
            val signedInB = accounts.awaitState { it is AccountState.SignedIn }
            answer.complete(Unit)
            assertEquals(AuthOutcome.DeletionSent, withdrawing.await())
            assertEquals(signedInB, accounts.state.value)
            assertNotNull(accounts.supabase.auth.currentSessionOrNull())
            assertEquals(setOf(StoredSessions.SESSION), secrets.values.keys)
        }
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
        assertEquals(signedInAs(A), accounts.state.value)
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
        assertEquals(mapOf(StoredSessions.REAUTH to "$A\na@example.com\n$S1\nUnknown"), secrets.values)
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
        assertEquals(signedInAs(A), accounts.state.value)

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
        assertEquals(signedInAs(A), accounts.state.value)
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
