plugins {
    id("com.android.library")
}

android {
    namespace = "de.robv.android.xposed.stub"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}
