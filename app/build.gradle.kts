import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.crafters.gazecursor"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.crafters.gazecursor"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "2.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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

    androidResources {
        noCompress += listOf("task", "tflite")
    }
}

val faceLandmarkerUrl =
    "https://storage.googleapis.com/mediapipe-models/face_landmarker/face_landmarker/float16/1/face_landmarker.task"
val faceLandmarkerFile = layout.projectDirectory.file("src/main/assets/face_landmarker.task").asFile

val downloadFaceLandmarkerModel by tasks.registering {
    description = "Downloads the official MediaPipe face_landmarker.task into assets if missing."
    outputs.file(faceLandmarkerFile)
    onlyIf { !faceLandmarkerFile.exists() }
    doLast {
        faceLandmarkerFile.parentFile.mkdirs()
        URI(faceLandmarkerUrl).toURL().openStream().use { input ->
            faceLandmarkerFile.outputStream().use { input.copyTo(it) }
        }
        check(faceLandmarkerFile.length() > 1_000_000) {
            faceLandmarkerFile.delete()
            "Downloaded model is too small; download failed. Fetch $faceLandmarkerUrl manually."
        }
    }
}
tasks.named("preBuild") { dependsOn(downloadFaceLandmarkerModel) }

dependencies {
    val cameraxVersion = "1.4.1"

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")

    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")

    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("com.google.mediapipe:tasks-vision:0.10.21")

    testImplementation("junit:junit:4.13.2")
}
