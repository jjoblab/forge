// Réglages de l'exemple Kotlin DSL : les scripts .kts sont la source du
// modèle pour le moteur Forge (décision D-24 — settings.gradle.kts et
// build.gradle.kts se lisent comme leurs jumeaux groovy) ; le forge.json
// voisin sert de test de parité.
rootProject.name = "kotlin-dsl"

include(":core", ":app")
