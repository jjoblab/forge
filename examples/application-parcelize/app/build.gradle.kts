// Application ANDROID de l'exemple : le plugin compilateur parcelize y est
// DÉCLARÉ par son alias court — le moteur active le jar LIVRÉ et ajoute le
// runtime kotlin-parcelize-runtime au classpath de compilation en
// COMPILE ONLY (comme le fait le plugin Gradle, dit en INFO).
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.parcelize)
}

android {
    namespace = "demo.parcelize"
    compileSdk = 34
    defaultConfig {
        minSdk = 28
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }
}
