// Réglages de l'exemple application-parcelize (chantier 10) : le plugin est
// déclaré par son ALIAS court « kotlin-parcelize » — l'identifiant complet
// « org.jetbrains.kotlin.plugin.parcelize » mène au MÊME plugin (le moteur
// normalise les deux).
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
rootProject.name = "application-parcelize"

include(":app")
