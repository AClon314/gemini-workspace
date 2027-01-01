plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

fun loadEnvValue(key: String, defaultValue: String): String {
    System.getenv(key)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val candidates = listOf(
        rootProject.file(".env"),
        rootProject.file("../../.env"),
    )
    for (file in candidates) {
        if (!file.isFile) continue
        val line = file.readLines()
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains("=") }
            .firstOrNull { it.substringBefore("=").trim() == key }
        if (line != null) {
            val raw = line.substringAfter("=").trim().trim('"', '\'')
            if (raw.isNotEmpty()) return raw
        }
    }
    return defaultValue
}

val defaultServerUrl = loadEnvValue(
    "GEMINI_TRACE_SERVER_URL",
    loadEnvValue("PI_OVERLAY_SERVER_URL", "http://127.0.0.1:7676"),
)
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")

android {
    namespace = "com.geminispace.geminitrace"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.geminispace.geminitrace"
        minSdk = 26
        targetSdk = 34
        versionCode = 3
        versionName = "0.3.0"
        buildConfigField("String", "DEFAULT_SERVER_URL", "\"$defaultServerUrl\"")
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Sign release with debug key for easy local sideloading when no custom keystore is set
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        jvmToolchain(17)
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/*.kotlin_module",
                "DebugProbesKt.bin",
            )
        }
    }
}

val syncI18nLocales = tasks.register<Copy>("syncI18nLocales") {
    from(rootProject.file("../../packages/i18n/locales"))
    include("*.json")
    into(layout.projectDirectory.dir("src/main/assets/i18n"))
}

tasks.named("preBuild").configure {
    dependsOn(syncI18nLocales)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
}
