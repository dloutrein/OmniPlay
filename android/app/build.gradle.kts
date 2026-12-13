plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.omniplay.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.omniplay.app"
        minSdk = 26
        targetSdk = 35
        // Every CI build used to ship versionCode 1 — with an identical version, some installers
        // treat "install" as a no-op (or balk) instead of actually replacing the running code, so
        // a build could look installed without it taking effect. CI passes -PversionCode=<run
        // number>, strictly increasing per build; local/dev builds fall back to 1.
        val build = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
        versionCode = build
        // Shown in Settings: 1.0.<build number>, same scheme as the Windows app.
        versionName = "1.0.$build"
        // The GitHub repo (owner/name) the in-app updater checks for releases: updateRepo in
        // gradle.properties, overridden with -PupdateRepo=... (CI passes the repo it publishes to).
        val updateRepo = (project.findProperty("updateRepo") as String?)?.trim().orEmpty()
        require(Regex("[\\w.-]+/[\\w.-]+").matches(updateRepo)) { "updateRepo must be owner/name, got '$updateRepo'" }
        buildConfigField("String", "UPDATE_REPO", "\"$updateRepo\"")
    }

    signingConfigs {
        // A fixed, committed debug keystore (password "android") so every build —
        // including each CI run — is signed with the SAME key. Without this each
        // ephemeral runner generates a random debug key, so new APKs can't update
        // an installed one in place (signature mismatch) and require a reinstall.
        // The committed debug keystore: debug keys aren't secret, and the README/release
        // notes say this APK is debug-signed, not released under any particular identity.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            // Shrunk and optimized (smaller, faster), and signed with the same key as every
            // earlier build so installed copies (and the in-app updater) update in place.
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            // Compress the torrent library's native code in the APK (~16 MB per CPU type
            // uncompressed); it's unpacked once at install instead.
            useLegacyPackaging = true
            // ffmpeg also ships 32-bit x86 builds; no device here needs them.
            excludes += "lib/x86/**"
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.navigation.compose)
    debugImplementation(libs.androidx.ui.tooling)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.androidx.datastore.preferences)

    // SMB2/3 client (pure Java/Kotlin, no native deps) — share browsing + the raw
    // random-access reads that back SmbDataSource's real streaming support.
    implementation(libs.jcifs.ng)
    // Generic HTML result-page scraping for user-configured search sites.
    implementation(libs.jsoup)
    // In-app network playback.
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.exoplayer.dash)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.ui)
    // GPU picture filters while watching (old TV looks).
    implementation(libs.androidx.media3.effect)
    // ffmpeg audio decoders for the player (Dolby/DTS/TrueHD on devices without them); same
    // version as media3.
    implementation(libs.media3.ffmpeg.decoder)
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.datasource)
    // SAF folder-tree access for user-picked local folders.
    implementation(libs.androidx.documentfile)
    // Artwork loading (fetched cover/poster URLs) in Compose.
    implementation(libs.coil.compose)
    // In-app torrent downloads: libtorrent's Java API plus its native library for ARM phones/TV
    // boxes (64- and 32-bit; many Google TV devices run 32-bit) and x86_64 (emulators, Chromebooks).
    implementation(libs.libtorrent4j)
    implementation(libs.libtorrent4j.android.arm64)
    implementation(libs.libtorrent4j.android.arm)
    implementation(libs.libtorrent4j.android.x64)
    // ffmpeg, to convert Dolby/DTS audio (which a Chromecast can't play) to AAC while casting.
    implementation(libs.ffmpeg.kit)
    // Games section: libretro emulator front end (the NES / SNES emulators themselves are fetched
    // into src/main/jniLibs by CI, see .github/workflows/android.yml).
    implementation(libs.libretrodroid)
}
