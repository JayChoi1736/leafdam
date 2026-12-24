package app.leafdam.chatgpt

/** First-time registration only. ChatGPT answers with an issued client ID, and that one is kept. */
internal const val NEW_REGISTRATION = "dynamic_agent_client"

internal const val PLAN_SCOPE = "chatgpt.tokens.use.direct"
internal const val SCOPES = "openid profile email offline_access resource.invoke $PLAN_SCOPE"

/**
 * Where the servers are. [ISSUER] and [RESOURCE] are names inside tokens and requests, not addresses, so they stay the
 * same when a debug build talks to the local fake server.
 * Read from https://auth.openai.com/.well-known/openid-configuration on 2026-12-24.
 */
data class Endpoints(val accounts: String, val api: String) {
    val authorize get() = "$accounts/api/accounts/authorize"
    val token get() = "$accounts/api/accounts/oauth/token"
    val revoke get() = "$accounts/api/accounts/oauth/revoke"
    val jwks get() = "$accounts/.well-known/jwks.json"
    val models get() = "$api/v1/models"
    val responses get() = "$api/v1/responses"

    companion object {
        const val ISSUER = "https://auth.openai.com"
        const val RESOURCE = "https://api.openai.com/v1"
        val OPENAI = Endpoints(accounts = "https://auth.openai.com", api = "https://api.openai.com")

        /** The fake server of a debug build at [base] (docs/chatgpt-symptom.md). */
        fun fake(base: String) = Endpoints(accounts = base, api = base)
    }
}
