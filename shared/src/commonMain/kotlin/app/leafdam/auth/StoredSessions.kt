package app.leafdam.auth

import io.github.jan.supabase.auth.SessionManager
import io.github.jan.supabase.auth.exception.NoSessionFoundException
import io.github.jan.supabase.auth.user.UserSession
import kotlin.concurrent.Volatile
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Encrypted storage for session secrets on this device (Android: a Keystore key, see
 * KeystoreSecretStore). Values never go to logs, OS backup or export files (I-4).
 */
interface SecretStore {
    suspend fun read(name: String): String?

    suspend fun write(name: String, value: String)

    suspend fun delete(name: String)
}

/** The account whose session ended without the user signing out (expired or revoked on the server). */
data class ReauthAccount(val userId: String, val email: String?)

internal val sessionJson = Json {
    encodeDefaults = true // expiresAt has a default; it must be stored, not recomputed on load
    ignoreUnknownKeys = true
}

/**
 * supabase-kt's session storage, kept in a [SecretStore]. supabase-kt deletes the session the same
 * way when the user signs out and when the server refuses to refresh it, so this class tells the two
 * apart: a delete outside [signingOut] leaves a re-authentication marker naming the account, and
 * the app then asks that account to sign in again (ACC-02) instead of looking signed out.
 */
internal class StoredSessions(private val secrets: SecretStore) : SessionManager {
    @Volatile
    private var userSignOut = false

    /** User of the session last loaded or saved; read when the session goes away. */
    @Volatile
    var current: ReauthAccount? = null
        private set

    override suspend fun saveSession(session: UserSession) {
        secrets.write(SESSION, sessionJson.encodeToString(UserSession.serializer(), session))
        current = session.account()
    }

    override suspend fun loadSession(): UserSession {
        val stored = secrets.read(SESSION) ?: throw NoSessionFoundException()
        val session = try {
            sessionJson.decodeFromString(UserSession.serializer(), stored)
        } catch (e: SerializationException) {
            secrets.delete(SESSION) // unreadable: start signed out rather than fail on every start
            throw NoSessionFoundException()
        } catch (e: IllegalArgumentException) {
            secrets.delete(SESSION)
            throw NoSessionFoundException()
        }
        current = session.account()
        return session
    }

    override suspend fun deleteSession() {
        val ended = current
        secrets.delete(SESSION)
        current = null
        if (!userSignOut && ended != null) secrets.write(REAUTH, "${ended.userId}\n${ended.email.orEmpty()}")
    }

    suspend fun reauth(): ReauthAccount? {
        val parts = secrets.read(REAUTH)?.split('\n', limit = 2) ?: return null
        if (parts.size != 2 || parts[0].isBlank()) return null
        return ReauthAccount(parts[0], parts[1].ifEmpty { null })
    }

    suspend fun clearReauth() = secrets.delete(REAUTH)

    /** Runs [block] as a sign-out the user asked for: the session it deletes leaves no marker. */
    suspend fun <T> signingOut(block: suspend () -> T): T {
        userSignOut = true
        try {
            return block()
        } finally {
            userSignOut = false
        }
    }

    private fun UserSession.account(): ReauthAccount? = user?.let { ReauthAccount(it.id, it.email) }

    companion object {
        const val SESSION = "session"
        const val REAUTH = "reauth"
    }
}
