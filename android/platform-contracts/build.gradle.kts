plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.lavasec.app.platform"
    compileSdk = 37
    compileSdkMinor = 1
    defaultConfig { minSdk = 28 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":foundation"))
    api(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
