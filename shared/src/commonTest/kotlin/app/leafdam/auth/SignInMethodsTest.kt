package app.leafdam.auth

import io.github.jan.supabase.auth.user.UserInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.io.IOException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

private const val S = "5e550000-0000-4000-8000-000000000003"

/**
 * How the app knows what an account signs in with (docs/auth-client.md): from what the server lists
 * for the user, kept with the session and with the marker of an ended one, and never guessed.
 */
class SignInMethodsTest {
    private val secrets = MemorySecrets()
    private val server = FakeServer()

    private fun accounts() = Accounts(config, secrets, server.engine, lifecycleCallbacks = false)

    private fun methods(user: String) = signInMethodsOf(sessionJson.decodeFromString(UserInfo.serializer(), user))

    private fun identity(provider: String, userId: String = A) =
        """{"id":"1","identity_id":"1","user_id":"$userId","identity_data":{},"provider":"$provider"}"""

    private fun user(identities: String, metadata: String) = """{"id":"$A","aud":"authenticated","email":"a@gmail.com","identities":$identities,"app_metadata":$metadata}"""

    @Test
    fun methodsAreKnownOnlyWhenTheServerListsThemTheSameWayTwice() {
        assertEquals(SignInMethods.Google, methods(userJson(A, "a@gmail.com", listOf("google"))))
        assertEquals(SignInMethods.Password, methods(userJson(A, "a@gmail.com", listOf("email"))), "the address says nothing")
        assertEquals(SignInMethods.Both, methods(userJson(A, "a@gmail.com", listOf("google", "email"))))

        val unreliable = mapOf(
            "neither is there" to userJson(A, "a@gmail.com"),
            "no identities" to user("[]", """{"provider":"google","providers":["google"]}"""),
            "no list of providers" to user("[${identity("google")}]", """{"provider":"google"}"""),
            "a list that is none" to user("[${identity("google")}]", """{"providers":"google"}"""),
            "more providers than identities" to user("[${identity("google")}]", """{"providers":["google","email"]}"""),
            "more identities than providers" to user("[${identity("google")},${identity("email")}]", """{"providers":["email"]}"""),
            "a method the app does not offer" to userJson(A, "a@gmail.com", listOf("google", "apple")),
            "an identity of someone else" to user("[${identity("google", B)}]", """{"providers":["google"]}"""),
        )
        unreliable.forEach { (case, user) -> assertEquals(SignInMethods.Unknown, methods(user), case) }
        assertEquals(SignInMethods.Unknown, signInMethodsOf(null))
    }

    @Test
    fun aPageAsksOnlyForWhatTheAccountHasAndThisAppCanAsk() {
        val google = SignInWay.Google
        val password = SignInWay.Password
        val mail = "a@example.com"
        fun check(methods: SignInMethods, email: String?, googleHere: Boolean, known: Boolean, vararg ways: SignInWay) =
            assertEquals(Proof(ways.toList(), known), proofOf(methods, email, googleHere), "$methods email=$email google=$googleHere")

        check(SignInMethods.Google, mail, true, known = true, google)
        check(SignInMethods.Google, null, true, known = true, google)
        check(SignInMethods.Google, mail, false, known = true)
        check(SignInMethods.Google, null, false, known = true)
        check(SignInMethods.Password, mail, true, known = true, password)
        check(SignInMethods.Password, mail, false, known = true, password)
        check(SignInMethods.Both, mail, true, known = true, google, password)
        check(SignInMethods.Both, mail, false, known = true, password)
        check(SignInMethods.Unknown, mail, true, known = false, google, password)
        check(SignInMethods.Unknown, mail, false, known = false, password)
        // A password belongs to an address. Without one what the server listed is incomplete.
        for (methods in listOf(SignInMethods.Password, SignInMethods.Both, SignInMethods.Unknown)) {
            check(methods, null, true, known = false, google)
            check(methods, null, false, known = false)
        }
    }

    @Test
    fun methodsAreKnownAfterARestartOfflineAndAfterTheSessionExpired() = realTime {
        server.handler = { json(sessionJson(A, "a@gmail.com", sessionId = S, providers = listOf("google"))) }
        val first = accounts()
        first.awaitReady()
        first.signIn("a@gmail.com", "secret1")
        val signedIn = AccountState.SignedIn(A, "a@gmail.com", methods = SignInMethods.Google)
        assertEquals(signedIn, first.awaitState { it is AccountState.SignedIn })
        first.close()

        server.handler = { throw IOException("offline") }
        repeat(2) {
            val restarted = accounts()
            assertEquals(signedIn, restarted.awaitReady())
            restarted.close()
        }

        expireStoredSession()
        val offline = accounts()
        assertEquals(signedIn.copy(offline = true), offline.awaitReady(), "the token ran out and nobody answers")
        offline.close()

        server.handler = { authError("refresh_token_not_found") }
        val reauth = AccountState.ReauthRequired(ReauthAccount(A, "a@gmail.com", SignInMethods.Google))
        repeat(2) {
            val ended = accounts()
            assertEquals(reauth, ended.awaitReady())
            ended.close()
        }
    }

    @Test
    fun aSessionStoredByAnEarlierVersionIsUnknownUntilTheServerGivesANewOne() = realTime {
        server.handler = { json(sessionJson(A, "a@gmail.com", providers = listOf("google"))) }
        accounts().run {
            awaitReady()
            signIn("a@gmail.com", "secret1")
            awaitState { it is AccountState.SignedIn }
            close()
        }
        rewriteStoredSession { it - StoredSessions.METHODS } // exactly what the version before wrote
        server.handler = { throw IOException("offline") }
        repeat(2) {
            val earlier = accounts()
            assertEquals(AccountState.SignedIn(A, "a@gmail.com", methods = SignInMethods.Unknown), earlier.awaitReady())
            earlier.close()
        }

        server.handler = { json(sessionJson(A, "a@gmail.com", refresh = "refresh-2", providers = listOf("google"))) }
        val refreshed = accounts()
        refreshed.awaitReady()
        refreshed.sessionRefused() // refreshes
        val known = AccountState.SignedIn(A, "a@gmail.com", methods = SignInMethods.Google)
        assertEquals(known, refreshed.awaitState { it is AccountState.SignedIn && it.methods != SignInMethods.Unknown })
        refreshed.close()
        assertEquals(known, accounts().awaitReady())
    }

    @Test
    fun aMarkerOfAnEarlierVersionStillNamesItsAccount() = realTime {
        server.handler = { json("false") }
        for (marker in listOf("$A\na@gmail.com", "$A\na@gmail.com\n$S")) {
            secrets.values[StoredSessions.REAUTH] = marker
            val accounts = accounts()
            assertEquals(AccountState.ReauthRequired(ReauthAccount(A, "a@gmail.com", SignInMethods.Unknown)), accounts.awaitReady(), marker)
            accounts.close()
        }
        assertEquals("""{"session_id":"$S"}""", server.seen.value.single().body)
    }

    @Test
    fun anEmptyAddressIsNone() = realTime {
        server.handler = { json(sessionJson(A, "", providers = listOf("google"))) }
        val accounts = accounts()
        accounts.awaitReady()
        accounts.signIn("a@gmail.com", "secret1")
        assertEquals(AccountState.SignedIn(A, null, methods = SignInMethods.Google), accounts.awaitState { it is AccountState.SignedIn })
        accounts.close()
    }

    @Test
    fun anotherAccountDoesNotTakeOverWhatWasKnownOfTheLast() = realTime {
        server.handler = { json(sessionJson(A, "a@gmail.com", providers = listOf("google"))) }
        val accounts = accounts()
        accounts.awaitReady()
        accounts.signIn("a@gmail.com", "secret1")
        accounts.awaitState { it is AccountState.SignedIn }
        accounts.signOut()
        assertTrue(secrets.values.isEmpty())
        server.handler = { json(sessionJson(B, "b@gmail.com")) }
        accounts.signIn("b@gmail.com", "secret1")
        assertEquals(AccountState.SignedIn(B, "b@gmail.com", methods = SignInMethods.Unknown), accounts.awaitState { it is AccountState.SignedIn })
        accounts.close()
    }

    private fun rewriteStoredSession(change: (Map<String, JsonElement>) -> Map<String, JsonElement>) {
        val stored = sessionJson.parseToJsonElement(secrets.values.getValue(StoredSessions.SESSION)).jsonObject
        secrets.values[StoredSessions.SESSION] = JsonObject(change(stored)).toString()
    }

    private fun expireStoredSession() = rewriteStoredSession { it + ("expiresAt" to JsonPrimitive("2026-12-01T00:00:00Z")) }
}
