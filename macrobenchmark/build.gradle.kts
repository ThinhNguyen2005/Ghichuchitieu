plugins {
    alias(libs.plugins.android.test)
}

android {
    namespace = "com.notepay.macrobenchmark"
    compileSdk = 37

    defaultConfig {
        minSdk = 34 // Macrobenchmark compilation resets preserve fixture data on API 34+.
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("full") {
            dimension = "distribution"
            testInstrumentationRunnerArguments["notepay.targetPackage"] = "com.notepay.full.benchmark"
        }
        create("play") {
            dimension = "distribution"
            testInstrumentationRunnerArguments["notepay.targetPackage"] = "com.notepay.benchmark"
        }
    }

    buildTypes {
        create("benchmark") {
            isDebuggable = true // Test process only; never applied to the target.
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }
    targetProjectPath = ":app"
    experimentalProperties["android.experimental.self-instrumenting"] = true
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

androidComponents {
    beforeVariants(selector().all()) { variant ->
        variant.enable = variant.buildType == "benchmark"
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.benchmark.macro.junit4)
    implementation(libs.androidx.test.uiautomator)
    implementation(libs.androidx.junit)
    implementation(libs.junit)
}
