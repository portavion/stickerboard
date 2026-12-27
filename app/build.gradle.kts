import com.android.build.api.artifact.SingleArtifact
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Same release key forever. A new key cannot update the phone install; uninstalling
// wipes stickers in app-private storage. See README.
val keystorePropsFile =
    file("${System.getProperty("user.home")}/.android/stickerboard-release.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
}
if (gradle.startParameter.taskNames.any { it.contains("Release") } && !keystorePropsFile.exists()) {
    throw GradleException(
        "Release builds must use ~/.android/stickerboard-release.jks (see README). Do not create a new key."
    )
}

android {
    namespace = "com.portavion.stickerboard"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "com.portavion.stickerboard"
        minSdk = 26
        targetSdk = 36
        versionCode = 11
        versionName = "1.0.0-beta.10"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        manifestPlaceholders["appLabel"] = "@string/app_name"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        create("release") {
            if (keystorePropsFile.exists()) {
                storeFile = file(keystoreProps.getProperty("storeFile")!!)
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            if (project.hasProperty("bench")) {
                applicationIdSuffix = ".bench"
            } else if (project.hasProperty("dev")) {
                applicationIdSuffix = ".dev"
                manifestPlaceholders["appLabel"] = "stickerboard dev"
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    sourceSets {
        getByName("main").assets.srcDir("../third_party")
    }

    androidResources {
        noCompress += "tflite"
    }

    testOptions {
        unitTests.all {
            it.inputs.file("src/main/AndroidManifest.xml").withPathSensitivity(PathSensitivity.RELATIVE)
            if (project.hasProperty("privacy.write")) {
                it.systemProperty("privacy.write", "1")
                it.doNotTrackState("Regenerates privacy files outside the build directory")
            } else {
                it.inputs.files("../docs/privacy/index.html", "../docs/privacy/play-data-safety.md")
                    .withPathSensitivity(PathSensitivity.RELATIVE)
            }
        }
    }
}

androidComponents.onVariants { variant ->
    val manifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
    variant.hostTests.values.forEach { hostTest ->
        hostTest.configureTestTask { test ->
            test.inputs.file(manifest).withPathSensitivity(PathSensitivity.RELATIVE)
            test.jvmArgumentProviders.add { listOf("-Dprivacy.manifest=${manifest.get().asFile}") }
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("com.google.ai.edge.litert:litert:2.5.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
