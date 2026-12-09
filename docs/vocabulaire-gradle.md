# Vocabulaire Gradle — l'audit qui fonde le renommage (D-44)

*Mission « Forge parle Gradle », 2026-12-09. Ce document est le point de vérité du
renommage : chaque ligne ci-dessous est **vérifiée** sur une sortie réelle de Gradle
(Gradle **8.10.2**, AGP **8.5.2**, Kotlin **2.2.10**, KSP **2.2.10-2.0.2**, Hilt
**2.56.2** — les versions du dépôt et de l'exemple `kotlin-hilt`), exécutée sur la
machine de développement de cette mission. Tout ce qui n'a PAS pu être vérifié est
marqué **non vérifié** — jamais un nom inventé présenté comme un fait.*

**Méthode.** Trois captures, archivées avec le patch de la mission :

1. `./gradlew tasks --all` du dépôt forge lui-même (projet JVM/Kotlin réel — le
   vocabulaire du plugin Java + Kotlin JVM, et les tâches d'aide) ;
2. un projet de vérification minimal (`com.android.application` + Kotlin Android +
   KSP + Hilt, même wrapper, même SDK) : `tasks --all`, un build complet, un build
   à jour, un échec de compilation, `--dry-run`, `dependencies`, `help` ;
3. les documentations officielles citées en pied de document.

---

## 1. Tâches — Forge (avant) → Gradle/AGP (vérifié)

### 1.1 Modules Android (`application`)

Le périmètre d'un module Android Forge est la **variante debug** (une seule ; la
chaîne release existe : `assembleRelease`, `minifyReleaseWithR8`, `bundleRelease`).
AGP qualifie donc chaque tâche du nom de la variante.

| Forge (avant) | Gradle / AGP (vérifié) | Preuve (sortie réelle) |
| --- | --- | --- |
| `resolveDependencies` | **aucune tâche équivalente** : la résolution est implicite (elle vit dans les entrées de chaque tâche). Les rapports s'obtiennent par `dependencies` / `dependencyInsight` (tâches d'aide, §4) | `tasks --all` du dépôt : aucune tâche de résolution |
| `processResources` (aapt2) | **`processDebugResources`** ; le manifeste : `processDebugMainManifest`, `processDebugManifest` ; la fusion des ressources : `mergeDebugResources`. En Gradle, `processResources` = les ressources **Java** d'un module JVM : collision de sens, tranchée | build réel : `> Task :app:processDebugResources` |
| `generateBuildConfig` | **`generateDebugBuildConfig`** | `tasks --all` + build réel (option `buildFeatures.buildConfig`) |
| `generateViewBinding` | `generateDebugViewBinding` — **non vérifié** (l'exemple de vérification n'active pas viewBinding ; nom inféré du schéma `<verbe><Variante><Capitalisé>` constaté sur `generateDebugBuildConfig`, `generateDebugResValues`) — marqué tel quel | — |
| `kspKotlin` | **`kspDebugKotlin`** | build réel : `> Task :app:kspDebugKotlin` |
| `compileKotlin` | **`compileDebugKotlin`** — « Compiles the debug kotlin. » | build réel |
| `compileJava` | **`compileDebugJavaWithJavac`** | build réel |
| `rewriteHilt` | **`hiltAggregateDepsDebug`** puis **`hiltJavaCompileDebug`** (le plugin Hilt crée les deux ; elles courent APRÈS les compilations, avant le dex) | build réel : `> Task :app:hiltAggregateDepsDebug`, `> Task :app:hiltJavaCompileDebug` |
| `dex` | **`dexBuilderDebug`** (dexe les classes du module) ; **`mergeDexDebug` n'existe PAS** en AGP 8.5.2 : le merge debug est scindé en `mergeExtDexDebug` / `mergeLibDexDebug` / `mergeProjectDexDebug` (seul `mergeDexRelease` existe) | `tasks --all` + build réel |
| `packageApk` | **`packageDebug`** — et AGP **signe DANS** `packageDebug` (plus `validateSigningDebug`, pas de tâche de signature séparée) | build réel |
| `signApk` | *(absorbé par `packageDebug` — voir ci-dessus)* | build réel |
| `compileTestKotlin` | **`compileDebugUnitTestKotlin`** — non vérifié sur build réel (pas de test Kotlin dans le projet de vérification) ; le schème `<étape><Variante>UnitTest` est constaté sur `compileDebugUnitTestJavaWithJavac` et `testDebugUnitTest` | `tasks --all` |
| `compileTestJava` | **`compileDebugUnitTestJavaWithJavac`** | `tasks --all` |
| `test` | **`testDebugUnitTest`** — « Run unit tests for the debug build. » | `tasks --all` |
| `minifyRelease` | `minifyReleaseWithR8` — déjà le nom Forge (`minifyReleaseWithR8`) ✓ | `tasks --all` du dépôt |
| `processResourcesRelease` | `processReleaseResources` ✓ (le schème Forge « suffixeRelease » est déjà le bon) | `tasks --all` |
| `packageRelease` / `signRelease` / `bundleRelease` | `packageRelease` / `packageRelease` (signature dedans) / `bundleRelease` ✓ | `tasks --all` |

### 1.2 Modules JVM (`java-library`)

Les noms des plugins Java/Kotlin de Gradle — SANS variante :

| Forge | Gradle (vérifié, `tasks --all` du dépôt) |
| --- | --- |
| `resolveDependencies` | aucune (implicite — cf. §1.1) |
| `compileKotlin` | `compileKotlin` — « Compiles the compilation 'main' in target ''. » ✓ inchangé |
| `compileJava` | `compileJava` ✓ inchangé |
| `compileTestKotlin` | `compileTestKotlin` ✓ inchangé |
| `compileTestJava` | `compileTestJava` ✓ inchangé |
| `test` | `test` — « Runs the test suite. » ✓ inchangé |
| `jar` | `jar` ✓ inchangé |
| `processResources` | `processResources` (ressources **Java** — le sens Gradle, qui est aussi celui de Forge pour un module JVM) ✓ |

### 1.3 Cycle de vie et agrégats

| Forge | Gradle (vérifié) |
| --- | --- |
| `assemble`, `build`, `clean`, `check`, `classes` | identiques ✓ (dépôt : `assemble`, `build`, `clean`, `check`, `classes`) |
| — | **`testClasses`** — « Assembles test classes. » (dépôt : présent sur chaque module JVM) |
| — | **`tasks`** (`--all` : liste complète), **`help`**, **`projects`**, **`properties`**, **`dependencies`**, **`dependencyInsight`**, `buildEnvironment`, `outgoingVariants`, `components` [obsolète], `buildDependents`, `buildNeeded` |
| `assembleDebug` (alias existant) | `assembleDebug` ✓ — « Assembles main output for variant debug » (vérifié : le vrai existe sur le module `:app` du dépôt) |
| — | **`installDebug`** — « Installs the Debug build. » (vérifié : la tâche EXISTE côté AGP — c'est une tâche d'installation qui exige un appareil branché à `adb` ; le « non-écart » de la comparaison REF-174 était fondé sur la mauvaise référence) |
| `bundleRelease` | `bundleRelease` ✓ |
| — | `lint` — « Runs lint on the default variant. », `lintDebug` — « Print text output from the corresponding lint report task » (l'analyse : `lintReportDebug` / `lintAnalyzeDebug`) |

**Flavors et AAR terminal** : réexaminés sur l'autorité Gradle/AGP (la comparaison
REF-174 mesurait un AUTRE IDE mobile, pas Gradle). Flavors : le schème AGP est
`<tâche><Flavor><BuildType>` (`assembleFullDebug`, `compileFullDebugKotlin`…) —
une **analyse chiffrée** (coût, protocole, modèle) est livrée dans
`docs/limites-et-suite.md`, pas d'implémentation sans accord. AAR : la tâche
AGP vérifiée est `bundleDebugAar` — **non vérifiée** sur build réel (aucune
android-library dans le projet de vérification), le nom est celui de la
documentation AGP ; analyse chiffrée livrée au même endroit.

### 1.4 Le chemin des tâches

Vérifié : Gradle écrit **`:app:compileDebugKotlin`** (deux-points initial, le
chemin complet du projet). Un nom sans préfixe (`compileDebugKotlin`) désigne la
tâche du projet courant. Décision D-44 : Forge **accepte les deux formes** en
entrée (le nom nu résout contre le module demandé) et **affiche le chemin
complet** `:app:…` dans la console et le répertoire.

---

## 2. Statuts d'une tâche (badges)

Vérifiés sur les builds réels (console `plain`) :

| Badge Gradle | Sens (constaté) | Équivalent Forge (avant → après) |
| --- | --- | --- |
| *(rien)* | la tâche a travaillé | *(rien)* ✓ |
| `UP-TO-DATE` | entrées inchangées, rien à faire | `À JOUR` ✓ |
| `FROM-CACHE` | sortie relue du cache | `DU CACHE` ✓ |
| `NO-SOURCE` | aucune source à traiter | `SANS SOURCE` ✓ |
| `SKIPPED` | `onlyIf` faux, `-x`, dry-run. **Après un échec, les tâches jamais lancées ne s'affichent PAS** (constaté : l'échec de `checkDebugAarMetadata` n'a listé AUCUNE dépendante, le décompte dit « 2 actionable tasks: 2 executed ») | `SAUTÉE` — sémantique à aligner : les bloquées transitives ne sont plus affichées ni comptées |
| `FAILED` | la tâche a échoué | `ÉCHOUÉE` ✓ |

**Une seule ligne par tâche** (constaté) : en console `plain`, la ligne
`> Task :app:x` apparaît à l'**issue** de la tâche, badge au bout si l'issue
n'est pas un succès exécuté ; les lignes de la tâche (diagnostics `e:`,
téléchargements) vivent SOUS cette ligne. Rien au démarrage.

**Décompte final** (constaté) : `N actionable tasks: X executed, Y up-to-date`
— la ligne n'apparaît **pas** quand tout a été exécuté (premier build), apparaît
dès qu'une tâche n'a pas travaillé ; `skipped (non-actionable)` s'affiche quand
des tâches sont sautées ; les jamais-lancées-d'un-échec ne comptent PAS.

---

## 3. Options de ligne de build

| Option Gradle | Sémantique (doc. officielle + comportement constaté) | Forge avant |
| --- | --- | --- |
| `--rerun-tasks` | ignore toutes les sorties à jour, tout re-exécute | absente |
| `--continue` | continue après un échec pour exécuter les branches indépendantes | absente (l'exécuteur laisse déjà finir les branches indépendantes — sans le flag, Gradle ARRÊTE à la première failure : Forge doit aligner son défaut) |
| `--dry-run` / `-m` | construit le graphe, exécute rien : chaque tâche affichée `:app:x SKIPPED` (constaté — sans préfixe `> Task`), verdict « BUILD SUCCESSFUL » | absente |
| `-x <tâche>` / `--exclude-task` | retire la tâche (et ses dépendantes orphelines) du graphe : elles deviennent `SKIPPED` | absente |
| `--tests <filtre>` | filtre les tests exécutés | absente |
| `--console=plain\|rich\|auto` | plain : une ligne par tâche à l'issue ; rich : en-tête au démarrage, badge réécrit à l'issue | absente (le comportement actuel de Forge = rich, sans le dire) |
| `--profile` | rapport HTML de performance du build | absente (le moteur a déjà la trace JSON + les compteurs de tâches) |
| `--refresh-dependencies` | ✓ déjà livré (protocole 10) | ✓ |
| `-q` / `-i` / `-d` (`--quiet`…) | ✓ déjà livré (`consoleLevel`, protocole 4) | ✓ |

---

## 4. Rapports d'aide (vérifiés sur sortie réelle)

- `help` : message d'accueil + « To see a list of available tasks, run gradlew
  tasks » + « To see more detail about a task, run gradlew help --task <task> ».
- `tasks` : groupes (`Build tasks`, `Build Setup tasks`, `Help tasks`,
  `Verification tasks`, `Other tasks`…), une ligne par tâche
  `nom - description`.
- `dependencies` : en-tête du projet, puis par configuration un arbre
  `+--- groupe:artefact:version`, `(*)` = déjà développé, `(c)` = contrainte.
- `dependencyInsight --dependency <nom> --configuration <conf>` : pourquoi
  cette version, qui la demande (chaîne de demandeurs).
- `projects` : l'arbre des sous-projets ; `properties` : les propriétés du
  projet.

---

## 5. Console — le format exact constaté

```
> Task :app:kspDebugKotlin

> Task :app:compileDebugKotlin FAILED
e: file:///chemin/Casse.kt:1:22 Unresolved reference 'Inexistant'.

FAILURE: Build failed with an exception.

* What went wrong:
Execution failed for task ':app:compileDebugKotlin'.
> A failure occurred while executing …

* Try:
> Run with --stacktrace option to get the stack trace.
> Run with --info or --debug option to get more log output.
> Run with --scan option to get full insights.
> Get more help at https://help.gradle.org.

BUILD FAILED in 19s
16 actionable tasks: 2 executed, 14 up-to-date
```

- diagnostics Kotlin : `e: file:///<chemin absolu>:<ligne>:<colonne> message`
  (descripteur `w:` pour les avertissements) ;
- verdict : `BUILD SUCCESSFUL in 14s` / `BUILD FAILED in 19s` — la tâche
  fautive vit dans le bloc `* What went wrong`, PAS dans la ligne de verdict ;
- les détails de raisonnement d'up-to-date (`Task :app:x is not up-to-date
  because …`) : niveau `--info` uniquement (constaté en exécutant `--info`).

---

## 6. Ce qui reste « non vérifié »

- `generateDebugViewBinding`, `compileDebugUnitTestKotlin`,
  `bundleDebugAar` : noms cohérents avec les schèmes constatés mais non
  observés sur un build réel de cette mission — à vérifier au premier projet
  concerné ;
- les badges d'annulation (`buildCancelled`) : aucun équivalent Gradle (Gradle
  n'annule pas une tâche en cours par option) — vocabulaire propre à Forge,
  assumé ;
- `lintVitalRelease` et la famille `lintReport*` : constatés dans `tasks
  --all` mais leur sémantique fine (rapport texte vs analyse) n'a pas été
  exécutée.

---

## Sources

- Sorties réelles exécutées pour cette mission (Gradle 8.10.2, JDK Temurin 17) :
  `./gradlew tasks --all` du dépôt forge ; projet de vérification AGP 8.5.2 +
  Kotlin 2.2.10 + KSP 2.2.10-2.0.2 + Hilt 2.56.2 : `tasks --all`, `assembleDebug`
  (x2 : froid, à jour), échec de `compileDebugKotlin`, `--dry-run`,
  `dependencies`, `help`. Les transcriptions brutes accompagnent le patch
  (fichiers `verification-*.txt` de la mission).
- Documentation officielle : référence des options de ligne de commande
  (docs.gradle.org — `--continue`, `--rerun-tasks`, `-m`, `-x`, `--tests`,
  `--console`, `--profile`) et guide des tâches de build AGP
  (developer.android.com — le cycle `assembleDebug`).
