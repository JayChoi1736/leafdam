package app.leafdam.auth

import io.github.jan.supabase.auth.SessionManager
import io.github.jan.supabase.auth.exception.NoSessionFoundException
import io.github.jan.supabase.auth.user.UserSession
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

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
 * the app then asks that account to sign in again (ACC-02) instead of looking signed out. The
 * marker keeps the ended session's id too, so the app can ask the server whether the account was
 * deleted ([REAUTH], docs/withdrawal.md). [DELETED] marks an account the server deleted until the
 * user has seen it.
 */
internal class StoredSessions(private val secrets: SecretStore) : SessionManager {
    @Volatile
    private var userSignOut = false

    /** User of the session last loaded or saved; read when the session goes away. */
    @Volatile
    var current: ReauthAccount? = null
        private set

    /** The server's id of that session (the access token's `session_id`), if it has one. */
    @Volatile
    private var currentSessionId: String? = null

    override suspend fun saveSession(session: UserSession) {
        secrets.write(SESSION, sessionJson.encodeToString(UserSession.serializer(), session))
        remember(session)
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
        remember(session)
        return session
    }

    override suspend fun deleteSession() {
        val ended = current
        val endedSession = currentSessionId
        secrets.delete(SESSION)
        current = null
        currentSessionId = null
        if (!userSignOut && ended != null) {
            secrets.write(REAUTH, listOfNotNull(ended.userId, ended.email.orEmpty(), endedSession).joinToString("\n"))
        }
    }

    suspend fun reauth(): ReauthAccount? = reauthParts()?.let { ReauthAccount(it[0], it[1].ifEmpty { null }) }

    /** The server's id of the session that ended, when the marker has one. */
    suspend fun reauthSessionId(): String? = reauthParts()?.getOrNull(2)?.ifEmpty { null }

    private suspend fun reauthParts(): List<String>? {
        val parts = secrets.read(REAUTH)?.split('\n', limit = 3) ?: return null
        if (parts.size < 2 || parts[0].isBlank()) return null
        return parts
    }

    suspend fun clearReauth() = secrets.delete(REAUTH)

    /** [account] was deleted on the server; kept until [clearDeleted], across restarts. */
    suspend fun markDeleted(account: ReauthAccount) = secrets.write(DELETED, "${account.userId}\n${account.email.orEmpty()}")

    suspend fun deleted(): ReauthAccount? {
        val parts = secrets.read(DELETED)?.split('\n', limit = 2) ?: return null
        if (parts.size != 2 || parts[0].isBlank()) return null
        return ReauthAccount(parts[0], parts[1].ifEmpty { null })
    }

    suspend fun clearDeleted() = secrets.delete(DELETED)

    /** Runs [block] as a sign-out the user asked for: the session it deletes leaves no marker. */
    suspend fun <T> signingOut(block: suspend () -> T): T {
        userSignOut = true
        try {
            return block()
        } finally {
            userSignOut = false
        }
    }

    private fun remember(session: UserSession) {
        current = session.account()
        currentSessionId = sessionIdOf(session.accessToken)
    }

    private fun UserSession.account(): ReauthAccount? = user?.let { ReauthAccount(it.id, it.email) }

    companion object {
        const val SESSION = "session"
        const val REAUTH = "reauth"
        const val DELETED = "deleted"
    }
}

/** The `session_id` claim of a Supabase access token; null when it has none or is not a JWT. */
internal fun sessionIdOf(accessToken: String): String? = try {
    val payload = accessToken.split('.').getOrNull(1) ?: return null
    val json = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL).decode(payload).decodeToString()
    (Json.parseToJsonElement(json).jsonObject["session_id"] as? JsonPrimitive)?.contentOrNull
} catch (e: IllegalArgumentException) {
    null // not base64 or not JSON (SerializationException is one)
}
