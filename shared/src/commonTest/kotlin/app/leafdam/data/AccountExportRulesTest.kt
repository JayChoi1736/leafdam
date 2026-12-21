package app.leafdam.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json

/** The fixed parts of the export format (docs/export-format.md): manifest, photo entry names, file name. */
class AccountExportRulesTest {
    @Test
    fun theManifestListsFormatVersionAccountTimeAndFiles() {
        val manifest = exportManifest(
            accountHash = "a".repeat(64),
            createdAtEpochMillis = 1799708400000L, // 2027-01-11T23:00:00Z
            files = listOf(
                ExportFile("data.json", "b".repeat(64), 1234),
                ExportFile("photos/p-1.jpg", "c".repeat(64), 5678),
            ),
        )
        val expected = Json.parseToJsonElement(
            """
            {
              "format": "leafdam-export",
              "format_version": 1,
              "account_hash": "${"a".repeat(64)}",
              "created_at": "2027-01-11T23:00:00Z",
              "files": [
                {"path": "data.json", "sha256": "${"b".repeat(64)}", "byte_size": 1234},
                {"path": "photos/p-1.jpg", "sha256": "${"c".repeat(64)}", "byte_size": 5678}
              ]
            }
            """,
        )
        assertEquals(expected, manifest)
        assertEquals(expected.toString(), manifest.toString(), "keys in the documented order")
    }

    @Test
    fun aPhotoEntryIsNamedByItsIdWithTheExtensionOfItsType() {
        val expected = mapOf(
            "image/jpeg" to "photos/p-1.jpg",
            "image/png" to "photos/p-1.png",
            "image/webp" to "photos/p-1.webp",
            "image/heic" to "photos/p-1.heic",
            "image/heif" to "photos/p-1.heif",
            "image/gif" to "photos/p-1.gif",
            "image/bmp" to "photos/p-1",
            "application/octet-stream" to "photos/p-1",
            null to "photos/p-1",
        )
        assertEquals(expected, expected.keys.associateWith { exportPhotoPath("p-1", it) })
    }

    @Test
    fun theSuggestedFileNameCarriesTheDate() {
        assertEquals("leafdam-export-2027-01-12.zip", exportFileName(LocalDate(2027, 1, 12)))
    }
}
