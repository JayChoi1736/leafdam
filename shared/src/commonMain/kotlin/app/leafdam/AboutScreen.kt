package app.leafdam

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import app.leafdam.design.AppCard
import app.leafdam.design.AppText
import app.leafdam.design.Artwork
import app.leafdam.design.BottomSheet
import app.leafdam.design.Hairline
import app.leafdam.design.HeroCard
import app.leafdam.design.Lead
import app.leafdam.design.MenuRow
import app.leafdam.design.ScreenScaffold
import app.leafdam.design.Spacing
import app.leafdam.design.TextRole
import app.leafdam.design.tagged
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_info
import app.leafdam.resources.leafdam_plant_monstera

/** [version] is the installed app's. */
@Composable
internal fun AboutScreen(version: String, navigator: ScreenNavigator) = ScreenScaffold("앱 정보", navigator::back) {
    HeroCard {
        Artwork(Res.drawable.leafdam_plant_monstera, Modifier.fillMaxWidth().height(160.dp))
        AppText(APP_NAME, role = TextRole.Headline)
        AppText("앱 버전 $version", Modifier.tagged("app-version"))
    }
    RowsCard {
        MenuRow(Res.drawable.leafdam_ic_info, "오픈소스 라이선스", "open-licenses", "글꼴과 라이브러리의 이용 조건") { navigator.open(Screen.Licenses) }
    }
}

/** A licence, what in the app is under it, and its text in composeResources/files. */
private enum class License(val title: String, val covers: String, val file: String) {
    OFL("SIL Open Font License 1.1", "Noto Sans KR", "NotoSansKR-OFL.txt"),
    OFL_GOOGLE("SIL Open Font License 1.1", "Google Sans", "GoogleSans-OFL.txt"),
    APACHE(
        "Apache License 2.0",
        "Kotlin, kotlinx, AndroidX, Jetpack Compose, Compose Multiplatform, Ktor, OkHttp, Okio, Kermit, Multiplatform Settings, " +
            "cryptography-kotlin, kaml, SnakeYAML Engine KMP, UrlEncoder, Guava, JSpecify",
        "apache-2.0.txt",
    ),
    MIT("MIT License", "$APP_NAME, supabase-kt, SLF4J", "mit.txt"),
    SQLITE("Public Domain", "SQLite", "sqlite.txt"),
    ANDROID_SDK("Android Software Development Kit License", "Google Play services, Google ID", "android-sdk.txt"),
}

@Composable
internal fun LicensesScreen(navigator: ScreenNavigator) {
    var reading by rememberSaveable { mutableStateOf<License?>(null) }
    ScreenScaffold("오픈소스 라이선스", navigator::back) {
        Lead("함께 쓰는 오픈소스", "누르면 이용 조건을 볼 수 있어요.")
        License.entries.forEach { license ->
            AppCard(tag = "license-${license.name.lowercase()}", onClick = { reading = license }, clickLabel = "이용 조건 보기") {
                AppText(license.title, role = TextRole.Title)
                AppText(license.covers, role = TextRole.Supporting)
            }
        }
    }
    reading?.let { license ->
        val parts by produceState(emptyList<LicensePart>(), license) { value = licensePartsOf(Res.readBytes("files/${license.file}").decodeToString()) }
        BottomSheet(license.title, "license-text", { reading = null }) {
            Column(
                Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large).background(MaterialTheme.colorScheme.surfaceVariant).padding(Spacing.lg),
                Arrangement.spacedBy(Spacing.xs),
            ) {
                AppText("적용 대상", role = TextRole.Supporting)
                AppText(license.covers, Modifier.tagged("license-covers"), TextRole.Strong)
            }
            parts.forEach { part ->
                when (part) {
                    is LicensePart.Heading -> AppText(part.text, Modifier.padding(top = Spacing.sm), TextRole.Title)
                    is LicensePart.Body -> AppText(part.text)
                    LicensePart.Rule -> Hairline()
                }
            }
        }
    }
}

/** A piece of a licence text as it is drawn. Every word of the original is in one of them, in its order. */
internal sealed interface LicensePart {
    data class Heading(val text: String) : LicensePart
    data class Body(val text: String) : LicensePart

    /** A line of dashes. */
    data object Rule : LicensePart
}

private const val WRAPPED_LINE = 55
private const val LONGEST_HEADING = 70
private val DASHES = Regex("-{5,}")
private val NUMBERED_SECTION = Regex("(\\d+\\. [A-Z][^.]+\\.)(?: (.+))?", RegexOption.DOT_MATCHES_ALL)
private val LICENSE_NAME = Regex("[A-Z][A-Za-z ]* License")

/** The parts of a licence text. Its long lines were cut to fit a page of text, so each goes on in the next one. */
internal fun licensePartsOf(text: String): List<LicensePart> = buildList {
    fun addBody(lines: List<String>) {
        val body = lines.withIndex().joinToString("") { (index, line) ->
            line + if (index == lines.lastIndex) "" else if (line.length >= WRAPPED_LINE) " " else "\n"
        }
        val section = NUMBERED_SECTION.matchEntire(body)
        if (section == null) {
            if (body.isNotEmpty()) add(LicensePart.Body(body))
        } else {
            add(LicensePart.Heading(section.groupValues[1]))
            section.groupValues[2].takeIf { it.isNotEmpty() }?.let { add(LicensePart.Body(it)) }
        }
    }

    fun addLines(lines: List<String>, underRule: Boolean) {
        val first = lines.firstOrNull() ?: return
        val isHeading = when {
            first.length > LONGEST_HEADING || first.startsWith("Copyright") -> false
            lines.getOrNull(1)?.startsWith("http") == true -> true
            lines.size == 1 && (underRule || LICENSE_NAME.matches(first) || first.startsWith("APPENDIX")) -> true
            else -> first.none { it.isLowerCase() } && first.count { it in 'A'..'Z' } > 2
        }
        if (isHeading) add(LicensePart.Heading(first))
        addBody(if (isHeading) lines.drop(1) else lines)
    }

    text.split(Regex("\\n\\s*\\n")).forEach { block ->
        val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
        var start = 0
        lines.forEachIndexed { index, line ->
            if (!DASHES.matches(line)) return@forEachIndexed
            addLines(lines.subList(start, index), underRule = start > 0)
            add(LicensePart.Rule)
            start = index + 1
        }
        addLines(lines.drop(start), underRule = false)
    }
}
