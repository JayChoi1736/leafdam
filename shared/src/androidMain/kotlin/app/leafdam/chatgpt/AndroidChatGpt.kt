package app.leafdam.chatgpt

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import app.leafdam.auth.KeystoreSecretStore
import app.leafdam.data.MAX_GROWTH_PHOTO_BYTES
import app.leafdam.data.Partition
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okio.buffer
import okio.source

/** Directory of the ChatGPT connections under the app's files dir. Backup rules keep it on the device (AB-11). */
const val CHATGPT_STORE_DIR = "chatgpt"

/**
 * A sign-in page that waits for an activity to open it. [address] holds one-time values: open it, do not log it.
 * Answer [opened] with false when no browser takes it.
 */
class SignInPage(val address: String) {
    val opened = CompletableDeferred<Boolean>()

    override fun toString() = "SignInPage"
}

/**
 * The ChatGPT connections of this process. Each owner of records has a directory of its own, named by a hash, so one
 * account's connection never reads another's tokens. Making this object reads and sends nothing.
 */
class AndroidChatGpts(context: Context, private val endpoints: Endpoints, appVersion: String) : ChatGpts {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val http = openAiClient("$AGENT_NAME/$appVersion")
    private val device = Device(appVersion, "${Build.MANUFACTURER} ${Build.MODEL}", "Android ${Build.VERSION.RELEASE}")
    private val deviceStore = secrets("device")
    private val connections = mutableMapOf<Partition, AndroidChatGpt>()

    private val pages = Channel<SignInPage>(Channel.UNLIMITED)

    /** Sign-in pages to open, each delivered once. */
    val pagesToOpen = pages.receiveAsFlow()

    private val returns = Channel<Unit>(Channel.CONFLATED)

    /** The browser has delivered its result: the app can come to the front. */
    val browserReturned = returns.receiveAsFlow()

    @Synchronized
    override fun of(owner: Partition): ChatGpt = connection(owner)

    @Synchronized
    private fun connection(owner: Partition) = connections.getOrPut(owner) {
        val signIn = SignIn(
            secrets(directoryOf(owner)), deviceStore, http, endpoints, scope,
            returnLink = "${app.packageName}://chatgpt",
            openPage = { address ->
                val page = SignInPage(address).also { pages.send(it) }
                if (!page.opened.await()) throw Failure(Problem.NO_BROWSER, "no_browser")
            },
            browserReturned = { returns.send(Unit) },
        )
        AndroidChatGpt(app, signIn, http, endpoints, device)
    }

    override suspend fun forget(userId: String) {
        connection(Partition.Account(userId)).forget()
    }

    /** Returns when no sign-in is running. */
    suspend fun awaitSignInsDone() {
        val current = synchronized(this) { connections.values.toList() }
        current.forEach { chatGpt -> chatGpt.connection.first { it != Connection.SigningIn } }
    }

    /** Ends everything in memory, as the end of the process would. What is stored stays. */
    fun close() {
        synchronized(this) { connections.values.forEach { it.closeCheck() } }
        scope.cancel()
    }

    /** Each directory has its own key, so a file moved from one owner to another cannot be read. */
    private fun secrets(directory: String) = KeystoreSecretStore(app, "leafdam.chatgpt.$directory", "$CHATGPT_STORE_DIR/$directory")

    private fun directoryOf(owner: Partition): String = when (owner) {
        Partition.Guest -> "guest"
        is Partition.Account ->
            MessageDigest.getInstance("SHA-256").digest(owner.userId.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

private class AndroidChatGpt(
    private val context: Context,
    private val signIn: SignIn,
    http: OkHttpClient,
    endpoints: Endpoints,
    override val device: Device,
) : ChatGpt {
    private val assistant = Assistant(http, endpoints, signIn)
    private var check: SymptomCheck? = null

    override val connection: StateFlow<Connection> = signIn.connection
    override val steps: StateFlow<List<StepResult>> = signIn.steps
    override val testServer: String? = endpoints.api.takeIf { endpoints != Endpoints.OPENAI }

    override fun startSignIn(askAgain: Boolean, otherAccount: Boolean) = signIn.start(askAgain, otherAccount)
    override fun cancelSignIn() = signIn.cancel()
    override fun welcomeSeen() = signIn.welcomeSeen()
    override suspend fun disconnect() = signIn.disconnect()
    override suspend fun models(): List<Model> = assistant.models()
    override suspend fun ask(question: Question): Reply = assistant.ask(question)

    suspend fun forget() {
        closeCheck()
        signIn.forget()
    }

    override suspend fun photoFrom(uri: String, today: Long): Photo? = withContext(Dispatchers.IO) {
        readAtMost(Uri.parse(uri), MAX_GROWTH_PHOTO_BYTES)?.let { smallPhoto(it, day = null, today) }
    }

    override suspend fun photoFrom(bytes: ByteArray, day: Long): Photo? = withContext(Dispatchers.Default) { smallPhoto(bytes, day, day) }

    private fun readAtMost(uri: Uri, limit: Long): ByteArray? = try {
        context.contentResolver.openInputStream(uri)?.source()?.buffer()?.use { if (it.request(limit + 1)) null else it.readByteArray() }
    } catch (e: IOException) {
        null
    } catch (e: SecurityException) {
        null
    }

    @Synchronized
    override fun check(plantId: Long): SymptomCheck {
        check?.takeIf { it.plantId == plantId }?.let { return it }
        closeCheck()
        return SymptomCheck(plantId, this, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)).also { check = it }
    }

    @Synchronized
    override fun closeCheck() {
        check?.close()
        check = null
    }

    override fun copy(text: String) {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("잎담 ChatGPT 결과", text))
    }
}
