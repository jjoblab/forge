// Déclaration des plugins du build (la référence Gradle du banc de fidélité
// construit l'exemple par ../gradlew assembleDebug ; l'import Forge lit les
// alias du catalogue, les « apply false » ne s'appliquent à rien).
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

// Dépôts du build racine (réplique de la sémantique de repli de Gradle :
// ils s'appliquent à tous les modules).
repositories {
    google()
    mavenCentral()
}
