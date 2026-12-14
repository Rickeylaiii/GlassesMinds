plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "com.glassesminds.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.glassesminds.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
        testInstrumentationRunner = "com.glassesminds.app.AssistantDeviceCheck"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    packaging.jniLibs.useLegacyPackaging = true
    testOptions { unitTests.isReturnDefaultValues = true }
}
val verifyTtsAssets by tasks.registering {
    val manifest = rootProject.file("tts-checksums.json")
    val entries = groovy.json.JsonSlurper().parse(manifest) as Map<*, *>
    val assets = entries.keys.map { file(it.toString()) }
    doLast {
        check(assets.isNotEmpty() && assets.all { it.isFile }) {
            "Missing offline voices. Run python prepare_tts.py in android-native before building."
        }
    }
}
tasks.named("preBuild") { dependsOn(verifyTtsAssets) }

dependencies {
    implementation(files("libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar"))
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.compose.ui:ui:1.10.4")
    implementation("androidx.compose.ui:ui-tooling-preview:1.10.4")
    implementation("androidx.compose.material3:material3:1.4.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.github.gkonovalov.android-vad:webrtc:2.0.10")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    debugImplementation("androidx.compose.ui:ui-tooling:1.10.4")
}
