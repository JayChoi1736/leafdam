import java.util.Properties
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
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        getByName("debug") {
            // The local fake OpenAI server (docs/chatgpt-symptom.md). Blank, as in every installed build, means OpenAI itself.
            buildConfigField("String", "FAKE_OPENAI_URL", quoted(serverSetting("leafdam.fakeOpenAi.url", "LEAFDAM_FAKE_OPENAI_URL")))
        }
        getByName("release") {
            isMinifyEnabled = false
            buildConfigField("String", "FAKE_OPENAI_URL", quoted(""))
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

dependencies {
    implementation(project(":shared"))
    implementation(libs.androidx.activity.compose)
    // Reminder receivers run the database sync in a coroutine (WateringReminders).
    implementation(libs.kotlinx.coroutines.core)
    // Google sign-in through Credential Manager (GoogleCredentials). Shown only with a web client ID.
    implementation(libs.androidx.credentials)
    implementation(libs.androidx.credentials.play.services.auth)
    implementation(libs.googleid)
    // Custom Tab for the ChatGPT sign-in page. Already in the app through supabase-kt.
    implementation(libs.androidx.browser)
    implementation(libs.androidx.fragment) // see libs.versions.toml: keeps lint's ActivityResult check satisfied

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.compose.ui.test.junit4)
    // Fake account server for the account switch tests (AccountSwitchTest).
    androidTestImplementation(libs.ktor.client.mock)
    // The real HTTP engine with a hook that drops an answer (SyncLocalSupabaseTest, SYNC-03a).
    androidTestImplementation(libs.ktor.client.okhttp)
    androidTestImplementation(project(":fakeOpenAi"))
}
