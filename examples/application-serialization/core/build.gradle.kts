// Bibliothèque KOTLIN de l'exemple : le plugin compilateur serialization y
// est DÉCLARÉ (les @Serializable du module reçoivent leurs sérialiseurs), et
// un VRAI test Jupiter prouve l'aller-retour JSON — la tâche <module>:test
// l'exécute, le même que Gradle.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}
