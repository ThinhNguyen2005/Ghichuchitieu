import org.gradle.api.GradleException
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.detekt)
}

val benchmarkEnabled = providers.gradleProperty("notepay.benchmark").orNull == "true"
if (benchmarkEnabled && (file("google-services.json").exists() || file("signing.properties").exists())) {
    throw GradleException("Use an isolated checkout without Firebase or release signing configuration for benchmarks.")
}

// Áp dụng google-services plugin có điều kiện: chỉ kích hoạt khi có file google-services.json
// để đảm bảo project luôn build thành công trên máy chưa cấu hình Firebase.
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

val signingProps = Properties().apply {
    val f = rootProject.file("app/signing.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// Supabase credentials optional: blank by default -> app runs safely in offline-only mode.
val resolvedSupabaseUrl = (
    localProps.getProperty("SUPABASE_URL")
        ?: providers.gradleProperty("notepay.supabaseUrl").orNull
        ?: providers.environmentVariable("SUPABASE_URL").orNull
        ?: ""
).trim().replace("\"", "\\\"")

val resolvedSupabaseAnonKey = (
    localProps.getProperty("SUPABASE_ANON_KEY")
        ?: providers.gradleProperty("notepay.supabaseAnonKey").orNull
        ?: providers.environmentVariable("SUPABASE_ANON_KEY").orNull
        ?: ""
).trim().replace("\"", "\\\"")

// Web Client ID lấy từ gradle.properties (notepay.webClientId) hoặc env var (NOTEPAY_WEB_CLIENT_ID)
val resolvedWebClientId = providers.gradleProperty("notepay.webClientId")
    .orElse(providers.environmentVariable("NOTEPAY_WEB_CLIENT_ID"))
    .orElse("")
    .get()

// Release automation supplies these environment variables from the version tag.
// They remain unset locally, so local builds keep the existing 1.0/1 defaults.
val resolvedVersionName = providers.environmentVariable("NOTEPAY_VERSION_NAME")
    .orElse("1.0")
    .get()
    .also { require(it.isNotBlank()) { "NOTEPAY_VERSION_NAME must not be blank" } }
val resolvedVersionCode = providers.environmentVariable("NOTEPAY_VERSION_CODE")
    .map { value ->
        value.toIntOrNull()
            ?: error("NOTEPAY_VERSION_CODE must be a positive integer")
    }
    .orElse(1)
    .get()
    .also {
        require(it in 1..2_100_000_000) {
            "NOTEPAY_VERSION_CODE must be between 1 and 2,100,000,000"
        }
    }

val unitTestCoverageEnabled = providers.gradleProperty("notepay.enableUnitTestCoverage").orNull == "true"

// Local QA may suppress, never authorize, the optional cloud receipt fallback.
val disableSmartReceiptForQa = providers.gradleProperty("notepay.qa.disableSmartReceiptFallback")
    .map { value -> value.toBooleanStrict() }
    .orElse(false)

android {
    namespace = "com.notepay"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.notepay"
        // ML Kit Prompt API (Gemini Nano) yêu cầu Android 8.0 / API 26.
        minSdk = 26
        targetSdk = 36
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }
        buildConfigField("boolean", "ALLOW_SMART_RECEIPT_FALLBACK", "true")
        buildConfigField("String", "WEB_CLIENT_ID", "\"$resolvedWebClientId\"")
        buildConfigField("String", "SUPABASE_URL", "\"$resolvedSupabaseUrl\"")
        buildConfigField("String", "SUPABASE_ANON_KEY", "\"$resolvedSupabaseAnonKey\"")
    }

    signingConfigs {
        create("release") {
            if (signingProps.isNotEmpty()) {
                val configuredStoreFile = signingProps.getProperty("storeFile", "release.keystore")
                storeFile = File(configuredStoreFile).let { candidate ->
                    if (candidate.isAbsolute) candidate else rootProject.file("app/$configuredStoreFile")
                }
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }

    // Play: Google Play Store distribution (Internet access, no notification listener).
    // Full: Sideload / GitHub distribution (Internet access + bank notification capture).
    flavorDimensions += "distribution"

    productFlavors {
        create("play") {
            dimension = "distribution"
        }

        create("full") {
            dimension = "distribution"
            applicationIdSuffix = ".full"
            versionNameSuffix = "-full"
        }
    }

    buildTypes {
        debug {
            enableUnitTestCoverage = unitTestCoverageEnabled
            buildConfigField("boolean", "ALLOW_SMART_RECEIPT_FALLBACK", (!disableSmartReceiptForQa.get()).toString())
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            ndk {
                // Strip emulator ABIs (x86/x86_64) from release artifacts while keeping them in debug.
                abiFilters += setOf("arm64-v8a", "armeabi-v7a")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Never fall back to the debug keystore for release builds.
            // Local builds without app/signing.properties produce unsigned artifacts;
            // CI / release mode fails fast if the release keystore is missing.
            if (signingConfigs.findByName("release")?.storeFile?.exists() == true) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        if (benchmarkEnabled) {
            create("benchmark") {
                initWith(getByName("release"))
                // Only an isolated, non-debuggable, signed lab target; not the production package.
                applicationIdSuffix = ".benchmark"
                versionNameSuffix = "-benchmark"
                signingConfig = signingConfigs.getByName("debug")
                isDebuggable = false
                matchingFallbacks += listOf("release")
                ndk.abiFilters.clear()
                buildConfigField("String", "SUPABASE_URL", "\"\"")
                buildConfigField("String", "SUPABASE_ANON_KEY", "\"\"")
                buildConfigField("String", "WEB_CLIENT_ID", "\"\"")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }


    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "/META-INF/LICENSE*",
            "/META-INF/NOTICE*",
        )
    }

    sourceSets {
        getByName("debug").assets.directories.add("$projectDir/schemas")
        getByName("test").assets.directories.add("$projectDir/schemas")
        getByName("androidTest").assets.directories.add("$projectDir/schemas")
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = false
            all {
                it.jvmArgs("-XX:+EnableDynamicAgentLoading", "-Xmx768m")
                if (unitTestCoverageEnabled && it.name.endsWith("DebugUnitTest")) {
                    it.extensions.getByType(JacocoTaskExtension::class.java).apply {
                        // Robolectric loads application classes without a JVM code-source location.
                        isIncludeNoLocationClasses = true
                        includes = listOf("com.notepay.domain.*", "com.notepay.data.*")
                    }
                }
            }
        }
    }

    @Suppress("UnstableApiUsage")
    bundle {
        abi {
            enableSplit = true // Giúp người dùng chỉ tải đúng chip máy họ, giảm hàng chục MB
        }
        density {
            enableSplit = true // Tối ưu ảnh theo độ phân giải màn hình
        }
        language {
            enableSplit = false // Đảm bảo đổi ngôn ngữ trong app không bị lỗi thiếu chữ
        }
    }
}

gradle.taskGraph.whenReady {
    val requiresReleaseSigning = System.getenv("CI") == "true" ||
        System.getenv("NOTEPAY_REQUIRE_RELEASE_SIGNING") == "true"
    val buildingReleaseArtifact = allTasks.any { task ->
        task.project == project &&
            task.name.endsWith("Release") &&
            (task.name.startsWith("assemble") || task.name.startsWith("bundle") || task.name.startsWith("package"))
    }
    if (requiresReleaseSigning && buildingReleaseArtifact) {
        val hasReleaseKeystore = android.signingConfigs.findByName("release")?.storeFile?.exists() == true
        if (!hasReleaseKeystore) {
            throw GradleException("Release signing keystore is required in CI/release mode.")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.addAll(
            "-opt-in=kotlin.time.ExperimentalTime",
            "-Xannotation-default-target=param-property"
        )
    }
}

composeCompiler {
    if (providers.gradleProperty("notepay.enableComposeMetrics").orNull == "true") {
        metricsDestination = layout.buildDirectory.dir("compose_compiler")
        reportsDestination = layout.buildDirectory.dir("compose_compiler")
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// Full and Play share the same Room database and checked-in schema directory.
// Serialize production KSP writers without disabling parallel lint or test tasks.
val roomSchemaWriters = tasks.matching {
    it.name.startsWith("ksp") && it.name.endsWith("Kotlin") && !it.name.contains("Test")
}
roomSchemaWriters.configureEach {
    val writerName = name
    mustRunAfter(roomSchemaWriters.matching { it.name < writerName })
}

// Ensure KSP exports updated Room schema JSONs before debug/test assets are merged for MigrationTestHelper.
tasks.matching {
    it.name.startsWith("merge") && (it.name.endsWith("DebugAssets") || it.name.endsWith("AndroidTestAssets"))
}.configureEach {
    mustRunAfter(tasks.matching { it.name.startsWith("ksp") && it.name.endsWith("Kotlin") })
}

detekt {
    toolVersion = libs.versions.detekt.get()
    buildUponDefaultConfig = true
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    parallel = true
    source.setFrom(
        "src/main/java",
        "src/full/java",
        "src/play/java",
        "src/test/java",
        "src/testFull/java",
        "src/testPlay/java",
        "src/androidTest/java",
    )
}

dependencies {
    detektPlugins(libs.compose.rules.detekt)

    // Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    // Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    // Splash screen
    implementation(libs.androidx.core.splashscreen)

    // Adaptive layout (tablet / foldable): WindowSizeClass + Posture
    implementation(libs.androidx.compose.material3.adaptive)
    implementation(libs.androidx.compose.material3.adaptive.layout)
    implementation(libs.androidx.window.core)

    // Backdrop for Liquid Slider/Toggle
    implementation(libs.backdrop)

    // Image loading (VietQR CDN logos + QR images)
    implementation(libs.coil.compose)
    implementation(libs.coil.network)

    // Navigation
    implementation(libs.androidx.navigation.compose)

    // Firebase (BoM) & Authentication (không dùng artifact -ktx theo chuẩn mới)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.auth)

    // Credential Manager & Google ID (Đăng nhập Google hiện đại)
    implementation(libs.androidx.credentials)
    implementation(libs.androidx.credentials.play.services.auth)
    implementation(libs.googleid)

    // Hilt
    implementation(libs.hilt.android)
    implementation(libs.hilt.navigation.compose)
    ksp(libs.hilt.compiler)

    // Room
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.datastore.preferences)
    ksp(libs.androidx.room.compiler)

    // Coroutines + DateTime
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.play.services)
    implementation(libs.kotlinx.datetime)
    implementation(libs.kotlinx.collections.immutable)
    implementation(libs.zxing.core)

    // Gemini Nano qua Android AICore: inference local, không gửi dữ liệu tài chính lên cloud.
    implementation(libs.mlkit.genai.prompt)
    constraints {
        // ML Kit uses kotlinx-coroutines-guava, which currently requests Guava 32.0.0-jre.
        implementation(libs.guava.android) {
            because("Guava 33.8.0 includes fixes for CVE-2026-102554 and CVE-2026-118042")
        }
    }
    // Both flavors use the dynamic GMS Latin OCR module to avoid bundling ~40 MB of native OCR binaries.
    implementation(libs.mlkit.text.recognition.play)

    // WorkManager + Hilt-Work
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.hilt.work)
    ksp(libs.hilt.work.compiler)

    // Supabase (Shared Wallets realtime & sync) + Ktor OkHttp
    implementation(platform(libs.supabase.bom))
    implementation(libs.supabase.auth)
    implementation(libs.supabase.postgrest)
    implementation(libs.supabase.realtime)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.kotlinx.serialization.json)

    // Debug
    debugImplementation(platform(libs.androidx.compose.bom))
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    // Unit test
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
    testImplementation(libs.androidx.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.turbine)
    testImplementation(libs.truth)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.room.testing)

    // Instrumented
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}
