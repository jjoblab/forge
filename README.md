# Forge

**Forge** est un moteur de build Android/Java qui tourne entièrement sur l'appareil (ART), sans
daemon Gradle et sans ordinateur : compilation, traitement des ressources, dex, packaging et
signature d'APK se font sur le téléphone lui-même.

Forge est développé en **Java 17** (identifiants en anglais, commentaires et documents en français),
avec `minSdk 28` pour l'application hôte.

## Architecture : une coquille + un moteur téléchargeable

L'application est une **coquille** : interface, gestion des projets et des fichiers, assistant
d'installation, client du moteur. Elle ne contient **aucune** logique de build, aucun compilateur,
aucun dexeur, aucun binaire d'outil.

Le **moteur** est un paquet versionné, téléchargé puis installé dans le stockage privé de
l'application à la première utilisation, et exécuté dans un **processus séparé** : un crash ou un
manque de mémoire pendant un build ne fait jamais tomber l'interface. L'expérience visée est celle
d'un environnement de développement que l'on installe composant par composant (compilateur Java,
dexeur, signature, `aapt2`, plateformes Android), que l'on peut mettre à jour, réparer ou
désinstaller.

La conception détaillée (manifeste signé, vérification d'intégrité et d'authenticité, installation
atomique, contrat application ↔ moteur) est décrite dans la documentation.

## Structure du dépôt

| Répertoire | Rôle |
|---|---|
| `app/` | La coquille : interface Android, gestion des projets, assistant d'installation. |
| `api/` | Le contrat partagé application ↔ moteur : minimal, stable, versionné. |
| `json/` | Lecture/écriture JSON strictes, sans dépendance (manifeste, état, `forge.json`). |
| `client/` | Supervision du moteur : lancement de VM, poignée de main, reconnexion. |
| `setup/` | Logique d'installation et de mise à jour du moteur, testable sans interface. |
| `engine/` | Le moteur : cœur, pipelines Java et Android. Construit comme artefact téléchargeable. |
| `bench/` | Le banc de performances (chantier 0 de la feuille de route) : scénarios S1-S7, rapports comparables. |
| `fidelity/` | Le banc de fidélité face à Gradle (chantier 5) : corpus de projets open source figés, comparaison d'APK, tableau de bord. |
| `examples/` | Projets d'exemple construits par le moteur (scripts Gradle source du modèle, `forge.json` en test de parité — D-24). |
| `tools/` | Scripts de packaging, de publication et hooks de contrôle locaux. |
| `docs/` | Analyse, revue, conception et suivi du projet. |

## Documentation

- [`docs/analyse-moteur-build.md`](docs/analyse-moteur-build.md) — cartographie du moteur de
  référence qui a servi de point de départ (Phases 0-1).
- [`docs/revue-moteur-build.md`](docs/revue-moteur-build.md) — revue critique du moteur de
  référence : sécurité, performance, correction, maintenabilité (Phase 2).
- [`docs/conception.md`](docs/conception.md) — architecture cible et décisions justifiées
  D-01..D-12, améliorations priorisées, ordre d'implémentation (Phase 3).
- [`docs/distribution.md`](docs/distribution.md) — politiques de distribution (magasins,
  hors magasin, clés, licences) (Phase 3).
- [`docs/REFERENCES.md`](docs/REFERENCES.md) — registre des références `REF-xxx` (seul fichier du
  dépôt autorisé à citer le moteur de référence).
- [`docs/limites-et-suite.md`](docs/limites-et-suite.md) — ce qui est fait, ce qui reste, les
  hypothèses retenues.
- [`docs/performances.md`](docs/performances.md) — valeurs mesurées du banc de
  performances (chantier 0) : point de départ, historique, cibles.
- [`docs/fidelite.md`](docs/fidelite.md) — taux de compatibilité avec Gradle mesuré
  sur le corpus du banc de fidélité (chantier 5) : page GÉNÉRÉE.

## Mise en place pour contribuer

Après un clone :

```sh
./tools/setup-local.sh
```

Ce script installe les hooks git (`pre-commit`, `commit-msg`) via `core.hooksPath` et crée le
fichier local `.git/info/forbidden-terms.txt`. **Chaque contributeur doit peupler ce fichier avec
les expressions dont la présence est interdite dans le dépôt** (voir la politique de références
dans `docs/REFERENCES.md`) ; le fichier est volontairement non versionné pour que ces termes
n'apparaissent eux-mêmes dans aucun fichier du dépôt.

Les hooks refusent tout commit dont le contenu ou le message contient un terme interdit ailleurs
que dans `docs/REFERENCES.md`. La CI applique le même contrôle à chaque push (secret
`FORBIDDEN_TERMS`).

### Build et tests

Prérequis : JDK 17 et un SDK Android (plateforme 34, build-tools 34) — pointer `local.properties`
vers le SDK comme d'habitude.

```sh
./gradlew :api:test :client:test :setup:test :engine:test   # tests des modules purs (JVM)
./gradlew :app:testDebugUnitTest                            # tests de la coquille
./gradlew :app:assembleDebug                                # APK de la coquille
```

- [x] Mission « parler Gradle » (`feat/vocabulaire-gradle`, D-44, 2026-12-09) —
  vocabulaire vérifié contre Gradle/AGP réel (`docs/vocabulaire-gradle.md`) :
  noms AGP des modules Android (`compileDebugKotlin`, `packageDebug` qui SIGNE,
  `dexBuilderDebug`, `kspDebugKotlin`, `hiltJavaCompileDebug`…), noms des
  plugins JVM inchangés, ANCIENS noms acceptés en alias (coquille 0.4.12 et
  JoIDE inchangés), chemin `:app:x` accepté et affiché, console PLAIN de
  Gradle (une ligne par tâche à son issue, badges, décompte séparé, verdict
  compact, compteur d'erreurs corrigé) ; le mur KSP `java.awt` LEVÉ (frontal
  patché avant dexage, shims `jo.forge.ksppart.compat`, garde `PatchKspTest`).
  Première construction après renommage : re-exécution (invalidation unique
  des empreintes, annoncée). Les options à la Gradle
  (protocole 17 : --rerun-tasks, --continue, --dry-run/-m, -x, --tests,
  --console, --profile), testClasses et les tâches d'aide (help, tasks,
  projects, properties, dependencies), installDebug (trame INSTALL_REQUEST
  — packageDebug construit et signe, la coquille installe), rootProject.name
  lu et le dossier build/ de Gradle (resources/main, reports/tests/test)
  sont livrés — restent dependencyInsight et l'i18n du modèle
  (limites-et-suite.md, entrée 18).

## État du projet

- [x] Phase 0 — exploration du moteur de référence, épinglage du SHA, vérification de la licence.
- [x] Phase 1 — analyse complète (`docs/analyse-moteur-build.md`).
- [x] Phase 2 — revue critique (`docs/revue-moteur-build.md`).
- [x] Phase 3 — conception (`docs/conception.md`, `docs/distribution.md`).
- [x] Phase 4, étapes 1-7 — squelette Gradle, contrat `api` + moteur factice en processus
  séparé, installateur vérifié (manifeste signé, reprise, installation atomique), chargement réel, moteur de
  tâches, exécuteur borné annulable, empreintes et magasin persistant.
- [x] Phase 4, étapes 8-13 — pipeline Java (ECJ, jar déterministe), résolveur Maven
  (intégrité, conflits, hors ligne), pipeline Android jusqu'à l'**APK signé v1+v2**
  (aapt2 borné, d8, packaging déterministe), diagnostics/rédaction de secrets/trace
  exportable + écran de build dans la coquille, chaîne de publication (composants dexés,
  manifeste signé, clé de production épinglée, job CI de release), import Gradle statique.
- [x] Post-4 — assistant d'installation câblé dans la coquille (canal signé, composants
  avec tailles, progression, reprise), jonction des outils Android au moteur installé
  (`FORGE_ENGINE_DIR`), layout des composants publiés conforme à la convention
  d'installation, exemples embarqués importables sans permission, publications de
  test `v0.2.0`/`v0.2.1` (sans composants redistribuables du SDK — garde juridique ;
  `v0.2.1` signe les APK de test avec une clé d'essai stable).
- [x] Diagnostic sur appareil (`v0.2.2`) — stderr du moteur capturé en continu par le
  client (journal borné + code de sortie), rapport copiable/partageable depuis la
  coquille (journal de build, journal du moteur, dernière trace), moteurs successifs
  arrêtés (plus de VM oisives qui s'accumulent), filet de sécurité du serveur contre
  les erreurs graves avant les tâches.
- [x] Correctif d'ouverture + journal d'écroulements (`v0.2.3`) — la `v0.2.2` plantait
  à l'ouverture (boutons de journaux branchés sans `findViewById`) ; les exceptions
  non attrapées de la coquille s'écrivent maintenant dans un journal borné, exposé
  dans le rapport copiable ; garde de câblage des vues dans les tests (le plantage
  est attrapé avant l'installation, plus après).
- [x] Correctif ECJ sur ART (`v0.2.4`) — la `v0.2.3` échouait à `core:compileJava`
  sur l'appareil (`Can't find bundle … locale fr_HT`) : d8 ne convertissant que les
  classes, les ressources d'ECJ (messages, tables du parseur) étaient perdues au
  dexage ; les jars dexés les conservent maintenant à côté du dex (servies par le
  classloader d'ART), manifeste et signatures d'origine écartés, `about.html` (notice
  EPL-2.0) conservé.
- [x] Code de sortie honnête (`v0.2.5`) — le rapport disait « code de sortie :
  inconnu » d'un moteur à l'arrêt : `codeSortie()` se guérit seul (sentinelle muette
  = `waitFor` immédiat), la mort du moteur se publie hors de la file mono-fil (elle
  retardait l'arrêt du moteur qu'elle attendait), et un canal fermé sans code
  s'affiche comme tel.
- [x] API `java.compiler` sur ART (`v0.2.6`) — la `v0.2.5` échouait à
  `core:compileJava` (`Failed resolution of: Ljavax/lang/model/SourceVersion;`) :
  Android n'embarque pas ce module ; le composant `java-compiler` embarque l'API
  extraite de la JVM d'assemblage, `SourceVersion` réécrit pour ART.
- [x] Outils Android distribués, build Java complet sur appareil (`v0.2.7`-`v0.2.8`)
  — `platform-34` (android.jar) puis `aapt2-arm64-v8a` (prébuilt ReVanced, aligné
  16 Ko) publiés ; `multi-modules-java` construit de bout en bout sur l'appareil ;
  la chaîne Android validée jusqu'à `packageApk` ; le journal du build porte son
  verdict final.
- [x] Économie de données mobiles + signature pure Java (`v0.2.9`) — cache de
  composants par empreinte de contenu (un contenu inchangé ne se re-télécharge
  JAMAIS, liens durs depuis le cache), versions d'outils dérivées du contenu, release
  GitHub pérenne « outils » ; et la clé de signature de débogage est générée en pur
  Java (`keytool` est absent d'ART — le crash `app:signApk` de la `v0.2.8` est
  corrigé).
- [x] Kotlin sur JVM, composant `kotlin-compiler` expérimental (`v0.2.9`) — champ
  `language` du modèle, tâche `compileKotlin` avant `compileJava` (même répertoire de
  classes, le Java voit le Kotlin), diagnostics structurés, exemple `kotlin-simple`
  (mixte Kotlin+Java) ; composant dexé multi-dex (~19 Mo, 6 dex : l'embarquable +
  dépendances runtime de son POM), validé sur JVM, audit ART à mener.
- [x] APK signé sur appareil (`v0.2.9`, rapport du 2026-11-21) — `application-android`
  construit de bout en bout sur ART : 9 tâches en 3155 ms, `signApk` compris (APK v1+v2,
  clé de débogage en pur Java — le crash keytool est mort).
- [x] POM sûrs sur ART (`v0.2.10`) — le parseur POM durcissait son DOM par des
  fonctionnalités Xerces absentes d'ART, et la première dépendance Maven d'un build
  appareil (`kotlin-stdlib`, exemple `kotlin-simple`) tuait `resolveDependencies` :
  DOCTYPE rejeté par scan du prologue (portable, même position que Maven),
  durcissement au mieux (motif `runCatching` de la référence), diagnostic honnête
  (invalide ≠ introuvable).
- [x] Premier `compileKotlin` sur ART corrigé + Android+Kotlin (`v0.2.11`-`v0.2.13`) — le crash
  `Resource not found: …/PathUtil.class` (rapport `v0.2.10` : le jar dexé ne porte
  plus d'entrées `.class`, le compilateur ne peut plus s'auto-localiser) est corrigé
  par arguments publics uniquement : `-kotlin-home` (répertoire existant) et
  `-Xintellij-plugin-root=` (le jar réel, qui a conservé sa configuration d'extensions
  après le dexage) — aucune passe bytecode, contrairement au moteur de référence ;
  `-no-stdlib` systématique (stdlib par Maven, absence dite par avertissement
  actionnable), `-no-jdk` sur plateforme fournie, bug de décodage d'URL jar corrigé
  (la stdlib n'était JAMAIS posée sur JVM), compilation JOINTE (le Kotlin voit le
  Java du module, `R.java` compris), Android+Kotlin admis jusqu'à l'APK signé
  (exemple `application-kotlin`, validé sur JVM avec résolution Maven réelle).
  Deux murs suivants, constatés par rapports appareil successifs et corrigés :
  le correctif `v0.2.11` n'était jamais appliqué (chemin du composant inventé —
  corrigé `v0.2.12`, la ligne « maison Kotlin » figure désormais dans le journal) ;
  puis `sun.misc.Unsafe.copyMemory`, API cachée d'ART, tuait l'initialisation du
  cœur IntelliJ embarqué (corrigé `v0.2.13` par OMBRE tolérante dans `engine.jar` —
  même paquet, dix méthodes épinglées par balayage du jar, replis CAS et tableau ;
  le composant kotlin-compiler reste octet pour octet identique, cache appareil
  préservé) ; enfin `javax.xml.stream.XMLStreamException`, StAX étant absent
  d'Android (rapport `v0.2.13`) — corrigé `v0.2.14` : le composant porte l'API
  JSR-173 standalone, son implémentation aalto, la surface javax de chargement
  (Icon, Notification*) et les shims `SwingUtilities`/`jdk.jfr` headless.
- [x] Cache de résolution, téléchargements visibles et annulables, console de build,
  sync (`v0.2.21`) — second niveau de cache à la Gradle : le RÉSULTAT de résolution
  par module est mémorisé (`.forge/résolutions/`, clé = racines + dépôts + cible +
  médiation ; les racines `-SNAPSHOT` contournent) : une résolution aux entrées
  identiques, artefacts toujours en cache, se relit SANS marche ni réseau — la tâche
  est alors rapportée `FROM_CACHE`. Chaque transfert est visible au fil de l'eau
  (événement `DownloadEvent`, avancement borné, ligne vivante dans la coquille) et
  annulable au tampon près (testé à chaque nœud de la marche). Le journal suit les
  conventions des consoles de build : une ligne par tâche avec son issue
  (`> Tâche app:compileKotlin À JOUR`), bouton de verbosité (essentiel / détaillé /
  tout) et verdict final décompté (« build réussi — 24 tâches : 5 exécutées,
  12 à jour, 2 du cache, 5 sautées »). Nouvelle trame `SYNC_BUILD` (protocole 2) et
  bouton *Synchroniser* : résolution des dépendances seule, sans compilation — un
  build suivant voit la résolution à jour. Décisions D-13 à D-15 dans
  `docs/conception.md`.
- [x] Dexage par bibliothèque, pulsation des tâches, caches partagés (`v0.2.22`) —
  le mur Compose de la `v0.2.21` refermé : la mort par signal 9 au dexage (une invocation
  d8 monolithique sur ~30 Mo de classes dans un tas de 1 024 Mo sur ART, des minutes de
  silence) devient un dexage PAR BIBLIOTHÈQUE en seaux à hash de contenu (modèle
  `DexingTransform` d'AGP) : chaque invocation d8 ne voit qu'un jar, chaque seau scellé
  SURVIT à une mort brutale (le build suivant reprend où il en était), et la fusion par
  lots produit le multidex natif. Les tâches longues pulsent (protocole 3 : nom,
  progression, temps écoulé en ligne vivante) et la réplique Maven, les résolutions et
  les seaux vivent désormais dans un cache PARTAGÉ entre projets
  (`<forgeHome>/cache/`) — réimporter un exemple ne re-télécharge plus rien.
  Décisions D-16 à D-18 dans `docs/conception.md`.
- [x] Dex final sans fusion, reprise automatique du build (`v0.2.23`) — le second mur
  Compose refermé : après la `v0.2.22`, le premier build mourait encore pendant la
  FUSION des seaux (104 s de d8 au retry réussi, à chaque build non à jour). Dès
  `minSdk 26`, chaque bibliothèque est dexée UNE FOIS en forme FINALE (d8 découpant
  seul au-delà de 64 k références) et l'assemblage multidex devient une COPIE
  renumérotée — `classes.dex` du module d'abord, puis `classes2.dex`,
  `classes3.dex`… un dex par bibliothèque, AUCUNE fusion d8. L'exactitude se vérifie
  sur les classes DÉFINIES des dex produits (lecture des `class_defs`). Et quand le
  tueur de processus d'Android 12+ fauche le moteur malgré tout, la coquille RELANCE
  elle-même le moteur et le build (3 tentatives au plus) — les caches font converger
  chaque tentative. Au passage : `packageApk` peut enfin passer `À JOUR` (le
  répertoire de dex est une entrée de répertoire, plus un « fichier non régulier »).
  Décisions D-19/D-20 dans `docs/conception.md`.
- [x] La pile moderne réelle : processeurs d'annotations exécutés (`v0.4.3`) — Room et
  Dagger en **Java** (`annotationProcessor`) sont générés et compilés par ECJ sur les
  deux chemins (frontal JVM et compilateur interne android.jar), jusqu'à l'APK signé
  (exemple `application-moderne` : Compose + Kotlin/Java mélangés + export `api`
  entre frères) ; kapt reste le mur dit honnêtement (D-27). L'épreuve a
  corrigé quatre bugs moteur au passage : un `try/finally` Java contre une
  bibliothèque de plate-forme mourait de « SANITY CHECK: Invalid opcode -88 »
  (`inlineJsrBytecode` jamais posé — depuis l'origine du compilateur interne), la
  fermeture `api` des frères manquait aux modules Android, un empaquetage Maven
  « bundle » (OSGi) était refusé à tort, et la découverte des processeurs
  héritait celle du compilateur Kotlin embarqué (javaslang, un tisseur de bytecode).
  L'architecture d'un projet construit est documentée dans
  `docs/architecture-projet.md` (`.forge/` l'état, `build/` les sorties).
- [x] **Hilt s'exécute** (`v0.4.5`, D-29) — le rôle du plugin Gradle de Hilt, tenu
  par le moteur : la tâche `<module>:rewriteHilt` permute dans une **copie** (jamais
  en place) les superclasses des classes `@AndroidEntryPoint` vers les bases
  `Hilt_` générées par KSP, redirige les appels de constructeur super (le
  vérificateur JVM refuse le seul échange d'attribut) et pose l'élément `value`
  de l'annotation (le descripteur en `CONSTANT_Utf8`, la convention des
  compilateurs réels) ; l'option `disableAndroidSuperclassValidation` est tenue
  par le moteur, pas juste posée. **KSP s'exécute aussi sur l'appareil** : le
  composant `ksp` (frontal autonome dexé, `lib/ksp.jar`) est publié (les
  processeurs téléchargés y restent le mur honnête — liste bénie à venir). La
  preuve : l'exemple `kotlin-hilt` (hilt-compiler 2.56.2 réel, application +
  bibliothèque, jusqu'à l'**APK signé**). La publication est durcie au passage :
  la séquence anti-recul signée est le maximum des manifestes publiés + 1 (course
  mesurée : deux étiquettes poussées d'une commande sont traitées dans un ordre
  arbitraire), les publications sont sérialisées.
- [x] **Les AAR en surcouches aapt2** (`v0.4.6`) — correctif de l'échec appareil
  « resource 'styleable/SearchView' has a conflicting value » (MyApp2, material
  1.12.0 contre appcompat 1.7.0) : `Aapt2Tool.link` passait TOUTES les archives
  en arguments positionnels — autant de packages de BASE, et aapt2 refuse que
  deux bases déclarent la même ressource (le styleable `SearchView` existe dans
  appcompat ET material avec des attrs `android:` différents, reproductible en
  liant les deux AAR en positionnels). Désormais les archives des AAR passent en
  SURCOUCHES `-R` dans l'ordre croissant de priorité (le classpath résolu,
  inversé : les dépendances profondes d'abord, les directes en dernier — elles
  recouvrent, la même priorité que Gradle ; les surcouches s'accumulent, la
  dernière voit les attrs des précédentes), et les ressources du module
  seules restent la base positionnelle (elles recouvrent tout). La fusion des
  manifestes garde SON ordre (priorité décroissante, le premier gagne).
  Régression couverte par `Aapt2ToolTest.surcouchesBibliothequesResolventLeConflitDeStyleable`.
- [x] **Le travailleur compilateur persistant** (feuille de route, chantier 1,
  décision D-32) — ECJ, kotlinc et KSP vivent dans un processus de travail
  CHAUD à tas dédié (l'échelle du fourche : chaque marche sondée, la
  reprise descend d'un cran après une mort de mémoire) : plus de fourche
  `app_process` neuve PAR compilation ECJ sur l'appareil (1 à 3 s
  économisés par build), les compilateurs quittent le tas du moteur (pic
  mesuré à S4 kotlin-hilt : **1 058 Mo → 185 Mo** côté moteur, les
  compilateurs vivent dans le travailleur avec reprise en cas de panne),
  le cache des lecteurs de classes des jars immuables traverse les builds,
  et la PRESSION MÉMOIRE se relaie : la coquille traduit
  `onTrimMemory(TRIM_MEMORY_RUNNING_LOW)` en trame `MEMORY_PRESSURE`
  (protocole 13) — le moteur vide les caches du travailleur, ou l'arrête
  franchement (il redémarre paresseusement). Cycle de vie : démarrage
  paresseux, arrêt après 10 min d'inactivité, UNE reprise après une panne
  puis repli franc SIGNALÉ sur le chemin historique, échappatoire
  `forge.worker=off`. L'opération `TOOL` de la trace est enfin émise
  (outil, chemin chaud/froid, attente, compilation, caches). Tests :
  reprise transparente après mort en pleine compilation, deux classpaths
  sans contamination, round-trip des documents — mesures dans
  [`docs/performances.md`](docs/performances.md) (durées égales sur la
  machine de développement où la compilation était déjà en processus ;
  le gain de durée vise l'appareil).
- [x] **Compilation incrémentale Java, Kotlin et KSP** (chantier 2, D-33) — l'état
  incrémental d'ECJ (sélection des unités, fermeture transitive des dépendances,
  équivalence prouvée au bit près), le runner du compilateur Kotlin officiel en
  incrémental, la génération KSP incrémentale par le frontal officiel.
- [x] **L'évitement de compilation entre modules, le pacte d'ABI** (chantier 3) — un
  frère dont l'ABI (signatures publiques) ne change pas ne recompile PAS ses
  consommateurs : S3 (une modification de corps dans l'application) mesuré à
  ~185 ms de tâches exécutées.
- [x] **Le dex et l'APK incrémentaux** (chantier 4, D-34) — le dexage PAR CLASSE du
  programme (seules les classes modifiées repassent par d8), la MISE À JOUR SUR
  PLACE de l'APK (une entrée de même contenu est RECOPIÉE BRUTE — octets
  compressés d'origine, sans décompression) : l'index d'entrées
  (`unsigned.apk.index`) mémorise empreinte, méthode et position.
- [x] **Le cache distant de bibliothèques précompilées** (chantier 6, D-36) — les dex
  des bibliothèques Maven (clé de contenu, minSdk ≥ 26) servis par un dépôt HTTP
  SIGNÉ Ed25519, vérifiés de bout en bout (source + contenu, 404 gratuit) ;
  S1 application-compose à caches froids mesuré **3,53× plus vite** (426 → 121 s).
- [x] **Le chemin de publication** (chantier 7, D-37) — la variante RELEASE complète :
  `buildTypes.release` lu au modèle (minifyEnabled, proguardFiles,
  signingConfig — les mots de passe par l'ENVIRONNEMENT, jamais dans le
  modèle), la minification R8 avec les règles du manifeste + les défauts AGP
  embarqués + les règles CONSOMMATEUR des AAR, le trio
  `outputs/mapping/release/` (mapping, seeds, usage), l'empaquetage et la
  signature release, le bundle AAB (`assembleRelease`, `bundleRelease` dans le
  champ *Tâches demandées* de la coquille).
- [x] **Forge, fournisseur de l'espace de travail pour l'éditeur** (chantier 8, D-38,
  protocole 15) — les demandes `workspace/open` (le modèle vu par l'éditeur),
  `workspace/classpath`, `workspace/android`, `workspace/prepare`,
  `workspace/analyzeKotlin` (< 1 s en état stable, le compilateur K2 en
  travailleur chaud) : un IDE (JoIDE ; code-lsp historique) consomme Forge comme
  bibliothèque versionnée pour l'analyse, sans recompiler. **Remplacé en partie
  par la mission forge-lsp** : la suite vit dans `jjoblab/forge-lsp` (l'émission
  du modèle `workspace.json` = partie I-B, lot L10).
- [x] **Le déploiement sans réinstallation** (chantier 9, D-39/D-40) — le PLAN
  D'INSTALLATION (à jour → rien à faire ; dex seuls changés → la voie rapide ;
  structurel → complet), la RÉINSTALLATION SILENCIEUSE (Android 12+ : le système
  arbitre, la coquille installeur d'enregistrement), et L'ÉCHANGE DE CODE À
  CHAUD : une bibliothèque injectée aux APK debug seuls (fournisseur du
  manifeste fusionné + agent JVMTI `libforgeswap.so` en quatre ABI) reçoit les
  dex changés et redéfinit les classes par `RedefineClasses` — un corps de
  méthode modifié devient visible SANS réinstaller, SANS relancer l'activité
  (les limites d'Apply Changes restent : corps de méthode seulement).
- [x] **Les plugins compilateur Kotlin `serialization` et `parcelize`** (chantier 10,
  D-41) — les jars compilateur `kotlin-serialization-compiler-plugin-embeddable` et
  `kotlin-parcelize-compiler` sont LIVRÉS avec le moteur (dexés comme le plugin
  Compose, versions VERROUILLÉES sur le compilateur — vérifiées à l'assemblage et
  par la CI), activés par DÉCLARATION dans `plugins { … }` (le comportement du
  plugin Gradle, les deux identifiants de parcelize menant au même plugin) ; le
  runtime `kotlin-parcelize-runtime` est ajouté automatiquement en `compileOnly`,
  comme le fait le plugin Gradle. Les exemples `application-serialization` et
  `application-parcelize` (avec l'aller-retour JSON en vrai test Jupiter et le
  `@Parcelize` jusqu'à l'APK signé) rejoignent le corpus du banc de fidélité.
- [x] **Le module `ecj-art` : Forge possède et publie son propre patch ECJ pour ART**
  (mission forge-lsp, partie I-A, D-42) — le patcheur (ASM 9.7, shims
  `jo.forge.ecjart.compat`, liste de shims versionnée, registre EPL-2.0 embarqué)
  vit dans le dépôt comme module AUTONOME ; le moteur consomme le jar local
  (`ecj-3.40.0-art.jar`), plus AUCUNE coordonnée externe (le dépôt JitPack est
  retiré du build) ; l'artefact `jo.forge:ecj-art:3.40.0-1` est publié
  (mavenLocal + JitPack) et consommé par `engine-java` du dépôt forge-lsp ;
  test d'équivalence (bytecode octet pour octet, mêmes diagnostics que l'ECJ
  amont) et projet de fumée CI (`tools/fumee-ecj-art/`).

- [ ] Vérification sur appareil réel (ART) — reste : installation PackageInstaller de
  l'APK produit, validation appareil du `compileKotlin` corrigé (`kotlin-simple`,
  puis `application-kotlin`) ; procédure dans `docs/limites-et-suite.md`.

## Tester sur un appareil

Depuis la publication [`v0.2.14`](https://github.com/jjoblab/forge/releases/latest) :

1. **Coquille** : installez l'APK joint à la version (chargement latéral ; clé d'essai
   stable — les versions de test successives s'installent l'une sur l'autre).
2. **Moteur** : dans l'application, section *Installation du moteur* — le canal par
   défaut (version GitHub la plus récente) charge le manifeste signé (vérifié contre
   la clé épinglée dans la coquille), affiche les composants avec tailles, puis
   télécharge (reprise en cas de coupure) et installe le moteur en lecture seule.
   Depuis la `v0.2.9`, un contenu déjà téléchargé ne passe PLUS par le réseau (cache
   par empreinte de contenu : la mise à jour `v0.2.13` → `v0.2.14` ne re-télécharge que
   le cœur ~0,1 Mo et le composant Kotlin ~19,3 Mo — StAX et surface javax y vivent
   désormais ; compilateurs Java, plateforme et aapt2 sont liés localement) ; le
   composant `kotlin-compiler` (~19,3 Mo) est proposé, expérimental sur ART.
3. **Premier build** : bouton *Importer les projets d'exemple* puis *Construire* —
   l'exemple Java se compile sur l'appareil par ECJ dans le processus moteur
   (`app_process`) ; un second build est presque entièrement *à jour*. L'exemple
   `application-android` est VALIDÉ de bout en bout (APK signé v1+v2, rapport
   `v0.2.9`) ; l'exemple `kotlin-simple` (Kotlin+Java mélangés, `compileKotlin`
   puis `compileJava`) est corrigé sur ART en `v0.2.14` — voir l'étape suivante.
4. **Premier build Kotlin** : `kotlin-simple` (les crashs `compileKotlin` des rapports
   `v0.2.10` (auto-localisation), `v0.2.12` (API cachée `copyMemory`) et `v0.2.13`
   (StAX absent d'Android) sont corrigés
   en `v0.2.14` : rapport attendu), puis `application-kotlin`
   (Android+Kotlin, admis depuis la `v0.2.11`, validé sur JVM jusqu'à l'APK signé
   avec résolution Maven réelle de la stdlib).
5. **La variante release** (chantier 7) : tapez `assembleRelease` (ou
   `bundleRelease`) dans le champ *Tâches demandées* avant de construire —
   minification R8, signature release et bundle AAB suivent le modèle
   `buildTypes.release` de l'exemple `application-moderne`.
6. **L'installation et l'échange à chaud** (chantier 9) : après un build, le
   bouton *Installer* suit le PLAN — rien à faire quand l'installé est le
   build courant, réinstallation SANS dialogue quand seuls des dex ont changé
   (Android 12+), et pour un corps de méthode modifié : ÉCHANGE À CHAUD — le
   changement vit dans l'application lancée, rien à réinstaller (l'application
   doit être lancée et débogable — les APK debug de Forge le sont).
7. **En cas de problème** : bouton *Copier les journaux* (presse-papiers) ou
   *Partager* — le rapport contient le journal du build, le journal du moteur
   (stderr capturé, la trace qui survit à une mort du processus), les écroulements
   de la coquille (piles d'appels écrites avant un « force close », depuis `v0.2.3`)
   et la dernière trace de build ; le code de sortie du moteur y est décrit (arrêt
   propre, signal du tueur de mémoire, échec interne).

Le pipeline Android complet est VALIDÉ sur appareil jusqu'à l'APK signé v1+v2
(`v0.2.9`, rapport du 2026-11-21) ; reste à constater l'installation PackageInstaller
de l'APK produit. Le composant `kotlin-compiler` est publié depuis la `v0.2.9` ;
le `compileKotlin` sur ART franchit ses murs un à un (auto-localisation `v0.2.11`,
maison jamais posée `v0.2.12`, API cachée `copyMemory` corrigée en `v0.2.13` par ombre
tolérante, StAX et surface javax servis par le composant en `v0.2.14`), validation
appareil attendue.
Voir `docs/distribution.md` §7 et `docs/limites-et-suite.md`.

## Licence

Forge est publié sous licence **Apache-2.0** (voir [`LICENSE`](LICENSE), décision
consignée dans `docs/distribution.md` §7). Les dépendances embarquées dans le moteur
(ECJ sous EPL-2.0, d8/R8 et apksig sous Apache-2.0) sont listées avec leurs conditions
de redistribution dans `docs/distribution.md`.
