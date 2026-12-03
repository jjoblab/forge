# Exemple application Android avec bibliothèque android-library

Projet à deux modules, le premier du genre dans le dépôt : une **bibliothèque
Android** (`android-library`) consommée par une application, chaque module dans
SON langage — la bibliothèque en **Kotlin**, l'application en **Java** :

- `ui` — module `android-library` **Kotlin** : les classes compilent contre
  `android.jar` (v1 : ressources et AAR non livrés — écart consigné dans
  `docs/limites-et-suite.md`), la tâche `generateBuildConfig` produit les
  constantes de la bibliothèque (`LIBRARY_PACKAGE_NAME` + champ personnalisé
  `LIBRARY_NAME`), et la chaîne s'arrête à `jar` ;
- `app` — application Android **Java** qui dépend de `ui` en portée `api` :
  son `compileJava` dépend du `compileKotlin` de la bibliothèque (la tâche du
  frère porte le langage du frère), le R.java généré par aapt2 participe à la
  compilation, et la chaîne va jusqu'à l'**APK signé**.

Scénarios du modèle de projet couverts par cet exemple (les autres exemples ne
les couvrent pas) : type `android-library`, plugin `com.android.library`,
bibliothèque **Kotlin** consommée par une application **Java**, `buildConfig`
dans une bibliothèque.

Chaîne exécutée par le moteur — `ui` : `resolveDependencies` →
`generateBuildConfig` → `compileKotlin` (compilation jointe, `LIBRARY_PACKAGE_NAME`
généré compris) → `compileJava` → `jar` ; `app` : `resolveDependencies` →
`processResources` → `compileJava` (contre les classes de `ui`) → `dex` →
`packageApk` → `signApk` (v1+v2, clé de débogage du projet).

Sortie : `build/app/outputs/app-debug.apk`.

## Sur l'appareil

Exige le composant `kotlin-compiler` (assistant du moteur) pour le
`compileKotlin` de `ui`. La stdlib Kotlin reste en dépendance Maven de `ui` :
sur ART, le chargeur ne sert pas les entrées `.class` du jar dexé du compilateur
— c'est le résolveur Maven qui la fournit (voir `examples/kotlin-simple`).
