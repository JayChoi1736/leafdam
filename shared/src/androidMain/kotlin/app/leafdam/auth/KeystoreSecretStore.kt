package app.leafdam.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Directory of the session store under the app's files dir. Backup rules keep it on the device (AB-11). */
const val SECRET_STORE_DIR = "auth"

private const val KEYSTORE = "AndroidKeyStore"
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val FORMAT_VERSION: Byte = 1
private const val TAG_BITS = 128
private val NAME = Regex("[a-z]{1,32}")

/**
 * [SecretStore] on Android. Each value is encrypted with an AES-256-GCM key that lives in the Android
 * Keystore and never leaves it; the file holds only version, IV and ciphertext, and the value's name
 * is bound as associated data so files cannot be swapped. A file that no longer decrypts (key gone,
 * file damaged) is deleted and read as absent, which means signed out. The files go to [directory] under the
 * app's files dir.
 */
class KeystoreSecretStore(
    context: Context,
    private val keyAlias: String = "leafdam.auth.session",
    directory: String = SECRET_STORE_DIR,
) : SecretStore {
    private val dir = File(context.applicationContext.filesDir, directory)
    private val lock = Mutex()

    override suspend fun read(name: String): String? = io {
        val file = file(name)
        if (!file.isFile) return@io null
        try {
            decrypt(name, file.readBytes())
        } catch (e: GeneralSecurityException) {
            file.delete()
            null
        } catch (e: IllegalArgumentException) {
            file.delete()
            null
        } catch (e: java.nio.BufferUnderflowException) {
            file.delete()
            null
        } catch (e: NegativeArraySizeException) {
            file.delete()
            null
        }
    }

    override suspend fun write(name: String, value: String) = io {
        val file = file(name)
        dir.mkdirs()
        val part = File(dir, "${file.name}.part")
        part.writeBytes(encrypt(name, value))
        if (!part.renameTo(file)) {
            part.delete()
            throw IOException("could not store $name")
        }
    }

    override suspend fun delete(name: String) {
        io { file(name).delete() }
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { lock.withLock { block() } }

    private fun file(name: String): File {
        require(NAME.matches(name)) { "bad secret name" }
        return File(dir, "$name.bin")
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private fun encrypt(name: String, value: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key()) // the Keystore picks a fresh random IV
        cipher.updateAAD(name.toByteArray())
        val sealed = cipher.doFinal(value.toByteArray())
        val iv = cipher.iv
        return ByteBuffer.allocate(2 + iv.size + sealed.size).put(FORMAT_VERSION).put(iv.size.toByte()).put(iv).put(sealed).array()
    }

    private fun decrypt(name: String, stored: ByteArray): String {
        val buffer = ByteBuffer.wrap(stored)
        if (buffer.get() != FORMAT_VERSION) throw GeneralSecurityException("unknown format")
        val iv = ByteArray(buffer.get().toInt()).also { buffer.get(it) }
        val sealed = ByteArray(buffer.remaining()).also { buffer.get(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(name.toByteArray())
        return String(cipher.doFinal(sealed))
    }
}
