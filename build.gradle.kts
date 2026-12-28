import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.skullcane.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.skullcane.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
}

 
// Decode the checked-in launcher artwork into an Android drawable before resource processing.
val generatedIconResDir = layout.buildDirectory.dir("generated/res/skullcaneIcon")
val generateSkullcaneIcon = tasks.register("generateSkullcaneIcon") {
    val encodedIcon = file("src/main/icon/skullcane-icon.webp.b64")
    inputs.file(encodedIcon)
    val outputIcon = generatedIconResDir.map { it.file("drawable-nodpi/ic_launcher_art.webp") }
    outputs.file(outputIcon)
    doLast {
        val destination = outputIcon.get().asFile
        destination.parentFile.mkdirs()
        destination.writeBytes(
            Base64.getDecoder().decode(encodedIcon.readText().trim())
        )
    }
}
android.sourceSets.getByName("main").res.srcDir(generatedIconResDir)
tasks.named("preBuild").configure {
    dependsOn(generateSkullcaneIcon)
}
