// Réglages de l'exemple application-serialization (chantier 10) : le plugin
// compilateur kotlinx.serialization est DÉCLARÉ (le comportement du plugin
// Gradle) — le moteur Forge le lit à l'import et active le jar LIVRÉ.
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
rootProject.name = "application-serialization"

include(":core", ":app")
