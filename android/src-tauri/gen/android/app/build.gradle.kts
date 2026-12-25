import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("rust")
}

val tauriProperties = Properties().apply {
    val propFile = file("tauri.properties")
    if (propFile.exists()) {
        propFile.inputStream().use { load(it) }
    }
}

val ultronKeystorePath = System.getenv("ULTRON_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
val ultronKeystoreFile = ultronKeystorePath?.let { file(it) }?.takeIf { it.exists() }
val ultronKeystorePassword = System.getenv("ULTRON_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
val ultronKeyAlias = System.getenv("ULTRON_KEY_ALIAS")?.takeIf { it.isNotBlank() }
val ultronKeyPassword = System.getenv("ULTRON_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
val hasFixedSigning = ultronKeystoreFile != null &&
    ultronKeystorePassword != null &&
    ultronKeyAlias != null &&
    ultronKeyPassword != null

android {
    compileSdk = 37
    namespace = "com.ultron.phone"
    defaultConfig {
        manifestPlaceholders["usesCleartextTraffic"] = "false"
        applicationId = "com.ultron.phone"
        minSdk = 24
        targetSdk = 37
        versionCode = System.getenv("ULTRON_VERSION_CODE")?.toIntOrNull()
            ?: tauriProperties.getProperty("tauri.android.versionCode", "1000005").toInt()
        versionName = System.getenv("ULTRON_VERSION_NAME")?.takeIf { it.isNotBlank() }
            ?: tauriProperties.getProperty("tauri.android.versionName", "1.0.5")
    }
    signingConfigs {
        if (hasFixedSigning) {
            create("ultronFixed") {
                storeFile = ultronKeystoreFile
                storePassword = ultronKeystorePassword
                keyAlias = ultronKeyAlias
                keyPassword = ultronKeyPassword
                storeType = "PKCS12"
            }
        }
    }
    buildTypes {
        getByName("debug") {
            manifestPlaceholders["usesCleartextTraffic"] = "true"
            isDebuggable = true
            isJniDebuggable = true
            isMinifyEnabled = false
            if (hasFixedSigning) {
                signingConfig = signingConfigs.getByName("ultronFixed")
            }
            packaging {
                jniLibs.keepDebugSymbols.add("*/arm64-v8a/*.so")
                jniLibs.keepDebugSymbols.add("*/armeabi-v7a/*.so")
                jniLibs.keepDebugSymbols.add("*/x86/*.so")
                jniLibs.keepDebugSymbols.add("*/x86_64/*.so")
            }
        }
        getByName("release") {
            if (hasFixedSigning) {
                signingConfig = signingConfigs.getByName("ultronFixed")
            }
            optimization {
               enable = true
            }
            proguardFiles(
                *fileTree(".") {
                  include("**/*.pro")
                  exclude("build/**")
                }.files.toTypedArray()
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    buildFeatures {
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_1_8
    }
}

rust {
    rootDirRel = "../../../"
}

dependencies {
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-process:2.10.0")
    implementation("com.google.zxing:core:3.5.3") // reads the PC's link code
    // Gemma on the phone. 0.17+ needs a newer Kotlin than this project has.
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")
    // Offline wake word engine for foreground / lock-screen listening (no Google beep or disconnect).
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    implementation("com.alphacephei:vosk-android:0.3.75@aar")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.4")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.0")
}

apply(from = file("tauri.build.gradle.kts"))
