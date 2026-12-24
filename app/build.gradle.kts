import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "tv.pult.remote"
    compileSdk = 35

    defaultConfig {
        applicationId = "tv.pult.remote"
        minSdk = 26
        targetSdk = 34
        versionCode = 21
        versionName = "1.11.0"
    }

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            create("release") {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isDebuggable = false
            isMinifyEnabled = false
            if (keystorePropertiesFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
    }

    packaging {
        resources.excludes += setOf("META-INF/AL2.0", "META-INF/LGPL2.1", "META-INF/DEPENDENCIES")
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

// Каждая сборка автоматически копирует APK с версией рядом с проектом: PultTV-v<версия>.apk
fun registerApkCopy(variant: String, apkName: String) {
    tasks.matching { it.name == "assemble${variant.replaceFirstChar { it.uppercase() }}" }.configureEach {
        doLast {
            val version = android.defaultConfig.versionName ?: "dev"
            val source = layout.buildDirectory.file("outputs/apk/$variant/$apkName").get().asFile
            val target = rootProject.projectDir.parentFile?.resolve("PultTV-v$version.apk")
            if (source.exists() && target != null) {
                source.copyTo(target, overwrite = true)
                println("APK для установки: ${target.absolutePath}")
            }
        }
    }
}

registerApkCopy("debug", "app-debug.apk")
registerApkCopy("release", "app-release.apk")

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    implementation("dev.mobile:dadb:1.2.10")
    implementation("org.java-websocket:Java-WebSocket:1.5.7")
}
