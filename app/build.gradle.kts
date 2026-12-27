plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ling.iwaraflow"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.ling.iwaraflow"
        minSdk = 28
        targetSdk = 36
        versionCode = 120
        versionName = "0.20.5"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // All four languages must remain available offline when switching within a split install.
    bundle { language { enableSplit = false } }
    androidResources {
        generateLocaleConfig = true
        // Do not offer extra locales supplied only by AndroidX dependencies.
        localeFilters.addAll(listOf("zh-rCN", "en", "ja", "ko"))
    }

    buildTypes {
        create("qa") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".qa"
            matchingFallbacks += listOf("debug")
        }
        release {
            isMinifyEnabled = providers.gradleProperty("optimizeRelease").orNull != "false"
            isShrinkResources = isMinifyEnabled
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    // Install device regressions beside the signed app, preserving its account and library.
    testBuildType = providers.gradleProperty("instrumentationBuildType").orElse("debug").get()
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.activity:activity-ktx:1.11.0")
    implementation("androidx.security:security-crypto:1.1.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.2.0")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.media3:media3-exoplayer:1.11.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.0")
    implementation("androidx.media3:media3-ui:1.11.0")
    implementation("androidx.media3:media3-datasource:1.11.0")
    implementation("androidx.media3:media3-database:1.11.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.coil-kt:coil:2.7.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("org.mockito:mockito-core:5.18.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
}


// Native Java agents cannot load their bootstrap JAR from some Unicode Windows temp paths.
tasks.withType<Test>().configureEach {
    val testTemp = rootProject.layout.projectDirectory.dir(".test-tmp")
    systemProperty("java.io.tmpdir", testTemp.asFile.absolutePath)
    doFirst { testTemp.asFile.mkdirs() }
}
