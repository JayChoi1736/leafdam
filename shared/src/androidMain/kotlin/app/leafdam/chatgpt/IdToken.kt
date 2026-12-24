package app.leafdam.chatgpt

import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** Who signed in, taken from a checked ID token. */
internal data class Identity(val subject: String, val email: String?)

private const val CLOCK_SKEW_SECONDS = 60

/** Checks signature, issuer, audience, expiry and nonce. The token itself is not kept after this. */
internal fun verifyIdToken(token: String, jwks: JsonObject, clientId: String, nonce: String, nowSeconds: Long): Identity {
    fun refuse(what: String): Nothing = throw Failure(Problem.SIGN_IN_UNSAFE, "id_token_$what")

    val parts = token.split('.')
    if (parts.size != 3) refuse("format")
    val header = decodeJson(parts[0]) ?: refuse("format")
    val claims = decodeJson(parts[1]) ?: refuse("format")
    val signature = decodeBytes(parts[2]) ?: refuse("format")

    if (header.text("alg") != "RS256") refuse("algorithm")
    val key = (jwks["keys"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        .firstOrNull { it.text("kid") == header.text("kid") && it.text("kty") == "RSA" } ?: refuse("key")
    if (!signatureMatches(key, "${parts[0]}.${parts[1]}", signature)) refuse("signature")

    if (claims.text("iss") != Endpoints.ISSUER) refuse("issuer")
    val audience = when (val aud = claims["aud"]) {
        is JsonArray -> aud.map { (it as? JsonPrimitive)?.content }
        else -> listOf(claims.text("aud"))
    }
    if (clientId !in audience || (audience.size > 1 && claims.text("azp") != clientId)) refuse("audience")
    val expiry = claims.long("exp") ?: refuse("expiry")
    if (expiry + CLOCK_SKEW_SECONDS <= nowSeconds) refuse("expiry")
    if (!sameSecret(claims.text("nonce").orEmpty(), nonce)) refuse("nonce")
    val subject = claims.text("sub")?.takeIf { it.isNotEmpty() } ?: refuse("subject")
    return Identity(subject, claims.text("email"))
}

internal fun sameSecret(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

private fun signatureMatches(key: JsonObject, signed: String, signature: ByteArray): Boolean = try {
    fun number(name: String) = BigInteger(1, Base64.getUrlDecoder().decode(key.text(name).orEmpty()))
    val public = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(number("n"), number("e")))
    Signature.getInstance("SHA256withRSA").run {
        initVerify(public)
        update(signed.toByteArray())
        verify(signature)
    }
} catch (_: GeneralSecurityException) {
    false
} catch (_: IllegalArgumentException) {
    false
}

private fun decodeBytes(part: String): ByteArray? = try {
    Base64.getUrlDecoder().decode(part)
} catch (_: IllegalArgumentException) {
    null
}

private fun decodeJson(part: String): JsonObject? = decodeBytes(part)?.let {
    try {
        Json.parseToJsonElement(String(it)).jsonObject
    } catch (_: IllegalArgumentException) {
        null
    }
}
