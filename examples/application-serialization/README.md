# Exemple application-serialization (chantier 10)

Projet à deux modules construit par le moteur Forge, avec le plugin compilateur
**kotlinx.serialization** DÉCLARÉ dans `plugins { … }` (le comportement du plugin
Gradle — le moteur active le jar LIVRÉ avec le compilateur, version alignée) :

- `core` — bibliothèque Kotlin (`@Serializable`, plugin déclaré) dont le VRAI test
  Jupiter prouve l'aller-retour `Json.encodeToString` / `decodeFromString`
  (tâche `core:test`) ;
- `app` — application Android (activité qui encode puis décode un profil) dont
  l'APK debug est produit par la chaîne Forge complète.

Le runtime `kotlinx-serialization-json` reste une dépendance NORMALE du projet,
résolue comme les autres. La référence Gradle du banc de fidélité construit le
même projet (`../gradlew :app:assembleDebug`) avec les versions EXACTES du
catalogue `gradle/libs.versions.toml` — le Kotlin 2.2.10 du catalogue est celui
du compilateur embarqué.
