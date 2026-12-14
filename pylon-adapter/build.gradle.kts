plugins {
    alias(libs.plugins.android.library)
    id("com.dk.pylon")
}

android {
    namespace = "com.dk.demo.adapter"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        minSdk = 24
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(project(":pylon"))
}
