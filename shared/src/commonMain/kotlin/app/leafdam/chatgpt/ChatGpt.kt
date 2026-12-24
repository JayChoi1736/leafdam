package app.leafdam.chatgpt

import app.leafdam.data.Partition
import kotlinx.coroutines.flow.StateFlow

/** The name ChatGPT shows for this app while connecting and in its settings (agent_name_hint). */
const val AGENT_NAME = "Leafdam"

/** Where the user sees and limits what this app uses of the plan. */
const val USAGE_PAGE = "https://chatgpt.com/settings/usage"

/** The ChatGPT connections of this device, one per owner of records (docs/chatgpt-symptom.md). */
interface ChatGpts {
    /** The connection of [owner] and of nobody else: another account's tokens cannot be reached through it. */
    fun of(owner: Partition): ChatGpt

    /** Account [userId] leaves this device: deletes its tokens, then tells OpenAI. Safe to repeat. */
    suspend fun forget(userId: String)
}

/** One owner's ChatGPT connection and the questions sent over it. */
interface ChatGpt {
    val connection: StateFlow<Connection>

    /** How each sign-in step ended, for the copied report. */
    val steps: StateFlow<List<StepResult>>
    val device: Device

    /** Tells the user that a test server answers instead of ChatGPT; null in every normal build. */
    val testServer: String?

    /**
     * Starts a sign-in unless one is running. [askAgain] shows ChatGPT's permission page again after a decline.
     * [otherAccount] registers a new ChatGPT account; the present one stays until the new one is confirmed.
     */
    fun startSignIn(askAgain: Boolean = false, otherAccount: Boolean = false)
    fun cancelSignIn()
    fun welcomeSeen()

    /** Deletes the tokens on this device, then asks OpenAI to end the session. */
    suspend fun disconnect()

    /** The account's models in the server's order. Throws [Failure]. */
    suspend fun models(): List<Model>

    /** Sends [question] once and returns its complete answer. Throws [Failure]; a partial answer is never returned. */
    suspend fun ask(question: Question): Reply

    /** The small JPEG without metadata made from a picked photo; null when it cannot be read as a picture. */
    suspend fun photoFrom(uri: String, today: Long): Photo?

    /** The same from a kept growth photo's [bytes], dated [day]. */
    suspend fun photoFrom(bytes: ByteArray, day: Long): Photo?

    /** The question being prepared or answered for [plantId]. Kept while the screen is rebuilt, until [closeCheck]. */
    fun check(plantId: Long): SymptomCheck
    fun closeCheck()

    fun copy(text: String)
}

/** For the report only. */
data class Device(val appVersion: String, val phone: String, val system: String)

/** The connection as the screens show it. */
sealed interface Connection {
    /** The store has not been read yet. */
    data object Loading : Connection

    /** [registered]: ChatGPT issued this app a client ID before, so the next sign-in uses that one. */
    data class NotConnected(val registered: Boolean, val problem: Failure? = null, val disconnected: Disconnected? = null) :
        Connection

    data object SigningIn : Connection

    /** The user came back without allowing plan usage. Nothing can be sent. */
    data class PlanDeclined(val email: String?, val problem: Failure? = null) : Connection

    /**
     * [firstTime] is true once, right after the first sign-in: the guidelines ask for a short welcome then.
     * [problem] says why connecting another account failed; this one still works.
     */
    data class Connected(val email: String?, val firstTime: Boolean, val problem: Failure? = null) : Connection
}

/** After "연결 끊기" the tokens on the device are gone either way; this says whether OpenAI confirmed it too. */
enum class Disconnected { CONFIRMED, NOT_CONFIRMED }

/** What the report says about the connection, in the order it happens. */
enum class Step(val label: String) {
    LISTENER("수신 준비"),
    BROWSER("브라우저 열기"),
    CALLBACK("브라우저에서 돌아옴"),
    STATE("요청 일치 확인"),
    REGISTRATION("앱 등록 번호 확인"),
    TOKEN("토큰 받기"),
    ID_TOKEN("ID 토큰 확인"),
    PLAN("요금제 권한 확인"),
    REFRESH("토큰 갱신"),
    MODELS("모델 목록 받기"),
}

/** [error] is null when the step went well, else a plain code. */
data class StepResult(val step: Step, val error: String?)

/** A model of the account. [takesImages] is null when the model list does not say. */
data class Model(val slug: String, val name: String, val takesImages: Boolean?)

data class Usage(val input: Long, val output: Long, val total: Long)

/** [schemaAccepted]: the server took the JSON schema for the answer; false when it refused and the app asked without it. */
data class Reply(val answer: Answer, val usage: Usage?, val schemaAccepted: Boolean)
