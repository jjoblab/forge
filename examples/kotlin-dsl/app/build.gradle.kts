// Application JVM JAVA de l'exemple : elle consomme la bibliothèque Kotlin
// « core » (portée api) — sans déclarer la stdlib elle-même : la fermeture
// RUNTIME du moteur suit les dépendances d'exécution des frères (la stdlib
// de core rejoint l'exécution de app), comme Gradle. La tâche du frère porte
// le langage du frère (app:compileJava dépend de core:compileKotlin).
plugins {
    id("java-library")
}

dependencies {
    api(project(":core"))
}
