package app.leafdam.data

import app.leafdam.auth.Accounts
import app.leafdam.auth.AuthOutcome
import app.leafdam.auth.MemorySecrets
import app.leafdam.auth.ServerConfig
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

private const val USER = "11111111-1111-1111-1111-111111111111"
private const val PLANT = "aaaaaaaa-0000-4000-8000-000000000001"
private const val EVENT = "bbbbbbbb-0000-4000-8000-000000000002"
private const val REQUEST = "cccccccc-0000-4000-8000-000000000003"

/** The change queue's rules that need no database: retry waits, the rows it sends, answers it reads, labels. */
class ChangeQueueRulesTest {
    @Test
    fun failedSendsWaitTenSecondsDoublingUpToThirtyMinutes() {
        assertEquals(
            listOf(10_000L, 20_000L, 40_000L, 80_000L, 160_000L, 320_000L, 640_000L, 1_280_000L, 1_800_000L, 1_800_000L),
            (1..10).map(::syncRetryDelayMillis),
        )
        assertEquals(1_800_000L, syncRetryDelayMillis(64), "no overflow after many failures")
        assertEquals(1_800_000L, syncRetryDelayMillis(Int.MAX_VALUE))
        assertFailsWith<IllegalArgumentException> { syncRetryDelayMillis(0) }
    }

    @Test
    fun datesAndTimesUseTheServerFormats() {
        assertEquals("2027-01-12", serverDate(20830))
        assertEquals("1970-01-01", serverDate(0))
        assertEquals("2027-01-11T23:00:00Z", serverTime(1799708400000))
        assertEquals("2027-01-11T23:00:00.123Z", serverTime(1799708400123))
    }

    @Test
    fun plantAndScheduleRowsCarryEveryColumnTheServerKeeps() {
        assertEquals(
            """{"id":"$PLANT","user_id":"$USER","name":"몬스테라","location":null}""",
            SyncRows.plant(PLANT, USER, PlantEntity(7, "몬스테라", null, USER)).toString(),
        )
        assertEquals(
            """{"id":"$PLANT","user_id":"$USER","plant_id":"$PLANT","interval_days":7,"next_due_on":"2027-01-12"}""",
            SyncRows.schedule(PLANT, USER, PLANT, WateringScheduleEntity(7, 7, 20830)).toString(),
        )
    }

    @Test
    fun aCareEventNamesItsCreatingRequestOnlyWhenItIsNew() {
        val event = WateringEventEntity(
            "w-1", 7, 1799708400000, "completed", 20830, "Asia/Seoul",
            closedDueEpochDay = 20830, dueAfterEpochDay = 20837, canceledAtEpochMillis = null, correctedAtEpochMillis = 1799708500000,
        )
        val created = SyncRows.careEvent(EVENT, USER, PLANT, event, createdBy = REQUEST)
        assertEquals(
            """{"id":"$EVENT","user_id":"$USER","plant_id":"$PLANT","request_id":"$REQUEST","kind":"completed",""" +
                """"occurred_at":"2027-01-11T23:00:00Z","recorded_on":"2027-01-12","recorded_zone_id":"Asia/Seoul",""" +
                """"closed_due_on":"2027-01-12","due_after_on":"2027-01-19","canceled_at":null,"corrected_at":"2027-01-11T23:01:40Z"}""",
            created.toString(),
        )
        val changed = SyncRows.careEvent(EVENT, USER, PLANT, event, createdBy = null)
        assertFalse("request_id" in changed, "a change keeps the request that created the event")
        assertEquals(created - "request_id", changed)

        // Recorded before V5 and V7: the dates the device never knew stay null, together.
        val legacy = SyncRows.careEvent(EVENT, USER, PLANT, WateringEventEntity("w-0", 7, 0, "completed", null, null), createdBy = REQUEST)
        listOf("recorded_on", "recorded_zone_id", "closed_due_on", "due_after_on").forEach { assertEquals(JsonNull, legacy[it], it) }
    }

    @Test
    fun aGrowthRecordGoesWithoutItsPhoto() {
        assertEquals(
            """{"id":"$EVENT","user_id":"$USER","plant_id":"$PLANT","record_date":"2027-01-12","memo":"새 잎",""" +
                """"client_created_at":"2027-01-11T23:00:00Z","client_updated_at":null}""",
            SyncRows.growthRecord(EVENT, USER, PLANT, GrowthRecordEntity("g-1", 7, 20830, "새 잎", 1799708400000, null)).toString(),
        )
    }

    @Test
    fun answersAreReadAsAppliedOrConflict() {
        val applied = assertIs<WriteOutcome.Answered>(writeOutcomeOf("""{"status":"applied","server_version":2,"row":{"id":"$PLANT"}}"""))
        assertTrue(applied.applied)
        assertEquals(2L, applied.serverVersion)
        val conflict = assertIs<WriteOutcome.Answered>(writeOutcomeOf("""{"status":"conflict","server_version":3,"row":{"id":"$PLANT"}}"""))
        assertFalse(conflict.applied)
        assertEquals(3L, conflict.serverVersion)
        val gone = assertIs<WriteOutcome.Answered>(writeOutcomeOf("""{"status":"conflict","server_version":null,"row":null}"""))
        assertNull(gone.serverVersion)
        assertFailsWith<IllegalStateException> { writeOutcomeOf("""{"status":"maybe"}""") }
        assertFailsWith<IllegalStateException> { writeOutcomeOf("""{"status":"applied","server_version":null}""") }
    }

    @Test
    fun aRowShowsItsFurthestFromSentStateAndAPlantShowsEverythingUnderIt() {
        val statuses = SyncStatuses(
            listOf(
                SyncStateRow(7, "plants", "7", "waiting"),
                SyncStateRow(7, "care_events", "w-1", "failed"),
                SyncStateRow(7, "care_events", "w-1", "waiting"),
                SyncStateRow(7, "watering_schedules", "7", "waiting"),
                SyncStateRow(8, "growth_records", "g-1", "conflict"),
                SyncStateRow(8, "growth_records", "g-1", "waiting"),
                SyncStateRow(9, "plants", "9", "waiting"),
            ),
        )
        assertEquals(SyncState.WAITING, statuses.plant(7))
        assertEquals(SyncState.FAILED, statuses.event("w-1"))
        assertEquals(SyncState.WAITING, statuses.schedule(7))
        assertEquals(SyncState.CONFLICT, statuses.growthRecord("g-1"))
        assertEquals(SyncState.FAILED, statuses.anyOfPlant(7))
        assertEquals(SyncState.CONFLICT, statuses.anyOfPlant(8))
        assertEquals(SyncState.WAITING, statuses.anyOfPlant(9))
        assertNull(statuses.plant(8), "plant 8 itself is on the server")
        assertNull(statuses.event("w-2"))
        assertNull(SyncStatuses.None.anyOfPlant(7))
    }
}

/** rpc/sync_write over HTTP, against a fake server: what goes out and how each kind of answer is read. */
class SupabaseSyncServerTest {
    private class Seen(val path: String, val body: String, val authorization: String?)

    private val seen = mutableListOf<Seen>()
    private var answer: suspend io.ktor.client.engine.mock.MockRequestHandleScope.() -> io.ktor.client.request.HttpResponseData =
        { json("""{"status":"applied","server_version":1,"row":{}}""") }

    private fun io.ktor.client.engine.mock.MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

    private fun jwt(userId: String): String {
        val header = Base64.UrlSafe.encode("""{"alg":"HS256","typ":"JWT"}""".encodeToByteArray()).trimEnd('=')
        val payload = Base64.UrlSafe.encode("""{"sub":"$userId","role":"authenticated"}""".encodeToByteArray()).trimEnd('=')
        return "$header.$payload.c2ln"
    }

    private val engine = MockEngine { request ->
        val body = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
        seen += Seen(request.url.encodedPath, body, request.headers[HttpHeaders.Authorization])
        if (request.url.encodedPath.endsWith("/token")) {
            json(
                """{"access_token":"${jwt(USER)}","token_type":"bearer","expires_in":3600,"refresh_token":"refresh",""" +
                    """"user":{"id":"$USER","aud":"authenticated","role":"authenticated","email":"a@example.com"}}""",
            )
        } else {
            answer()
        }
    }

    private fun realTime(block: suspend () -> Unit) = runTest { withContext(Dispatchers.Default) { withTimeout(20_000) { block() } } }

    private val request = buildJsonObject {
        put("table_name", "plants")
        put("op", "upsert")
        put("base_version", null as Long?)
        put("row_data", buildJsonObject { put("id", PLANT); put("user_id", USER); put("name", "몬스테라") })
    }

    @Test
    fun sendsTheRequestUnderItsIdWithTheSessionAndReadsEachKindOfAnswer() = realTime {
        val accounts = Accounts(ServerConfig("http://127.0.0.1:54321", "test-anon-key", ""), MemorySecrets(), engine, lifecycleCallbacks = false)
        accounts.awaitReady()
        val server = SupabaseSyncServer(accounts.supabase)
        assertNull(server.sessionUserId(), "signed out: no account would send")
        assertEquals(AuthOutcome.SignedIn, accounts.signIn("a@example.com", "secret1"))
        assertEquals(USER, server.sessionUserId())

        val applied = assertIs<WriteOutcome.Answered>(server.write(REQUEST, request))
        assertTrue(applied.applied)
        val sent = seen.last()
        assertEquals("/rest/v1/rpc/sync_write", sent.path)
        assertEquals("Bearer ${jwt(USER)}", sent.authorization)
        val body = Json.parseToJsonElement(sent.body).jsonObject
        assertEquals(JsonObject(mapOf("request_id" to JsonPrimitive(REQUEST)) + request), body)

        answer = { json("""{"status":"conflict","server_version":4,"row":{"id":"$PLANT"}}""") }
        assertEquals(4L, assertIs<WriteOutcome.Answered>(server.write(REQUEST, request)).serverVersion)

        answer = { json("""{"code":"22023","message":"request_id was already used for a different write"}""", HttpStatusCode.BadRequest) }
        assertEquals(WriteOutcome.Refused(400), server.write(REQUEST, request))
        answer = { json("""{"message":"boom"}""", HttpStatusCode.ServiceUnavailable) }
        assertEquals(WriteOutcome.Refused(503), server.write(REQUEST, request))
        answer = { throw IOException("offline") }
        assertEquals(WriteOutcome.Unreachable, server.write(REQUEST, request))
        answer = { json("not json") }
        assertEquals(WriteOutcome.Unreachable, server.write(REQUEST, request), "an unreadable answer is retried like no answer")
        accounts.close()
    }

    @Test
    fun readsTheSessionsOwnRowsAndGivesNullWithoutAnAnswerItCanRead() = realTime {
        val accounts = Accounts(ServerConfig("http://127.0.0.1:54321", "test-anon-key", ""), MemorySecrets(), engine, lifecycleCallbacks = false)
        accounts.awaitReady()
        val server = SupabaseSyncServer(accounts.supabase)
        assertEquals(AuthOutcome.SignedIn, accounts.signIn("a@example.com", "secret1"))

        val tables = """{"plants":[{"id":"$PLANT"}],"watering_schedules":[],"care_events":[],"growth_records":[],"growth_photos":[]}"""
        answer = { json(tables) }
        assertEquals<JsonObject?>(Json.parseToJsonElement(tables).jsonObject, server.readOwnRows())
        val sent = seen.last()
        assertEquals("/rest/v1/rpc/read_own_rows", sent.path)
        assertEquals("Bearer ${jwt(USER)}", sent.authorization)
        assertEquals("{}", sent.body, "no arguments: the server picks the rows by the session")

        answer = { json("""{"message":"permission denied"}""", HttpStatusCode.Forbidden) }
        assertNull(server.readOwnRows())
        answer = { throw IOException("offline") }
        assertNull(server.readOwnRows())
        answer = { json("not json") }
        assertNull(server.readOwnRows())
        accounts.close()
    }
}
