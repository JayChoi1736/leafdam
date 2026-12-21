package app.leafdam

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.Accounts
import app.leafdam.auth.AuthOutcome
import app.leafdam.auth.SecretStore
import app.leafdam.auth.ServerConfig
import app.leafdam.data.AccountPartitions
import app.leafdam.data.AndroidGrowthPhotos
import app.leafdam.data.ChangeQueue
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.data.LeafdamDatabase
import app.leafdam.data.PlantRepository
import app.leafdam.data.SupabaseSyncServer
import app.leafdam.data.buildLeafdamDatabase
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * A photo recorded before the photo storage migration, on the upgraded local Supabase
 * (docs/photo-storage.md). `scripts/supabase_photo_upgrade_e2e.py --app` writes the account's
 * photo at `<user_id>/<photo id>.jpg` under the earlier rule, upgrades the stack, and runs this
 * class with the account in the instrumentation arguments (`legacyEmail`, `legacyPassword`,
 * `legacyPath`). An empty device signs in and gets the note and that photo's bytes from the path
 * its metadata names; removing the photo there deletes that object, then marks its metadata
 * deleted, and the note stays. Skipped without the arguments or the build's server settings.
 */
class PhotoUpgradeE2eTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val arguments = InstrumentationRegistry.getArguments()
    private val email = arguments.getString("legacyEmail").orEmpty()
    private val password = arguments.getString("legacyPassword").orEmpty()
    private val legacyPath = arguments.getString("legacyPath").orEmpty()
    private val dbFile = context.getDatabasePath("photo-upgrade-e2e.db")
    private val home = File(context.cacheDir, "e2e-photo-upgrade")

    private class MemorySecrets : SecretStore {
        private val values = ConcurrentHashMap<String, String>()

        override suspend fun read(name: String): String? = values[name]

        override suspend fun write(name: String, value: String) {
            values[name] = value
        }

        override suspend fun delete(name: String) {
            values.remove(name)
        }
    }

    @Before
    fun emptyDevice() {
        assumeTrue("build has no local Supabase settings (scripts/e2e_local.sh)", LocalSupabase.configured)
        assumeTrue("no account from scripts/supabase_photo_upgrade_e2e.py --app", email.isNotEmpty() && legacyPath.isNotEmpty())
        cleanUp()
    }

    @After
    fun cleanUp() {
        context.deleteDatabase(dbFile.absolutePath)
        home.deleteRecursively()
    }

    /** The object at [path] as [token]'s session reads it: the HTTP status and the body. */
    private fun objectBytes(path: String, token: String): Pair<Int, ByteArray> {
        val connection = URL("${LocalSupabase.api}/storage/v1/object/authenticated/growth-photos/$path").openConnection() as HttpURLConnection
        connection.setRequestProperty("apikey", LocalSupabase.anonKey)
        connection.setRequestProperty("Authorization", "Bearer $token")
        val status = connection.responseCode
        val body = (if (status < 400) connection.inputStream else connection.errorStream)?.use { it.readBytes() } ?: ByteArray(0)
        connection.disconnect()
        return status to body
    }

    private fun JSONObject.rows(table: String): List<JSONObject> = getJSONArray(table).let { rows -> (0 until rows.length()).map(rows::getJSONObject) }

    @Test
    fun aPhotoFromBeforeTheUpgradeComesBackOnAnEmptyDeviceAndIsDeletedAtItsPath() = runBlocking {
        val token = LocalSupabase.accessToken(email, password)
        val userId = JSONObject(LocalSupabase.http("GET", "${LocalSupabase.api}/auth/v1/user", bearer = token).second).getString("id")
        val before = LocalSupabase.ownRows(token)
        val old = before.rows("growth_photos").single { it.getString("object_path") == legacyPath && it.isNull("deleted_at") }
        val memo = before.rows("growth_records").single { it.getString("id") == old.getString("record_id") }.getString("memo")
        assertTrue("an old name, not <user_id>/<photo id>", legacyPath.endsWith(".jpg") && legacyPath != "$userId/${old.getString("id")}")
        val (status, onServer) = objectBytes(legacyPath, token)
        assertEquals(200, status)

        val accounts = Accounts(ServerConfig(LocalSupabase.api, LocalSupabase.anonKey), MemorySecrets(), lifecycleCallbacks = false)
        val db: LeafdamDatabase = Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath).buildLeafdamDatabase()
        val photos = AndroidGrowthPhotos(context, filesDir = File(home, "files"), cacheDir = File(home, "cache"))
        val queue = ChangeQueue(db, SupabaseSyncServer(accounts.supabase), photos) { System.currentTimeMillis() }
        try {
            accounts.awaitReady()
            assertEquals(AuthOutcome.SignedIn, accounts.signIn(email, password))
            AccountPartitions(db).signedIn(userId)
            checkNotNull(queue.pull(userId))
            val plant = PlantRepository(db).getAll().single().id
            val note = GrowthRepository(db).recordsFor(plant).single { it.photo?.id == old.getString("id") }
            assertEquals(memo, note.memo)
            assertTrue(queue.fetchPhotos(userId) >= 1)
            assertArrayEquals("the file is the object at the old path, byte for byte", onServer, photos.read(old.getString("id")))

            // Removing the photo on this device deletes the object at that path, then its metadata.
            assertTrue(GrowthRepository(db).save(note.id, plant, note.epochDay, note.memo, null, System.currentTimeMillis()) is GrowthSaveResult.Saved)
            assertEquals(0, queue.send(userId))
        } finally {
            db.close()
            accounts.close()
        }
        assertEquals("the old object is gone", 400, objectBytes(legacyPath, token).first)
        val after = LocalSupabase.ownRows(token)
        assertFalse("its metadata is a tombstone", after.rows("growth_photos").single { it.getString("id") == old.getString("id") }.isNull("deleted_at"))
        assertEquals(memo, after.rows("growth_records").single { it.getString("id") == old.getString("record_id") }.getString("memo"))
    }
}
