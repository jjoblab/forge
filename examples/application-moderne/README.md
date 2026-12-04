# application-moderne

La pile moderne d'un vrai projet Android, multi-module, pour éprouver le
moteur — chaque brique est celle qu'un projet réel utilise :

| Module | Contenu | Ce que le build prouve |
|---|---|---|
| `app` | application Kotlin + **Compose** (Material3), avec un peu de **Java** dans le même module | compilation jointe Kotlin+Java, plugin compilateur Compose, dex et APK signé |
| `core` | bibliothèque **Kotlin + Java mélangés** | `compileKotlin` puis `compileJava` contre ses classes |
| `data` | bibliothèque Android **Java** — **Room** en `annotationProcessor` | la génération de code (`AppDatabase_Impl`, `UserDao_Impl`) s'exécute à la compilation, JVM comme appareil (v0.4.3) |
| `di` | bibliothèque Android **Java** — **Dagger** en `annotationProcessor` | `DaggerAppComponent` est généré et validé (erreurs de graphe en diagnostics) |

Les dépendances s'écoulent comme sous Gradle : `:di` exporte (`api`)
`:data`, l'application consomme le graphe Dagger et la base Room depuis
`:di`.

## La limite honnête : Hilt, kapt, KSP

Cet exemple s'arrête volontairement AVANT Hilt : `kapt`/`KSP` (les
processeurs d'annotations **Kotlin**) ne sont pas exécutés par Forge — la
génération de code depuis du Kotlin exige des talons que le moteur ne livre
pas. Un module qui déclare `kapt`/`ksp` échoue d'un diagnostic honnête qui
cite les processeurs, jamais d'un mur de références non résolues ; Room et
Dagger en Java (`annotationProcessor`) fonctionnent, eux, complètement.
Voir `docs/limites-et-suite.md`.

## Construire

```
forge app:assembleDebug
```

L'APK signé arrive sous `build/app/outputs/app-debug.apk`.
