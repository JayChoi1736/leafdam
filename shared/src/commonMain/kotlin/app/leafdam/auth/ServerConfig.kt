package app.leafdam.auth

/**
 * Where the app's account server lives (docs/auth-client.md). The build injects local values only
 * (local.properties, environment or Gradle properties); nothing here is committed. Blank values turn
 * the account features off: the app keeps working with local records only.
 */
data class ServerConfig(val url: String, val anonKey: String, val googleWebClientId: String = "", val emailSignUp: Boolean = false) {
    /** Account features are on: a http(s) server address and its public key are set. */
    val remoteEnabled: Boolean
        get() = anonKey.isNotBlank() && (url.startsWith("https://") || url.startsWith("http://"))

    /** The Google button shows only when the server is on and a Google web client ID is set. */
    val googleEnabled: Boolean
        get() = remoteEnabled && googleWebClientId.isNotBlank()

    /** A new account can be made here: with Google, or by email when the build turns that on. */
    val canJoin: Boolean
        get() = googleEnabled || (remoteEnabled && emailSignUp)

    /** Never prints the key. */
    override fun toString(): String =
        "ServerConfig(url=$url, remoteEnabled=$remoteEnabled, googleEnabled=$googleEnabled, emailSignUp=$emailSignUp)"
}
