plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// ---- Version -----------------------------------------------------------------------------------------------
// Release builds take their version from the git tag: CI passes -PappVersionName=X.Y.Z for a tag vX.Y.Z, and
// X.Y.Z-ci.N for other builds. Local builds are "<latest tag>-dev". The version code is derived from the name, so
// every kind of build upgrades cleanly: release X.Y.Z < its CI builds < a local dev build < release X.Y.(Z+1).
val latestTag: String = providers.exec {
    commandLine("git", "describe", "--tags", "--abbrev=0", "--match", "v*")
    isIgnoreExitValue = true
}.standardOutput.asText.getOrElse("").trim().removePrefix("v")

val appVersionName: String = providers.gradleProperty("appVersionName").orNull
    ?: (latestTag.ifEmpty { "0.2.0" } + "-dev")

fun versionCodeOf(name: String): Int {
    val v = Regex("""^(\d+)\.(\d+)\.(\d+)""").find(name)?.groupValues ?: return 1
    val base = v[1].toInt() * 1_000_000 + v[2].toInt() * 10_000 + v[3].toInt() * 100
    val extra = when {
        name.endsWith("-dev") -> 99
        "-ci." in name -> 1 + (name.substringAfter("-ci.").toIntOrNull() ?: 0).coerceIn(0, 97)
        else -> 0
    }
    return base + extra
}

android {
    namespace = "dev.hyperdesk"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "dev.hyperdesk"
        minSdk = 36
        targetSdk = 36
        versionName = appVersionName
        versionCode = providers.gradleProperty("appVersionCode").orNull?.toInt() ?: versionCodeOf(appVersionName)
        buildConfigField("String", "REPO", "\"3ig/hyperdesk\"")
    }

    // The release key lives outside the repo; its location and passwords come from ~/.gradle/gradle.properties
    // locally, and from repository secrets on GitHub Actions. See docs/RELEASE.md.
    val releaseStore = providers.gradleProperty("hyperdeskReleaseStoreFile").orNull
    signingConfigs {
        if (releaseStore != null) {
            create("release") {
                storeFile = file(releaseStore)
                storePassword = providers.gradleProperty("hyperdeskReleaseStorePassword").get()
                keyAlias = providers.gradleProperty("hyperdeskReleaseKeyAlias").get()
                keyPassword = providers.gradleProperty("hyperdeskReleaseKeyPassword").get()
            }
        }
    }
    val signing = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug").also {
        logger.warn("hyperdeskReleaseStoreFile not set: APKs are signed with the debug key and cannot update a release install")
    }

    buildTypes {
        debug {
            // Same app ID as the release build on purpose: two copies would both try to run the desktop on the
            // monitor. Signed with the release key when it is available, so a local build installs over a
            // release and the next release installs over it.
            signingConfig = signing
        }
        release {
            // No R8: the shell helper is started by class name through Shizuku UserService / app_process and
            // relies on reflection into system services.
            isMinifyEnabled = false
            signingConfig = signing
        }
    }

    packaging { dex { useLegacyPackaging = true } }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }
    lint { checkReleaseBuilds = false; abortOnError = false }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.13.1")
    // Shizuku API + provider to run the privileged shell helper without Wireless debugging or Wi-Fi.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
