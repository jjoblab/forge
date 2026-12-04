# L'architecture d'un projet sous Forge

Comment un projet est rangé quand il est construit par Forge — les sources à
vous, le reste au moteur. Ce document décrit l'arborescence RÉELLE produite
par un build (constatée sur `examples/application-moderne`), répertoire par
répertoire, avec la règle qui gouverne chacun : **les sorties vivent sous
`build/` (jetables), l'état sous `.forge/` (persistant) — jamais l'inverse,
jamais mélangés aux sources.**

## Vue d'ensemble

```
mon-projet/
├── settings.gradle(.kts)     ← la source du modèle (D-24) : modules inclus
├── build.gradle(.kts)        ← dépôts du build racine (mavenCentral, google)
├── gradle.properties         ← versions interpolées, mode strict
├── gradle/libs.versions.toml ← catalogue de versions (libs.*)
├── forge.json                ← repli hérité (déprécié), test de parité
│
├── core/                     ── MODULES : vos sources, jamais écrits par le build
│   ├── build.gradle
│   └── src/main/{java,kotlin}/...
├── data/                     ← un autre module (Room, annotationProcessor…)
├── di/                       ← un autre module (Dagger…)
├── app/                      ← l'application Android (Compose…)
│
├── build/                    ── SORTIES : tout est jetable, recréé au besoin
└── .forge/                   ── ÉTAT DU MOTEUR : cache, empreintes, traces
```

Les scripts Gradle sont la **source de vérité du modèle** (décision D-24) :
Forge lit `settings.gradle` (les `include`), les `build.gradle` de chaque
module (plugins, dépendances, bloc `android`), `gradle.properties` et le
catalogue de versions — sans jamais exécuter de code de script. `forge.json`
n'est plus lu qu'en repli (déprécié depuis v0.3.0, retrait à la v0.5.0) et
sert de test de parité aux exemples.

## `build/` — les sorties, une arborescence par module

Chaque module `<module>` reçoit **son propre sous-répertoire** de sorties,
indépendant de son type :

```
build/
├── core/                            ← un module java-library Kotlin+Java
│   ├── classes/                     ← .class de compileKotlin PUIS compileJava
│   │   └── demo/…
│   ├── libs/core.jar                ← l'artefact du module (jar, aplati pour libs:core)
│   ├── resolved/                    ← ce que la résolution Maven a tranché
│   │   ├── classpath.json           ← classpath de compilation + exécution
│   │   ├── classpath-test.json      ← classpath DU SOURCE SET DE TEST
│   │   └── classpath-processors.json ← chemin des processeurs d'annotations
│   ├── testClasses/                 ← .class des tests
│   └── test-results/                ← résultats de l'exécution des tests
│
├── data/                            ← une android-library Java avec Room
│   ├── classes/                     ← vos .class + les .class GÉNÉRÉS
│   │   └── demo/data/AppDatabase_Impl.class, UserDao_Impl.class…
│   ├── generated/sources/annotations/ ← sources générées par l'apt, lisibles
│   │   └── demo/data/AppDatabase_Impl.java
│   ├── libs/data.jar
│   └── resolved/…
│
├── db/                              ← une android-library KOTLIN avec Room (KSP)
│   ├── classes/                     ← vos .class + les .class GÉNÉRÉS
│   │   └── demo/db/AppDatabase_Impl.class…
│   ├── generated/sources/ksp/       ← sources générées par KSP (v0.4.4)
│   │   ├── kotlin/demo/db/AppDatabase_Impl.kt, UserDao_Impl.kt…
│   │   └── java/, resources/        ← (les processeurs Java ou à ressources)
│   ├── generated/ksp-état/           ← caches + classes du frontal — HORS sources
│   ├── libs/db.jar
│   └── resolved/classpath-ksp.json  ← chemin des processeurs KSP (jamais classpath)
│
└── app/                             ← l'application Android
    ├── generated/r/                 ← le R.java du module (résolution aapt2)
    ├── classes/                     ← classes du module (R + BuildConfig + vôtres)
    ├── compiled/, linked/, merged/  ← étapes aapt2 : compilé → lié → fusionné
    ├── dex/, dex-input/             ← dexage (d8), entrées de seaux
    ├── packaged/unsigned.apk        ← APK assemblé, avant signature
    ├── outputs/app-debug.apk        ← l'APK SIGNÉ (le livrable)
    └── resolved/…
```

Règles :

- **Tout disparaît sans dommage.** `build/` est jetable — `forge clean`
  l'efface, le prochain build reconstruit ce qui manque (les empreintes
  décident ce qui est `À JOUR`, `DU CACHE` ou à refaire).
- **Les classes générées rejoignent les vôtres.** Le code d'un processeur
  d'annotations (`annotationProcessor`, v0.4.3) est compilé DANS
  `classes/` — comme javac ; ses SOURCES restent consultables sous
  `generated/sources/annotations/`. Pareil pour KSP (`ksp`, v0.4.4) : la
  tâche `<module>:kspKotlin` précède les compilations et ses sources
  générées vivent sous `generated/sources/ksp/{kotlin,java,resources}` —
  la racine collectée par la compilation jointe (les `.kt` générés
  compilent comme les vôtres, les `.java` générés compilent par ECJ) ; les
  caches du frontal vivent à part (`generated/ksp-état/`), jamais
  collectés comme sources.
- **La résolution est un fichier, pas un secret.** `resolved/*.json` dit
  exactement quels jars (et quels AAR explosés) composent chaque classpath —
  c'est aussi l'entrée d'empreinte : changer une version de dépendance
  recompile ce qui en dépend.

## `.forge/` — l'état du moteur, ce qui le fait aller vite

```
.forge/
├── state/                 ← le magasin d'EMPREINTES (D-12) : l'oracle à jour
│                             de chaque tâche (entrées hachées, sorties, version
│                             du code) — ce qui rend le build incrémental
├── deps/                  ← la réplique Maven locale : chaque artefact téléchargé
│   │                         (groupe/artefact/version/, AAR explosés à côté)
├── résolutions/           ← cache de résultats de résolution : re-resoudre un
│                             graphe identique relit, sans réseau
├── model/                 ← le modèle DÉRIVÉ des scripts Gradle (cache jetable,
│   │                         jamais une source) : <sha256>.json + .warnings.txt
│                             (le journal d'import, localisé fichier:ligne:colonne)
├── dex/                   ← seaux de dex PAR CONTENU : les bibliothèques déjà
│                             dexées d'un build précédent se reprennent telles quelles
├── traces/                ← la trace JSON du dernier build (post-mortem, atomique)
└── debug-key.forge        ← la clé de signature de DÉBOGAGE du projet, générée
                              à la première signature d'APK (jamais une vraie clé)
```

Règles :

- **`.forge/` survit aux builds** — c'est lui qui rend le deuxième build
  rapide (empreintes, réplique, seaux de dex) — mais il reste SUPPRIMABLE :
  un `.forge/` perdu ne casse rien, il se reconstruit (téléchargements en
  plus).
- **Le nom vient du moteur de référence** : Gradle tient le même état dans
  `.gradle/` (numéros de version, verrous, caches de configuration) — Forge
  tient le sien dans `.forge/`, et les sorties restent dans `build/` des deux
  côtés. Un projet peut être construit par les DEUX sans collision :
  Forge n'écrit jamais dans `.gradle/`, Gradle n'écrit jamais dans `.forge/`.
- **Les caches partagés (D-18)** : quand le moteur est installé sur
  l'appareil, réplique Maven, résultats de résolution et seaux de dex
  déménagent sous le répertoire du moteur (`cache/`) — une réimportation de
  projet ne les perd plus, deux projets se les partagent.

## Les sources — la vôtre, conventions Gradle

```
<module>/
├── build.gradle(.kts)
└── src/
    ├── main/
    │   ├── java/          ← Java (et le Java d'un module Kotlin : joint)
    │   ├── kotlin/        ← Kotlin (compileKotlin précède compileJava)
    │   ├── res/           ← ressources Android (aapt2)
    │   └── AndroidManifest.xml
    └── test/              ← le source set de TEST (dépendances propres,
        ├── java/          ←   classpath séparé, tâches compileTestJava/test)
        ├── kotlin/
        └── resources/
```

Un module Kotlin et Java **cohabite** : `compileKotlin` compile le `.kt`
d'abord, en résolution jointe (les `.java` du module sont PARSÉS pour la
résolution de symboles), puis `compileJava` compile le Java CONTRE les
classes Kotlin fraîches — les deux écrits dans le même `classes/`, le jar et
les modules aval n'y voient qu'un seul module.

## Le graphe d'un build (tâches par type de module)

```
java-library      : resolveDependencies → compileKotlin? → compileJava → jar
                                            ↘ compileTestKotlin? ↘ compileTestJava ↘ test

android-library   : resolveDependencies → [generateBuildConfig] → compileKotlin?
                                                      → compileJava (android.jar + apt) → jar

application       : resolveDependencies → processResources (aapt2, R.java)
                  → [generateBuildConfig] → [generateViewBinding]
                  → compileKotlin? → compileJava (android.jar + apt)
                  → dex (d8) → packageApk → signApk (v1+v2, clé de débogage)
```

Les agrégats (`assemble`, `build`, `test`, `clean`) ferment la dépendance des
tâches concernées ; une tâche dont une entrée a changé (contenu haché, D-12)
s'exécute, les autres déclarent `À JOUR` — et le décompte final le dit :
« 12 tâches : 3 exécutées, 9 à jour ».

## La pile moderne, ce qui tourne et le mur documenté

| Brique | Sous Forge |
|---|---|
| Kotlin + Java mélangés | fonctionne (compilation jointe) |
| Compose | fonctionne (sonde de classpath → plugin compilateur) |
| Room **en Java** | fonctionne — `annotationProcessor` exécuté (v0.4.3) |
| Dagger **en Java** | fonctionne — `annotationProcessor` exécuté (v0.4.3) |
| Hilt / kapt / KSP (Kotlin) | **mur honnête** : lus, jamais exécutés — la compilation du module échoue d'un message qui cite les processeurs, pas d'un mur de références non résolues (voir `docs/limites-et-suite.md`) |
| apt sur l'appareil | **mur honnête** : l'API `java.compiler` est absente du runtime Android — le traitement s'exécute sur la JVM de développement |

Un mot sur ECJ et les types référencés : le compilateur d'Eclipse COMPLÈTE
les types qu'un projet utilise (javac, lui, est paresseux) — une classe
référençant `androidx.lifecycle.LiveData` dans sa signature doit la voir au
classpath : un projet réel sous Forge déclare donc la dépendance
explicitement, même quand Gradle s'en passe. C'est le cas de l'exemple
`application-moderne` (Room + `lifecycle-livedata-core`).

## En résumé

| Emplacement | Nature | Supprimable ? |
|---|---|---|
| `<module>/src/…` | vos sources | c'est votre projet |
| `build/<module>/classes` | sorties de compilation | oui, recréé |
| `build/<module>/generated` | code généré (R, apt, BuildConfig) | oui, régénéré |
| `build/<module>/libs`, `outputs` | artefacts (jar, APK signé) | oui, reconstruits |
| `build/<module>/resolved` | classpaths tranchés | oui, re-résolus |
| `.forge/state` | empreintes (incrémentalité) | oui, rebuild lent |
| `.forge/deps` | réplique Maven | oui, re-téléchargé |
| `.forge/model` | modèle dérivé + journal d'import | oui, ré-analysé |
| `.forge/traces` | trace du dernier build | oui |
| `.forge/debug-key.forge` | clé de débogage | oui (régénérée, autre clé) |
