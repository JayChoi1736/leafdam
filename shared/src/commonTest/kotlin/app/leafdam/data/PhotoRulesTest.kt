package app.leafdam.data

import app.leafdam.auth.Accounts
import app.leafdam.auth.AuthOutcome
import app.leafdam.auth.MemorySecrets
import app.leafdam.auth.ServerConfig
import app.leafdam.ui.photoReplaceable
import app.leafdam.ui.photoRetryable
import app.leafdam.ui.photoSyncLabel
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val OWNER = "11111111-1111-1111-1111-111111111111"
private const val PHOTO = "dddddddd-0000-4000-8000-000000000004"
private const val RECORD = "eeeeeeee-0000-4000-8000-000000000005"

/** Photo rules that need no database: the metadata row the app sends and how a photo's state reads on screen. */
class PhotoRulesTest {
    @Test
    fun aPhotosMetadataSaysUploadedAndPointsAtItsOneObject() {
        val uploadedHere = SyncRowEntity("growth_photos", "p-1", PHOTO, null)
        val row = SyncRows.photo(
            PHOTO, OWNER, RECORD, GrowthPhotoEntity("p-1", "g-1", "content://media/picker/0/7", "image/jpeg", 2048, 1799708400000),
            uploadedHere.photoPath(OWNER),
        )
        assertEquals(
            """{"id":"$PHOTO","user_id":"$OWNER","record_id":"$RECORD","mime_type":"image/jpeg","byte_size":2048,""" +
                """"client_added_at":"2027-01-11T23:00:00Z","upload_state":"uploaded","object_path":"$OWNER/$PHOTO"}""",
            row.toString(),
            "no picker URI, and the object path is <user_id>/<photo id>",
        )
        assertEquals("$OWNER/$PHOTO", photoObjectPath(OWNER, PHOTO))
    }

    @Test
    fun aPhotoTheServerListedKeepsThePathItsMetadataNames() {
        // A photo recorded before the photo storage migration may have its object at <user_id>/<photo id>.jpg.
        val listed = SyncRowEntity("growth_photos", "p-1", PHOTO, 1, objectPath = "$OWNER/$PHOTO.jpg")
        assertEquals("$OWNER/$PHOTO.jpg", listed.photoPath(OWNER))
        assertEquals("$OWNER/$PHOTO", listed.copy(objectPath = null).photoPath(OWNER), "none listed: where this device uploads")
    }

    @Test
    fun aPhotosStateIsShownApartFromItsRecordsAndSaysWhatToDo() {
        val statuses = SyncStatuses(
            listOf(
                SyncStateRow(7, "growth_records", "g-1", "waiting"),
                SyncStateRow(7, "growth_photos", "p-1", "failed"),
                SyncStateRow(8, "growth_photos", "p-2", "rejected", "too_large"),
                SyncStateRow(9, "growth_photos", "p-3", "waiting"),
            ),
            photosOnServer = setOf("p-1", "p-4"),
        )
        assertEquals(PhotoSyncStatus(SyncState.FAILED), statuses.photo("p-1"))
        assertEquals(PhotoSyncStatus(SyncState.REJECTED, PhotoRefusal.TOO_LARGE), statuses.photo("p-2"))
        assertEquals(SyncState.WAITING, statuses.growthRecord("g-1"))
        assertEquals(SyncState.WAITING, statuses.anyOfPlant(7), "a failed photo does not mark its plant (P-1)")
        assertNull(statuses.anyOfPlant(8), "nor a refused one")
        assertNull(statuses.growthRecord("p-1"))
        assertFalse(statuses.photoOnServer("p-1"), "something of it still waits")
        assertTrue(statuses.photoOnServer("p-4"))
        assertFalse(statuses.photoOnServer("p-5"))

        assertEquals("사진은 이 기기에 저장했어요. 아직 보내지 않았어요.", photoSyncLabel(PhotoSyncStatus(SyncState.WAITING)))
        assertEquals("사진을 보내지 못했어요. 연결되면 자동으로 다시 보내요.", photoSyncLabel(PhotoSyncStatus(SyncState.FAILED)))
        assertEquals(
            "사진이 너무 커서 보낼 수 없어요. 20MB 이하인 사진을 골라 주세요.",
            photoSyncLabel(PhotoSyncStatus(SyncState.REJECTED, PhotoRefusal.TOO_LARGE)),
        )
        assertEquals("보낼 수 없는 사진이에요. 다른 사진을 골라 주세요.", photoSyncLabel(PhotoSyncStatus(SyncState.REJECTED, PhotoRefusal.NOT_AN_IMAGE)))
        assertEquals(
            "이 기기에 사진이 없어 보내지 못했어요.",
            photoSyncLabel(PhotoSyncStatus(SyncState.REJECTED, PhotoRefusal.FILE_MISSING)),
        )
        SyncState.entries.forEach { assertTrue("사진" in photoSyncLabel(PhotoSyncStatus(it)), it.name) }
        assertEquals(
            listOf(SyncState.FAILED, SyncState.REJECTED),
            SyncState.entries.filter { photoRetryable(PhotoSyncStatus(it)) },
            "the user can ask again after a failure or a refusal",
        )
        PhotoRefusal.entries.forEach {
            val refused = PhotoSyncStatus(SyncState.REJECTED, it)
            assertTrue(photoReplaceable(refused) && !photoRetryable(refused), "$it: only another photo helps")
        }
        assertFalse(SyncState.entries.any { photoReplaceable(PhotoSyncStatus(it)) }, "the same photo may still go through")
        PhotoRefusal.entries.forEach { assertEquals(it, PhotoRefusal.of(it.stored)) }
        assertNull(PhotoRefusal.of(null))
    }
}

/** The photo bucket over HTTP against a fake Storage API: what goes out, and how each answer is read. */
class PhotoStorageClientTest {
    private class Seen(val method: HttpMethod, val path: String, val query: String, val headers: Map<String, String?>, val body: ByteArray)

    private val seen = mutableListOf<Seen>()
    private var answer: suspend MockRequestHandleScope.(Seen) -> HttpResponseData = { json("{}") }

    private fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

    /** Storage's way to refuse: HTTP 400 with the real status in the body. */
    private fun MockRequestHandleScope.storageError(code: Int, error: String) =
        json("""{"statusCode":"$code","error":"$error","message":"$error"}""", HttpStatusCode.BadRequest)

    private fun jwt(userId: String): String {
        val header = Base64.UrlSafe.encode("""{"alg":"HS256","typ":"JWT"}""".encodeToByteArray()).trimEnd('=')
        val payload = Base64.UrlSafe.encode("""{"sub":"$userId","role":"authenticated"}""".encodeToByteArray()).trimEnd('=')
        return "$header.$payload.c2ln"
    }

    private val engine = MockEngine { request ->
        val body = when (val content = request.body) {
            is OutgoingContent.ByteArrayContent -> content.bytes()
            else -> ByteArray(0)
        }
        val headers = mapOf(
            HttpHeaders.Authorization to request.headers[HttpHeaders.Authorization],
            HttpHeaders.CacheControl to request.headers[HttpHeaders.CacheControl],
            "x-upsert" to request.headers["x-upsert"],
            HttpHeaders.ContentType to (request.body.contentType?.withoutParameters()?.toString() ?: request.headers[HttpHeaders.ContentType]),
        )
        val call = Seen(request.method, request.url.encodedPath, request.url.encodedQuery, headers, body)
        if (request.url.encodedPath.endsWith("/token")) {
            json(
                """{"access_token":"${jwt(OWNER)}","token_type":"bearer","expires_in":3600,"refresh_token":"refresh",""" +
                    """"user":{"id":"$OWNER","aud":"authenticated","role":"authenticated","email":"a@example.com"}}""",
            )
        } else {
            seen += call
            answer(call)
        }
    }

    private fun realTime(block: suspend () -> Unit) = runTest { withContext(Dispatchers.Default) { withTimeout(20_000) { block() } } }

    private suspend fun signedIn(): Pair<Accounts, SupabaseSyncServer> {
        val accounts = Accounts(ServerConfig("http://127.0.0.1:54321", "test-anon-key", ""), MemorySecrets(), engine, lifecycleCallbacks = false)
        accounts.awaitReady()
        assertEquals(AuthOutcome.SignedIn, accounts.signIn("a@example.com", "secret1"))
        return accounts to SupabaseSyncServer(accounts.supabase)
    }

    private val path = "$OWNER/$PHOTO"
    private val bytes = ByteArray(300) { it.toByte() }

    @Test
    fun anUploadNeverOverwritesKeepsAShortCacheAndReadsEachAnswer() = realTime {
        val (accounts, server) = signedIn()
        answer = { json("""{"Key":"growth-photos/$path","Id":"x"}""") }
        assertEquals(PhotoUpload.Stored, server.uploadPhoto(path, bytes, "image/jpeg"))
        val sent = seen.single()
        assertEquals(HttpMethod.Post, sent.method)
        assertEquals("/storage/v1/object/growth-photos/$path", sent.path)
        assertEquals("Bearer ${jwt(OWNER)}", sent.headers[HttpHeaders.Authorization], "the session, not the anon key")
        assertEquals("false", sent.headers["x-upsert"])
        assertEquals("max-age=60", sent.headers[HttpHeaders.CacheControl])
        assertEquals("image/jpeg", sent.headers[HttpHeaders.ContentType])
        assertContentEquals(bytes, sent.body)

        answer = { storageError(409, "Duplicate") }
        assertEquals(PhotoUpload.Stored, server.uploadPhoto(path, bytes, "image/jpeg"), "already there: the same photo from an earlier try")
        answer = { storageError(413, "Payload too large") }
        assertEquals(PhotoUpload.Refused(PhotoRefusal.TOO_LARGE), server.uploadPhoto(path, bytes, "image/jpeg"))
        answer = { storageError(415, "invalid_mime_type") }
        assertEquals(PhotoUpload.Refused(PhotoRefusal.NOT_AN_IMAGE), server.uploadPhoto(path, bytes, "image/jpeg"))
        answer = { storageError(403, "Unauthorized") }
        assertEquals(PhotoUpload.Failed, server.uploadPhoto(path, bytes, "image/jpeg"), "a session problem may pass")
        answer = { json("""{"message":"boom"}""", HttpStatusCode.ServiceUnavailable) }
        assertEquals(PhotoUpload.Failed, server.uploadPhoto(path, bytes, "image/jpeg"))
        answer = { json("not json", HttpStatusCode.BadRequest) }
        assertEquals(PhotoUpload.Failed, server.uploadPhoto(path, bytes, "image/jpeg"))
        answer = { throw IOException("offline") }
        assertEquals(PhotoUpload.Failed, server.uploadPhoto(path, bytes, "image/jpeg"))
        answer = { json("{}") }
        server.uploadPhoto(path, bytes, null)
        assertEquals("application/octet-stream", seen.last().headers[HttpHeaders.ContentType], "no type: the bucket decides")

        accounts.signOut()
        val before = seen.size
        assertEquals(PhotoUpload.Failed, server.uploadPhoto(path, bytes, "image/jpeg"))
        assertEquals(before, seen.size, "signed out: nothing is sent")
        accounts.close()
    }

    @Test
    fun aDownloadAsksForAFiveMinuteLinkAndFetchesItWithoutTheSession() = realTime {
        val (accounts, server) = signedIn()
        answer = { call ->
            if (call.method == HttpMethod.Post) {
                json("""{"signedURL":"/object/sign/growth-photos/$path?token=t0ken"}""")
            } else {
                respond(bytes, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/jpeg"))
            }
        }
        assertContentEquals(bytes, server.downloadPhoto(path))
        val (sign, fetch) = seen
        assertEquals(HttpMethod.Post, sign.method)
        assertEquals("/storage/v1/object/sign/growth-photos/$path", sign.path)
        assertEquals("Bearer ${jwt(OWNER)}", sign.headers[HttpHeaders.Authorization])
        assertEquals("300", Json.parseToJsonElement(sign.body.decodeToString()).jsonObject.getValue("expiresIn").jsonPrimitive.content)
        assertEquals(HttpMethod.Get, fetch.method)
        assertEquals("/storage/v1/object/sign/growth-photos/$path", fetch.path)
        assertEquals("token=t0ken", fetch.query)
        assertNull(fetch.headers[HttpHeaders.Authorization], "the link is the permission: no session goes with it")
        assertEquals("http://127.0.0.1:54321/storage/v1/object/sign/growth-photos/$path?token=t0ken", server.photoLink(path))

        answer = { storageError(404, "not_found") }
        assertNull(server.downloadPhoto(path), "not the session's, or not there: nothing to sign")
        answer = { call -> if (call.method == HttpMethod.Post) json("""{"signedURL":"/object/sign/x?token=t"}""") else storageError(400, "InvalidJWT") }
        assertNull(server.downloadPhoto(path), "an expired link serves nothing")
        answer = { throw IOException("offline") }
        assertNull(server.downloadPhoto(path))
        accounts.close()
    }

    @Test
    fun aDeleteCountsAMissingObjectAsGoneButNotAnUnansweredOne() = realTime {
        val (accounts, server) = signedIn()
        answer = { json("""{"message":"Successfully deleted"}""") }
        assertTrue(server.deletePhoto(path))
        assertEquals(HttpMethod.Delete, seen.single().method)
        assertEquals("/storage/v1/object/growth-photos/$path", seen.single().path)
        assertEquals("Bearer ${jwt(OWNER)}", seen.single().headers[HttpHeaders.Authorization])

        // A missing key is refused like another account's; the bucket then has nothing to sign there.
        answer = { call -> if (call.method == HttpMethod.Delete) storageError(403, "permission denied") else storageError(404, "not_found") }
        assertTrue(server.deletePhoto(path))
        answer = { call ->
            if (call.method == HttpMethod.Delete) storageError(403, "permission denied") else json("""{"signedURL":"/object/sign/x?token=t"}""")
        }
        assertFalse(server.deletePhoto(path), "still there: not gone")
        answer = { throw IOException("offline") }
        assertFalse(server.deletePhoto(path))
        accounts.close()
    }
}
