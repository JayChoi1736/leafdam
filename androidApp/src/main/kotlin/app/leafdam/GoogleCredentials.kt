package app.leafdam

import android.content.Context
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import app.leafdam.auth.GoogleIdResult
import app.leafdam.auth.GoogleIdTokens
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Google sign-in through Credential Manager (docs/auth-client.md). Each request asks for a Google ID
 * token for the web client [webClientId] bound to a fresh nonce: Google gets the nonce's SHA-256 and
 * the server gets the raw value, so a token is only accepted for the request that asked for it.
 * [activity] shows the account picker. [getCredential] and [clearState] are the Credential Manager
 * calls; tests pass fakes, since no real Google client exists for this app yet.
 */
class GoogleCredentials(
    private val activity: Context,
    private val webClientId: String,
    private val getCredential: suspend (Context, GetCredentialRequest) -> GetCredentialResponse =
        { context, request -> CredentialManager.create(context).getCredential(context, request) },
    private val clearState: suspend (Context) -> Unit =
        { context -> CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest()) },
    private val newNonce: () -> String = ::randomNonce,
) : GoogleIdTokens {
    override suspend fun request(): GoogleIdResult {
        val rawNonce = newNonce()
        val option = GetGoogleIdOption.Builder()
            .setServerClientId(webClientId)
            .setFilterByAuthorizedAccounts(false)
            .setNonce(sha256Hex(rawNonce))
            .build()
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        return try {
            val credential = getCredential(activity, request).credential
            if (credential is CustomCredential && credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                GoogleIdResult.Token(GoogleIdTokenCredential.createFrom(credential.data).idToken, rawNonce)
            } else {
                GoogleIdResult.Failed
            }
        } catch (e: GetCredentialCancellationException) {
            GoogleIdResult.Canceled
        } catch (e: NoCredentialException) {
            GoogleIdResult.NoAccount
        } catch (e: GetCredentialException) {
            GoogleIdResult.Failed
        } catch (e: GoogleIdTokenParsingException) {
            GoogleIdResult.Failed
        }
    }

    override suspend fun clear() = clearState(activity)
}

/** 32 random bytes as hex. */
internal fun randomNonce(): String = ByteArray(32).also(SecureRandom()::nextBytes).toHex()

/** SHA-256 of [value] as lowercase hex, the form Supabase compares with the token's `nonce` claim. */
internal fun sha256Hex(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).toHex()

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
