package app.leafdam

import android.content.Context
import android.os.Bundle
import android.util.Base64
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.PasswordCredential
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialUnknownException
import androidx.credentials.exceptions.NoCredentialException
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.GoogleIdResult
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** A token shaped like Google's (the library decodes its payload); the signature is fake. */
internal fun fakeGoogleIdToken(clientId: String, nonce: String): String {
    fun part(json: String) = Base64.encodeToString(json.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    val payload = """{"iss":"https://accounts.google.com","aud":"$clientId","sub":"1098","email":"plant.lover@gmail.com","nonce":"$nonce"}"""
    return part("""{"alg":"RS256","typ":"JWT"}""") + "." + part(payload) + ".c2lnbmF0dXJl"
}

internal fun googleAnswer(idToken: String, type: String = GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_SIWG_CREDENTIAL) = GetCredentialResponse(
    CustomCredential(type, GoogleIdTokenCredential.Builder().setId("plant.lover@gmail.com").setIdToken(idToken).build().data),
)

/**
 * The Credential Manager path of Google sign-in with a fake Credential Manager: no Google client or
 * account exists for this app yet, so the real picker is never shown (docs/auth-client.md).
 */
class GoogleCredentialsTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val clientId = "1234-test.apps.googleusercontent.com"

    private fun google(answer: (GetCredentialRequest) -> GetCredentialResponse) =
        GoogleCredentials(context, clientId, getCredential = { _, request -> answer(request) }, newNonce = { "raw-nonce-1" })

    @Test
    fun asksForAnIdTokenForTheWebClientWithTheHashedNonce() = runBlocking {
        var asked: GetCredentialRequest? = null
        val token = fakeGoogleIdToken(clientId, sha256Hex("raw-nonce-1"))
        google { request ->
            asked = request
            googleAnswer(token)
        }.request()

        val option = asked!!.credentialOptions.single() as GetSignInWithGoogleOption
        assertEquals(clientId, option.serverClientId)
        assertEquals(sha256Hex("raw-nonce-1"), option.nonce)
    }

    @Test
    fun readsTheTokenFromEitherKindOfGoogleCredential() = runBlocking {
        val token = fakeGoogleIdToken(clientId, sha256Hex("raw-nonce-1"))
        for (type in listOf(GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL, GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_SIWG_CREDENTIAL)) {
            val answer = google { googleAnswer(token, type) }.request() as GoogleIdResult.Token
            assertEquals(type, token, answer.idToken)
            assertEquals(type, "raw-nonce-1", answer.rawNonce)
        }
    }

    @Test
    fun cancelNoAccountAndOtherErrorsAreToldApart() = runBlocking {
        assertSame(GoogleIdResult.Canceled, google { throw GetCredentialCancellationException() }.request())
        assertSame(GoogleIdResult.NoAccount, google { throw NoCredentialException() }.request())
        assertSame(GoogleIdResult.Failed, google { throw GetCredentialUnknownException() }.request())
        assertSame(GoogleIdResult.Failed, google { GetCredentialResponse(PasswordCredential("a", "b")) }.request())
        assertSame(
            GoogleIdResult.Failed,
            google { GetCredentialResponse(CustomCredential(GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_SIWG_CREDENTIAL, Bundle())) }.request(),
        )
    }

    @Test
    fun clearForgetsTheChosenAccount() = runBlocking {
        var cleared = 0
        GoogleCredentials(context, clientId, getCredential = { _, _ -> error("not used") }, clearState = { cleared++ }).clear()
        assertEquals(1, cleared)
    }

    @Test
    fun nonceHashIsSha256Hex() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha256Hex("abc"))
        val nonces = List(20) { randomNonce() }
        assertEquals(20, nonces.toSet().size)
        assertTrue(nonces.all { it.matches(Regex("[0-9a-f]{64}")) })
    }
}
