import java.net.URI
import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("plugin.serialization") version "2.3.20"
}

// Load local properties
val plazaProperties = Properties().apply {
    val propFile = rootProject.file("plaza.properties")
    if (propFile.canRead()) {
        propFile.inputStream().use { load(it) }
    }
}
val plazaApi = plazaProperties.getProperty("PLAZA_API", "").trim()
val appBridgeApiVersion = 1

android {
    namespace = "one.plaza.nightwaveplaza"
    compileSdk = 37

    defaultConfig {
        applicationId = "one.plaza.nightwaveplaza"
        minSdk = 24
        targetSdk = 37
        versionCode = 256
        versionName = "26.12.1"

        buildFeatures {
            buildConfig = true
        }

        vectorDrawables {
            useSupportLibrary = true
        }

        fun String.asConfigValue() = "\"$this\""
        buildConfigField("String", "PLAZA_API", plazaApi.asConfigValue())
        buildConfigField("String", "PLAZA_URL_OVERRIDE", plazaProperties.getProperty("PLAZA_URL_OVERRIDE", "").asConfigValue())
        buildConfigField("int", "BRIDGE_API_VERSION", appBridgeApiVersion.toString())
        buildConfigField("String", "VIEW_MANIFEST_URL", "\"https://updates.plaza.one/manifest.json\"")

        manifestPlaceholders += mapOf(
            "sentryDsn" to plazaProperties.getProperty("SENTRY_DSN", "")
        )
    }

    signingConfigs {
        create("release") {
            storeFile = file("keystore/NightwavePlaza.jks")
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("RELEASE_SIGN_KEY_ALIAS")
            keyPassword = System.getenv("RELEASE_SIGN_KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs["release"]
            isShrinkResources = true
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            buildConfigField("String", "VIEW_MANIFEST_URL", "\"\"")
        }
        create("beta") {
            initWith(getByName("release"))
            buildConfigField("String", "VIEW_MANIFEST_URL", "\"\"")
        }
    }

    buildFeatures {
        viewBinding = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += "/META-INF/AL2.0"
            excludes += "/META-INF/LGPL2.1"
        }
    }

    bundle {
        language {
            enableSplit = false
        }
    }

    lint {
        // Translations are managed via Crowdin and may lag behind default strings
        warning += "MissingTranslation"
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.activity:activity-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.core:core-splashscreen:1.2.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")

    implementation("androidx.media3:media3-exoplayer:1.11.2")
    implementation("androidx.media3:media3-session:1.11.2")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.2")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.2")

    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("androidx.webkit:webkit:1.18.0")

    implementation("com.github.bumptech.glide:glide:5.0.10")

    implementation("com.jakewharton.timber:timber:5.0.1")
    implementation("io.sentry:sentry-android:8.69.1")
    //debugImplementation "com.squareup.leakcanary:leakcanary-android:2.14"
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(17)
    }
}

val verifyPlazaApi = tasks.register("verifyPlazaApi") {
    val configuredApi = plazaApi
    doLast {
        if (configuredApi.isEmpty()) {
            throw GradleException(
                "PLAZA_API is not set. Create plaza.properties in the repo root with e.g. PLAZA_API=https://api.plaza.one/v2"
            )
        }
        val uri = runCatching { URI(configuredApi) }.getOrNull()
        if (uri == null || (uri.scheme != "http" && uri.scheme != "https") || uri.host.isNullOrBlank()) {
            throw GradleException(
                "PLAZA_API must be a valid http(s) URL (got: \"$configuredApi\")."
            )
        }
    }
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(verifyPlazaApi)
}

tasks.register("printVersionName") {
    val vName = android.defaultConfig.versionName ?: "unknown"

    doLast {
        println(vName)
    }
}

tasks.register<ReleaseTask>("release") {
    group = "publishing"
    description = "Verify repository state, run checks, and create/push a release tag"
    appVersionName.set(android.defaultConfig.versionName ?: "")
    appVersionCode.set(android.defaultConfig.versionCode ?: 0)
    dryRun.set(providers.gradleProperty("dryRun").map { it.isEmpty() || it.equals("true", ignoreCase = true) }.orElse(false))
    yes.set(providers.gradleProperty("yes").map { it.isEmpty() || it.equals("true", ignoreCase = true) }.orElse(false))
    skipChecks.set(providers.gradleProperty("skipChecks").map { it.isEmpty() || it.equals("true", ignoreCase = true) }.orElse(false))
    repoDir.set(rootProject.layout.projectDirectory)
    notCompatibleWithConfigurationCache("Release task runs interactive git commands")
    outputs.upToDateWhen { false }
}

tasks.register<FetchAppViewTask>("fetchAndEmbedView") {
    if (project.hasProperty("dev")) {
        devManifestUrl.set("https://updates.plaza.one/manifest-dev.json")
    } else {
        devManifestUrl.set("")
    }
    manifestUrl.set("https://updates.plaza.one/manifest.json")
    bridgeApiVersion.set(appBridgeApiVersion)
    assetsDir.set(layout.projectDirectory.dir("src/main/assets/www"))

    // Disable cache
    outputs.upToDateWhen { false }
}