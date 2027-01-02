package app.leafdam.auth

import io.github.jan.supabase.auth.user.UserInfo
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** How an account can prove who it is, as the server last listed it (docs/auth-client.md). */
enum class SignInMethods {
    Google,
    Password,
    Both,

    /** Nothing the app can rely on: a session stored before the app kept this, or an answer that does not add up. */
    Unknown,
}

/**
 * The server names an account's methods twice, in `identities` and in `app_metadata.providers`; only
 * when both say the same is it known. The provider `email` stands for a password, because this app
 * makes email accounts with one and offers no sign-in by mail link.
 */
internal fun signInMethodsOf(user: UserInfo?): SignInMethods {
    if (user == null) return SignInMethods.Unknown
    val identities = user.identities.orEmpty()
    val linked = identities.map { it.provider }.toSet()
    val listed = (user.appMetadata?.get("providers") as? JsonArray)?.map { (it as? JsonPrimitive)?.contentOrNull }?.toSet()
    if (linked != listed || identities.any { it.userId != user.id }) return SignInMethods.Unknown
    return when (linked) {
        setOf("google") -> SignInMethods.Google
        setOf("email") -> SignInMethods.Password
        setOf("email", "google") -> SignInMethods.Both
        else -> SignInMethods.Unknown
    }
}

enum class SignInWay { Google, Password }

/**
 * What a page can ask an account for: its [ways], the first one shown first, none when this device
 * cannot ask at all. While not [known], they are only what may work, and the page must not say the
 * account has them.
 */
data class Proof(val ways: List<SignInWay>, val known: Boolean)

/** [google]: this build and device can ask Google. A password needs the address it belongs to, so without [email] there is none. */
fun proofOf(methods: SignInMethods, email: String?, google: Boolean): Proof {
    val reliable = if (email == null && methods != SignInMethods.Google) SignInMethods.Unknown else methods
    val ways = listOfNotNull(
        SignInWay.Google.takeIf { google && reliable != SignInMethods.Password },
        SignInWay.Password.takeIf { email != null && reliable != SignInMethods.Google },
    )
    return Proof(ways, known = reliable != SignInMethods.Unknown)
}
