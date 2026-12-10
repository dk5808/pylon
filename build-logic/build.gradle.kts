plugins {
    `java-gradle-plugin`
    `kotlin-dsl`
}

repositories {
    google()
    mavenCentral()
}

dependencies {
    implementation("com.android.tools.build:gradle-api:9.5.1")
    implementation("org.ow2.asm:asm:9.7.1")
    implementation("org.ow2.asm:asm-commons:9.7.1")
}

gradlePlugin {
    plugins {
        create("pylon") {
            id = "com.dk.pylon"
            implementationClass = "com.dk.pylon.gradle.PylonInstrumentationPlugin"
            displayName = "Pylon Android tracking instrumentation"
            description = "Compile-time ASM instrumentation for Pylon Service, " +
                "BroadcastReceiver and ContentProvider tracking."
        }
    }
}
