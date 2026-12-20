package app.leafdam.auth

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** The session store on a real device Keystore (docs/auth-client.md). */
class KeystoreSecretStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val alias = "leafdam.test.secrets"
    private val dir = File(context.filesDir, SECRET_STORE_DIR)
    private val token = "refresh-token-7f3a9c"

    private fun store() = KeystoreSecretStore(context, alias)

    private fun deleteKey() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)

    @BeforeTest
    @AfterTest
    fun clean() {
        dir.deleteRecursively()
        deleteKey()
    }

    @Test
    fun valuesSurviveANewInstanceAndAreNotStoredInPlainText() = runBlocking {
        store().write("session", """{"refresh_token":"$token"}""")
        assertEquals("""{"refresh_token":"$token"}""", store().read("session"), "a restart reads the same value")
        val onDisk = File(dir, "session.bin").readBytes()
        assertFalse(String(onDisk, Charsets.ISO_8859_1).contains(token), "the file holds ciphertext only")
        assertEquals(listOf("session.bin"), dir.list()!!.toList(), "no temporary file is left behind")
    }

    @Test
    fun deleteRemovesTheValue() = runBlocking {
        store().write("session", "x")
        store().delete("session")
        assertNull(store().read("session"))
        assertFalse(File(dir, "session.bin").exists())
    }

    @Test
    fun aFileMovedUnderAnotherNameDoesNotDecrypt() = runBlocking {
        store().write("reauth", "user-a")
        File(dir, "reauth.bin").renameTo(File(dir, "session.bin"))
        assertNull(store().read("session"))
        assertFalse(File(dir, "session.bin").exists(), "an unreadable value is dropped")
    }

    @Test
    fun aDamagedFileOrALostKeyReadsAsSignedOut() = runBlocking {
        store().write("session", "x")
        val file = File(dir, "session.bin")
        file.writeBytes(file.readBytes().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })
        assertNull(store().read("session"))

        store().write("session", "y")
        deleteKey()
        assertNull(store().read("session"))
        store().write("session", "z")
        assertEquals("z", store().read("session"), "a new key is made after the old one is gone")
    }

    @Test
    fun namesCannotLeaveTheStoreDirectory() = runBlocking {
        val refused = runCatching { store().write("../escape", "x") }
        assertTrue(refused.isFailure)
        assertFalse(File(context.filesDir, "escape.bin").exists())
    }
}
