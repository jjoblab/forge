// Bibliothèque KOTLIN de l'exemple : scripts Kotlin DSL, dépendances par
// catalogue de versions (libs.kotlin.stdlib), et un VRAI test Jupiter dans
// le source set de test (src/test/kotlin) — la tâche <module>:test l'exécute.
plugins {
    id("java-library")
    id("org.jetbrains.kotlin.jvm")
}

dependencies {
    implementation(libs.kotlin.stdlib)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}
