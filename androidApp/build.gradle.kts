import com.android.build.api.artifact.SingleArtifact
import com.android.tools.build.bundletool.model.AppBundle
import java.io.IOException
import java.io.OutputStream
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.Certificate
import java.util.Properties
import java.util.jar.JarFile
import java.util.zip.ZipFile
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeCompiler)
}

/**
 * Account server settings (docs/auth-client.md), local values only: a Gradle property, else an
 * environment variable, else the untracked local.properties. Blank turns account features off.
 */
val localProperties = Properties().apply {
    providers.fileContents(rootProject.layout.projectDirectory.file("local.properties")).asText.orNull?.let { load(it.reader()) }
}

fun serverSetting(property: String, environment: String): String =
    providers.gradleProperty(property).orNull ?: providers.environmentVariable(environment).orNull
        ?: localProperties.getProperty(property) ?: ""

fun quoted(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

/** A setting that is off unless it says `true`; a typo fails the build instead of passing for off. */
fun serverSwitch(property: String, environment: String): Boolean {
    val value = serverSetting(property, environment)
    return when {
        value == "true" -> true
        value.isBlank() || value == "false" -> false
        else -> throw GradleException("$property ($environment) must be true or false.")
    }
}

/**
 * The environment variables with the Play upload key (docs/release.md). Not Gradle properties: the
 * checkout's gradle.properties is tracked, so a password there could be committed.
 */
enum class UploadKey {
    LEAFDAM_UPLOAD_STORE_FILE,
    LEAFDAM_UPLOAD_STORE_PASSWORD,
    LEAFDAM_UPLOAD_KEY_ALIAS,
    LEAFDAM_UPLOAD_KEY_PASSWORD,
}

val uploadKeySettings: Map<UploadKey, String> =
    UploadKey.entries.associateWith { providers.environmentVariable(it.name).getOrElse("") }.filterValues { it.isNotBlank() }

android {
    namespace = "app.leafdam"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        // Provisional application ID; confirm before the first Play upload.
        applicationId = "app.leafdam"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = 1
        versionName = "0.0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "SUPABASE_URL", quoted(serverSetting("leafdam.supabase.url", "LEAFDAM_SUPABASE_URL")))
        buildConfigField("String", "SUPABASE_ANON_KEY", quoted(serverSetting("leafdam.supabase.anonKey", "LEAFDAM_SUPABASE_ANON_KEY")))
        buildConfigField(
            "String",
            "GOOGLE_WEB_CLIENT_ID",
            quoted(serverSetting("leafdam.google.webClientId", "LEAFDAM_GOOGLE_WEB_CLIENT_ID")),
        )
        buildConfigField("boolean", "EMAIL_SIGN_UP", serverSwitch("leafdam.emailSignUp", "LEAFDAM_EMAIL_SIGN_UP").toString())
        // Stays empty until asking for a withdrawal by mail is approved (docs/withdrawal.md).
        buildConfigField("String", "WITHDRAWAL_PAGE_URL", quoted(serverSetting("leafdam.withdrawalPageUrl", "LEAFDAM_WITHDRAWAL_PAGE_URL")))
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        // Without the whole key the release APK stays unsigned and checkUploadKey stops the Play bundle.
        if (uploadKeySettings.size == UploadKey.entries.size) {
            create("upload") {
                // Not file(): it parses URIs, and its error for a malformed one shows the value.
                storeFile = File(uploadKeySettings.getValue(UploadKey.LEAFDAM_UPLOAD_STORE_FILE))
                storePassword = uploadKeySettings.getValue(UploadKey.LEAFDAM_UPLOAD_STORE_PASSWORD)
                keyAlias = uploadKeySettings.getValue(UploadKey.LEAFDAM_UPLOAD_KEY_ALIAS)
                keyPassword = uploadKeySettings.getValue(UploadKey.LEAFDAM_UPLOAD_KEY_PASSWORD)
            }
        }
    }

    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.findByName("upload")
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    testOptions {
        managedDevices {
            localDevices {
                // Emulator downloaded and run by Gradle: ./gradlew :androidApp:api34DebugAndroidTest
                create("api34") {
                    device = "Pixel 6"
                    apiLevel = 34
                    systemImageSource = "aosp"
                }
            }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
    }
}

abstract class UploadKeyTask : DefaultTask() {
    @get:Internal
    abstract val settings: MapProperty<UploadKey, String>

    /** Opens the upload key and returns its certificate. Failures name a setting, never its value. */
    protected fun uploadCertificate(): Certificate {
        val given = settings.get()
        val missing = UploadKey.entries - given.keys
        if (missing.isNotEmpty()) fail("${missing.joinToString()} not set.")
        val storeFile = File(given.getValue(UploadKey.LEAFDAM_UPLOAD_STORE_FILE))
        if (!storeFile.isAbsolute || !storeFile.isFile) fail("LEAFDAM_UPLOAD_STORE_FILE is not the absolute path of a file.")
        val store = try {
            // The default type, as the Android Gradle Plugin opens it. It reads PKCS12 and JKS.
            KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                storeFile.inputStream().use { load(it, given.getValue(UploadKey.LEAFDAM_UPLOAD_STORE_PASSWORD).toCharArray()) }
            }
        } catch (_: IOException) {
            fail("LEAFDAM_UPLOAD_STORE_FILE is not a keystore that LEAFDAM_UPLOAD_STORE_PASSWORD opens.")
        }
        val alias = given.getValue(UploadKey.LEAFDAM_UPLOAD_KEY_ALIAS)
        if (!store.entryInstanceOf(alias, KeyStore.PrivateKeyEntry::class.java)) {
            fail("LEAFDAM_UPLOAD_KEY_ALIAS names no private key in the keystore.")
        }
        try {
            store.getKey(alias, given.getValue(UploadKey.LEAFDAM_UPLOAD_KEY_PASSWORD).toCharArray())
        } catch (_: GeneralSecurityException) {
            fail("LEAFDAM_UPLOAD_KEY_PASSWORD does not open the key.")
        }
        return store.getCertificate(alias)
    }

    protected fun fail(reason: String): Nothing = throw GradleException("Play bundle: $reason See docs/release.md.")
}

abstract class CheckUploadKey : UploadKeyTask() {
    @TaskAction
    fun check() {
        uploadCertificate()
    }
}

abstract class VerifyReleaseBundle : UploadKeyTask() {
    @get:InputFile
    abstract val bundle: RegularFileProperty

    @get:Input
    abstract val applicationId: Property<String>

    @get:Input
    abstract val versionCode: Property<Int>

    @get:Input
    abstract val versionName: Property<String>

    @TaskAction
    fun verify() {
        val file = bundle.get().asFile
        val certificate = uploadCertificate()
        JarFile(file, true).use { jar ->
            val signatureFile = Regex("META-INF/(MANIFEST\\.MF|[^/]+\\.(SF|RSA|DSA|EC))")
            for (entry in jar.entries()) {
                if (entry.isDirectory || signatureFile.matches(entry.name)) continue
                // Reading to the end checks the digest. Only then does the entry know its signers.
                jar.getInputStream(entry).use { it.transferTo(OutputStream.nullOutputStream()) }
                val signer = entry.codeSigners?.singleOrNull()?.signerCertPath?.certificates?.first()
                if (signer != certificate) fail("${entry.name} in ${file.name} is not signed with the upload key.")
            }
        }
        val manifest = ZipFile(file).use { AppBundle.buildFromZip(it).baseModule.androidManifest }
        val built = "${manifest.packageName} ${manifest.versionName.orElse(null)} (${manifest.versionCode.orElse(null)})"
        val expected = "${applicationId.get()} ${versionName.get()} (${versionCode.get()})"
        if (built != expected) fail("${file.name} is $built, but the release build is $expected.")
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString(":") { "%02X".format(it) }
        logger.lifecycle("Verified $file\n  $built\n  Upload certificate SHA-256: $fingerprint")
    }
}

val checkUploadKey = tasks.register<CheckUploadKey>("checkUploadKey") {
    description = "Checks that the Play upload key is given and opens."
    settings = uploadKeySettings
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        tasks.register<VerifyReleaseBundle>("verifyReleaseBundle") {
            group = "verification"
            description = "Builds the Play bundle and checks its signature, package and version."
            settings = uploadKeySettings
            bundle = variant.artifacts.get(SingleArtifact.BUNDLE)
            applicationId = variant.applicationId
            versionCode = variant.outputs.single().versionCode
            versionName = variant.outputs.single().versionName
        }
    }
}

// By name, so that an Android Gradle Plugin without these tasks fails the build instead of dropping the check.
afterEvaluate {
    tasks.named("signReleaseBundle") { dependsOn(checkUploadKey) }
    if (android.signingConfigs.findByName("upload") != null) tasks.named("validateSigningRelease") { dependsOn(checkUploadKey) }
    tasks.named("preReleaseBuild") { mustRunAfter(checkUploadKey) }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.androidx.activity.compose)
    // Reminder receivers run the database sync in a coroutine (WateringReminders).
    implementation(libs.kotlinx.coroutines.core)
    // Google sign-in through Credential Manager (GoogleCredentials). Shown only with a web client ID.
    implementation(libs.androidx.credentials)
    implementation(libs.androidx.credentials.play.services.auth)
    implementation(libs.googleid)
    implementation(libs.androidx.fragment) // see libs.versions.toml: keeps lint's ActivityResult check satisfied

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.compose.ui.test.junit4)
    // Fake account server for the account switch tests (AccountSwitchTest).
    androidTestImplementation(libs.ktor.client.mock)
    // The real HTTP engine with a hook that drops an answer (SyncLocalSupabaseTest, SYNC-03a).
    androidTestImplementation(libs.ktor.client.okhttp)
}
