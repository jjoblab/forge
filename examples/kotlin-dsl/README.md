# Exemple Kotlin DSL (scripts .kts, catalogue de versions, vrai test)

Projet JVM à deux modules écrit en **scripts Gradle Kotlin DSL**
(`settings.gradle.kts`, `build.gradle.kts` — lus comme leurs jumeaux groovy,
décision D-24) avec un **catalogue de versions** (`gradle/libs.versions.toml`,
lot L2) :

- `core` — bibliothèque **Kotlin** dont les dépendances viennent du catalogue
  (`libs.kotlin.stdlib` en `implementation`), et un **vrai test JUnit 5** dans
  le source set de test (`src/test/kotlin`) : `junit-jupiter` en
  `testImplementation`, `junit-platform-launcher` en `testRuntimeOnly` — la
  tâche `core:test` compile puis exécute les tests (JUnit 5 découvert sur le
  classpath de test) ;
- `app` — bibliothèque **Java** qui consomme `core` (portée `api`) SANS
  déclarer la stdlib : la fermeture RUNTIME du moteur suit les dépendances
  d'exécution des frères — la stdlib de `core` rejoint l'exécution de `app`,
  comme Gradle.

Scénarios du modèle de projet couverts par cet exemple (les autres exemples ne
les couvrent pas) : scripts Kotlin DSL (`.kts`), catalogue de versions
(`gradle/libs.versions.toml`, alias `libs.*`), source set de TEST avec un vrai
test JUnit 5, portées `testImplementation`/`testRuntimeOnly`, et fermeture
runtime des dépendances de modules frères.

Chaîne exécutée par le moteur — `core` : `resolveDependencies` →
`compileKotlin` → `compileJava` → `jar` → `compileTestJava` → `test` ; `app` :
`resolveDependencies` → `compileJava` → `jar`. Les agrégats `test` et `build`
existent (lot L3).

## Exécuter le résultat (JVM)

```
java -cp build/core/classes:build/app/classes:build/core/resolved/... demo.app.Main
```
(le classpath complet est dans `build/<module>/resolved/classpath.json`).
