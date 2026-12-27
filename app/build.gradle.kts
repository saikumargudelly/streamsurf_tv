import io.gitlab.arturbosch.detekt.Detekt
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("io.gitlab.arturbosch.detekt")
}

val keystoreProperties = Properties().apply {
    val propsFile = rootProject.file("keystore.properties")
    if (propsFile.exists()) {
        propsFile.inputStream().use { load(it) }
    }
}

val releaseStorePath: String? = System.getenv("KEYSTORE_PATH")
    ?.takeIf { it.isNotBlank() }
    ?: keystoreProperties.getProperty("storeFile")?.takeIf { it.isNotBlank() }
val releaseStorePassword: String? = System.getenv("KEYSTORE_PASSWORD")
    ?.takeIf { it.isNotBlank() }
    ?: keystoreProperties.getProperty("storePassword")?.takeIf { it.isNotBlank() }
val releaseKeyAlias: String? = System.getenv("KEY_ALIAS")
    ?.takeIf { it.isNotBlank() }
    ?: keystoreProperties.getProperty("keyAlias")?.takeIf { it.isNotBlank() }
val releaseKeyPassword: String? = System.getenv("KEY_PASSWORD")
    ?.takeIf { it.isNotBlank() }
    ?: keystoreProperties.getProperty("keyPassword")?.takeIf { it.isNotBlank() }

val releaseStoreFile = releaseStorePath?.let { path ->
    val f = File(path)
    if (f.isAbsolute) f else rootProject.file(path)
}
val hasReleaseSigning = releaseStoreFile?.exists() == true &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

android {
    namespace = "dev.veyra.tv.browser"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.veyra.tv.browser"
        minSdk = 25
        targetSdk = 35
        versionCode = 17
        versionName = "1.0.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            if (hasReleaseSigning) {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
            isDebuggable = true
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
        viewBinding = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        lintConfig = rootProject.file("lint.xml")
        baseline = file("lint-baseline.xml")
        sarifReport = true
        htmlReport = true
        xmlReport = false
        textReport = false
        abortOnError = true
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/*.kotlin_module",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.version",
                "kotlin/**",
                "DebugProbesKt.bin"
            )
        }
    }
}

detekt {
    buildUponDefaultConfig = true
    parallel = true
    config.setFrom(files("$rootDir/config/detekt/detekt.yml"))
    baseline = file("$rootDir/config/detekt/baseline.xml")
    source.setFrom(files("src/main/java"))
}

tasks.withType<Detekt>().configureEach {
    jvmTarget = "17"
    exclude("**/build/**", "**/generated/**", "**/testFixtures/**")
    reports {
        sarif.required.set(true)
        html.required.set(true)
        xml.required.set(false)
        txt.required.set(false)
        md.required.set(false)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")

    // Lean Media3 playback stack (no media3-ui, no media3-session, no FFmpeg/AV1 bloat)
    // Stay on stable 1.11.2; note 1.12.0-rc02 brings DV Profile 7 -> HEVC fallback,
    // low-memory DTS-HD passthrough retries, and lower SubtitleView cue memory once 1.12.0 hits stable.
    implementation("androidx.media3:media3-exoplayer:1.11.2")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.2")
    implementation("androidx.media3:media3-exoplayer-dash:1.11.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

tasks.register<Copy>("copyReleaseApkToDist") {
    from(layout.buildDirectory.file("outputs/apk/release/app-release.apk"))
    into(rootProject.layout.projectDirectory.dir("dist"))
    doLast {
        val distDir = rootProject.layout.projectDirectory.dir("dist").asFile
        val src = File(distDir, "app-release.apk")
        val ver = android.defaultConfig.versionName
        if (src.exists()) {
            src.copyTo(File(distDir, "streamsurf-tv-release.apk"), overwrite = true)
            src.copyTo(File(distDir, "streamsurf-tv-v${ver}-release.apk"), overwrite = true)
            src.copyTo(File(distDir, "veyra-tv-release.apk"), overwrite = true)
            src.copyTo(File(distDir, "veyra-tv-v${ver}-release.apk"), overwrite = true)
        }
    }
}

tasks.register<Copy>("copyDebugApkToDist") {
    from(layout.buildDirectory.file("outputs/apk/debug/app-debug.apk"))
    into(rootProject.layout.projectDirectory.dir("dist"))
    doLast {
        val distDir = rootProject.layout.projectDirectory.dir("dist").asFile
        val src = File(distDir, "app-debug.apk")
        if (src.exists()) {
            src.copyTo(File(distDir, "streamsurf-tv-debug.apk"), overwrite = true)
            src.copyTo(File(distDir, "veyra-tv-debug.apk"), overwrite = true)
        }
    }
}

afterEvaluate {
    tasks.findByName("assembleRelease")?.finalizedBy("copyReleaseApkToDist")
    tasks.findByName("assembleDebug")?.finalizedBy("copyDebugApkToDist")
}



