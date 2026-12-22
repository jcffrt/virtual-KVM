plugins { id("com.android.application") }

android {
    namespace = "cc.olitec.rawkvm.relay"
    compileSdk = 36
    defaultConfig {
        applicationId = "cc.olitec.rawkvm.relay"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint { warningsAsErrors = false; abortOnError = true }
}
dependencies { implementation(project(":relay-core")) }
