// Application ANDROID de l'exemple : le plugin compilateur serialization y
// est DÉCLARÉ aussi (l'activité encode le profil) — le moteur active le jar
// LIVRÉ, le runtime kotlinx-serialization-json reste une dépendance NORMALE
// du projet, résolue comme les autres.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "demo.serialization"
    compileSdk = 34
    defaultConfig {
        minSdk = 28
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.serialization.json)
}
