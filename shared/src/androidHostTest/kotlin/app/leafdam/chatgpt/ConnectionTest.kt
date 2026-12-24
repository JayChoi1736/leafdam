package app.leafdam.chatgpt

import app.leafdam.auth.SecretStore
import app.leafdam.fake.FakeOpenAi
import app.leafdam.fake.Mode
import app.leafdam.fake.ODD_ANSWERS
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Sign-in, saved tokens and requests over real HTTP on 127.0.0.1, against [FakeOpenAi] (docs/chatgpt-symptom.md). */
class ConnectionTest {
    private class MemoryStore : SecretStore {
        val values = ConcurrentHashMap<String, String>()

        override suspend fun read(name: String) = values[name]

        override suspend fun write(name: String, value: String) {
            values[name] = value
        }

        override suspend fun delete(name: String) {
            values.remove(name)
        }
    }

    private val fake = FakeOpenAi()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store = MemoryStore()
    private val device = MemoryStore()

    @AfterTest
    fun close() {
        scope.cancel()
        fake.close()
    }

    /** The browser: follows the redirects to the app's listener and returns what the page says. */
    private fun browse(address: String): Pair<Int, String> {
        val connection = URI(address).toURL().openConnection() as HttpURLConnection
        val status = connection.responseCode
        return status to (if (status < 400) connection.inputStream else connection.errorStream)?.reader()?.readText().orEmpty()
    }

    private fun signIn(
        store: SecretStore = this.store,
        endpoints: Endpoints = Endpoints.fake(fake.url),
        signInMillis: Long = 20_000,
        open: (String) -> Unit = { address -> scope.launch(Dispatchers.IO) { browse(address) } },
    ) = SignIn(store, device, HTTP, endpoints, scope, "app.leafdam://chatgpt", openPage = { open(it) }, signInMillis = signInMillis)

    private suspend fun SignIn.settled(): Connection =
        withTimeout(30_000) { connection.first { it != Connection.Loading && it != Connection.SigningIn } }

    private suspend fun SignIn.run(askAgain: Boolean = false, otherAccount: Boolean = false): Connection {
        settled()
        start(askAgain, otherAccount)
        return settled()
    }

    private fun photo(size: Int = 1) = Photo(byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + ByteArray(size), 1, 1, 20_830)

    private fun question(photos: Int = 1, facts: List<Fact> = emptyList()) =
        Question(Model("fake-plant-1", "Fake Plant 1", null), ASKED, List(photos) { photo(it + 1) }, facts, 20_830)

    private suspend fun connected(): Pair<SignIn, Assistant> {
        val signIn = signIn()
        assertIs<Connection.Connected>(signIn.run())
        return signIn to Assistant(HTTP, Endpoints.fake(fake.url), signIn)
    }

    private fun problem(work: suspend () -> Unit): Failure = assertFailsWith<Failure> { runBlocking { work() } }

    @Test
    fun aFirstSignInSendsTheDocumentedParametersAndStoresTheIssuedClient() = runBlocking<Unit> {
        val signIn = signIn()

        assertEquals(Connection.Connected(FakeOpenAi.EMAIL, firstTime = true), signIn.run())

        val asked = fake.to("/api/accounts/authorize").single().query
        assertEquals("dynamic_agent_client", asked["client_id"])
        assertEquals("Leafdam", asked["agent_name_hint"])
        assertEquals("openid profile email offline_access resource.invoke chatgpt.tokens.use.direct", asked["scope"])
        assertEquals("https://api.openai.com/v1", asked["resource"])
        assertEquals("S256", asked["code_challenge_method"])
        assertTrue(Regex("http://127\\.0\\.0\\.1:\\d+/auth/callback").matches(asked.getValue("redirect_uri")))
        assertTrue(signIn.steps.value.all { it.error == null }, signIn.steps.value.toString())

        // The next sign-in uses the issued client ID, the same host, and new one-time values.
        signIn.disconnect()
        assertEquals(Connection.Connected(FakeOpenAi.EMAIL, firstTime = false), signIn.run())
        val again = fake.to("/api/accounts/authorize").last().query
        assertTrue(again.getValue("client_id").startsWith("oaiapp_"))
        assertNull(again["agent_name_hint"])
        assertEquals(asked["ext_agent_host_id"], again["ext_agent_host_id"])
        for (name in listOf("state", "nonce", "code_challenge")) assertNotEquals(asked[name], again[name])
    }

    @Test
    fun aConnectionIsThereAfterARestartWithoutAnyRequest() = runBlocking<Unit> {
        connected()
        val before = fake.requests.size
        assertEquals(Connection.Connected(FakeOpenAi.EMAIL, firstTime = false), signIn().settled())
        assertEquals(before, fake.requests.size)
    }

    @Test
    fun withoutAConnectionNothingIsRequested() = runBlocking<Unit> {
        val signIn = signIn()
        assertEquals(Connection.NotConnected(registered = false), signIn.settled())
        val failure = problem { Assistant(HTTP, Endpoints.fake(fake.url), signIn).ask(question()) }
        assertEquals(Problem.REVOKED, failure.problem)
        assertEquals(0, fake.requests.size)
    }

    @Test
    fun decliningKeepsNoTokenAndAsksForConsentNextTime() = runBlocking<Unit> {
        fake.mode = Mode.DECLINE
        val signIn = signIn()
        val declined = assertIs<Connection.PlanDeclined>(signIn.run())
        assertEquals(Problem.PLAN_DECLINED, declined.problem?.problem)
        assertEquals(0, fake.to("/api/accounts/oauth/token").size)
        assertNull(store.values["session"])

        fake.mode = Mode.NORMAL
        assertIs<Connection.Connected>(signIn.run(askAgain = true))
        assertEquals("consent", fake.to("/api/accounts/authorize").last().query["prompt"])
    }

    @Test
    fun aSignInWithoutThePlanScopeIsItsOwnState() = runBlocking<Unit> {
        fake.mode = Mode.NO_PLAN_SCOPE
        val signIn = signIn()
        assertEquals(Connection.PlanDeclined(FakeOpenAi.EMAIL), signIn.run())
        assertEquals(Problem.NO_PLAN_PERMISSION, problem { signIn.accessToken() }.problem)
        assertEquals(Connection.PlanDeclined(FakeOpenAi.EMAIL), signIn().settled())
    }

    @Test
    fun resultsThatDoNotMatchTheRequestAreThrownAway() {
        val expected = mapOf(
            Mode.WRONG_STATE to "state",
            Mode.WRONG_NONCE to "id_token_nonce",
            Mode.BAD_SIGNATURE to "id_token_signature",
            Mode.WRONG_AUDIENCE to "id_token_audience",
            Mode.WRONG_ISSUER to "id_token_issuer",
            Mode.EXPIRED_ID_TOKEN to "id_token_expiry",
        )
        for ((mode, code) in expected) runBlocking {
            store.values.clear()
            fake.mode = mode
            val signIn = signIn()
            val result = assertIs<Connection.NotConnected>(signIn.run(), "$mode")
            assertEquals(Problem.SIGN_IN_UNSAFE to code, result.problem?.let { it.problem to it.code }, "$mode")
            assertNull(store.values["session"], "$mode")
            assertEquals(code, signIn.steps.value.last().error, "$mode")
        }
        assertEquals(0, runBlocking { fake.requests.count { it.path == "/api/accounts/oauth/token" && it.form["client_id"] == "dynamic_agent_client" } })
    }

    @Test
    fun anotherChatGptAccountNeedsItsOwnStepAndReplacesTheFirstOnlyWhenItWorks() = runBlocking<Unit> {
        val (signIn, _) = connected()
        signIn.disconnect()
        fake.mode = Mode.OTHER_ACCOUNT
        assertEquals(Problem.OTHER_ACCOUNT, assertIs<Connection.NotConnected>(signIn.run()).problem?.problem)

        fake.mode = Mode.NORMAL
        assertIs<Connection.Connected>(signIn.run())
        val first = signIn.accessToken()
        fake.mode = Mode.DECLINE
        val kept = assertIs<Connection.Connected>(signIn.run(otherAccount = true))
        assertEquals(Problem.PLAN_DECLINED, kept.problem?.problem)
        assertEquals(first, signIn.accessToken())

        fake.mode = Mode.OTHER_ACCOUNT
        assertIs<Connection.Connected>(signIn.run(otherAccount = true))
        assertNotEquals(first, signIn.accessToken())
        withTimeout(10_000) { while (fake.to("/api/accounts/oauth/revoke").size < 2) delay(20) } // the first account's session ends too
    }

    @Test
    fun theListenerTakesOneCallbackOnTheExactPathOnly() = runBlocking<Unit> {
        val answers = mutableListOf<Int>()
        val signIn = signIn(open = { address ->
            scope.launch(Dispatchers.IO) {
                val listener = URI(fakeRedirect(address))
                answers += browse("http://127.0.0.1:${listener.port}/favicon.ico").first
                answers += browse("http://127.0.0.1:${listener.port}/auth/callback/x?code=1&state=2").first
                val (status, page) = browse(address)
                answers += status
                assertTrue("app.leafdam://chatgpt" in page)
                assertFalse("code_" in page)
                val second = runCatching { browse("http://127.0.0.1:${listener.port}/auth/callback?code=1&state=2") }
                assertTrue(second.isFailure || second.getOrThrow().first == 410)
            }
        })
        assertIs<Connection.Connected>(signIn.run())
        assertEquals(listOf(404, 404, 200), answers)
    }

    private fun fakeRedirect(address: String) =
        java.net.URLDecoder.decode(Regex("redirect_uri=([^&]+)").find(address)!!.groupValues[1], "UTF-8")

    @Test
    fun aSignInThatNobodyFinishesTimesOutAndClosesTheListener() = runBlocking<Unit> {
        var address = ""
        val signIn = signIn(signInMillis = 300, open = { address = it })
        assertEquals(Problem.SIGN_IN_TIMEOUT, assertIs<Connection.NotConnected>(signIn.run()).problem?.problem)
        assertFailsWith<java.io.IOException> { browse(fakeRedirect(address)) }
    }

    @Test
    fun anAppThatDiedDuringASignInSaysSoOnceAndCanStartAgain() = runBlocking<Unit> {
        val first = signIn(open = {})
        first.settled()
        first.start(askAgain = false, otherAccount = false)
        withTimeout(10_000) { while (first.steps.value.none { it.step == Step.BROWSER }) delay(20) }

        val second = signIn() // the store as a new process finds it
        assertEquals(Problem.SIGN_IN_LOST, assertIs<Connection.NotConnected>(second.settled()).problem?.problem)
        assertNull(signIn().settled().let { (it as Connection.NotConnected).problem })
        assertIs<Connection.Connected>(second.run())
        first.cancel()
    }

    @Test
    fun aRefreshReplacesBothTokensAndRunsOnceForManyRequests() = runBlocking<Unit> {
        fake.accessSeconds = 60 // under the two minutes before which the app refreshes
        val (signIn, assistant) = connected()
        val before = store.values.getValue("session")
        fake.accessSeconds = 3600
        List(5) { async(Dispatchers.Default) { assistant.models() } }.awaitAll()

        val refreshes = fake.to("/api/accounts/oauth/token").filter { it.form["grant_type"] == "refresh_token" }
        assertEquals(1, refreshes.size)
        assertNull(refreshes.single().form["scope"])
        assertTrue(refreshes.single().form.getValue("client_id").startsWith("oaiapp_"))
        val after = store.values.getValue("session")
        for (name in listOf("access_token", "refresh_token")) assertNotEquals(parseObject(before)!!.text(name), parseObject(after)!!.text(name))
        assertTrue(refreshes.single().form.getValue("refresh_token") !in after)
        assertEquals(1, signIn.steps.value.count { it.step == Step.REFRESH && it.error == null })
    }

    @Test
    fun aRevokedConnectionIsForgottenAndCanBeMadeAgain() = runBlocking<Unit> {
        val (signIn, assistant) = connected()
        fake.mode = Mode.REVOKED
        assertEquals(Problem.REVOKED, problem { assistant.ask(question()) }.problem)
        assertEquals(Problem.REVOKED, assertIs<Connection.NotConnected>(signIn.connection.value).problem?.problem)
        assertNull(store.values["session"])
        fake.mode = Mode.NORMAL
        assertIs<Connection.Connected>(signIn.run())
        assertEquals("fake-plant-1", assistant.models().first().slug)
    }

    @Test
    fun aFreshTokenThatIsRefusedEndsTheConnectionOrAsksForThePlanAgain() = runBlocking<Unit> {
        val (signIn, assistant) = connected()
        fake.mode = Mode.REFUSE_TOKENS
        assertEquals(Problem.REVOKED, problem { assistant.ask(question()) }.problem)
        assertEquals(Problem.REVOKED, assertIs<Connection.NotConnected>(signIn.connection.value).problem?.problem)
        assertNull(store.values["session"])

        fake.mode = Mode.NORMAL
        assertIs<Connection.Connected>(signIn.run())
        fake.mode = Mode.PLAN_WITHDRAWN
        assertEquals(Problem.NO_PLAN_PERMISSION, problem { assistant.ask(question()) }.problem)
        assertEquals(FakeOpenAi.EMAIL, assertIs<Connection.PlanDeclined>(signIn.connection.value).email)
        fake.mode = Mode.NORMAL
        assertIs<Connection.Connected>(signIn.run(askAgain = true))
    }

    @Test
    fun aConnectionThatWorksIsNotReplacedByOneWithoutThePlan() = runBlocking<Unit> {
        val (signIn, assistant) = connected()
        val before = store.values.toMap()
        fake.mode = Mode.NO_PLAN_SCOPE
        val kept = assertIs<Connection.Connected>(signIn.run(otherAccount = true))
        assertEquals(Problem.PLAN_DECLINED, kept.problem?.problem)
        for (name in listOf("session", "registration")) assertEquals(before[name], store.values[name])
        fake.mode = Mode.NORMAL
        assertEquals(2, assistant.models().size)
    }

    @Test
    fun aSlowDisconnectDoesNotEndTheNextSignIn() = runBlocking<Unit> {
        val (signIn, _) = connected()
        fake.mode = Mode.SLOW_REVOKE
        val disconnecting = scope.launch { signIn.disconnect() }
        withTimeout(10_000) { signIn.connection.first { it is Connection.NotConnected } }
        assertNull(store.values["session"])
        assertIs<Connection.Connected>(signIn.run())
        disconnecting.join()
        assertIs<Connection.Connected>(signIn.connection.value)
        assertTrue(store.values.containsKey("session"))
    }

    @Test
    fun aStorageThatFailsIsAFailureWithWords() = runBlocking<Unit> {
        val broken = object : SecretStore {
            override suspend fun read(name: String): String? = throw java.security.ProviderException("broken")
            override suspend fun write(name: String, value: String) = throw java.io.IOException("full")
            override suspend fun delete(name: String) = Unit
        }
        val signIn = signIn(broken)
        assertEquals(Problem.NOT_STORED, assertIs<Connection.NotConnected>(signIn.settled()).problem?.problem)
        assertEquals(Problem.NOT_STORED, assertIs<Connection.NotConnected>(signIn.run()).problem?.problem)
        signIn.forget()
    }

    @Test
    fun aQuestionWhoseAnswerNeverCameMayHaveCountedAndIsNotCalledOffline() = runBlocking<Unit> {
        val (_, assistant) = connected()
        fake.mode = Mode.NO_ANSWER
        assertEquals(Problem.INTERRUPTED, problem { assistant.ask(question()) }.problem)
        assertEquals(1, fake.questions.size)
    }

    @Test
    fun noNetworkKeepsTheConnection() = runBlocking<Unit> {
        fake.accessSeconds = 60
        val (signIn, assistant) = connected()
        fake.close()
        assertEquals(Problem.NO_NETWORK, problem { assistant.ask(question()) }.problem)
        assertIs<Connection.Connected>(signIn.connection.value)
        assertTrue(store.values.containsKey("session"))
    }

    @Test
    fun disconnectingDeletesTheTokensEvenWithoutAnAnswer() = runBlocking<Unit> {
        val (signIn, _) = connected()
        signIn.disconnect()
        assertNull(store.values["session"])
        assertEquals(Disconnected.CONFIRMED, assertIs<Connection.NotConnected>(signIn.connection.value).disconnected)
        assertEquals("refresh_token", fake.to("/api/accounts/oauth/revoke").single().form["token_type_hint"])

        assertIs<Connection.Connected>(signIn.run())
        fake.close()
        signIn.disconnect()
        assertNull(store.values["session"])
        assertEquals(Disconnected.NOT_CONFIRMED, assertIs<Connection.NotConnected>(signIn.connection.value).disconnected)
    }

    @Test
    fun forgettingAnOwnerLeavesNothingOfTheConnection() = runBlocking<Unit> {
        val (signIn, _) = connected()
        signIn.forget()
        assertEquals(emptyMap(), store.values.toMap())
        assertEquals(1, fake.to("/api/accounts/oauth/revoke").size)
        assertEquals(Connection.NotConnected(registered = false), signIn.connection.value)
        // Again, and for an owner that never connected: nothing to tell OpenAI.
        signIn.forget()
        signIn(MemoryStore()).forget()
        assertEquals(1, fake.to("/api/accounts/oauth/revoke").size)
    }

    @Test
    fun questionsWithOneAndFivePhotosGoOutAsShown() = runBlocking<Unit> {
        val (_, assistant) = connected()
        val facts = listOf(Fact(Part.NAME, listOf("몬스테라")), Fact(Part.WATERING, listOf("2027-01-10 물 줌", "2027-01-05 물 줌")))
        for ((photos, sentFacts) in listOf(1 to emptyList(), 5 to facts)) {
            val question = question(photos, sentFacts)
            val reply = assistant.ask(question)
            assertTrue(reply.text.startsWith("사진 ${photos}장을 봤어요."), reply.text)
            assertEquals(Usage(1234, 321, 1555), reply.usage)

            val sent = fake.questions.last()
            assertEquals("false", sent.json["store"].toString())
            assertEquals("true", sent.json["stream"].toString())
            assertEquals(question.photos.map { it.jpeg.toList() }, sent.images.map { it.toList() })
            assertEquals("Leafdam/test", sent.headers["user-agent"])
            assertEquals(ASKED, sent.texts.first())
            val told = parseObject(sent.texts.last())!!
            assertEquals(setOf("today", "photos") + sentFacts.map { it.part.key }, told.keys)
        }
        assertEquals(2, fake.questions.size)
    }

    @Test
    fun everyRefusalHasItsOwnWordsAndNoPartialAnswer() = runBlocking<Unit> {
        val (signIn, assistant) = connected()
        val expected = mapOf(
            Mode.USAGE_LIMIT to Problem.USAGE_LIMIT,
            Mode.USAGE_LIMIT_MID_STREAM to Problem.USAGE_LIMIT,
            Mode.FAILED_MID_STREAM to Problem.BUSY,
            Mode.CUT_STREAM to Problem.INTERRUPTED,
            Mode.INCOMPLETE to Problem.INTERRUPTED,
            Mode.NOT_ELIGIBLE to Problem.PLAN_NOT_ELIGIBLE,
            Mode.NO_IMAGES to Problem.NO_IMAGE_INPUT,
            Mode.DETAIL_ONLY to Problem.BLOCKED,
        )
        for ((mode, problem) in expected) {
            fake.mode = mode
            val before = fake.questions.size
            val failure = problem { assistant.ask(question()) }
            assertEquals(problem, failure.problem, "$mode ${failure.code}")
            assertEquals(before + 1, fake.questions.size, "$mode is sent once")
            assertIs<Connection.Connected>(signIn.connection.value, "$mode keeps the connection")
        }
        fake.mode = Mode.DETAIL_ONLY
        assertEquals("Region not supported for (이메일 가림)", problem { assistant.ask(question()) }.detail)
    }

    @Test
    fun anAnswerIsReceivedCopiedAndSavedExactlyAsItWasWritten() = runBlocking<Unit> {
        val (_, assistant) = connected()
        val question = question()
        for (words in ODD_ANSWERS) {
            fake.words = words
            val reply = assistant.ask(question)
            assertEquals(words, reply.text)
            val copied = report(Device("1", "p", "s"), emptyList(), Run(question, 1.0, Run.Result.Answered(reply)))
            for (text in listOf(copied, memoOf(question, reply.text))) assertTrue(text.endsWith("\n답:\n$words"), text)
        }
        fake.words = "그 질문에는 답할 수 없어요."
        fake.mode = Mode.REFUSAL
        assertEquals("그 질문에는 답할 수 없어요.", assistant.ask(question).text)
    }

    @Test
    fun aCompletedAnswerWithoutWordsIsAnError() = runBlocking<Unit> {
        val (_, assistant) = connected()
        for (words in listOf("", " ", "\n\n")) {
            fake.words = words
            assertEquals(Problem.EMPTY_ANSWER to "empty_answer", problem { assistant.ask(question()) }.let { it.problem to it.code })
        }
    }

    @Test
    fun aModelWithoutPhotosIsNotAsked() = runBlocking<Unit> {
        val (_, assistant) = connected()
        val blind = Question(Model("text-only", "Text", takesImages = false), "왜요?", listOf(photo()), emptyList(), 20_830)
        assertEquals(Problem.NO_IMAGE_INPUT, problem { assistant.ask(blind) }.problem)
        assertEquals(0, fake.questions.size)
    }

    @Test
    fun stoppingAQuestionEndsTheRequestAtOnceAndIsNoFailure() = runBlocking<Unit> {
        val (_, assistant) = connected()
        fake.mode = Mode.SLOW
        var failure: Throwable? = null
        val asking = scope.launch { try { assistant.ask(question()) } catch (e: Failure) { failure = e } }
        withTimeout(10_000) { while (fake.questions.isEmpty()) delay(20) }
        delay(200)
        withTimeout(3_000) { asking.cancel(); asking.join() }
        assertNull(failure)
    }

    @Test
    fun theReportHoldsNoSecretAndNoAddress() = runBlocking<Unit> {
        val (signIn, assistant) = connected()
        val question = question(facts = listOf(Fact(Part.MEMOS, listOf("2027-01-10 메모"))))
        fun reported(result: Run.Result) = report(Device("0.0.1", "Google Pixel 6", "Android 14"), signIn.steps.value, Run(question, 1.26, result))
        val answered = reported(Run.Result.Answered(assistant.ask(question)))
        fake.mode = Mode.DETAIL_ONLY
        val refused = reported(Run.Result.Failed(problem { assistant.ask(question) }))

        for (text in listOf(answered, refused)) {
            assertTrue("- ID 토큰 확인: 정상" in text)
            assertTrue("- 걸린 시간: 1.2초" in text)
            assertTrue("질문: $ASKED" in text)
            assertTrue(fake.secrets.size >= 7, "${fake.secrets.size}")
            for (secret in fake.secrets + FakeOpenAi.EMAIL + "2027-01-10 메모") assertFalse(secret in text)
        }
        assertTrue("입력 1234, 출력 321, 합계 1555" in answered)
        assertTrue("과습일 수 있지만" in answered)
        assertTrue("http_403" in refused)
    }

    @Test
    fun theModelListIsReadInBothShapesWithoutHiddenOnes() {
        val listed = readModels("""{"models":[{"slug":"a","display_name":"A","visibility":"list","input_modalities":["text"]},{"slug":"b","visibility":"hide"}]}""")
        assertEquals(listOf(Model("a", "A", takesImages = false)), listed)
        assertEquals(listOf(Model("x", "x", takesImages = null)), readModels("""{"data":[{"id":"x"}]}"""))
        assertEquals(emptyList(), readModels("<html>"))
    }

    private companion object {
        val HTTP = openAiClient("Leafdam/test")

        /** The user's own words are copied as they are, an address of his included. */
        const val ASKED = "잎이 왜 노래졌나요? help@example.org에도 물어봤어요."
    }
}
