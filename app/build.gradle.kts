plugins {
    id("com.android.application")
}

android {
    namespace = "com.zaa.player"
    compileSdk = 37

    defaultConfig {
        // Internal app ID kept from the first version so updates install over it and keep your data
        applicationId = "com.tonton.player"
        minSdk = 21
        targetSdk = 34
        // minutes since 2024-01-01: always goes up, even if the CI run counter were ever reset
        versionCode = ((System.currentTimeMillis() / 60_000L) - 28_401_120L).toInt()
        versionName = "1.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
        // crash reports (Sentry): the DSN comes from the SENTRY_DSN secret; empty = reporting off
        val sentryDsn = (System.getenv("SENTRY_DSN") ?: "").trim().replace("\\", "").replace("\"", "")
        buildConfigField("String", "SENTRY_DSN", "\"$sentryDsn\"")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            // the keystore and its password come from GitHub secrets (KEYSTORE_BASE64, KEYSTORE_PASSWORD)
            storeFile = file("release.keystore")
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = "tonton"
            keyPassword = System.getenv("KEYSTORE_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // NewPipe Extractor uses java.time / java.nio APIs that older Android versions lack
        isCoreLibraryDesugaringEnabled = true
    }

    packaging {
        resources {
            excludes += setOf("META-INF/README.md", "META-INF/CHANGES", "META-INF/COPYRIGHT",
                "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*")
        }
    }

    lint {
        // errors stop the build; warnings are reported but don't
        abortOnError = true
        checkReleaseBuilds = true
        textReport = true
        // our screens are plain Activities, where android:tint is right (the engine brings AppCompat's check)
        disable += "UseAppTint"
    }
}

configurations.all {
    // both YouTube engines use nanojson: keep NewPipe's fork (same classes, a superset) only
    resolutionStrategy.dependencySubstitution {
        substitute(module("com.grack:nanojson"))
            .using(module("com.github.TeamNewPipe:nanojson:e9d656ddb49a412a5a0a5d5ef20ca7ef09549996"))
    }
    // Media3 stays at 1.5.1 everywhere: newer versions need Android 6+, and live TV supports Android 5
    resolutionStrategy.eachDependency {
        if (requested.group == "androidx.media3") useVersion("1.5.1")
        // the engine asks for androidx libraries that now need Android 6; these still support 5
        if (requested.group == "androidx.core" && (requested.name == "core" || requested.name == "core-ktx")) {
            useVersion("1.15.0")
        }
    }
}

dependencies {
    val media3 = "1.5.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    // Smooth Streaming (.ism/Manifest): played when the link or the server's bytes say so
    implementation("androidx.media3:media3-exoplayer-smoothstreaming:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.core:core:1.13.1") // file sharing (setup backup)
    // Faster, more robust connections (connection reuse, better handling of slow servers)
    implementation("androidx.media3:media3-datasource-okhttp:$media3")
    // FFmpeg audio decoders (Dolby AC3/E-AC3, DTS, …) for boxes that can't play them natively
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.5.0+1")
    // YouTube playback without Google libraries or an API key (GPL-3.0). When YouTube changes and
    // videos stop playing, bumping this version is usually the fix.
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.27.1")
    // The YouTube engine from MeeTube / SmartTube (Android 7+): keeps working when YouTube changes,
    // including SABR, YouTube's newer streaming protocol. NewPipe Extractor stays as the backup.
    implementation(project(":youtubeapi"))
    implementation(project(":mediaserviceinterfaces"))
    implementation(project(":sharedutils"))
    implementation(project(":sabr-media3"))
    implementation("io.reactivex.rxjava3:rxjava:3.1.12")
    // Anonymous crash reports (core only: no NDK, replay or tracing modules, so it adds well under 1 MB)
    implementation("io.sentry:sentry-android-core:8.63.0")
    // Casting to Chromecast / Google TV (Android 6+ with Google Play services); DLNA TVs need nothing extra
    implementation("com.google.android.gms:play-services-cast-framework:22.1.0")
    // Torrents in Home Theatre (Android 7+, ARM). 2.1.0-39 and later need Android 9, which many TV boxes lack.
    implementation("org.libtorrent4j:libtorrent4j:2.1.0-38")
    implementation("org.libtorrent4j:libtorrent4j-android-arm64:2.1.0-38")
    implementation("org.libtorrent4j:libtorrent4j-android-arm:2.1.0-38")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")

    // unit tests for the parsing layer (plain JVM; the real org.json replaces Android's stub)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.libtorrent4j:libtorrent4j-linux:2.1.0-38") // plays a real torrent, shared from this machine
}
