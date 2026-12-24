import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidMultiplatformLibrary)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}

kotlin {
    // Room's generated LeafdamDatabaseConstructor is an expect/actual object.
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    android {
        namespace = "app.leafdam.shared"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()
        compilerOptions {
            jvmTarget = JvmTarget.JVM_11
        }
        // Runs commonTest on the JVM host: ./gradlew :shared:testAndroidHostTest
        withHostTestBuilder {}
        // Compose resources cannot configure the device-test assets task without this.
        androidResources { enable = true }
        // Room needs an Android Context and the device SQLite, so DB tests run on an
        // emulator downloaded by Gradle: ./gradlew :shared:api34AndroidDeviceTest
        withDeviceTestBuilder {}.configure {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            managedDevices {
                localDevices {
                    create("api34") {
                        device = "Pixel 6"
                        apiLevel = 34
                        systemImageSource = "aosp"
                    }
                }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.compose.material3)
            implementation(libs.compose.components.resources)
            // api: LeafdamDatabase is a public RoomDatabase that androidApp opens and closes.
            api(libs.room.runtime)
            implementation(libs.sqlite.bundled)
            implementation(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.datetime)
            // Remote account and server (docs/auth-client.md). api: androidApp builds Accounts and tests reach
            // the server through the same client.
            api(libs.supabase.auth)
            api(libs.supabase.postgrest)
            api(libs.supabase.storage)
        }
        androidMain.dependencies {
            // Photo Picker launcher (ActivityResultContracts.PickVisualMedia) for growth photos.
            implementation(libs.androidx.activity.compose)
            // HTTP engine for supabase-kt.
            implementation(libs.ktor.client.okhttp)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            // Virtual time for todayUpdates (WD-7) tests.
            implementation(libs.kotlinx.coroutines.test)
            // Fake Supabase server for Accounts tests.
            implementation(libs.ktor.client.mock)
        }
        // Sign-in and requests over real HTTP against the fake OpenAI server (docs/chatgpt-symptom.md).
        getByName("androidHostTest").dependencies {
            implementation(project(":fakeOpenAi"))
        }
        getByName("androidDeviceTest").dependencies {
            implementation(kotlin("test"))
            implementation(libs.androidx.test.runner)
        }
    }
}

compose.resources {
    packageOfResClass = "app.leafdam.resources"
}

room {
    // Exported schemas are committed; future migration tests compare against them.
    schemaDirectory("$projectDir/schemas")
}

dependencies {
    add("kspAndroid", libs.room.compiler)
}
