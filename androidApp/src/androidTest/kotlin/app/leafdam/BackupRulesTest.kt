package app.leafdam

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.SECRET_STORE_DIR
import app.leafdam.chatgpt.CHATGPT_STORE_DIR
import app.leafdam.data.LEAFDAM_DATABASE_FILE
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.xmlpull.v1.XmlPullParser

/**
 * OS backup and device transfer carry no app data (AB-11, docs/account-data-boundary.md): the Room DB,
 * photo files, session and token stores and reminder state stay on the device, and a new device restores
 * from the server. The rules are read from the installed APK and applied to the app's real paths the way
 * Android's full backup does.
 */
class BackupRulesTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val protected: Context = context.createDeviceProtectedStorageContext()

    /** Backup rule domains and the directory each names (android.app.backup.FullBackup.BackupScheme). */
    private val domains: Map<String, File> = mapOf(
        "root" to context.dataDir,
        "file" to context.filesDir,
        "database" to context.getDatabasePath("x").parentFile!!,
        "sharedpref" to File(context.dataDir, "shared_prefs"),
        "external" to requireNotNull(context.getExternalFilesDir(null)) { "no external files dir" },
        "device_root" to protected.dataDir,
        "device_file" to protected.filesDir,
        "device_database" to protected.getDatabasePath("x").parentFile!!,
        "device_sharedpref" to File(protected.dataDir, "shared_prefs"),
    ).mapValues { it.value.canonicalFile }

    /** Never backed up, whatever the rules say. */
    private val alwaysSkipped = listOf(context, protected)
        .flatMap { listOf(it.cacheDir, it.codeCacheDir, it.noBackupFilesDir) }
        .map { it.canonicalFile }

    /** Files that must not leave the device, including stores the app does not have yet. */
    private val appFiles: Map<String, File> = mapOf(
        "Room DB" to context.getDatabasePath(LEAFDAM_DATABASE_FILE),
        "Room DB WAL" to context.getDatabasePath("$LEAFDAM_DATABASE_FILE-wal"),
        "Room DB shared memory" to context.getDatabasePath("$LEAFDAM_DATABASE_FILE-shm"),
        "Room DB journal" to context.getDatabasePath("$LEAFDAM_DATABASE_FILE-journal"),
        "kept growth photo" to File(context.filesDir, "growth-photos/photo-1"),
        "session store" to File(context.filesDir, "$SECRET_STORE_DIR/session.bin"),
        "re-auth marker" to File(context.filesDir, "$SECRET_STORE_DIR/reauth.bin"),
        "ChatGPT tokens" to File(context.filesDir, "$CHATGPT_STORE_DIR/guest/session.bin"),
        "session DataStore" to File(context.filesDir, "datastore/session.preferences_pb"),
        "token SharedPreferences" to File(context.dataDir, "shared_prefs/session.xml"),
        "reminder state" to File(context.dataDir, "shared_prefs/${WateringReminders.PREFS_NAME}.xml"),
        "new private dir" to File(context.dataDir, "app_future/data"),
        "new database" to context.getDatabasePath("future.db"),
        "external file" to File(domains.getValue("external"), "export.zip"),
        "device-protected file" to File(protected.filesDir, "data"),
        "device-protected database" to protected.getDatabasePath("future.db"),
        "device-protected preferences" to File(protected.dataDir, "shared_prefs/future.xml"),
        "device-protected private dir" to File(protected.dataDir, "app_future/data"),
    )

    private data class Rule(val exclude: Boolean, val path: File)

    @Test
    fun manifestPointsAtTheBackupRules() {
        assertFalse("allowBackup", context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP != 0)
        assertEquals("android:dataExtractionRules", R.xml.data_extraction_rules, manifestResource("dataExtractionRules"))
        assertEquals("android:fullBackupContent", R.xml.backup_rules, manifestResource("fullBackupContent"))
    }

    @Test
    fun deviceTransferCarriesNoAppData() = assertNothingBackedUp(R.xml.data_extraction_rules, "device-transfer")

    @Test
    fun cloudBackupCarriesNoAppData() = assertNothingBackedUp(R.xml.data_extraction_rules, "cloud-backup")

    @Test
    fun androidElevenAndLowerBackupCarriesNoAppData() = assertNothingBackedUp(R.xml.backup_rules, "full-backup-content")

    /** Without rules every one of these files would be backed up, so the checks above can fail. */
    @Test
    fun withoutRulesEveryAppFileIsBackedUp() {
        assertEquals(emptySet<String>(), appFiles.filterValues { !isBackedUp(it, emptyList()) }.keys)
    }

    private fun assertNothingBackedUp(xml: Int, section: String) {
        val rules = sections(xml)[section] ?: throw AssertionError("no <$section>: without it everything is backed up")
        assertEquals("<$section> backs up", emptySet<String>(), appFiles.filterValues { isBackedUp(it, rules) }.keys)
    }

    /**
     * Android walks each domain on its own, from the domain directory or, when there are includes, from
     * each include. It skips a file or directory only when that exact path is excluded, so an exclude
     * above where the walk starts (root "." for files/) does not cover it.
     */
    private fun isBackedUp(file: File, rules: List<Rule>): Boolean {
        val target = file.canonicalFile
        if (alwaysSkipped.any { target.isAtOrUnder(it) }) return false
        val domain = domains.values.filter { target.isAtOrUnder(it) }.maxByOrNull { it.path.length } ?: return false
        val includes = rules.filterNot { it.exclude }.map { it.path }
        val starts = if (includes.isEmpty()) listOf(domain) else includes.filter { it.isAtOrUnder(domain) && target.isAtOrUnder(it) }
        val excludes = rules.filter { it.exclude }.map { it.path }
        return starts.any { start -> excludes.none { it.isAtOrUnder(start) && target.isAtOrUnder(it) } }
    }

    private fun File.isAtOrUnder(dir: File) = path == dir.path || path.startsWith(dir.path + "/")

    /** Rules by section name. Like Android, a rule with an unknown domain or a ".." or "//" path is ignored. */
    private fun sections(xml: Int): Map<String, List<Rule>> {
        val sections = mutableMapOf<String, MutableList<Rule>>()
        var section: MutableList<Rule>? = null
        context.resources.getXml(xml).use { parser ->
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.START_TAG) continue
                when (val tag = parser.name) {
                    "full-backup-content", "cloud-backup", "device-transfer" -> section = sections.getOrPut(tag) { mutableListOf() }
                    "include", "exclude" -> {
                        val dir = domains[parser.getAttributeValue(null, "domain")] ?: continue
                        val path = parser.getAttributeValue(null, "path") ?: continue
                        if (".." in path || "//" in path) continue
                        checkNotNull(section) { "<$tag> outside a section" }.add(Rule(tag == "exclude", File(dir, path).canonicalFile))
                    }
                }
            }
        }
        return sections
    }

    /** Resource id an `android:` attribute of `<application>` in the installed APK's manifest points to. */
    private fun manifestResource(attribute: String): Int {
        context.assets.openXmlResourceParser("AndroidManifest.xml").use { parser ->
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.START_TAG) continue
                if (parser.name == "manifest") assertEquals(context.packageName, parser.getAttributeValue(null, "package"))
                if (parser.name == "application") return parser.getAttributeResourceValue(ANDROID_NS, attribute, 0)
            }
        }
        throw AssertionError("no <application> in the APK manifest")
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }
}
