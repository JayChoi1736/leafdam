package app.leafdam

import androidx.test.platform.app.InstrumentationRegistry
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * The running local Supabase as the build was pointed at it (scripts/e2e_local.sh): plain HTTP
 * calls from the test, and confirming a sign-up from the local Mailpit inbox. [api] is empty when
 * the build has no server settings; tests then skip, and the script fails on a skip.
 */
object LocalSupabase {
    val api = BuildConfig.SUPABASE_URL.trimEnd('/')
    val anonKey = BuildConfig.SUPABASE_ANON_KEY
    val configured get() = api.isNotBlank() && anonKey.isNotBlank()
    private val mailpit get() = (InstrumentationRegistry.getArguments().getString("mailpitUrl") ?: "http://10.0.2.2:54324").trimEnd('/')

    fun http(method: String, url: String, body: String? = null, bearer: String? = null): Pair<Int, String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("apikey", anonKey)
        bearer?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toByteArray()) }
        }
        val status = connection.responseCode
        val text = (if (status < 400) connection.inputStream else connection.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
        connection.disconnect()
        return status to text
    }

    /** Opens the confirmation link from the local Mailpit inbox, as the user would from their mail app. */
    fun confirmFromMail(email: String) {
        val query = URLEncoder.encode("to:$email", "UTF-8")
        var link: String? = null
        repeat(80) {
            if (link != null) return@repeat
            val messages = JSONObject(http("GET", "$mailpit/api/v1/search?query=$query").second).getJSONArray("messages")
            if (messages.length() > 0) {
                val text = JSONObject(http("GET", "$mailpit/api/v1/message/${messages.getJSONObject(0).getString("ID")}").second).getString("Text")
                link = Regex("https?://\\S+?(/auth/v1/verify\\?\\S+)").find(text)?.groupValues?.get(1)
            } else {
                Thread.sleep(250)
            }
        }
        val path = requireNotNull(link) { "no confirmation mail for $email in Mailpit" }
        // The mail links to the host's 127.0.0.1; the emulator reaches the same server at the build's address.
        val (status, _) = http("GET", api + path)
        assertTrue("confirmation link answered $status", status in 300..399)
    }

    /** Signs [email] up over HTTP and confirms it, so the app can sign in at once. */
    fun signUpConfirmed(email: String, password: String) {
        assertEquals(200, http("POST", "$api/auth/v1/signup", """{"email":"$email","password":"$password"}""").first)
        confirmFromMail(email)
    }

    /** A fresh access token of [email], as another device of the same account would have. */
    fun accessToken(email: String, password: String): String {
        val (status, answer) = http("POST", "$api/auth/v1/token?grant_type=password", """{"email":"$email","password":"$password"}""")
        assertEquals(answer, 200, status)
        return JSONObject(answer).getString("access_token")
    }

    /** Every row of the account behind [token], per table, read the way the app reads (rpc/read_own_rows). */
    fun ownRows(token: String): JSONObject {
        val (status, answer) = http("POST", "$api/rest/v1/rpc/read_own_rows", "{}", bearer = token)
        assertEquals(answer, 200, status)
        return JSONObject(answer)
    }
}
