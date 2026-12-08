// WatchTransport interface with Fake (T9) and BLE (T10) implementations.
// Android library because the BLE implementation needs the Android Bluetooth APIs.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.venturewatch.transport"
    compileSdk = libs.versions.sdk.compile.get().toInt()
    compileSdkMinor = libs.versions.sdk.compileMinor.get().toInt()
    buildToolsVersion = libs.versions.build.tools.get()
    defaultConfig {
        minSdk = libs.versions.sdk.min.get().toInt()
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":core-protocol"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
}
