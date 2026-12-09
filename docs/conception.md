# Conception de Forge

> Phase 3 du plan de travail. Architecture cible en Java, détail de l'architecture coquille +
> moteur téléchargeable, améliorations évaluées et priorisées, ordre d'implémentation. Chaque
> renvoi `REF-xxx` désigne une entrée de [`REFERENCES.md`](REFERENCES.md) ; les constats
> `S-x`, `P-x`, `C-x`, `M-x` viennent de [`revue-moteur-build.md`](revue-moteur-build.md).
> Le « moteur de référence » y est décrit sans être nommé (règle du projet).

## 1. Objectifs et méthode

Forge reprend l'ambition constatée du moteur de référence — compiler, dexer, packager et signer
un projet Android **entièrement sur l'appareil**, sans Gradle ni ordinateur (analyse §7) — avec
trois différences structurelles :

1. **La coquille ne construit pas.** Toute la logique de build vit dans un moteur versionné,
   téléchargé et installé à la première exécution, exécuté dans un processus séparé. Le moteur
   de référence embarquait au contraire tout dans l'application monolithique ; son propre design
   documenté d'un service séparé n'a jamais été implémenté (REF-008).
2. **La chaîne d'approvisionnement est vérifiée.** Le moteur de référence télécharge jars, AAR et
   binaires sans aucune somme de contrôle et accepte HTTP (S-1, S-2, S-5) ; chez nous, rien
   n'est téléchargé, installé ou chargé sans vérification SHA-256 et signature.
3. **Les faiblesses constatées deviennent des exigences** : annulation de bout en bout sans
   processus orphelin (C-1), écritures atomiques généralisées (C-2, C-11, C-13), parallélisme
   calculé (P-3), reprise de téléchargement (P-4), diagnostics structurés qui traversent la
   frontière de processus.

Méthode : chaque décision ci-dessous est présentée en style « registre de décisions »
(contexte → décision → justification → alternatives rejetées), puis les composants sont
conçus en détail. Le document fixe ce que la Phase 4 implémente ; tout écart constaté pendant
l'implémentation sera consigné dans [`limites-et-suite.md`](limites-et-suite.md).

## 2. Vue d'ensemble

```mermaid
flowchart LR
    subgraph COQUILLE["Coquille (application Android, jo.forge.app)"]
        UI[Interface : projets,\nassistant d'installation, builds]
        FS[Service premier plan\nForgeHostService]
        CL[Client du moteur\njo.forge.client]
        INST[Installateur\njo.forge.setup]
    end
    subgraph API["api/ (contrat partagé, pur Java)"]
        P[Trames, messages,\nnégociation de version]
    end
    subgraph MOTEUR["Moteur (processus séparé, téléchargé)"]
        BOOT[bootstrap.EngineMain]
        CORE[Moteur de tâches\ngraphe, exécuteur, empreintes]
        PIPE[Pipelines\nJava, Android]
        RES[Résolveur de\ndépendances]
    end
    subgraph DISQUE["Stockage privé de l'application"]
        HOME[forge/engines/&lt;v&gt;/\nengine.jar + lib/ + bin/]
        STATE[forge/state/\ninstallé.json, empreintes]
        PROJ[Projets de l'utilisateur\n(stockage partagé)]
    end
    UI --> INST --> HOME
    UI --> FS --> CL
    CL <-->|"stdio : trames API"| BOOT
    BOOT --> CORE --> PIPE
    PIPE --> RES
    CORE <--> PROJ
    CL -.-> STATE
    CORE -.-> STATE
```

Principes directeurs :

- **Purité JVM du moteur, du client et de l'installateur.** `api/`, `client/`, `setup/`,
  `engine/` ne dépendent d'**aucune** API Android : ils se compilent et se testent sur JDK 17,
  puis s'exécutent sur ART. Les chemins, la mémoire totale et l'ABI sont *injectés* par la
  coquille. Seule `app/` touche Android. C'est ce qui rend le cœur testable en continu (le
  moteur de référence, testé surtout en JVM, réserve des surprises sur ART — REF-133) tout en
  restant honnête : ce qui n'a pas été vérifié sur appareil sera signalé.
- **Un seul canal d'exécution.** Tout ce qui tourne hors coquille est une machine virtuelle
  enfant lancée par le même mécanisme (`VmLauncher`), avec le même protocole de trames que le
  transport principal — un seul code à auditer, pas deux (leçon de la duplication constatée
  REF-128, M-5).
- **Les données volumineuses ne traversent pas le canal de contrôle.** Fichiers sources,
  classpaths, sorties et artefacts restent sur le disque (même UID) ; l'IPC ne porte que du
  contrôle et des deltas d'événements — invariant repris du design non implémenté du moteur
  de référence (REF-008) et adapté à notre transport.

## 3. Registre des décisions

### D-01 — Transport application ↔ moteur : trames sur les flux standards d'une VM enfant

**Contexte.** Le cahier des charges exige un moteur en processus séparé et demande de comparer
Binder/AIDL, Messenger et socket local. Le moteur doit rester pur Java (§2).

**Décision.** La coquille lance le moteur comme **processus enfant** (`app_process` sur
appareil, `java` en développement/tests) et communique par **trames binaires longueur-préfixées
sur les flux standard (stdin/stdout)** de l'enfant ; stderr est réservé aux diagnostics
d'écroulement.

**Justification.**

| Critère | AIDL/Binder | Messenger | Socket local (TCP 127.0.0.1) | **stdio + VM enfant** |
|---|---|---|---|---|
| Moteur pur Java (testable JVM) | non (API Android) | non | oui | **oui** |
| Confidentialité du canal | médium (services) | médium | **faible** (port joignable par toute app locale : il faudrait un jeton) | **fort** (tubes privés parent↔enfant) |
| Charge utile > 1 Mo | non (tampon Binder) | non | oui | **oui** |
| Contrôle du tas du moteur | non (plafond `dalvik.vm.heapsize`) | non | selon lancement | **oui** (`-Xmx` au lancement) |
| Détection de mort du moteur | binder mort | idem | EOF | **EOF + exit code** |
| Coût d'annulation propre | élevé | élevé | moyen | **faible** (SIGKILL du groupe) |
| Dépendance à des comportements OEM | faible | faible | faible | **moyen** (exécution d'`app_process`) — atténué par D-03 |

Le point décisif est la **souveraineté sur le tas** : compiler ou dexer demande des centaines de
méga-octets, or un processus applicatif Android est plafonné par `dalvik.vm.heapsize`
(≈ 576 Mo constatés sur l'appareil du moteur de référence, REF-087). Une VM enfant lancée avec
son propre `-Xmx` sort de ce plafond — c'est exactement la technique que le moteur de référence
utilise pour ses passes lourdes (REF-088, REF-089) ; nous l'étendons au moteur entier.
Second point : les tubes stdio sont **privés par construction** (pas de port local à protéger
contre les autres applications du téléphone), là où un socket TCP local exigerait un protocole
d'authentification par jeton. Troisième point : la mort du moteur est un simple EOF — pas de
lien binder à nettoyer.

**Alternatives rejetées.** AIDL : contrairait le contrat à des types Android et plafonnerait le
tas du moteur ; Messenger : sérialisation systématique et traitement un-à-un, inadapté au flux
d'événements ; socket : canal à sécuriser contre les applications locales pour un bénéfice nul
sur ce point. **Repli documenté** (D-03) : si un appareil empêche l'exécution d'`app_process`,
le même moteur démarre chargé par `DexClassLoader` dans un processus Android `:engine` et parle
le même protocole sur des tubes créés par la coquille — seul le lanceur change.

### D-02 — Modèle de processus : une VM moteur par session, des VM travailleuses par passe lourde

**Contexte.** Un crash ou un manque de mémoire dans le build ne doit pas faire tomber
l'interface (exigence) ; Android 12+ fait peser une menace spécifique sur les processus enfants
d'applications (tueur de « processus fantômes », limite système ~32, ciblage des enfants CPU
avides en arrière-plan).

**Décision.**

- La coquille exécute les builds dans un **service premier plan** (`ForgeHostService`,
  notification obligatoire — l'équivalent de ce que la feuille de route du moteur de référence
  prévoyait, REF-008). Ce service **supervise** le moteur : lancement, ping de vie, redémarrage
  au besoin, arrêt.
- Le **moteur** reste en vie entre les builds (caches et résolveur chauds) et **s'éteint de
  lui-même après un délai d'inactivité** (10 min par défaut, configuré) : moins de processus
  résidents, moins de surface pour le tueur de processus fantômes.
- Les passes lourdes (compilation Java, dex, plus tard Kotlin) tournent dans des **VM
  travailleuses** enfants du moteur, lancées avec leur propre `-Xmx` et détruites à la fin de la
  passe. Communication : les mêmes trames que D-01, sur les stdio du travailleur.
- **Budget de concurrence** : le nombre de travailleuses simultanées est plafonné à
  `min(cœurs − 1, RAM disponible / tas travailleur, 3)` — le moteur de référence codait
  « 2 » en dur (REF-022, P-3) ; nous le calculons et l'exposons dans les événements de build.

**Justification de l'écart avec le moteur de référence.** Il lance ses compilateurs dans des VM
forkées (REF-088) mais garde le *cœur* du build dans le processus de l'application : un OOM du
dex tuait l'IDE entier. Notre découpage (coquille | moteur | travailleuses) garantit
l'isolation exigée à chaque étage. Contre le tueur de processus fantômes : service premier plan
+ budget ≤ 3 travailleuses + extinction au repos + message à l'utilisateur (voir
[`distribution.md`](distribution.md) §8) décrivant l'option « désactiver les restrictions de
processus enfants » d'Android 14+ pour les gros builds.

### D-03 — Chargement du code téléchargé : jars dexés en lecture seule sur le classpath d'une VM enfant

**Contexte.** Le moteur est du code téléchargé après installation. Android exige que le code
chargé dynamiquement soit en **lecture seule** sur les versions récentes (jamais un fichier
ouvert en écriture), et le cahier des charges demande de trancher `DexClassLoader` contre
processus dédié.

**Décision.** L'artefact moteur est un **jar contenant `classes.dex`** (plus ses bibliothèques
compagnon, dexées elles aussi, dans `lib/`). Sur appareil, il est chargé **comme classpath d'une
VM `app_process`** : `CLASSPATH=engine.jar:lib/*.jar app_process -Xmx… /
jo.forge.engine.bootstrap.EngineMain`. L'installateur pose ces fichiers en **lecture seule**
(`0444`/`0555`) dès l'installation, et toute vérification d'intégrité a lieu **avant** le
chargement (D-05). Le repli, si un OEM bloquait `app_process` : `DexClassLoader` (parent =
chargeur de la coquille, `api/` partagé) dans un processus `:engine` declaré dans le manifeste
de la coquille — les jars restant en lecture seule hors usage.

**Justification.** Le chargement sur classpath d'`app_process` est le mécanisme par lequel le
système lui-même lance du code Java ; il est indépendant du `targetSdk` (aucune écriture
requise), et il donne D-01/D-02 (tas, isolement) gratuitement. `DexClassLoader` reste le
repli documenté : mécanisme standard des plugins, permis à tous niveaux d'API tant que le
fichier est en lecture seule. Dans les deux cas, la règle « vérifié avant chargement, lecture
seule au chargement » corrige S-1/S-2 pour le code du moteur lui-même.

### D-04 — Exécution des binaires natifs (`aapt2`) : `targetSdk 28` et binaire téléchargé, repli Java pur documenté

**Contexte.** Depuis Android 10, une application dont le `targetSdk` ≥ 29 ne peut pas
`execve()` un fichier de son stockage inscriptible (politique W^X de SELinux). Le moteur de
référence contourne en embarquant l'outil de ressources comme `.so` dans son APK et ne
l'exécute que depuis `nativeLibraryDir` (REF-063) — impossible pour nous : la coquille ne doit
embarquer **aucun** binaire d'outil, l'outil est un composant téléchargé.

**Décision.**

1. La coquille est publiée avec **`targetSdk 28`** (et `minSdk 28`). Un `targetSdk` ≤ 28
   préserve le droit d'exécuter des fichiers du stockage privé de l'application : le composant
   `aapt2-<abi>` téléchargé, vérifié (SHA-256 + manifeste signé, D-05) et posé en exécutable
   (`0555`) dans `forge/engines/<v>/bin/aapt2/<abi>/` est lancé par `ProcessBuilder` comme
   **enfant direct du moteur**.
2. Le **repli long terme** est écrit dès maintenant : l'interface d'invocation de l'outil de
   ressources (`ResourceCompiler`) est une interface du moteur, avec deux implémentations
   permises — `NativeResourceCompiler` (binaire, par défaut) et une future
   `PureJavaResourceCompiler` (compile/link en Java pur, à la manière de ce que le moteur de
   référence a déjà fait pour AIDL et la fusion de manifestes, REF-073/REF-064). Le jour où le
   `targetSdk` devra monter (ou pour une variante « boutique » sans code téléchargé), la
   bascule est un changement d'implémentation, pas d'architecture.
3. `minSdk 28` est inchangé : la restriction dépend du `targetSdk`, pas du `minSdk` (constat
   §5.1 de la revue).

**Justification.** Les alternatives ont été pesées : (a) livrer `aapt2` dans un APK compagnon
installable — impose `PackageInstaller` avec confirmation (REF-070), une icône parasite et la
même question de politique de distribution, pour un bénéfice nul hors Play Store ;
(b) tout réimplémenter en Java pur dès maintenant — des mois de travail pour couvrir
compile+link d'aapt2 alors que le binaire existe et fonctionne (le moteur de référence le
prouve, REF-063) ; (c) `targetSdk 28` — un cran de compatibilité documenté, cohérent avec une
distribution hors magasin (voir [`distribution.md`](distribution.md) §2 et §5 : Google Play
exige aujourd'hui un `targetSdk` bien plus récent **et** interdit de toute façon le
téléchargement de code exécutable hors Play). Le choix (c) est le seul qui respecte
l'architecture « coquille vide » du cahier des charges sans réécriture massive. Il est
assumé, documenté et accompagné de son plan de sortie (point 2).

**Garde-fous.** Le binaire n'est exécuté qu'après vérification d'intégrité (D-05) ; il est un
enfant direct du moteur (annulation = destruction, D-08) ; il est soumis au watchdog de D-09
(le moteur de référence n'en avait aucun — S-8) ; son ABI est validée contre l'ABI de
l'appareil avant tout lancement ; sa sortie n'est jamais interprétée comme code.

### D-05 — Manifeste signé et vérification systématique

**Décision.** Le manifeste des composants (`manifest.json`, D-06) est un fichier JSON signé :
la signature couvre **les octets exacts** du fichier (pas une re-sérialisation), algorithme
**ECDSA P-256 / SHA-256**, encodage DER, fichier compagnon `manifest.sig`. La clé publique est
**épinglée dans la coquille** (constante + ressource). Vérifications en cascade, toutes
bloquantes : HTTPS obligatoire (refus de `http://` et de toute redirection dégradante — corrige
S-2) → signature du manifeste → SHA-256 de chaque composant → (à l'installation) taille et
somme de chaque fichier extrait. Échec = rejet net + diagnostic explicite + re-téléchargement
une fois, puis échec propre.

**Pourquoi ECDSA P-256 et pas Ed25519.** Ed25519 via `java.security` n'est disponible sur
Android qu'à partir de l'API 33 ; `minSdk 28` l'exclut. ECDSA P-256 est disponible partout
(JVM et ART), avec des clés courtes. La signature couvre les octets bruts pour éviter toute
ambiguïté de canonisation JSON.

**Dépendances Maven** (projets de l'utilisateur) : la même discipline s'applique — sommes
`.sha1`/`.sha256` publiées par les dépôts vérifiées avant tout usage (classpath **et** APK
signé — corrige S-1), dépôts autorisés par liste signée par la même clé (corrige le suivi de
redirections incontrôlé constaté REF-126).

### D-06 — Composants du manifeste

| Identifiant | Contenu | Taille approx. | Dépend de |
|---|---|---|---|
| `engine-core` | `engine.jar` (classes.dex du moteur) + `lib/*.jar` dexées (ECJ, dexeur, signeur) | ~15-25 Mo | — |
| `aapt2-arm64-v8a`, `aapt2-x86_64` | binaire natif par ABI | ~2-4 Mo/ABI | — |
| `platform-<api>` | `android.jar` du niveau visé (34 à la publication, PUBLIÉ depuis v0.2.7) | ~24 Mo | — |
| `kotlin-compiler` (optionnel, PUBLIÉ depuis v0.2.9 — expérimental sur ART) | compilateur Kotlin dexé (`kotlin-compiler-embeddable` + dépendances runtime de son POM, 6 dex) | ~19 Mo | — |

Chaque entrée : `id`, `version`, `size`, `sha256`, `urls` (miroirs), `abis`, `minAppVersion`,
`depends`. Le cœur (compilateur Java, dexeur, signeur) est **découpé en entrées distinctes du
manifeste** mais livré groupé dans `engine-core` au début — le découpage fin (mise à jour du
seul ECJ, par exemple) arrivera avec le pas de chargement à la demande ; le manifeste le
permets dès le départ. `minAppVersion` implémente la « négociation de compatibilité par version
de protocole » du cahier des charges : coquille trop vieille pour le manifeste → refus propre
avant tout téléchargement ; moteur trop vieux pour la coquille → refus propre à la poignée de
main (D-07).

### D-07 — Contrat `api/` : petit, versionné, sans fuite

**Décision.** Le module `api/` ne contient que : les constantes de version de protocole, le
codage des trames (`FrameWriter`/`FrameReader`), les enregistrements de messages
(requests/events), et leurs codecs. Aucun type interne du moteur n'y apparaît ; la coquille ne
dépend que de `api/`.

- **Trame** : `[int32 longueur][int16 type][int64 idCorrélation][charge utile]`, limite
  8 Mo, flux en **lecture/écriture séparées, chacun avec son thread dédié**. Le moteur doit
  continuer à lire pendant qu'il construit (sinon interblocage : le tampon du tube se remplit).
- **Poignée de main** : le moteur envoie `HELLO{versionMoteur, protocoleMin, protocoleMax,
  capacités}` dès le départ ; la coquille répond `CLIENT_HELLO{versionCoquille,
  protocoleChoisi}` ; chaque côté refuse proprement si sa plage ne couvre pas le protocole
  proposé (exigence du cahier des charges, testée en Phase 4.2).
- **Fonctions** (exigées) : `PING`/`PONG`, `STATUS` (état, version, composants installés),
  `START_BUILD` → événements `LOG`, `DIAGNOSTIC`, `TASK_STATE`, `PROGRESS`, `BUILD_FINISHED`,
  `CANCEL_BUILD` → `CANCELLED`, `SHUTDOWN`.
- **Diagnostics structurés** : les `DIAGNOSTIC` portent `{sévérité, fichier, ligne, colonne,
  code, message, outil}` — parité avec le format du moteur de référence (REF-040, REF-053),
  exploitable par l'éditeur, y compris à travers la frontière de processus.

**Choix de codage.** Binaire à la `DataInput/DataOutput` (pas de JSON sur ce canal) : compact,
sans dépendance, décodage trivial des deux côtés, versionnable par type de trame. Le JSON
(réservé au manifeste et aux fichiers d'état, avec notre propre petit parseur — voir D-10)
n'a pas à passer le canal de contrôle.

### D-08 — Annulation de bout en bout, sans orphelin

**Décision.** `CANCEL_BUILD` déclenche, dans l'ordre : (1) jeton d'annulation coopératif posé
(interruption des threads de tâches — les tâches vérifient le jeton à leurs points sûrs) ;
(2) destruction **de tous les processus enfants directs** du moteur (travailleuses, outils
natifs) — chaque enfant est inscrit dans un registre dès son lancement, `destroy()`, grâce
2 s, `destroyForcibly()` ; (3) `CANCELLED` envoyé à la coquille seulement quand plus aucun
enfant n'est vivant ; (4) à l'extinction du moteur (normal ou crash), le registre est re-parcouru
— un enfant survivant à la mort de son parent est tué par la coquille, qui reste propriétaire
du groupe. **Invariant structurel : aucun processus enfant ne lance lui-même de petit-fils**
(les outils natifs n'en forkent pas ; les travailleuses exécutent du travail en-thread). C'est
la correction directe de C-1 (sous-processus orphelins du moteur de référence) et de l'exigence
« aucun processus orphelin » du cahier des charges ; le scénario est couvert par un test
d'intégration (Phase 4.6).

### D-09 — Sobriété, watchdogs et sûreté d'exécution

- **Mémoire** : tas moteur `512 Mo` par défaut (`256 Mo` en mode basse mémoire), tas
  travailleur `384 Mo` (`256 Mo`, 1 travailleuse max). Budgets passés au lanceur (D-02),
  exposés dans `STATUS`. La coquille calcule le mode basse mémoire d'après la RAM de l'appareil
  (< 4 Go) et le propose à l'utilisateur.
- **Watchdog par sous-processus** (corrige S-8) : échéance par enfant (10 min par défaut,
  configurable), `destroyForcibly` + diagnostic à l'expiration.
- **Flux plutôt que chargements complets** : extraction d'archives en flux avec garde
  anti-traversée (chemins canonisés, entrées absolues/`..`/symlinks refusés — parité avec la
  garde constatée REF-071/REF-128, unifiée en un seul utilitaire, corrige M-5), hachage en
  flux, pas de cache non borné (quotas + éviction LRU par entrée — corrige P-2 et le vidage
  massif constaté REF-031/REF-036, P-5).
- **Secrets** : jamais en argument de sous-processus (corrige S-3), jamais au repos en clair
  (keystore Android ou redemande — corrige S-4), point unique de rédaction dans le journal
  (corrige S-9). La signature est un appel de bibliothèque **en processus** (apksig), pas un
  outil externe.
- **XML durci partout** (corrige S-6) : une fabrique unique de parseurs, DTD et entités
  externes désactivées.

### D-10 — Modules du dépôt et packages

```
api/      → jo.forge.api            (contrat : trames, messages, versions) — zéro dépendance
client/   → jo.forge.client         (lanceur de VM, superviseur, corrélation) — pur Java
setup/    → jo.forge.setup          (manifeste, téléchargement, vérification, installation,
                                     mise à jour/réparation/désinstallation, planification) — pur Java
engine/   → jo.forge.engine         (bootstrap, modèle, graphe, exécuteur, état/empreintes,
          |                          pipelines compile/android, résolveur, diagnostics) — pur Java
          └ jo.forge.engine.bootstrap.EngineMain = point d'entrée de la VM moteur
app/      → jo.forge.app            (coquille Android : assistant, service hôte, éditeur minimal)
tools/    → scripts + plus tard : packaging/publication du manifeste signé
```

Le module `client/` est un ajout justifié au schéma suggéré : la supervision du moteur
(lancement, poignée de main, reconnexion) n'est ni du contrat (`api/` doit rester minuscule),
ni de l'installation (`setup/`), ni de l'Android (`app/`) — et la garder en pur Java la rend
testable sur JVM comme le reste. Les charts détaillées par module vivent dans les `README.md`
existants. Le petit parseur/écriteur JSON, né dans `setup/` (≈ 400 lignes testées), vit depuis
l'étape 8 dans son propre module `json/` — le moteur lit `forge.json` et écrit sa trace avec,
sans dépendre de l'installateur ; il évite une
dépendance à une bibliothèque JSON : maîtrise du comportement sur ART, surface d'audit réduite
(manifeste, état, `forge.json`, trace — jamais sur le canal de contrôle, D-07).

### D-11 — Modèle de projet déclaratif

Chaque projet est décrit par `forge.json` à sa racine (modules, type de chaque module
`APPLICATION | JAVA_LIBRARY | ANDROID_LIBRARY`, dépendances entre modules, dépôts,
dépendances Maven externes, options de signature). Le moteur transforme ce modèle déclaratif en
DAG de tâches (étape 5 de la Phase 4) — même principe que la transformation constatée chez le
référentiel (analyse §2), en plus simple parce que le format est nôtre et statique. L'import
de scripts Gradle (Phase 4.13, optionnel) sera un lecteur statique vers ce modèle.

> **Depuis la D-24 (v0.3.x)** : la SOURCE du modèle est l'import statique des scripts Gradle
> ; `forge.json` survit comme repli déprécié (retrait à v0.5.0) et comme forme du cache
> dérivé. Le format déclaratif reste le contrat interne du moteur.

### D-12 — Empreintes et magasin d'état

- **Empreinte d'une tâche** = SHA-256 sur : version du format, version du code de la tâche,
  versions des composants d'outils impliqués (ECJ, dexeur…), propriétés déclarées, et pour
  chaque entrée (fichier, répertoire, classpath) : chemin relatif normalisé + empreinte de
  contenu. Le contenu — pas la date — pour les sorties d'autres tâches (corrige C-6, C-18) ;
  les liens symboliques sont refusés avec diagnostic plutôt que silencieusement ignorés
  (corrige C-12).
- **Magasin** : un fichier par tâche sous `forge/state/tasks/`, nom **injectif** (hex du nom —
  corrige C-3), en-tête magique + version de format + somme de contrôle, écriture **temp +
  renommage atomique** (corrige C-2, C-13), identité de format dans chaque artefact de cache
  (corrige C-11).
- **Corruption** : enregistrement illisible/somme invalide → la tâche est traitée comme
  périmée (re-run sûr), avertissement dans le journal — jamais de faux « up to date ».
- **Up-to-date** : l'oracle compare empreinte stockée et empreinte recalculée, et vérifie que
  les sorties déclarées existent encore (parité avec le recalcul « live » du moteur de
  référence, REF-023). Erreur de lecture d'une entrée ⇒ invalidation + journal (corrige C-4).

### D-13 — Cache de résolution (v0.2.21)

Le pendant du « metadata cache » de Gradle, que la réplique Maven (D des dépôts) ne couvre
pas : celle-ci évite de re-télécharger les FICHIERS, mais chaque build re-marche le graphe —
des centaines de lectures de POM et de métadonnées de module, chacune potentiellement réseau,
pour une fermeture Compose.

- **Deux niveaux** : (1) la réplique Maven `.forge/deps` (artefacts, POM, `.module`, marqueurs
  négatifs — existait déjà) ; (2) le **résultat de résolution** par module, sous
  `.forge/résolutions/<hex(module)>.json` : la liste ordonnée des coordonnées retenues et leur
  empaquetage, pour les classpaths de compilation et d'exécution.
- **Clé** = SHA-256 de tout ce qui influe sur la résolution : racines (coordonnées ET portées,
  ordre compris), dépôts, cible Android, niveau d'API, politique de médiation, version du
  format. Une lecture ne vaut QUE si tous les artefacts mémorisés existent toujours dans la
  réplique (sinon : échec de cache silencieux, la marche répare).
- **Sémantique des versions** (parité Gradle) : version STATIQUE crue indéfiniment — zéro
  requête ; racine `-SNAPSHOT` = volatile, ce cache est contourné (lecture ET écriture) ;
  la revalidation périodique des modules changeants reste un écart consigné.
- **Relecture** : la tâche `<module>:resolveDependencies` reconstitue le classpath depuis les
  coordonnées mémorisées (explosion AAR au besoin, bornes `minCompileSdk` recontrôlées — la
  cible fait partie de la clé), marque son contexte « depuis cache » : l'état de tâche
  rapporté est `FROM_CACHE` (protocole 2), et le journal dit combien de dépendances sont
  relues sans aucune requête réseau. Un échec de relecture retombe sur la marche — un cache
  défaillant ne bloque jamais un build.
- **Écriture** : atomique (temp + renommage), silencieuse en échec (le cache est une
  optimisation, pas une obligation).

### D-14 — Progression et annulation des téléchargements (v0.2.21)

Constat d'appareil (2026-11-22) : la résolution d'un projet Compose, c'est des centaines de
requêtes séquentielles ; sans flux visible, « un long silence de plusieurs minutes se lit
comme un plantage », et une annulation pendant une lecture réseau longue ne prenait effet
qu'au délai de lecture (30 s).

- **Progression** : chaque transfert émet début/avancement/fin (`DownloadProgress`)
  — avancement borné (un événement au moins tous les 128 Kio, pas de saturation du canal) ;
  côté coquille (protocole 2), un `DownloadEvent` structuré nourrit la ligne vivante du
  résumé (« Téléchargement : ui-android-1.7.1.aar (2,3 / 4,1 Mio) ») et, en journal détaillé,
  une ligne par fichier terminé. Une coquille protocole 1 reçoit la dégradation : une entrée
  INFO par fichier terminé.
- **Annulation** : le résolveur reçoit un fournisseur d'annulation (le jeton du build) —
  testé à chaque nœud de la marche et à CHAQUE tampon réseau (`HttpTransport.Annulée` →
  `TaskCancelledException`) : l'annulation coupe le transfert en cours, pas au prochain délai.
- **Décompte final** : l'exécuteur compte les issues par tâche (exécutées, à jour, du cache,
  échouées, sautées) et le verdict du build les porte — « build réussi — 24 tâches : 5
  exécutées, 12 à jour, 2 du cache, 5 sautées » ; les sautées n'entrent pas dans les
  actionnables (sémantique des consoles de build classiques).

### D-15 — Sync (v0.2.21)

L'équivalent du sync des environnements de build classiques : préparer tout SAUF compiler —
aujourd'hui la résolution des dépendances de chaque module (modèle déjà lu à chaque build).

- **Trame dédiée** `SYNC_BUILD` (protocole 2, charge utile identique à `START_BUILD`) : le
  graphe est filtré aux tâches `:resolveDependencies` ; le flux d'événements et le
  `BuildFinished` sont ceux d'un build — la coquille n'a qu'un bouton de plus.
- **Compatibilité** : un moteur protocole 1 ne connaît pas la trame — la COQUILLE refuse
  d'envoyer un sync vers un moteur négociant < 2 (une trame inconnue tuerait son lecteur) ;
  un moteur qui reçoit la trame par un autre chemin répond `PROTOCOL_ERROR` proprement.
- **Après un sync**, un build voit la résolution `UP_TO_DATE` : les empreintes (D-12) font la
  jointure, aucune invalidation supplémentaire n'est nécessaire.

### D-16 — Dexage par bibliothèque, fusion par lots (v0.2.22)

Constat appareil du 2026-11-21 (rapports `v0.2.21`, exemple `application-compose`) : le build
meurt par **signal 9** (code 137) après `compileJava` — c'est la tâche `:dex` : une invocation
d8 monolithique sur ~45 jars (~30 Mo de classes, fermeture Compose) dans un tas de 1 024 Mo
sur ART, des minutes de silence total, puis le tueur de processus d'Android 12+ (D-02) frappe
le processus enfant gourmand.

- **Seaux par bibliothèque** (modèle du `DexingTransform` d'AGP et du moteur de référence,
  `SharedLibraryDexer`) : chaque jar est dexé SÉPARÉMENT, en mode intermédiaire (un `.dex`
  par classe), dans un seau `<cache>/minApi<N>-v<format>/<sha256-24>/` scellé par une
  sentinelle `.seau-complet`. Le pic mémoire de CHAQUE invocation d8 est borné par la plus
  grosse bibliothèque, plus par la fermeture entière.
- **Résilience aux morts brutales** : un seau scellé survit à un signal 9 — le build suivant
  reprend les seaux terminés et ne re-dexe que les manquants (le seau partiel sans sentinelle
  est reconstruit proprement). Un build tué à 80 % a déjà fait 80 % du travail.
- **Exactitude vérifiée** : chaque classe dexable du jar doit avoir son `.dex` dans le seau —
  un dexeur peut « réussir » en silenciant des classes (leçon du moteur de référence) ;
  manquant = échec nommé, seau détruit.
- **Clés de seau** : hash du CONTENU du jar assaini (sans `module-info.class`, copie
  déterministe) ; `minApi` et format au chemin parent. Dès `minApi 26`, clé de contenu seul
  (pas de désucrage — parité `DESUGAR_FREE_MIN_API`) ; sous 26, le désucrage dépend de
  l'ensemble : l'empreinte de l'univers des jars (noms + tailles, immuabilité Maven) entre
  dans la clé.
- **Fusion par lots** : d8 est son propre fusionneur (modèle AGP `mergeDex`) — les `.dex`
  par classe sont regroupés en lots ≤ 6 000 classes, chaque lot fusionné en dex indexé
  indépendant (`classes.dex`, `classes2.dex`… multidex natif dès minSdk 21 ; sous 21, un
  seul lot comme avant, limite 64 k méthodes). Le parcours des seaux est RÉCURSIF : d8 écrit
  chaque `.dex` au chemin de sa classe (`demo/app/MainActivity.dex`). Les synthétiques
  globaux (désucrage) sont rejoués au premier lot. `packageApk` embarque TOUS les
  `classes*.dex` (triés).
- **Progression pulsée** : chaque bibliothèque et chaque lot de fusion posent leur message
  de progression (D-17) — « dexage : 12/41 — ui-android-1.7.1.aar ».

### D-17 — Pulsation des tâches longues (v0.2.22)

Le même constat : « un long silence de plusieurs minutes se lit comme un plantage ». La
progression des téléchargements (D-14) ne couvrait pas les tâches CPU (compilations, dexage).

- **Événement `HeartbeatEvent` (protocole 3, additif)** : l'exécuteur tient la liste des
  tâches EN COURS (contexte + début) et un chien de garde émet, au plus toutes les 30 s, une
  pulsation par tâche : nom, DERNIER message de progression posé par la tâche
  (`TaskContext.progression(String)` — dernier appel gagnant), temps écoulé. Jamais émise
  pour une tâche à jour ou sautée (elle ne s'exécute pas). Dégradation protocole < 3 :
  RIEN (le silence d'avant restait la norme pour ces coquilles — un journal récurrent
  aurait été du bruit nouveau).
- **Coquille** : la pulsation vit dans la LIGNE VIVANTE du résumé (« app:dex — dexage :
  12/41 (1 min 30 s) »), jamais dans le journal (elle se répète).
- **Correctif connexe** (rapport 3 du 2026-11-21) : la verbosité du journal vivait en
  mémoire de l'activité — un redémarrage de la coquille la remettait à « essentiel » et
  l'utilisateur lisait la disparition des lignes de téléchargement comme une régression.
  Elle est désormais persistée (préférences partagées).

### D-18 — Caches de build partagés entre projets (v0.2.22)

Le rapport 3 du 2026-11-21 a montré la faiblesse structurelle : réplique Maven, résultats de
résolution et seaux de dex vivaient DANS le projet (`.forge/`) — une réimportation
d'exemple (qui supprime le répertoire projet) perdait TOUT : re-téléchargement intégral,
re-marche du graphe, re-dexage complet. Le modèle de référence et le `~/.gradle/caches` :
les caches vivent au niveau du MOTEUR.

- **Emplacement** : `<forgeHome>/cache/` — dérivé du répertoire moteur
  (`<forgeHome>/engines/<version>` → parent du parent → `cache`), frère du cache de
  composants de l'installateur (partagé entre versions du moteur). Réplique Maven sous
  `cache/maven/`, résultats de résolution sous `cache/résolutions/`, seaux de dex sous
  `cache/dex/`. Sans moteur installé (développement, tests) : comportement d'avant,
  `.forge/` du projet.
- **Sûreté du partage** : la clé du cache de résolution (racines + dépôts + cible +
  médiation, D-13) est indépendante du projet PAR CONSTRUCTION ; la réplique est adressée
  par coordonnées (immuabilité Maven). Le fichier de résolution gagne le préfixe
  d'empreinte : deux projets au même nom de module et à des entrées différentes
  coexistent au lieu de s'écraser.
- **Effet** : réimporter un exemple (ou changer de projet) ne perd plus rien — la résolution
  est relue `FROM_CACHE` sans une requête réseau, les seaux de dex sont repris tels quels.
- **Ce qui reste PAR projet** : les empreintes de tâches (`.forge/state/`) et les traces
  (`.forge/traces/`) — elles décrivent l'état DU projet, comme le `.gradle/` d'un projet.

### D-19 — Dexage final par bibliothèque, assemblage multidex SANS fusion (v0.2.23)

Constat appareil du 2026-11-22 (rapports `v0.2.22`, `application-compose`, moto g06) : le
premier build meurt ENCORE (code de sortie inconnu, tueur de processus D-02) — mais la
lecture croisée déplace le coupable : les 57 seaux de dex ont SURVÉCU (le retry n'a plus
qu'à fusionner : « 57 reprise(s) du cache de dex »), les tâches de compilation sont passées
`À JOUR` au second passage — c'est la FUSION, dernière longue passe CPU, qui tue ; et même
réussie, elle COÛTE : 103,8 s sur les 108 s du build de reprise.

- **Voie finale dès `minApi 26`** (la frontière SANS désucrage déjà retenue par D-16 — les
  lambdas, seuls désucrades restants à ce niveau, sont LOCAUX à leur bibliothèque ; ni
  méthodes par défaut ni statiques d'interface à abaisser dès 24) : chaque jar est dexé UNE
  FOIS en forme FINALE (`OutputMode.DexIndexed`, d8 découpant lui-même en
  `classes.dex`, `classes2.dex`… au-delà de 64 k références) dans son seau à hash de
  contenu — même clé, même sentinelle, même résilience aux morts brutales que D-16.
- **Assemblage PAR COPIE** : `app:dex` recopie les dex des seaux sous les noms suivants de
  la séquence APK — AUCUNE invocation d8. Le module d'ABORD (`classes.dex` : ses classes
  ombragent celles des bibliothèques à l'exécution, comme l'ordre d'un classpath), puis
  les dépendances de projet, puis les bibliothèques Maven (`classes2.dex`,
  `classes3.dex`…). Le goulot de 104 s devient une copie de fichiers ; le premier build
  n'a plus de longue traîne CPU où le tueur frappe.
- **Exactitude vérifiée sur les classes DÉFINIES** : le nom de fichier n'a plus de lien
  avec la classe — les `class_defs` des dex du seau sont LUS (`DexDefinedClasses`, analyse
  minimale de l'en-tête : `string_ids`, `type_ids`, `class_defs`, échec nommé sur toute
  incohérence) et chaque classe du jar doit y figurer ; manquante = échec nommé, seau
  détruit — la même politique que D-16, l'instrument en plus.
- **Séparation des formats** : les seaux finaux vivent sous `minApi<N>-final-v1`, les
  intermédiaires sous `minApi<N>-v1` — un projet `minSdk < 26` garde la voie de D-16
  INTÉGRALE (désucrage par lots, clé d'univers), et les deux familles ne se mélangent
  jamais. La propriété d'empreinte « dexeur » (`d8-final-multidex` / `d8-lots`) et la
  version de tâche invalident les passages antérieurs.
- **Connexe (rapport v0.2.22)** : `packageApk` déclarait le RÉPERTOIRE de dex comme
  entrée FICHIER — l'oracle refusait (« Entrée non régulière ») et la tâche ne pouvait
  jamais passer `À JOUR`. Le répertoire est désormais une entrée RÉPERTOIRE (hachée
  récursivement), et l'oracle hache récursivement tout répertoire déclaré comme fichier
  (une mauvaise déclaration ne prive plus une tâche de son statut). Le tri des
  `classes*.dex` de l'APK devient NUMÉRIQUE (`classes10` après `classes9`).

### D-20 — Reprise automatique du build après mort du moteur (v0.2.23)

Le même constat, côté coquille : « le moteur a encore été tué, puis j'ai appuyé sur build
de nouveau et réussi » — l'utilisateur faisait LUI-MÊME la reprise que les caches (D-13,
D-16, D-18) rendent presque gratuite.

- **Reprise automatique bornée** : une mort INATTENDUE du moteur (génération courante,
  sans verdict `BuildFinished`) pendant qu'un build est en cours relance le moteur et
  re-soumet le build — jusqu'à 3 tentatives (l'initiale + 2 reprises). Le journal affiche
  la cause (code de sortie, queue du stderr) puis « reprise automatique du build
  (tentative 2 sur 3) » ; au-delà du maximum, l'échec est affiché comme avant.
- **Convergence par les caches** : chaque tentative hérite de la précédente — résolution
  `FROM_CACHE` (D-13/D-18), tâches `À JOUR` (empreintes), seaux de dex repris au près
  (D-16) : même un tueur qui frapperait à chaque tentative ne ferait qu'allonger le
  build, chaque passage complétant le travail du précédent.
- **Jamais de reprise abusive** : un verdict `BuildFinished` (réussite, échec OU
  annulation) et une annulation utilisateur posée ferment la fenêtre de reprise ; une
  mort APRÈS le verdict (arrêt de routine, extinction au repos) reste silencieuse comme
  avant. L'état d'installation est relu à chaque tentative (une réparation entre-temps
  est honorée).
- **Pourquoi ne pas « empêcher » le tueur** : les parades réelles au tueur de processus
  fantômes d'Android 12+ (D-02) exigent une action UTILISATEUR (désactivation de la
  surveillance des processus fantômes par `adb`, option « restrictions de processus
  enfants » d'Android 14+ — documentées dans `distribution.md` §8) ; le repli
  `DexClassLoader` en processus `:engine` réel (D-03) éliminerait le statut « fantôme »
  mais imposerait le tas de l'application au compilateur Kotlin — l'arbitrage reste
  ouvert, la reprise automatique rend le tueur SUPPORTABLE en attendant.

### D-21 — La console de build appartient au moteur (protocole 4, v0.2.26)

Constat d'architecture : chaque coquille (l'app de test, JoIDE) RECOMPOSAIT les lignes
de console depuis les événements structurés — badges d'issues (`À JOUR`, `DU CACHE`),
verdict décompté, lignes de diagnostics. Deux coquilles = deux consoles qui divergent ;
le format de sortie vivait chez l'afficheur alors que Gradle, notre référence de
sémantique, DICTE ses sorties depuis le moteur et offre leur tri par arguments
(`-q`, `-i`, `-d`).

- **Le moteur compose, la coquille affiche** : une classe unique du moteur
  (`BuildConsole`) rédige les lignes — `> Tâche app:compileJava — À JOUR` (rien au
  démarrage, pas de badge = travail fait), verdict final `BUILD RÉUSSI en 12 s — N
  tâches : …` / `BUILD ÉCHOUÉ à la tâche fautive` / `BUILD ANNULÉ`, diagnostics `⚠
  fichier:ligne — message`, téléchargements finis `↓ fichier (taille)`. Les lignes
  partent en `LogEvent` (nouveau niveau `LIFECYCLE`, sévérité entre INFO et WARN) ;
  les coquilles protocole 4 n'affichent plus QUE ces lignes — représenter, filtrer,
  jamais rédiger. Les événements structurés gardent leurs rôles : barre de
  progression, ligne vivante de pulsation, saut à l'erreur pour l'éditeur, verdict
  pour les boutons.
- **Le tri est un argument, appliqué par le moteur** : `BuildOptions.consoleLevel`
  (protocole 4, champ en fin de charge — lecteur tolérant pour les requêtes
  d'avant : `verbose` dérivé). Défaut `LIFECYCLE` = la console de build classique
  (tâches + verdict + avertissements + erreurs) ; `INFO` = l'équivalent du `-i` ;
  `DEBUG` = le `-d` ; `WARN`/`ERROR` = le `-q` (les ERREURS ne peuvent jamais être
  triées). Le booléen `verbose` historique est DÉRIVÉ du niveau : une seule source
  de vérité. Une coquille reste libre de filtrer ENCORE pour son affichage local —
  mais le tri de référence vit dans le moteur, demandé par argument.
- **Le journal de trace reste complet** : le tri ne prive que le canal, jamais le
  post-mortem — le journal borné de la trace (A-13) reçoit tout, y compris les
  entrées DEBUG d'une console silencieuse et la transcription des lignes composées
  (le modèle du scan Gradle).
- **Dégradations sans double affichage** : vers une coquille protocole 3, le moteur
  ne compose RIEN (elle compose encore elle-même, comme hier — aucune ligne
  dupliquée), ne filtre rien non plus (elle filtrait elle-même, son comportement
  tient), et le niveau `LIFECYCLE` ne part jamais sur son canal. Une coquille
  protocole 4 face à un moteur ancienne génération retombe sur sa composition locale
  (`EngineClient.protocolVersion()` lui dit laquelle des deux consoles vit).
- **Le faux moteur suit** : `FakeEngineServer` compose les mêmes lignes vers les
  coquilles protocole 4 — les tests de bout en bout (vrai processus) valident le
  contrat réel, pas un simulacre.

### D-22 — Le répertoire des tâches appartient au moteur (protocole 5, v0.2.27)

Constat d'architecture : la question « QUELLES tâches peut-on lancer ? » n'avait pas
de réponse canonique. Gradle répond `gradlew tasks` — le moteur ÉNUMÈRE son graphe
(groupes, descriptions, dépendances), la coquille affiche et laisse choisir ; la
cible part en argument (`gradlew :app:compileJava assemble`), le moteur calcule la
clôture. Chez Forge, la coquille ne pouvait que deviner (préfixer des noms) ou tout
lancer : ni l'un ni l'autre n'est un contrat.

- **`TASKS_REQUEST`/`TASKS`, une lecture jamais un build** : la coquille donne une
  racine, le moteur lit le modèle, assemble le pipeline pour ses NOMS et répond en
  une trame de descripteurs (`TaskDescription` : nom, groupe, description,
  dépendances, marque de cycle de vie). Rien ne s'exécute, les empreintes ne bougent
  pas — l'équivalent exact de `gradlew tasks`. Une racine illisible est une erreur de
  la DEMANDE (`INTERNAL_ERROR`, le moteur reste vivant), jamais un écroulement.
- **Les tâches de cycle de vie sont honnêtes** : `assemble` (agrégat des terminales
  du graphe — les sorties de tous les modules) et `clean` (suppression du `build/`
  du projet, jamais les sources ni l'état `.forge/`) vivent HORS du graphe concret
  par défaut — un build complet ne doit pas nettoyer ce qu'il construit — et
  s'injectent à la demande. Elles apparaissent dans le répertoire marquées
  `lifecycle` : une coquille affiche « assemble » en sachant que c'est une tâche
  d'agrégation, pas une étape de compilation. Pas de `build` (il vaudrait
  `assemble + check` et `check` n'existe pas encore — aucun alias menteur).
- **La cible est un argument, la clôture côté moteur** : `BuildOptions.tasks`
  (protocole 5, liste en fin de charge — lecteur tolérant, la forme d'avant reste le
  graphe complet). Demande vide : tout le graphe, la forme historique. Un nom
  inconnu échoue proprement avec les candidats — le refus de Gradle (« Task 'xxx'
  not found », liste des disponibles). La clôture des dépendances ne se calcule
  JAMAIS côté coquille : elle y divergerait dès la première tâche conditionnelle.
- **`clean` dans la même requête qu'une cible** : pas d'arête entre `clean` et le
  reste — l'ordre est non garanti, exactement comme Gradle ; qui veut un rebuild
  propre enchaîne deux requêtes (`clean`, puis le build).
- **Dégradations symétriques de la D-21** : une coquille d'avant le protocole 5 ne
  reçoit JAMAIS la trame (refus côté client avant émission — un type inconnu tuerait
  le lecteur du moteur ancien) et ses charges de build restent lisibles (graphe
  complet). Un moteur d'avant face à une coquille moderne : la négociation tombe à
  4, la console composée reste, le répertoire est refusé proprement côté client.
  Le faux moteur suit (`FakeEngineServer` répond un répertoire honnête, cycle de
  vie marqué) — les tests de bout en bout valident le contrat réel.

### D-23 — Des alias honnêtes et le répertoire par sous-ensembles (protocole 6, v0.2.28)

Constat d'architecture : la D-22 laissait deux questions ouvertes, toutes deux
expliquées par Gradle. « Que fait `build` ? » — Gradle répond `assemble + check`, et
la D-22 refusait l'alias plutôt que de le mentir (`check` n'existait pas). « Peut-on
regarder UNE partie du projet ? » — `gradlew :core:tasks` énumère le graphe de core
seul. Forge n'avait ni l'un ni l'autre : pas d'alias, un répertoire monolithique.

- **`build`, l'alias HONNÊTE** : il agrège les terminales ET les tâches de
  vérification qui EXISTENT — aujourd'hui aucune, il vaut exactement `assemble`, et
  ses dépendances le montrent (le répertoire les liste), sa description le DIT
  (« aucune tâche de vérification n'existe aujourd'hui : assemble seul »). Le
  modèle de Gradle sans mentir en avance : quand des vérifications existeront,
  `build` grandira seul.
- **`check`/`lint`/`test` SOUS-TENDUS, jamais promis** : ces agrégats n'apparaissent
  dans le répertoire — et ne s'exécutent — SI ET SEULEMENT SI des tâches concrètes
  de vérification (`module:lint`, `module:test`) existent dans le graphe. Le
  vocabulaire des suffixes est LE point unique (`SUFFIXES_VERIFICATION` dans
  `LifecycleTasks`) : ajouter une tâche `app:lint` à un pipeline suffit — `lint` et
  `check` vivent d'eux-mêmes, aucun registre parallèle. Demander un alias sans
  sous-tension est le refus honnête des noms inconnus (candidats cités).
- **Le répertoire PAR SOUS-ENSEMBLE de modules** : `TasksRequest.modules` (liste en
  fin de charge, trame bornée — un moteur 5 lit la racine et ignore l'excédent ;
  un lecteur 6 sur une charge d'avant attrape la fin de flux : sous-ensemble vide,
  tout le projet). La vue d'un sous-ensemble énumère les concrets des modules
  demandés puis leurs agrégats PROPRES (`core:assemble` — les terminales de core,
  pas celles du projet — et `core:clean`, qui supprime `build/core/` seul) :
  l'équivalent de `gradlew :core:tasks`. Un module inconnu est refusé avec les
  modules disponibles — le même refus honnête que pour un nom de tâche.
- **Les agrégats de module sont des cibles** : `gradlew :core:assemble` a son
  équivalent exact — `BuildOptions.tasks = [core:assemble]` injecte l'agrégat du
  module, la clôture tire core complet mais JAMAIS app (le nom EST le périmètre).
  `core:clean` nettoie `build/core/` seul.
- **Un nom de cycle de vie ne masque JAMAIS un concret homonyme** : si un pipeline
  définit un jour son propre `:assemble` concret, la cible du même nom exécute LE
  concret — l'injection vérifie l'absence d'homonyme dans le graphe.
- **Dégradations symétriques de la D-22** : coquille 6 vers moteur 5 : la
  négociation tombe à 5, la liste de modules part quand même (fin de charge, trame
  bornée) et le moteur 5 l'ignore — le répertoire COMPLET répond, la vue demandée
  se dégrade sans échec. Coquille 5 vers moteur 6 : la charge s'arrête après la
  racine, le lecteur 6 attrape la fin de flux — sous-ensemble vide, tout le projet.
  Le faux moteur délègue au VRAI compositeur (`LifecycleTasks.descripteurs`) :
  `assemble`, `build`, le sous-ensemble et le refus des modules inconnus se
  comportent exactement comme chez le vrai moteur — les tests de bout en bout
  valident le contrat réel.

### D-24 — Les scripts Gradle sont la source du modèle (v0.3.x, lots L0-L4)

Constat d'architecture : la D-11 donnait `forge.json` comme source du modèle, et l'« import
Gradle » (Phase 4.13) restait une bibliothèque sans aucun appelant — un projet Gradle réel ne
pouvait pas être construit tel quel (constats F-1 à F-6 du rapport d'analyse du 3 décembre
2026 : le KTS transformait un module Android en `java-library`, une interpolation tronquait
le bloc `dependencies`, les dépôts du `settings.gradle` n'étaient pas lus, l'import n'était
branché nulle part). La question posée : « peut-on faire des scripts Gradle
(`settings.gradle[.kts]`, `build.gradle[.kts]`, `gradle.properties`,
`gradle/libs.versions.toml`) la source de vérité du modèle ? »

- **Seule la SOURCE change** : `ForgeModel` reste la représentation interne, les pipelines
  (`JavaPipeline`, `AndroidPipeline`), le graphe, le protocole et la coquille ne bougent
  pas — c'est ce qui rend le changement peu risqué. `ProjectModelLoader` est LA porte
  d'entrée du moteur : `settings.gradle` présent → import des scripts ; sinon `forge.json`
  (repli déprécié depuis v0.3.0, retiré à la v0.5.0 ; les deux présents : les scripts
  gagnent et l'avertissement le dit).
- **Lecteur statique TOLÉRANT, jamais un évaluateur** (option B du rapport §6.1) : aucun
  code Groovy/Kotlin n'est évalué — les conditions, boucles et plugins maison sont signalés
  localisés (rapport §6.4), jamais exécutés. Le paquet `jo.forge.engine.gradle` :
  `GradleLexer` (jetons localisés ligne:colonne, commentaires retirés, chaînes avec
  interpolations gardées brutes), `GradleScriptParser` (arbre tolérant
  `Block`/`Call`/`Assign`/`Unknown` — les DEUX DSL : `nom arg` ≡ `nom(arg)`,
  `clef = valeur` ≡ `clef valeur` ; chaînages de méthodes, closures en position de valeur
  et appels imbriqués consommés équilibrés), `GradleProperties`
  (`gradle.properties`, `ext { }`, `val/def` — résolution de `${v}` et `$v`),
  `VersionCatalog` (`libs.versions.toml` : `[versions]`, `[libraries]`, `[plugins]`,
  `version.ref`, accès `libs.x` et `alias(libs.plugins.x)`),
  `GradleModelBuilder` (le modèle depuis l'arbre) et `ImportReport` (entrées
  `{gravité, fichier, ligne, colonne, message}` — plus jamais une perte silencieuse, plus
  jamais un avertissement sans position).
- **Politique d'erreur** (rapport §6.4) : toute construction non comprise est signalée en
  WARN localisé (jamais silencieuse) ; le mode strict (`forge.strict=true` dans le
  `gradle.properties` du projet) en fait une ERREUR de build citée — recommandé en CI.
  Les constructions comprises mais hors périmètre (`publishing`, `tasks.*`,
  `buildTypes`, `signingConfigs`…) sont documentées silencieuses : le bruit masquerait
  les avertissements utiles. Périmètre des dépendances de test (lot L3) : `testImplementation`
  et sœurs deviennent des dépendances du source set `test` — la tâche `<module>:test`
  exécute les tests, les agrégats `test` et `build` existent (F-6 fermé).
- **Cache dérivé, jetable** (rapport §6.5) : le modèle importé est écrit en
  `.forge/model/<sha256>.json` (`ModelCodec.write`) avec ses avertissements en
  `<sha256>.warnings.txt` — diffable pour le diagnostic, relu pour éviter de ré-analyser ;
  la clé hache le contenu de TOUTES les entrées et la version du moteur. Un cache corrompu
  se ré-importe : les scripts restent la seule source de vérité.
- **Modules imbriqués** : le nom Gradle (`libs:core`) reste la clé du modèle et des tâches
  (`libs:core:jar`), `ProjectLayout` traduit (`:` → `/` pour le répertoire, `libs-core.jar`
  pour l'artefact).
- **Exemples = tests de parité** (rapport §6.7.5) : les cinq exemples portent des scripts
  Gradle équivalents à leur `forge.json` — le modèle importé doit être ÉGAL au modèle lu
  (test paramétré, zéro avertissement) ; la parité Groovy/KTS est testée pareil
  (critère 6.7.3), et le dépôt Forge lui-même s'importe proprement (critère 6.7.1).
- La D-11 reste l'histoire du format déclaratif (`forge.json`) — qui survit comme repli
  déprécié et comme FORME DU CACHE DÉRIVÉ.

### D-25 — La coquille de référence : des arguments, jamais des retouches (v0.4.1)

Constat de terrain (rapports d'appareil du 3 décembre 2026) : la coquille servira
d'EXEMPLE — c'est elle que les futurs hébergeurs de Forge liront pour apprendre à
intégrer le moteur. Deux exigences en découlent, toutes deux calquées sur Gradle :
une application hôte affiche ce que le moteur émet, sans jamais le reformer ; et tout
réglage passe par des ARGUMENTS de la requête, jamais par une retouche locale des
sorties reçues.

- **La coquille affiche, point final** : face à un moteur protocole 4+, le journal
  n'affiche QUE les `LogEvent` reçus, à la lettre (`addLine(log.message())` —
  le message est affiché TEL QUEL). Le moteur compose et trie (D-21). La garde
  `EngineConsolePassThroughTest` verrouille le principe : la branche moderne n'a
  plus le droit de référencer une seule chaîne de composition locale, et la
  composition locale survit uniquement dans la branche héritée (moteur d'avant
  le protocole 4 — dégradation D-21, sans jamais doubler l'affichage).
- **Tous les paramètres d'exécution sont exposés** : la carte « Paramètres du
  moteur » couvre l'équivalent des options d'une ligne de build — niveau de
  journal (`WARN` le `-w`, `LIFECYCLE` le défaut, `INFO` le `-i`, `DEBUG` le
  `-d`), tâches demandées (`assemble`, `core:assemble`… vide : tout le graphe,
  protocole 5 / D-22), hors ligne (`--offline`), parallélisme
  (`--max-workers`), basse mémoire forcée (défaut : automatique selon la RAM,
  v0.2.15). `EngineArguments` traduit les saisies libres ; une saisie invalide
  rend le défaut, la sémantique reste AU MOTEUR (bornage, clôture, tri).
- **Les paramètres voyagent avec la reprise** : capturés sur le fil d'interface
  au lancement (les champs d'écran ne se lisent jamais depuis un fil
  d'arrière-plan), ils sont rejoués TELS QUELS par la reprise automatique
  (D-20) — un écran touché pendant le build ne change pas le build en cours.
  Ils survivent au redémarrage de la coquille (préférences), comme la verbosité.
- **La langue des sorties appartient au moteur** : le français des lignes
  (`> Tâche core:jar — À JOUR`, `BUILD ÉCHOUÉ…`) est ÉMIS par le moteur
  (`BuildConsole`, D-21) — la coquille n'affiche rien d'elle-même dans le
  journal, donc ne traduit rien non plus. Une autre langue serait une évolution
  du MOTEUR (un argument de la requête), jamais une traduction côté affichage :
  deux coquilles traduiraient divergemment. **C'est arrivé en v0.4.2 : voir
  D-26.**

### D-26 — La langue des sorties du moteur est un argument (v0.4.2, protocole 8)

Suite de D-25 : l'utilisateur choisit français ou anglais pour les sorties du
MOTEUR — le catalogue des messages vit côté moteur (une seule console, D-21),
la coquille CHOISIT, le moteur COMPOSE, la coquille affiche sans rien
retoucher.

- **Un argument, pas une traduction locale** : `BuildOptions.language`
  (`"fr"`/`"en"`, protocole 8, additif en fin de charge) part avec la requête
  de build. Le moteur compose TOUT dans la langue demandée — lignes de tâches,
  badges, verdicts, blocs d'échec, décomptes, piles, diagnostics, annonces,
  répertoire des tâches — via le catalogue `Texts` (une méthode par message,
  deux textes par méthode). L'anglais suit la console du moteur de référence :
  `> Task :app:compileJava — UP-TO-DATE`, `BUILD SUCCESSFUL in 12s`,
  `FAILURE: Build failed with a task.`, `* What went wrong:`.
- **Défaut : le français, strictement** : la langue historique du moteur. Les
  textes français par défaut sont inchangés octet à octet (fichiers d'or de la
  console régénérés identiques) : aucune coquille installée ne voit ses
  sorties changer sans demander `"en"`.
- **Le défaut du processus** : `--lang=fr|en` sur la ligne du moteur, puis la
  variable d'environnement `FORGE_LANG`, français sinon. Il sert les messages
  HORS build (répertoire des tâches, stderr d'écroulement) et les coquilles
  anciennes qui n'envoient pas la langue (la charge d'avant le protocole 8
  porte la langue ABSENTE — null — le moteur suit alors SON défaut, jamais un
  « fr » figé qui volerait le choix d'un moteur lancé `--lang=en`).
- **La trace JSON** : les CLÉS du fichier restent le format filaire stable
  (les coquilles installées les lisent) ; les VALEURS du journal suivent la
  langue du build.
- **Périmètre documenté** : les avertissements d'import du modèle (les
  constructions Gradle non comprises, `ProjectModelLoader`/`ImportGradle`) et
  les exceptions de validation du modèle restent en français cette version —
  leur traduction suivra au prochain lot (ils ne passent pas par la console de
  tâches du moteur).

## 4. Installateur (détail)

Séquence du premier lancement (chaque exigence du cahier des charges y est visible) :

```mermaid
sequenceDiagram
    participant U as Utilisateur
    participant A as Assistant (app)
    participant S as setup/
    participant R as Serveur (HTTPS)
    U->>A: Premier lancement
    A->>S: plan(engineHome)
    S->>R: GET manifest.json + manifest.sig
    S->>S: ECDSA (clé épinglée) + SHA-256
    A->>U: Composants, tailles, total, espace libre, avertissement mobile
    U->>A: Accepte (ou fournit un paquet local)
    loop chaque composant
        S->>R: Range: bytes=N- (reprise)
        S->>S: SHA-256 du partiel + assemblage
    end
    S->>S: extraction anti-zip-slip vers staging/
    S->>S: chmod lecture seule, staging → engines/<v> (atomique)
    S->>S: installé.json (temp + renommage)
    A->>U: Moteur prêt (ou retour arrière : staging supprimé)
```

- **Planification** : le plan (`Plan`) calcule l'ensemble à télécharger (composants, tailles,
  total, espace requis), compare à l'espace libre (port `StorageInfo` injecté par la coquille —
  `StatFs` sur appareil, simulé en test), et signale la connexion payante (port `NetworkInfo`).
- **Téléchargement reprenable** (corrige P-4) : écriture dans `downloads/<id>.part`, reprise par
  `Range` quand le serveur l'annonce, sinon redémarrage ; `fsync` régulier ; progression et
  annulation en rappel ; cohérence du partiel vérifiée avant assemblage.
- **Installation atomique** : extraction vers `engines/.staging-<uuid>/`, permissions lecture
  seule posées, puis **renommage** du staging en `engines/<version>` ; `installé.json` mis à
  jour en dernier, atomiquement. Échec à n'importe quel pas → suppression du staging, état
  précédent intact. **Mise à jour** = installer la nouvelle version puis basculer le pointeur
  puis supprimer l'ancienne. **Réparation** = vérification des sommes des fichiers installés
  puis réinstallation des composants altérés. **Désinstallation** = suppression + mise à jour
  du pointeur. **Hors ligne** : l'assistant accepte un répertoire local (SAF) contenant
  manifeste + signature + composants ; mêmes vérifications, zéro réseau.
- **Tant que le moteur n'est pas installé**, chaque fonction de build est désactivée avec un
  message unique et actionnable (« Installez le moteur pour construire »).

## 5. Moteur de tâches (détail)

- **API de tâche** : `Task` = `descriptor` (nom unique, type, dépendances, entrées/sorties
  typées, propriétés) + `execute(TaskContext)` ; `TaskContext` expose journal, jeton
  d'annulation, horloge, système de fichiers enraciné au projet. Les entrées/sorties sont
  déclarées **avant** l'exécution : c'est ce qui rend l'oracle D-12 et l'ordonnancement
  possibles.
- **Graphe** : construction depuis le modèle (D-11), validation des cycles par tri par niveaux
  (Kahn) au moment de la construction — message d'erreur listant le cycle constaté
  (le moteur de référence inférait des dépendances par préfixe de chemin non borné, C-5 ;
  nos dépendances sont explicites).
- **Exécuteur** : file de prêtes — une tâche dont toutes les dépendances sont terminées est
  soumise au pool borné (D-02) ; pas de barrière par niveaux (gain sur les DAGs irréguliers),
  mais l'exécution reste **déterministe dans l'ordre de démarrage** (tri stable) pour des
  traces reproductibles. Statuts remontés par rappel → trames D-07.
- **Journaux** : tampon circulaire borné par build (corrige P-7), niveaux, et **rédaction de
  secrets** au point d'entrée (D-09).

## 6. Pipelines (conception, implémentés en étapes 8-10)

**Java** : `CompileJava` (ECJ en travailleur, `--release` configurable, processeurs
d'annotations), `Jar` (sorties déterministes — dates fixes dans les entrées de zip, parité
REF-066), normalisation du classpath pour l'empreinte (D-12). L'incrémental fin (recompilation
du seul fichier touché) viendra après la parité fonctionnelle ; l'up-to-date par tâche + les
empreintes ABI (voir §7) en donnent déjà l'essentiel du bénéfice — c'est le constat fait chez
le moteur de référence (REF-035, REF-131, REF-132).

**Plate-forme de compilation (v0.2.7)** : sur l'ART d'un appareil, ECJ ne peut emprunter
aucune classe de l'hôte (la plate-forme vit en dex/oat, illisibles pour lui) — sans
bibliothèque de plate-forme explicite, la moindre classe échoue sur `java.lang.Object`.
Tout module reçoit donc `android.jar` (composant `platform-<api>` installé) comme
bibliothèque de plate-forme quand le moteur tourne sur ART ; à un niveau ≥ 9, le frontal
par lots ne sait pas l'employer (refusé sur `-bootclasspath`, pas d'image `jrt`) : la
compilation passe par le compilateur INTERNE d'ECJ sur un environnement de noms classique
(`HeadlessCompiler`, REF-155), plate-forme posée comme simple bibliothèque. Sur JVM de
bureau, la plate-forme reste vide — sémantique JDK historique. Les tranches lambda
(`StringConcatFactory`, `LambdaMetafactory` — omises d'android.jar, exigées par tout
compilateur 9+ pour concaténations et lambdas) sont embarquées comme ressource
`/lambda-stubs.jar` du jar du moteur : signatures seules, servies en dernier recours par
l'environnement de noms, jamais dexées (REF-156).

**Android** : `Aapt2Compile`/`Aapt2Link` via `NativeResourceCompiler` (D-04) avec parsing de
la sortie en diagnostics structurés (REF-063 — parité), fusion de manifestes Java pur (parité
REF-064), `Dex` (bibliothèque d8 en travailleur, cache de dex des bibliothèques par empreinte
de contenu — les trois niveaux constatés REF-081/REF-092 restent la référence), packaging zip
aligné, signature (apksig, v2 minimum, v1 selon `minSdk` du projet cible), installation via
`PackageInstaller` avec confirmation (parité REF-070). Fusion de ressources **incrémentale**
par fichier (corrige P-1) : index source→sortie avec empreintes, seules les ressources
modifiées sont re-compilées/re-liées.

**Résolveur** : POM/BOM en XML durci (D-09, parité REF-121), médiation de versions
« plus proche gagne » **et** politique d'échec-sur-conflit qui échoue réellement (corrige
C-7), comparateur de versions aligné sur la sémantique Maven et testé sur la suite de cas
connus, cache hors ligne, bornes de résolution avec diagnostic (corrige C-16), sommes
vérifiées (D-05).

## 7. Améliorations évaluées, justifiées, priorisées

| # | Amélioration | Source | Coût | Gain attendu | Priorité | Décision |
|---|---|---|---|---|---|---|
| A-1 | Chaîne d'approvisionnement vérifiée (manifeste signé, SHA-256, HTTPS strict) | S-1, S-2, S-5 | faible | sécurité — bloque l'injection de code arbitraire | **P0** | dans la Phase 4 (installateur) |
| A-2 | Reprise de téléchargement | P-4 | faible | un échec à 90 % ne repart pas de zéro | **P0** | idem |
| A-3 | Annulation de bout en bout sans orphelin | C-1 | moyen | exigence du cahier des charges ; ressources rendues | **P0** | étape 6 |
| A-4 | Écritures atomiques + versions de format généralisées | C-2, C-11, C-13 | faible | plus d'états incohérents après crash | **P0** | transverse (utilitaire commun) |
| A-5 | Parallélisme calculé + file de prêtes | P-3, REF-104 | faible | gains directs multi-cœurs | **P0** | étape 6 |
| A-6 | Empreintes par contenu (classpath, sorties) | C-6, C-18 | faible | finis les faux up-to-date | **P0** | étape 7 |
| A-7 | Diagnostics structurés à travers l'IPC | REF-040/053 | faible | parité — l'éditeur saute à l'erreur | **P0** | étape 2+ (dès les trames) |
| A-8 | Cache de sorties générique adressé par contenu, borné (LRU) | comparaison Gradle, P-2, P-5 | moyen | la plus grande fonctionnalité Gradle absente du référentiel ; restauration après clean | **P1** | après la parité (étapes 8-10), conception déjà compatible (empreintes D-12) |
| A-9 | Fusion de ressources incrémentale | P-1 | moyen-élevé | plus grand goulot constaté | **P1** | étape 10, v1 |
| A-10 | Empreintes d'ABI / compile avoidance | C-6, REF-035 | moyen | recompilation en cascade évitée | **P1** | avec A-8 |
| A-11 | Mode basse mémoire | cahier des charges | faible | téléphones 3-4 Go servis | **P1** | budgets D-09 dès l'étape 4 |
| A-12 | Builds reproductibles (dates fixes, versions outillées dans la trace) | REF-066 | faible | traçage, confiance | **P2** | transverse |
| A-13 | Trace de build exportable (JSON : tâches, durées, versions) | cahier des charges | faible | diagnostic à distance | **P2** | étape 11 |
| A-14 | Cache de configuration (mémoïser le graphe par empreinte du modèle) | comparaison Gradle | moyen | reconfiguration évitée | **P2** | plus tard — modèle déclaratif déjà bon marché |
| A-15 | Bibliothèques pré-dexées téléchargeables (signées) | REF-129 | élevé | premiers builds plus rapides | **P3** | idée gardée, non engagée |
| A-16 | Surveillance de fichiers continue | comparaison Gradle | moyen | réactivité | **P3** | non engagée (batterie) |

## 8. Ordre d'implémentation (mise à jour du plan Phase 4)

Les 13 étapes du plan initial, affinées par cette conception :

1. **Squelette Gradle multi-modules** (`api`, `client`, `setup`, `engine`, `app`), wrapper,
   CI étendue (build + tests JVM + assemblage coquille).
2. **Contrat + moteur factice** : `api/` complet (trames, poignée de main, messages),
   `EngineMain` factice (ping, version, événements scriptés), `client/` (lanceur, superviseur,
   corrélation), coquille minimale. *Tests* : round-trip de trames, refus d'incompatibilité
   de protocole, événements reçus de bout en bout (lancement d'une vraie VM enfant en test
   JVM).
3. **Installateur** : manifeste + signature, téléchargement reprenable, vérification,
   installation atomique, mise à jour/réparation/désinstallation, plan + assistant.
   *Tests* : faux serveur HTTP (reprise après coupure, manifeste falsifié refusé, HTTP refusé,
   zip-slip refusé, installation interrompue puis reprise, hors ligne).
4. **Chargement réel** : lanceur sur le moteur installé, poignée de main complète, `STATUS`.
   *Tests* : JVM (lancement `java`), appareil signalé non vérifié (`app_process`).
5. **Moteur de tâches** : modèle `forge.json` → DAG, cycles, niveaux. *Tests* : cycles refusés
   avec message, niveaux corrects, graphe multi-modules d'exemple.
6. **Exécuteur** : file de prêtes, pool borné, annulation D-08, journaux. *Tests* : plafond de
   parallélisme mesuré, annulation rapide et sans orphelin, échec propagate et arrête.
7. **Empreintes et magasin** D-12. *Tests* : toucher un fichier ne relance que les tâches
   concernées, corruption du magasin → re-run sûr, écritures concurrentes.
8. **Pipeline Java** : ECJ, classpath normalisé, Jar déterministe. *Tests* : compilation
   d'un projet multi-modules, incrémentalité par tâche.
9. **Résolveur** : POM, médiation, cache, intégrité, hors ligne. *Tests* : conflits, bornes,
   sommes fausses rejetées.
10. **Pipeline Android** : ressources (aapt2 natif), dex (d8), packaging, signature,
    installation. *Tests* : build complet d'un projet exemple APK installable (sur JVM pour
    tout sauf l'installation), ressources incrémentales.
11. **Diagnostics et console** : rédaction, tampon borné, trace exportable, intégration
    coquille.
12. **Packaging et publication** : CI qui construit les composants, les dex, publie le
    manifeste signé et les artefacts.
13. *(Optionnel)* Import Gradle statique.

Chaque étape : lecture ciblée du moteur de référence avant, comparaison consignée dans
`REFERENCES.md` après, tests, commit atomique. Les étapes 1-2 livrent déjà la colonne
vertébrale observable (coquille qui parle à un moteur dans un autre processus) ; l'étape 8
livre le premier build réel ; l'étape 10 le premier APK.

## 9. Hypothèses, risques et non-vérifiés

1. **`app_process` depuis une application** : mécanisme éprouvé par des outils connus et par
   les forks du moteur de référence (REF-088), mais **non vérifié par nous sur appareil** à ce
   jour ; le repli `DexClassLoader` est conçu et testable, sa bascule est un changement de
   lanceur. Signalé dans `limites-et-suite.md` jusqu'à vérification.
2. **Tueur de processus fantômes (Android 12+)** : atténué par le service premier plan, le
   budget ≤ 3 travailleuses et l'extinction au repos ; les très gros builds peuvent demander à
   l'utilisateur de lever la restriction (documenté dans `distribution.md`). Le moteur survit
   à la mort d'une travailleuse (relance une fois, puis échec propre avec diagnostic).
3. **`targetSdk 28`** : assumé (D-04) ; interdit à terme toute distribution Play (déjà
   impossible pour ce modèle — `distribution.md` §2) ; testé à chaque sortie sur les versions
   Android récentes (la plateforme respecte les contraintes W^X selon le `targetSdk`, nos
   binaires tournant depuis le stockage privé en restent les bénéficiaires).
4. **Taille du moteur dexé** : ECJ + d8 + apksig dexés ≈ 20-25 Mo — à mesurer à l'étape 12 ;
   le découpage D-06 permet de maigrir si besoin.
5. **Non-vérifié sur ART** à ce jour (aucun code exécuté sur appareil) : chaque étape de la
   Phase 4 dira explicitement ce qui a tourné sur JVM uniquement. Les candidates au péage
   ART connues : `ProcessBuilder` + permissions d'exécution, comportement d'`app_process` par
   OEM, JIT sur les classes chargées par classpath (contournement connu côté référence,
   REF-133 — à réévaluer sur nos propres exécutions).

### D-27 — Les processeurs d'annotations : exécuter Java, dire le mur Kotlin (v0.4.3)

Constat de l'épreuve réelle (demande du 4 décembre 2026 : « éprouver le moteur
sur un projet réel multi-module avec Hilt Dagger, Room, Compose, Java ») :
la pile moderne vit de la génération de code à la compilation — la question
n'était pas SI le moteur devait parler aux processeurs, mais où s'arrêter
honnêtement. Le moteur de référence exécute trois familles : `annotationProcessor`
(Java, API `javax.annotation.processing`), kapt (Kotlin, par talons) et KSP
(Kotlin, Symbol Processing). Deux familles, un mur et un passeur.

- **`annotationProcessor` S'EXÉCUTE, sur les deux chemins du compilateur.** ECJ
  porte toute la plomberie d'apt en processus ; le frontal par lots la branche
  par `-processorpath`/`-s` (chemin JVM), et le compilateur INTERNE — celui
  d'une bibliothèque de plate-forme (android.jar) et de l'appareil — l'active
  par son champ public `annotationProcessorManager`. Le passeur (`AptRunner`)
  fournit le gestionnaire (découverte `ServiceLoader` sur le chemin de
  processeurs résolu par Maven, isolement délibéré du classpath hôte),
  l'environnement (rélié au vrai compilateur : le modèle d'éléments lit les
  liaisons du build en cours) et le messager (messages des processeurs en
  diagnostics structurés, jamais avalés — un `[Dagger/MissingBinding]` est une
  erreur de build comme chez le moteur de référence). Le drapeau décisif,
  mesuré : `CompilerOptions.storeAnnotations` — sans lui, la fermeture
  `AnnotatableTypeSystem` n'a pas lieu, les tours voient des racines vides et
  AUCUN processeur n'est jamais invoqué.
- **Le passeur est un JAR-RESSOURCE chargé par réflexion** (`/apt-runner.jar`,
  motif du composant compilateur Kotlin) : il référence l'API `java.compiler`
  du JDK, ABSENTE du runtime Android — l'audit de surface ART le refuse dans
  les classes du moteur, à juste titre (un build appareil mourrait de
  `Failed resolution of: Ljavax/annotation/processing/Processor;`). Sur
  l'appareil, un PRÉCONTRÔL échoue le premier : le build s'arrête d'un message
  qui dit la limite, jamais d'une classe introuvable.
- **kapt et KSP sont LUS et JAMAIS exécutés — le mur est dit au moment juste.**
  La génération depuis du Kotlin exige des talons que le moteur ne livre pas ;
  les déclarer ne doit pas produire un mur de « références non résolues » trois
  tâches plus tard. L'import les porte au modèle (`kaptProcessors`) avec un
  avertissement localisé ; la compilation du module échoue D'ABORD d'un
  message qui cite les processeurs et la sortie honnête (réécrire la partie en
  Java — `annotationProcessor` s'exécute — ou attendre la livraison de KSP).
  `testAnnotationProcessor` est signalé, pas exécuté (pas d'apt au source set
  de test — écart documenté).
- **Les sources générées restent lisibles** : `build/<module>/generated/sources/annotations/`
  (comme le moteur de référence), classes compilées dans `classes/` du module,
  répertoire nettoyé avant chaque passage (un processeur retiré ne laisse pas
  d'orphelin), chemin de processeurs résolu dans
  `build/<module>/resolved/classpath-processors.json` — un processeur n'est pas
  une dépendance : jamais sur le classpath du module.
- **L'épreuve a corrigé le moteur au passage** : (1) un empaquetage Maven
  « bundle » (OSGi : guava par Room) est un jar — refusé à tort, il tuait la
  résolution du chemin de processeurs ; (2) `inlineJsrBytecode` — les options
  brutes du compilateur interne le laissaient désactivé : tout `try/finally`
  Java compilé contre une bibliothèque de plate-forme mourait de « SANITY
  CHECK: Invalid opcode -88 » (jsr émis, scanner de tables de pile égaré) ;
  (3) la fermeture `api` des frères manquait aux modules ANDROID (un frère
  exportant un frère, le consommateur ne voyait pas ses classes — échec de
  compilation ET classes absentes du DEX) ; (4) l'isolement du chargeur de
  découvertes (le compilateur Kotlin embarqué porte un processeur javaslang,
  tisseur de bytecode, qui corrompait les unités générées).
- **L'écart assumé d'ECJ** : il COMPLÈTE les types référencés là où javac est
  paresseux — une classe de bibliothèque exposant `androidx.lifecycle.LiveData`
  dans une signature doit la voir au classpath : un projet réel sous Forge
  déclare la dépendance explicitement (l'exemple `application-moderne` le
  documente), quand le moteur de référence s'en passe. La parité complète
  exigerait un mode paresseux qu'ECJ n'offre pas ; l'explicitation est la
  sortie honnête.

---

### D-28 — KSP s'exécute : le frontal autonome KSP2, chargé par réflexion (v0.4.4)

Le mur de la v0.4.3 tombait par ce qu'il disait attendre : la génération de
code KOTLIN (« kapt/KSP non livrés »). La v0.4.4 l'exécute — par la même
architecture que le moteur de référence (registre REF-167 et suivants) ;
le sondage v0.4.4 l'a rejouée : Room 2.7.0 réel, sortie OK,
`AppDatabase_Impl.kt` généré.

- **KSP2 autonome, pas kapt — jamais kapt.** kapt exige le frontal javac et
  sa génération de talons : invivable sous un moteur qui compile par ECJ et
  kotlinc embarqués (la référence a tranché pareil). KSP2, lui, expose une
  entrée autonome de BIBLIOTHÈQUE —
  `KotlinSymbolProcessing(KSPConfig, fournisseurs, journal).execute()` — qui
  analyse Kotlin et Java par sa propre copie RELOCALISÉE de l'API d'analyse
  (préfixe `ksp/` : aucune collision avec le compilateur embarqué, chargé
  dans un chargeur ISOLÉ). Le modèle sépare désormais `kaptProcessors` (le
  mur, message qui dit le remède : `ksp(...)`) de `kspProcessors` (exécutés).
- **La tâche `<module>:kspKotlin`, avant les compilations.** L'ordre du
  moteur de référence : la génération AVANT la compilation, les sources
  générées sont des sources du module à part entière —
  `build/<module>/generated/sources/ksp/{kotlin,java,resources}` que
  `compileKotlin` (compilation jointe : `.kt` générés compilés, `.java`
  générés parsés) et `compileJava` (ECJ compile les `.java` générés)
  collectent ; classes et caches du frontal HORS de la racine
  (`generated/ksp-état/`), jamais collectés, jamais dans l'empreinte.
  `android.jar` rejoint le classpath d'ANALYSE : c'est lui qui dit la
  plateforme cible aux processeurs (Room y admet les DAO non suspendus — sur
  une plateforme JVM seule, il les exige : la sémantique KMP réelle, mesurée
  au sondage).
- **Le chargeur isolé et la réflexion — zéro dépendance de compilation.** Le
  moteur ne connaît AUCUNE classe KSP : le frontal (~61 Mo,
  `symbol-processing-aa-embeddable` 2.0.21-1.0.28, la ligne du compilateur
  embarqué), l'API fine et la configuration sont localisés sur le classpath
  du moteur (la sonde de classe du plugin Compose), puis chargés AVEC les
  jars de processeurs du module dans un chargeur enfant. Trois leçons de
  l'architecture observée, toutes implémentées : la découverte
  `META-INF/services` lit les jars ORIGINAUX (jamais `ServiceLoader` : le
  dexage des ressources perd les descripteurs), le journal COMPTE les
  erreurs (KSP2 peut rendre OK d'un passage qu'un processeur a avorté — une
  erreur comptée échoue la tâche), la locale FORMAT est épinglée sur
  `Locale.ROOT` le temps du passage (KotlinPoet formule les littéraux avec
  la locale par défaut — une locale à chiffres non latins produit du code
  que kotlinc refuse).
- **Le chemin de processeurs n'est pas un classpath.** Les `ksp 'g:a:v'` se
  résolvent par Maven dans `build/<module>/resolved/classpath-ksp.json`, la
  tâche les consomme seule — le module ne voit jamais ses processeurs.
- **L'appareil reste un mur honnête.** Le frontal n'est pas encore distribué
  en composant dexé : la tâche échoue du PREMIER message qui dit la limite
  (même précontrôle que l'apt v0.4.3), jamais d'un `NoClassDefFoundError`
  nu. Le suivi est consigné (limites-et-suite.md) : composant dexé, puis le
  « thin KSP » sur l'API d'analyse déjà embarquée.
- **Hilt suit, pas encore.** Son processeur KSP tournerait (il est un
  processeur comme un autre), mais son insertion exige en plus la
  réécriture POST-COMPILATION des classes `@AndroidEntryPoint` (l'option
  `disableAndroidSuperclassValidation` est une PROMESSE que quelqu'un
  réécrit la superclasse — la poser sans la réécrire échange un échec de
  build contre une application qui n'injecte jamais rien, silencieusement).
  La tâche-copie de transformation est spécifiée, pas livrée : le mur reste
  dit, honnêtement.
- **L'épreuve a encore corrigé le moteur au passage** : (1) les dépendances
  de variante SANS version (métadonnées KMP : Room 2.7 exige kotlin-stdlib
  sans version) adoptent la version du POM quand il la porte, sinon celle
  du graphe — la sémantique Gradle, en deux replis bornés ; (2) un
  empaquetage « pom » est un PORTE-MÉTADONNÉES (kotlin-stdlib-common) : sa
  descente est lue, AUCUNE classe ne rejoint un classpath ; (3) le cache
  négatif se marque à l'absence PARTOUT — un marqueur posé au premier 404
  (Central manque presque tout l'androidx) empoisonnait une résolution
  sœur PARALLÈLE en train de télécharger le même fichier du dépôt suivant
  (course mesurée sur l'exemple).

### D-29 — Hilt s'exécute : la réécriture post-compilation, le composant ksp, la publication sérialisée (v0.4.5)

Le mur de la v0.4.4 était dit avec précision (« Hilt suit dans la foulée
dès que la réécriture post-compilation sera livrée ») : la v0.4.5 la livre —
le rôle du plugin Gradle de Hilt, réécrit pour le moteur, plus les deux
murs voisins tombés au passage (le composant dexé du frontal, la course de
séquence de la chaîne de publication).

- **La tâche `<module>:rewriteHilt` — une COPIE, jamais en place.** Chez la
  référence, le processeur hilt GÉNÈRE les bases `Hilt_` (sources), et le
  PLUGIN Gradle permute par bytecode la superclasse des classes
  `@AndroidEntryPoint` — sans lui, l'application compile et l'injection
  n'arrive JAMAIS : c'est le silence que D-28 refusait d'échanger contre un
  échec de build. Ici : la tâche copie la sortie de compilation vers
  `build/<module>/classes-hilt/` et ne réécrit QUE dans la copie
  (l'original reste l'oracle d'empreinte des tâches de compilation) ; le
  dexeur, le jar et les consommateurs aval collectent la COPIE quand la
  transformation est active. L'activation est une SONDE (un artefact hilt au
  chemin `ksp` — motif du plugin Compose : aucune configuration à exiger de
  l'utilisateur).
- **La chirurgie minimale, SANS ASM — trois écritures.** Le fichier de
  classe est gelé par la JVMS §4 : (1) l'attribut `super_class` pointe
  l'entrée `CONSTANT_Class` de la base `Hilt_` (APPENDUE au pool de
  constantes, insérée à sa fin — rien d'avant ne bouge) ; (2) dans les codes
  des constructeurs, l'opérande `u2` de chaque
  `invokespecial AncienneBase.<init>` devient l'index d'un `MethodRef` NEUF
  vers `Hilt_Nom.<init>` — le vérificateur de la JVMS REFUSE le seul
  échange d'attribut (`VerifyError: Bad <init> method call`, mesuré au
  premier essai) et les `new AncienneBase()` éventuels gardent l'ancien
  MethodRef (leur récepteur n'est pas `this`) ; (3) l'élément `value` de
  l'annotation `@AndroidEntryPoint` reçoit le DESCRIPTEUR de la base —
  `Lpaquet/Hilt_Nom;` en `CONSTANT_Utf8` : le `class_info_index` de la JVMS
  désigne un UTF8 en pratique (javac mesuré, ASM, kotlinc), et le lecteur
  ASM du frontal Kotlin (`readUTF8` + `Type.getType`) CRASHAIT sur la forme
  « entrée Class » du premier essai (mesuré). Les instructions sont
  PARCOURUES par la table complète des longueurs (commutateurs alignés et
  `wide` compris), jamais cherchées en octets bruts — un immédiat ne se
  confond jamais avec un opérande de pool.
- **La promesse tenue, pas posée.** L'option
  `dagger.hilt.android.internal.disableAndroidSuperclassValidation` (le nom
  qualifié complet lu par le processeur : `dagger.hilt.` + le nom déclaré —
  mesuré dans les sources de hilt-compiler 2.56.2, l'option courte est
  INOPÉRANTE) est passée AU processeur par le moteur quand sa sonde voit
  hilt : le processeur génère alors les bases depuis la superclasse SOURCE,
  et la réécriture du moteur tient ce que l'option promet — le moteur
  devance le processeur, jamais l'inverse.
- **La garde du silence d'injection.** Des classes
  `@AndroidEntryPoint`/`@HiltAndroidApp` SANS processeur hilt au chemin
  `ksp` compileraient une application qui n'injecte jamais rien : le dexeur
  rend un AVERTISSEMENT qui le DIT (le cas frontière — la garde couvre les
  applications, le dex n'existe pas pour les bibliothèques — est consigné).
- **Le composant `ksp` — le frontal dexé de l'appareil.** La sonde par
  classe du classpath ne voit pas un jar DEXÉ (ses entrées `.class` ont
  disparu au dexage) : le moteur localise le composant par CONVENTION
  (`lib/ksp.jar` du moteur installé — motif du compilateur Kotlin), chargé
  par délégation parente (la session pose tout `lib/*.jar` au classpath de
  la VM moteur). Le mur suivant est dit honnêtement : les PROCESSEURS
  téléchargés ne se chargent pas sur ART (les octets `.class` d'un jar ne
  s'y définissent pas — le compilateur Kotlin le dit depuis v0.2.14) — la
  liste bénie des processeurs dexés à l'avance est le suivi consigné
  (motif de la référence : le dexage à l'exécution d'un jar téléchargé
  violerait la politique Play).
- **Frontal 2.1.10-1.0.31 — la ligne qui voit ses propres tours.** La ligne
  2.0.21-1.0.28 (celle du compilateur embarqué) ne rendait PAS les fichiers
  générés au tour N visibles aux requêtes de PAQUET du tour N+1 : la racine
  agrégée `_demo_app_App` n'était jamais lue, le composant
  `DaggerApp_HiltComponents_SingletonC` jamais généré — mesuré au sondage
  (le marqueur visible au tour 2 sous 2.1.10, JAMAIS sous 2.0.21). Le
  frontal est autonome (API d'analyse relocalisée sous `ksp/`, aucune
  exigence sur la version du compilateur embarqué) et hilt-compiler 2.56.2
  dépend lui-même de la ligne 2.1.10 : la monter aligne le moteur sur ce
  que le processeur attend.
- **La publication sérialisée — la course mesurée du 2026-12-04.** Deux
  étiquettes poussées en UNE commande sont créées par GitHub dans un ordre
  ARBITRAIRE : la course de v0.4.4 fut créée AVANT celle de v0.4.3, et la
  séquence signée (le numéro d'exécution) dit 113 APRÈS une 114 publiée —
  l'anti-recul des coquilles aurait refusé le NOUVEAU manifeste. La
  séquence devient le MAXIMUM des manifestes PUBLIÉS + 1 (lue des releases
  existantes, l'historique entier) et les publications sont SÉRIALISÉES
  (`concurrency` sur le job de publication) : la course ne se rejoue plus.
  La leçon opérationnelle est consignée : les étiquettes de version se
  poussent UNE PAR UNE.

### D-30 — Le banc de performances : mesurer avant d'optimiser (chantier 0, feuille de route)

La feuille de route d'amélioration exige que CHAQUE chantier de performance
s'appuie sur des chiffres avant/après produits par un banc COMMUN — « on ne
peut pas améliorer ce qu'on ne mesure pas ». Avant ce chantier, les mesures
vivaient dans les messages de commit et les rapports d'atelier : ponctuelles,
non comparables, personne ne pouvait dire si un changement avait accéléré ou
ralenti la boucle de build. Trois choix structurent le banc livré
(module `:bench`, `bench/README.md`) :

- **Le banc pilote le VRAI moteur dans une VM séparée, par le contrat.** Pas
  de moteur in-process, pas de moteur factice : `JavaVmLauncher` + `EngineClient`
  (le même chemin que la coquille), le classpath du banc étant celui de la VM
  moteur — l'équivalent JVM du `CLASSPATH` engine.jar + `lib/*.jar`. S1 (« à
  froid ») est ainsi HONNÊTE : caches vidés (état du projet, seaux dex, cache
  Maven partagé) et moteur fraîchement lancé ; S2..S7 rejouent sur le MÊME
  moteur chaud, les éditions restant en place d'un scénario au suivant — la
  boucle réelle de l'utilisateur. Un scénario qui échoue ARRÊTE son projet :
  les suivants sont consignés « abandonnés », jamais mesurés sur un état cassé.
- **Les compteurs vivent dans la trace, pas dans le protocole.** Une tâche
  pose ses mesures par `TaskContext.counter` (« recompiledFiles »,
  « classesRedexees », « seauxReconstruits »/« seauxRepris ») ; l'exécuteur
  les vide vers la trace JSON (format v2) sur chaque chemin de sortie. La
  coquille n'en entend pas parler : AUCUN bump de version de protocole,
  AUCUNE dégradation à écrire. Au passage, un bogue latent est tombé : le
  compte de « reprises » du dexage lisait une sentinelle au mauvais nom
  (« .seau-complet » contre « .bucket-complete ») — il annonçait toujours
  zéro ; `bucketOfDetaille` dit maintenant reconstruit/repris, et les
  compteurs mesurent le travail RÉEL.
- **La référence CI se mesure sur le matériel de la CI, jamais ailleurs.** Le
  job `bench` compare chaque scénario S2-S5 à
  `bench/results/reference-ci.json` (alerte au-delà de 20 %, le job
  échoue) ; la référence se régénère UNIQUEMENT par le job manuel
  `bench-baseline` (workflow dédié), qui la consigne dans le dépôt. Une
  référence mesurée sur la machine d'un développeur comparerait des
  machines, pas des builds.

*Options écartées :* un banc in-process (plus simple, mais S1 aurait menti —
kotlinc en environnement persistant, caches d'objets chauds — et la mémoire
du moteur serait indissociable de celle du banc) ; des compteurs dans les
événements du protocole (un bump de version pour de la télémétrie que la
coquille n'affiche pas) ; une référence posée par un développeur (bruit
matériel indissociable du bruit logiciel).

*Conséquences :* `docs/performances.md` porte les valeurs de départ et
l'historique ; chaque PR de performance joint son avant/après (règle 0.3 de
la feuille de route) ; la mémoire se mesure par lecture `/proc` (RSS du
moteur échantillonné par scénario, pics propres des enfants) — sans `/proc`,
le rapport dit `-1`, jamais un faux zéro. Le banc est pur Java
(ART-compatible) : sa première exécution sur appareil (dexé, lancé par
`app_process`) validera les mesures mémoire d'ART, procédure consignée dans
`docs/limites-et-suite.md`.

### D-31 — Le banc de fidélité : un taux de compatibilité mesuré, jamais déclaré (chantier 5, feuille de route)

La feuille de route remplace « ça marche sur nos exemples » par un taux
MESURÉ et publié. Trois choix structurent le banc livré (module `:fidelity`,
`fidelity/corpus.yml`, page générée `docs/fidelite.md`) :

- **La comparaison est SÉMANTIQUE là où les compilateurs diffèrent, BYTE à
  byte là où le contenu doit être identique.** Cinq axes : classes (champs et
  méthodes, SIGNATURES seules — les corps divergent par construction entre
  ECJ et javac), manifeste fusionné et table arsc (dumps du MÊME aapt2,
  normalisés), empreintes des contenus hors signatures (assets, ressources
  Java), natif. Les signatures d'APK sont exclues : chaque côté signe avec sa
  clé de débogage. Le lecteur dex est MAISON (en-tête, ids, class_defs,
  class_data) : déterministe, reproductible, sans outil externe — et sa
  justesse est testée contre de vrais APK ; les QUATRE listes de class_data
  recommencent chacune à un index ABSOLU (subtilité mesurée : les traiter en
  deux listes continues désynchronisait la dernière classe du dex).
- **Le corpus est FIGÉ au commit, la grille de classement ne pardonne rien.**
  34 projets open source épinglés par `git ls-remote` (catégories : Java,
  Kotlin, Compose, Hilt/Room, multimodule, DSL Groovy/Kotlin, catalogues,
  natif, et des sondeurs VOLONTAIRES de refus franc — safeargs,
  google-services, kapt : la classe attendue y est
  `NON_PRIS_EN_CHARGE_SIGNALÉ`, jamais `ÉCHEC`). Un écart non couvert par
  `fidelity/accepted-deviations.yml` (liste vide au départ, chaque règle porte sa
  RAISON) est un `ÉCART` : c'est la porte « zéro échec silencieux » de la
  feuille de route — tout APK différent sans raison écrite est un bug
  bloquant. Une référence Gradle qui ne construit pas est classée
  `RÉFÉRENCE_EN_ÉCHEC` : hors décompte, Forge n'est pas juge de projets cassés.
- **La cadence respecte le quota.** Le dépôt est privé : les minutes
  d'Actions ne sont pas illimitées. Le workflow `fidelite.yml` tourne
  HEBDOMADAIREMENT sur un sous-ensemble de veille (8 projets, un exécutant) ;
  le corpus COMPLET (six lots parallèles, fusion des résultats, tableau de
  bord consigné dans le dépôt) est un déclenchement MANUEL (« tout »). Le
  test de fumée à l'EXÉCUTION (émulateur, `am start`, `logcat`) reste un
  deuxième temps, consigné dans limites-et-suite.md.

*Options écartées :* des outils externes de comparaison de dex (désassembleur
complet, dépendance et nondéterminisme pour un besoin de SIGNATURES) ; un
corpus à HEAD (irreproductible d'une nuit à l'autre — la mesure du TAUX
deviendrait la mesure du mouvement des dépôts) ; une exécution complète à
chaque poussée (épuise le quota d'un dépôt privé en trois nuits).

*Conséquences :* le taux `IDENTIQUE` + `ÉQUIVALENT` est publié dans
`docs/fidelite.md` (cible initiale 70 %, 90 % à la fin de la phase D de la
feuille de route) ; chaque chantier qui suit (compilation incrémentale, ABI,
dex incrémental, R8/AAB) se valide d'abord contre ce banc — une optimisation
qui change les sorties y est ATTRAPÉE, pas seulement chronométrée.

### D-32 — Le travailleur chaud : les compilateurs dans un processus persistant, l'isolation par l'échelle de tas (chantier 1, feuille de route)

Le constat du chantier 1 : chaque compilation ECJ partait dans un
`app_process` NEUF (1 à 3 s de démarrage par build, choix v0.4.7 dicté par
les manques de mémoire), et kotlinc comme KSP vivaient dans LE tas du
moteur — 1 058 Mo de pic moteur à un S4 kotlin-hilt (mesuré par le banc du
chantier 0), à la limite d'un appareil modeste. La réponse est un processus
de travail PERSISTANT (`CompilerWorkerMain`, lancé paresseusement) qui
héberge ECJ, kotlinc et KSP, relié au moteur par un canal privé. Quatre
choix le structurent :

- **Un canal PRIVÉ, pas le protocole public.** `WorkerChannel` : trames
  longueur-préfixées (`[int32][int8 genre][charge UTF-8]`) sur les flux
  standards du travailleur, charges = les documents TEXTE du fourche
  (arguments, résultats — formats éprouvés par ses tests aller-retour,
  extraits en sérialiseurs partagés). Le contrat moteur↔coquille (`api`) ne
  change PAS pour le travailleur : les deux bouts vivent, changent et sont
  livrés ENSEMBLE. Le travailleur détourne `System.out` vers stderr AVANT
  tout travail (motif `EngineMain`, leçon d8 du chantier 0 : un compilateur
  bavard ne corrompra jamais le canal) ; les requêtes sont sérialisées sur
  UNE voie (l'attente s'y mesure et s'y dit) — la mémoire d'un appareil est
  le goulot, pas la parallélisation des compilateurs.
- **L'isolation par les DONNÉES, pas par les chargeurs.** Une requête ne voit
  JAMAIS l'état d'une autre : options et classpath reconstruits à chaque
  requête, KSP garde son `URLClassLoader` jetable par passage (le cache du
  chargeur par ensemble de jars processeurs, envisagé, est ÉCARTÉ : l'état
  statique des processeurs à travers un chargeur partagé n'a aucune garantie
  d'isolation — exactement le « jamais un résultat faux » de la règle 0.3).
  Seuls les caches de JARS IMMUABLES traversent les builds (empreinte
  chemin+taille+date, `JarCache` : les `ClassFileReader` ECJ et
  rien d'autre — les répertoires de classes des frères, qui changent à chaque
  build, ne sont jamais cachés). La garde des 75 % : un tas occupé au-delà
  du seuil APRÈS un `System.gc()` vide les caches — le travailleur préfère
  relire des jars que mourir.
- **Une échelle de tas avec reprise, pas une promesse de mémoire.** Le tas
  du travailleur reprend l'échelle du fourche (256-768 Mo), chaque marche
  sondée par la poignée PING/PONG du démarrage (une VM qui n'obtient pas son
  tas meurt là, en une seconde, pas au bout de trente secondes de
  compilation), les marches que la mémoire vive ne peut pas porter écartées,
  la marche INFÉRIEURE prise à la reprise après une mort de mémoire. Une
  PANNE en pleine requête donne UNE relance, puis le repli franc sur le
  chemin historique (fourche sur ART, in-process sinon), DIT en
  avertissement ; après une double panne, cinq minutes de refroidissement
  sans spam. Échappatoire de diagnostic : `forge.worker=off` (annexe B :
  l'optimisation reste désactivable).
- **La pression mémoire se RELAYE, elle ne se devine pas.** La coquille est
  la composante VISIBLE du processus : seule elle reçoit
  `onTrimMemory(TRIM_MEMORY_RUNNING_LOW)` d'Android. Nouvelle trame
  `MEMORY_PRESSURE` (protocole 13, additive, SANS réponse) coquille→moteur ;
  le moteur relaie sur un fil DÉDIÉ (jamais derrière la voie du travailleur :
  les trames suivantes, dont `CANCEL_BUILD`, restent lisibles) : vidage des
  caches, ou ARRÊT FRANC si critique — un travailleur mort redémarre
  paresseusement, la mémoire de l'appareil ne se négocie pas.

L'opération `TOOL` de la trace (définie depuis le protocole 12, jamais
émise) trouve ENFIN son émetteur : chaque tâche de compilation ouvre
l'opération de son outil (ecj, kotlinc, ksp) et la ferme avec le rapport du
passage (`worker=warm|froid`, attente dans la voie, compilation côté
travailleur, taille des caches) — le rapport voyage par `ThreadLocal` : les
tâches s'exécutent chacune sur leur fil et leurs compilations sont
synchrones, ce que le passage écrit, la tâche le lit juste après, jamais de
bavure entre tâches.

*Options écartées :* le cache du chargeur KSP par ensemble de jars
processeurs (aucune garantie d'isolation de l'état statique des
processeurs — le gain ne vaut pas le risque d'un résultat faux) ; une
socket locale au lieu des flux standards (un descripteur de plus à
nettoyer, aucun gain : le travailleur est TOUJOURS enfant du moteur) ; un
travailleur PAR MODULE (deux compilateurs chauds sur un appareil 4 Go :
l'inverse du but) ; l'arrêt du travailleur par le moteur au terme du build
(les 10 min d'inactivité par chien de garde INTERNE couvrent le cas sans
syntonisation fragile : le travailleur se surveille lui-même, le canal fermé
le tue aussi).

*Conséquences :* les mesures du banc (dev-jvm) disent une ÉGALITÉ de durée
sur la machine de développement — honnête : la compilation y était déjà
in-process avec keepalive — mais un moteur allégé de 873 Mo à S4
kotlin-hilt (185 Mo contre 1 058 : kotlinc et KSP vivent maintenant dans
l'échelle de tas du travailleur, avec reprise) ; le gain de DURÉE (fin des
fourches 1-3 s par compilation ECJ) se mesure sur l'appareil, procédure
consignée. La cible 2× de la feuille de route se joue donc surtout avec le
chantier 2 (incrémental : S3 recompile encore 49 fichiers pour un corps de
méthode). Le protocole passe à 13 (purement additif, refus `PROTOCOL_ERROR`
d'un canal désordonné, motif TASKS_REQUEST).

### D-33 — La compilation incrémentale : trois machines officielles, un diff calculé par le moteur (chantier 2, feuille de route)

Le constat du chantier 2 : un corps de méthode touché recompilait le module
ENTIER (49 fichiers à S3, tous les `.kt` à S4, KSP rejoué de zéro) — l'oracle
d'up-to-date épargne le build INTACT, pas le build TOUCHÉ. La réponse tient
en un partage des rôles, identique pour les trois langages :

- **le MOTEUR calcule le diff** : l'état `.forge/state/<module>/{java,kotlin,ksp}-incr.bin`
  retient l'empreinte SHA-256 du contenu de chaque source ; modifiées et
  disparues en sortent. Le moteur possède aussi le CONTEXTE (classpath par
  résolution et par CONTENU des frères, plate-forme, processeurs, options,
  versions des composants) : un contexte changé vide les caches et repasse
  en COMPLET, DIT en information — le moindre doute vaut une recompilation,
  jamais un résultat faux.
- **la MACHINE OFFICIELLE exécute la fermeture** — jamais le moteur ne
  réinvente l'analyse de dépendances d'un compilateur : Java par le lecteur
  de bytecode maison (`BytecodeAnalysis` : ABI publique/protégée, types
  référencés, constantes de compilation — le PIÈGE mesuré : « `Constante.MAX * 2` »
  ne laisse NI Fieldref NI CONSTANT_Class dans l'appelant, la fermeture
  conservatrice passe par la QUALIFICATION du TEXTE) ; Kotlin par
  `IncrementalFirJvmCompilerRunner` lui-même (le pont réflexif de 2.B, la
  classe que le plugin Gradle instancie, caches de symboles compris) ; KSP
  par le frontal autonome (`setIncremental` + `setModifiedSources` +
  `setRemovedSources`, ses caches d'origines déliant les générés de leurs
  sources disparues).
- **l'ÉQUIVALENCE est prouvée, pas promise** : des séquences seedées
  d'ajouts, suppressions et modifications ; à CHAQUE pas, le passage
  incrémental et le passage complet témoin produisent des résultats
  IDENTIQUES OCTET PAR OCTET (les `.class` Java jusqu'au bipush — ECJ est
  déterministe en résolution binaire comme source — et les générés KSP,
  rétablis compris).

Le geste KSP mérite d'être dit : le plugin Gradle PURGE la racine des
générés avant CHAQUE exécution (« Clean stale files for now. TODO: support
incremental processing ») et le frontal rétablit ensuite depuis ses
SAUVEGARDES (`caches/backups`) les générés des sources intactes —
l'incrémental de KSP2 2.2.10 vit dans l'ANALYSE (sales calculés, recherches
de symboles) et dans ce rétablissement, pas dans la préservation des
sorties. Le moteur fait COMME Gradle, ni plus ni moins : purger les sorties
sans garder les caches casserait le cycle, garder les sorties sans purger y
laisse l'orphelin du supprimé (mesuré : le test d'équivalence l'a pris la
main dans le sac au pas 2 de sa séquence).

*Options écartées :* réinventer la fermeture transitive Kotlin (les caches
de symboles du runner la calculent mieux que ne le ferait le moteur) ;
préserver les sorties KSP d'un passage à l'autre (dévier du geste Gradle —
mesuré, le généré d'une source supprimée y survit) ; vider l'état d'un
module vidé de ses sources en silence (les générés d'avant le chantier y
restaient des sources du module à jamais — bogue latent historique, corrigé :
la racine repart VIDE, l'état meurt).

*Conséquences :* à S3 (corps de méthode touché) le module MODIFIÉ recompile
1 fichier (core : 2→1) ; les CONSOMMATEURS du module restent complets — un
frère reconstruit change leur contexte par le CONTENU de son répertoire de
classes, la règle honnête du chantier 2 — c'est le chantier 3 (l'ABI des
frères) qui les épargnera ; S3 mesuré à 325 ms (référence Gradle 342 ms).
La montée en ligne Kotlin 2.2.10 / KSP 2.2.10-2.0.2 (déjà au cache des
corpus de fidélité) accompagne le chantier.

### D-34 — L'évitement de compilation entre modules : le pacte d'ABI (chantier 3, feuille de route)

Le constat du chantier 2 : les CONSOMMATEURS d'un frère reconstruit
restaient en compilation complète — l'oracle d'up-to-date et les états
incrémentaux hashaient le CONTENU du répertoire de classes du frère, et un
corps de méthode touché réécrivait TOUT le répertoire (dates comprises).
Pourtant la compilation du consommateur ne dépend que de l'ABI du frère —
ses signatures publiques et protégées, pas ses corps. La réponse est un
PACTE en trois gestes :

- **le frère PUBLIE son ABI** : chaque tâche qui produit les classes
  effectives d'un module (les deux compilations, la réécriture Hilt — le
  consommateur voit la COPIE) calcule l'empreinte d'ABI du module
  (`build/abi/fingerprint.txt` — par classe : l'empreinte d'ABI du
  chantier 2.A, l'empreinte de ses constantes de compilation, et pour une
  classe KOTLIN ses métadonnées `@kotlin.Metadata` et le CORPS de ses
  méthodes publiques) et l'écrit SI ELLE CHANGE SEULEMENT — la DATE du
  fichier est l'entrée des oracles des consommateurs, la réécrire à
  l'identique les réveillerait pour rien (le geste qui défait le chantier).
- **le consommateur HASH L'ABI, pas les classes** : les entrées « classpath »
  des oracles (compileJava, compileKotlin, KSP, compilations de test) et
  les empreintes de CONTEXTE des états incrémentaux (java-incr.bin,
  kotlin-incr.bin, ksp-incr.bin) prennent le fichier d'ABI du frère à la
  place de son répertoire de classes. Un frère reconstruit sans changer
  d'ABI n'existe plus pour le consommateur : À JOUR. Les répertoires
  PROPRES du module (le Kotlin fraîchement compilé d'un module mixte)
  restent hashés par contenu — le pacte ne porte que la frontière ENTRE
  modules.
- **le dex et l'empaquetage restent liés aux classes RÉELLES** : la
  feuille de route le demande — le pacte ne concerne QUE la compilation.

L'ABI d'une classe Kotlin mérite le détail : les métadonnées
`@kotlin/Metadata` y entrent ENTIÈRES (rendues par les valeurs
d'annotation — une signature privée ajoutée les change, conservatisme
assumé) et le corps de ses méthodes PUBLIQUES — les fonctions `inline` y
recopient leurs instructions chez l'appelant, CONSTANTES CHARGÉES
(résolues du pool : l'octet d'un `ldc` ne porte qu'un INDICE — mesuré :
« corps » et « corps autre » produisent les MÊMES octets d'instruction)
et SYMBOLES APPELÉS (classe, nom, descripteur) compris. Le conservatisme
vise aussi les corps publics NON inline (les délier exigerait de parser
les métadonnées protobuf de Kotlin) : un corps public Kotlin touché
recompile les consommateurs — Java, lui, reste PRÉCIS (corps exclus, ABI
seule).

*Options écartées :* hasher le FICHIER de classes entier d'une classe
Kotlin (un numéro de ligne touché réveillerait tous les consommateurs) ;
parser les métadonnées protobuf pour délier l'inline du reste (le coût
d'aujourd'hui ne vaut pas le gain du conservatisme) ; publier l'ABI par
TÂCHE dédiée dans le graphe (une tâche de plus dans le protocole, pour un
calcul que les compilations font déjà en passant).

*Conséquences :* à S3 (corps de méthode touché dans `core`) le consommateur
reste À JOUR — seuls `core:compileJava`, le jar, le dex et l'empaquetage
s'exécutent (mesuré sur le banc, multi-modules-java : 185 ms contre 325
avant le pacte et 342 à la référence Gradle — le détail par tâche montre
`app:compileJava` ABSENT des tâches exécutées) ; à S5 (signature publique, valeur de constante) et sur le
corps d'une `inline` Kotlin publique, le consommateur est RECOMPILÉ — le
pacte ne pardonne pas un changement d'ABI. Les annotations comptent avec
leurs VALEURS (`@JvmName("a")` n'est pas `@JvmName("b")` — les valeurs des
annotations d'une classe Java entraient déjà dans sa fermeture du
chantier 2, elles changent aujourd'hui plus finement). Les états
incrémentaux écrits avant ce chantier lisent des empreintes d'ABI
différentes : le premier build qui suit la mise à jour recompile une fois
(honnête, DIT par les raisons du chantier 2), les suivants vivent du
pacte.

### D-35 — Dex et APK incrémentaux : la classe pour unité, l'entrée pour unité (chantier 4, feuille de route)

Le maillon restant de la boucle S3/S4 : la compilation était
incrémentale, le dex NE L'ÉTAIT PAS. La voie finale (D-19) dexait le jar
ENTIER du module à chaque changement — un corps de méthode touché
redexait TOUTES ses classes ; le jar d'un frère reconstruit rebondissait
pareil ; et l'empaquetage REÉCRIVAIT l'APK entier, re-déflatant chaque
entrée de l'APK de base d'aapt2. Trois gestes referment la chaîne :

- **le dex PAR CLASSE des programmes-répertoires** (`ModuleClassDexer`) :
  chaque `.class` du module et des frères vit dans une case de cache à
  hash de contenu (`<cache>/minApi<N>-module-v1/<sha256>.dex`, le motif
  des seaux D-16) ; seules les classes MODIFIÉES repassent par d8 (UN
  passage intermédiaire `DexFilePerClassFile` pour tout le lot), puis une
  FUSION d8 bornée au programme réassemble les cases en `classes.dex`.
  La fusion elle-même est reprise telle quelle quand ses entrées ne
  changent pas (sentinelle d'empreinte : un programme intact ne coûte
  RIEN). L'ordre APK de D-19 demeure — le module d'abord, ses classes
  ombragent celles des bibliothèques — et les jars Maven gardent leurs
  seaux. La RÉPARTITION multidex reste stable d'un build à l'autre :
  l'ordre des programmes est fixe, la fusion reçoit ses entrées triées
  par nom de classe, d8 découpe lui-même au-delà de 64 k références.
- **la mise à jour SUR PLACE de l'APK** (`AlignedZipWriter` +
  `ApkEntryIndex`) : le principe de `zipflinger` d'AGP. L'index du build
  précédent (`unsigned.apk.index`, fichier voisin) mémorise l'empreinte
  du contenu non compressé de chaque entrée : une entrée inchangée est
  RECOPIÉE BRUTE — ses octets compressés d'origine, sans décompression ni
  recompression — et quand l'empreinte du FICHIER d'APK de base d'aapt2
  est la même, ses entrées ne sont même pas relues. L'écriture est
  ALIGNÉE : 4 octets sur les entrées non compressées (16 KiB pour un
  `lib/<abi>/*.so` non compressé), un champ extra factice — le geste de
  `zipalign`, qui devient inutile.
- **la signature reste ENTIÈRE** : la v2 porte sur tout le fichier, et le
  geste incrémental d'apksig n'existe pas en API publique. La mesure est
  désormais un compteur du banc (`signDurationMs`) — signer quelques Mo
  coûte peu, l'essentiel du gain vit dans l'écriture du zip.

*Frontières assumées :* la voie par classe ne s'applique qu'à
`minApi ≥ 26` — sous 26, le désucrage dépend de l'univers des jars (D-16)
et un passage par classe émettrait des synthétiques globaux qui
n'appartiennent à AUCUNE classe ; la détection d'un seul de ces fichiers
déclenche le repli honnête vers le jar complet du programme (DIT en
INFO, jamais un résultat faux). Le desugaring des nids (Java 11+) reste
local à chaque classe — le format dex n'a pas d'attributs de nid, d8
l'insère dans la classe même, la case de cache reste juste.

*Équivalence prouvée par test :* le passage incrémental (une classe
changée, les autres reprises du cache) produit les MÊMES octets que le
passage complet sur le même état — d8 en mode `DexFilePerClassFile` dexe
chaque classe indépendamment de son lot, et la fusion reçoit les mêmes
entrées triées. L'APK mis à jour sur place vaut la reconstruction
complète OCTET PAR OCTET (l'incrémental recopie les octets compressés du
précédent, le complet les re-déflate au même niveau : mêmes octets), et
l'APK signé passe `apksigner verify` avec son alignement préservé.

*Options écartées :* un dex final PAR CLASSE assemblé par copie (des
centaines de `classes*.dex` par APK, chacun son en-tête et son pool de
chaînes — le multidex légendaire) ; cacher la FUSION par empreinte
d'entrée seulement sans sentinelle de sortie (une mort brutale en pleine
fusion laisserait un répertoire de travail menteur) ; déléguer
l'alignement à zipalign (un outil de plus à embarquer, un passage de
plus sur le fichier, pour un bourrage que l'écrivain pose en écrivant).

*Conséquences :* à S3/S4 le compteur `classesRedexees` tombe à la classe
touchée (les frères inchangés ne re-fusionnent même pas), l'empaquetage
recopie l'arsc et les ressources inchangées et ne réécrit que les dex
changés. Les compteurs du banc suivent le geste (`moduleClassesCached`,
`apkEntriesCopied`, `apkEntriesWritten`, `signDurationMs`). La politique
de compression reste la règle historique (tout déflaté sauf `.arsc`
stocké et aligné ; les `.so` de l'APK de base restent compressés tant
que `extractNativeLibs=false` n'est pas négocié au manifeste —
l'écrivain SAIT aligner sur 16 KiB, la politique viendra avec la
décision). L'index d'APK n'est pas une sortie de l'oracle : sa perte ne
coûte qu'une reconstruction complète, jamais un faux résultat.

### D-36 — Le cache distant de bibliothèques précompilées : signé, vérifié, gratuit à l'échec (chantier 6, feuille de route)

Le constat de la feuille de route : un premier build Compose télécharge des
dizaines d'AAR, les explose puis dexe chaque bibliothèque — SUR l'appareil,
c'est l'étape la plus longue d'un build à froid. La réponse : un cache
distant EN LECTURE SEULE d'artefacts dérivés, indexé par
`sha256(artefact source) + outils (minApi, format)`, sur une branche dédiée
du dépôt (`cache-precompile`), servi par `raw.githubusercontent.com`.

- **La sécurité n'est pas négociable, et elle est de BOUT EN BOUT** : chaque
  paquet porte un manifeste (clé, empreinte SHA-256 COMPLÈTE de l'artefact
  source assaini, empreinte de chaque fichier) SIGNÉ Ed25519 par l'éditeur
  du cache — la clé publique est EMBARQUÉE dans le moteur
  (`RemoteDerivedCache.PUBLIC_KEY_HEX`), la clé privée vit dans le secret
  `FORGE_CACHE_ED25519` de la CI. Le moteur vérifie la signature, RECALCULE
  l'empreinte du jar qu'il a de toute façon téléchargé depuis Maven (un
  paquet qui ne correspond pas à SA source est rejeté — le critère exact de
  la feuille de route), et vérifie chaque fichier dépaqueté contre le
  manifeste. Toute anomalie vaut un calcul LOCAL, DIT en WARN — jamais un
  résultat faux, jamais un build bloqué par le réseau.
- **La consultation est gratuite** : un 404 n'est pas une anomalie (pas de
  WARN), et le cache négatif MEMOIRE ne re-sonde pas une clé absente pendant
  le processus. `BuildOptions.remoteCache=false` (protocole 14) coupe tout,
  le mode hors ligne coupe aussi. Les événements `DOWNLOAD` portent
  `fileKind=PREDEX` (protocole 14) — la coquille distingue un artefact
  Maven d'un seau rapporté.
- **La frontière assumée** : seuls les seaux à clé de CONTENU SEUL
  (`minApi ≥ 26`, la voie finale D-19) sont consultables à distance — sous
  26, la clé embarque l'empreinte de l'UNIVERS des jars du projet, propre à
  chaque build, la consultation n'y a pas de sens. Les AAR explosés et les
  snapshots de classpath Kotlin restent à calculer localement (l'explosion
  est un dézip, les snapshots sont désactivés depuis 2.B) — extensions
  consignées.
- **L'alimentation** : `RemoteCachePublisher` (tâche Gradle
  `:engine:publishRemoteCache`), exécuté par le workflow
  `cache-precompile.yml` (chaque lundi + manuel) — il résout les
  bibliothèques du corpus (`cache/bibliotheques.txt`) par le MÊME résolveur
  que le moteur (CIBLE ANDROID : les variantes `-android` des métadonnées
  Gradle doivent tomber sur les mêmes artefacts que le projet — mesuré :
  un résolveur JVM ratait 32 seaux sur 56), les dexe par la MÊME voie
  finale, paquette et signe. La branche est réécrite à chaque publication
  (des paquets immuables, une référence mobile).

*Options écartées :* un serveur de cache dédié (une infrastructure à
maintenir pour ce qu'une branche git fait gratuitement) ; publier les
transitives SÉPARÉMENT (la clé est le contenu : la fermeture de chaque
racine écrit les mêmes paquets, idempotent) ; vérifier la signature des
SEAUX seulement (le manifeste signé couvre le paquet ENTIER — fichiers
compris).

*Conséquences :* mesuré sur le banc (S1, application-compose, caches froids,
serveur local) : 425 955 ms → 120 707 ms (**3,53× plus rapide** — le critère
« au moins 3× » est tenu) ; la tâche de dex elle-même tombe de 60,5 s à
4,2 s (55 seaux sur 56 rapportés, un seul dexé localement). Le reste du
premier build vit dans la résolution Maven (102 s — téléchargements et
explosion, non couverts par ce chantier, extension consignée). Un moteur
dont la clé publique est PÉRIMÉE (clé tournée côté éditeur) retombe en
calcul local complet avec un WARN par paquet — la rotation impose une
publication moteur.

### D-37 — Le chemin de publication : la variante release, R8, la signature de production, l'AAB (chantier 7, feuille de route)

La publication sur le Play Store depuis l'appareil exige ce qui manquait :
la variante RELEASE. Elle réutilise les classes compilées de la variante
debug (mêmes sources, même classpath — les `buildConfigField` de la
variante restent ceux de la debug, limite documentée) et vit sous ses
propres intermédiaires (`intermediates/…/release/`, `outputs/apk/release/`,
`outputs/bundle/release/`).

- **le modèle porte la variante** : `AndroidFacet.ReleaseBuildType` — ce que
  le bloc `buildTypes.release` du DSL déclare (`minifyEnabled`,
  `shrinkResources`, `proguardFiles`, le `signingConfig` RÉFÉRENCÉ résolu
  dans les blocs `signingConfigs` : magasin + alias). Les MOTS DE PASSE
  n'entrent JAMAIS dans le modèle : ils arrivent par l'ENVIRONNEMENT du
  processus (`FORGE_KEYSTORE_PASSWORD`, `FORGE_KEY_PASSWORD` — la coquille
  les demande), masqués par le rédacteur de secrets s'ils s'échappent.
  Sans `buildTypes.release` déclaré, la chaîne reste les DÉFAUTS d'AGP :
  pas de minification, clé de débogage à la signature — AVERTISSEMENT DIT,
  jamais un refus silencieux.
- **la minification R8** (`minifyReleaseWithR8`, le MÊME jar que d8) : le
  programme ENTIER (module, frères, bibliothèques Maven) réduit, optimisé,
  obfusqué. Les règles dans l'ordre d'AGP : celles du MANIFESTE (générées
  par `aapt2 link --proguard` — sans elles, R8 effacerait les composants
  déclarés comme du code mort), les DÉFAUTS d'AGP EMBARQUÉS dans le moteur
  (l'équivalent de `proguard-android-optimize.txt` — `getDefaultProguardFile`
  n'a rien à télécharger), celles du PROJET, et les règles CONSOMMATEUR des
  AAR (`proguard.txt`, extrait par `ExplodedAar` depuis le format v3 —
  les explosions existantes se refont, jamais une périmée réutilisée).
  Sorties : le trio d'AGP sous `outputs/mapping/release/` (`mapping.txt`
  le retracement, `seeds.txt` les règles qui gardent, `usage.txt` le
  retraité).
- **la signature de production** : le `signingConfig` du modèle (JKS ou
  PKCS12), l'alias, les mots de passe de l'ENVIRONNEMENT — jamais sur une
  ligne de commande, jamais dans le modèle, jamais dans les journaux.
- **l'AAB** (`bundleRelease`) : la liaison PROTO (`aapt2 link
  --proto-format`, tâche `linkResourcesBundle`) fournit la matière
  (manifeste et ressources en protobuf, `resources.pb`) ; l'assemblage
  suit la disposition du bundle (`base/manifest/`, `base/resources.pb`,
  `base/res/`, `base/assets/`, `base/dex/`, `BundleConfig.pb` encodé à la
  main — les numéros de champs du proto public, vérifiés contre la classe
  embarquée) ; la signature du bundle est une signature JAR (v1 — le
  geste de `jarsigner`, le Play lit le manifeste signé) avec la clé de la
  variante.
- **l'isolation des variantes** : `assemble` et la demande vide restent la
  variante DEBUG (les terminales release sont EXCLUES des agrégats du
  quotidien — `assembleRelease`/`bundleRelease`/`app:assembleRelease` les
  demandent explicitement). `bundle`/`bundleDebug` gardent leur refus
  dédié, qui cite désormais `bundleRelease`.
- **le banc de fidélité compare AUSSI la release** (critère d'acceptation
  de la feuille de route) : `--release` construit `assembleRelease` des
  deux côtés (Gradle et Forge) et compare la LISTE DES CLASSES CONSERVÉES
  par R8 à la TOLÉRANCE de 5 % — R8 est déterministe à version égale,
  mais l'AGP du projet et le R8 embarqué ne le sont pas : l'EFFECTIF est
  le détecteur (une règle consommateur manquante retire des classes
  ENTIÈRES), les classes gardées NOMMÉES manquantes sont listées dans le
  détail. Le verdict release (bloc `release` du JSON, colonne du tableau
  de bord) ne fait PAS tomber le classement debug — les verdicts
  historiques restent comparables d'une semaine à l'autre. Câblé sur le
  lot de VEILLE du workflow Fidélité (le corpus complet ne la compare
  pas : 34 projets × R8 des deux côtés épuiserait le quota Actions pour
  un signal que la veille donne déjà chaque semaine).

*Options écartées :* recompiler les sources pour la release (une seconde
compilation par build pour des `buildConfigField` différents — les classes
debug réutilisées sont le choix d'AGP pour les sources partagées, la
limite est documentée) ; le mode complet de réduction des ressources de
R8 (`shrinkResources` est LU, l'application complète exige le graphe de
ressources de bundletool — le mode simplifié viendra avec la demande) ;
embarquer bundletool dans le moteur (la VALIDATION est un test JVM —
l'appareil n'a pas à porter l'outil).

*Conséquences :* mesuré sur l'exemple de référence `application-moderne`
(Kotlin + Compose + Room + Hilt, `minifyEnabled true`) : l'APK minifié
passe `apksigner verify`, le trio mapping/seeds/usage est posé, l'APK
release est plus PETIT que le debug (R8 a réduit), l'AAB suit la
disposition du bundle ET passe `bundletool validate`. Le test de fumée à
l'INSTALLATION (am start + logcat) exige un émulateur : consigné dans
limites-et-suite, il attend le chantier 9 (l'installation y est le geste).

### D-38 — Forge, fournisseur de l'espace de travail de `code-lsp` (chantier 8, feuille de route)

> **Historique** (2026-12-08) : la partie ECJ de cette décision (§ « UN SEUL
> ECJ (8.3) » — l'artefact JitPack du dépôt d'IDE) est REMPLACÉE par la
> décision **D-42** : Forge construit et publie son propre patch
> `ecj-art`. L'émission du modèle d'espace de travail au format neutre
> `workspace.json` (schéma de `forge-lsp`) est la partie I-B de la mission
> forge-lsp (lot L10) — le protocole 15 ci-dessous reste le contrat actif
> jusqu'à sa livraison.

Les serveurs LSP de `code-lsp` (`lspjava`, `lspkotlin`, `lspxml`) sont
matures mais ORPHELINS sur l'appareil : leur ligne de commande attend des
jars du cache Gradle (inexistant sur un téléphone) et leur régime vivant
exige un hôte qui n'existe plus. Forge calcule déjà tout ce qui leur
manque. La décision : le moteur devient la SOURCE DE VÉRITÉ du projet pour
l'éditeur — il SERVIRA l'espace de travail (modèle, classpaths, données
Android, générations, diagnostics), les serveurs ne relisent plus Gradle
quand il est là. Forge fournit, il ne REMPLACE pas (les serveurs restent
les serveurs).

- **le protocole 15, additif** : les demandes `workspace/open` (le modèle
  vu par l'éditeur : modules, langages, racines de sources ET générées,
  racines `res`, niveau Java, Kotlin — Compose et plugins compilateur —,
  écarts d'import), `workspace/classpath` (les entrées ORDONNÉES d'un
  module pour une portée compile/test/ksp/processors, sha256 PAR ENTRÉE —
  recalculé quand le résolveur ne l'a pas consigné), `workspace/android`
  (champ pour champ `ContractAndroidEngine` de lspjava, PLUS `android.jar`
  et, pour chaque AAR, son répertoire explosé, son manifeste, son `res/`
  et son `R.txt`), `workspace/prepare` (les générations utiles à
  l'éditeur SEULES : résolution, BuildConfig, ViewBinding, KSP — la
  CLÔTURE de ce qu'elles exigent comprise, jamais compilation propre ni
  dex) et `workspace/analyzeKotlin` (les contenus NON ENREGISTRÉS, la
  version du document). Les notifications SANS réponse `workspace/changed`
  (un module, ce qui a changé : classpath, sources générées, modèle,
  android) et `workspace/diagnosticsBuild` (les diagnostics groupés par
  fichier) suivent les builds. La DÉGRADATION suit le motif établi : une
  coquille qui n'a pas négocié 15 essuie `PROTOCOL_ERROR` (motif
  `TASKS_REQUEST`) et ne reçoit AUCUNE notification workspace — le silence
  d'avant reste sa norme.
- **la séparation des voies** : `workspace/classpath` sert les entrées
  RÉSOLUES (jars Maven, AAR explosés) — les classes des FRÈRES et la
  PLATE-FORME n'y vivent pas : les frères viennent du MODÈLE (le graphe
  des modules, leurs sorties), `android.jar` de `workspace/android`. Le
  pont assemble — le moteur ne duplique pas ce que le modèle dit déjà.
- **le client** (`:client`, pur Java, dépendant de `:api` seul) : les
  méthodes workspace d'`EngineClient`, `workspaceAvailable` (la poignée
  de main dit `protocolMax >= 15`), les écoutes posées à la volée
  (`onWorkspaceChanged`, `onWorkspaceDiagnostics`), les délais dédiés
  (60 s lecture, 600 s préparation) et le refus franc sur moteur ancien.
  « Un petit jar, sans dépendance lourde » (feuille de route, 8.2) : il
  se publie avec forge-api.
- **UN SEUL ECJ** (8.3) : Forge quitte `org.eclipse.jdt:ecj:3.36.0` pour
  l'ECJ 3.40.0 patché ART de code-lsp (`jo-codeide-lsp-java-ecj-art`,
  JitPack — les renommages `Runtime.Version`/`StackWalker`/`readAllBytes`
  vers les cales `jo.codeide.lsp.ecjart.compat`, EPL-2.0 préservée, jar à
  part). ECJ 3.40 a RETIRÉ les champs `originalComplianceLevel` et
  `originalSourceLevel` (la refonte amont lit `sourceLevel` — le correctif
  varargs de 3.36 meurt, le commentaire le raconte) et le drapeau
  `inlineJsrBytecode` (l'inlining des sous-routines est inconditionnel —
  le correctif try/finally de v0.4.3 meurt aussi). Les cales d'ecj-art
  sont compilées KOTLIN : la stdlib rejoint le classpath d'exécution du
  moteur, le composant `java-compiler` dexe ECJ ET la stdlib ENSEMBLE (la
  leçon du composant kotlin-compiler) et les tranches `java.lang.invoke`
  la portent aussi.
- **l'analyse Kotlin faisant autorité** (8.4) : la compilation K2
  incrémentale SANS ÉCRITURE DE SORTIE, le câblage EXACT de
  `compileKotlin` (la tâche est PORTEUSE de câblage — mêmes racines, même
  classpath, mêmes plugins : un diagnostic différent du build serait un
  mensonge). L'émission vit sous `.forge/workspace/analysis/<module>/` —
  JAMAIS dans `build/`, l'état du build n'est PAS touché (état PROPRE
  `analysis-kotlin.bin`, un build qui suit une analyse repart de SON
  état). Les contenus non enregistrés passent par un CALQUE stable
  (liens matériels pour les fichiers INTACTS — l'inoeud partagé ne coûte
  rien à relire —, écriture FRAICHE pour les modifiés : JAMAIS à travers
  le lien, l'inoeud commun RÉÉCRIRAIT la source de l'utilisateur, pris
  sur le fait par le test). La voie est DITE : travailleur chaud d'abord
  (`warm=true`), le repli in-process est annoncé, jamais caché.

*Options écartées :* réécrire les serveurs LSP dans Forge (la feuille de
route l'interdit : « Forge leur fournit l'espace de travail, il ne les
remplace pas ») ; le service `analyzeJava` partagé (8.5, OPTIONNEL : il
ne se construit que si le lot 7 du plan code-lsp — la topologie des
processus — montre que deux ECJ chargés dépassent le budget mémoire) ;
servir les frères et `android.jar` dans `workspace/classpath` (la
duplication du modèle — le pont les assemble).

*Conséquences :* le protocole 15 exige une coquille ET un moteur à jour
pour l'espace de travail (les deux bouts vivent et sont publiés
ensemble). L'explosion des AAR passe au format v4 (`R.txt` extrait — les
R TRANSITIFS pour l'éditeur, le geste `--aar` de lspxml ; les explosions
v3 se refont, jamais une périmée réutilisée en silence). Le premier
passage du runner K2 sur des caches neufs semait un
`FileNotFoundException` (`shrunk-classpath-snapshot.bin` lu sans garde) :
la sémantique d'un premier passage est un rétrécissement VIDE, le fichier
est semé comme une liste vide. Mesuré (dev-jvm, 2 cœurs partagés) : le
chemin du moteur coûte ~20 ms (graphe 0-1, calque 1-3, diff 5-16), la
seconde entière vit dans la ronde K2 elle-même (état incrémental, cliché
rétréci — identique EN PROCESSUS : le coût est au compilateur, pas à la
voie) ; le critère « moins d'une seconde » se joue sur la MEILLEURE des
saisies en état stable (903 ms mesuré ici, les mesures complètes dans
`docs/performances.md`).

### D-39 — Le déploiement sans réinstallation complète : le plan d'installation et la voie silencieuse (chantier 9 étape 1, feuille de route)

Raccourcir la boucle « je modifie → l'application tourne » : après S3, la
réinstallation ne doit plus coûter le dialogue système et l'attente. Deux
leviers, le premier livré.

- **le plan d'installation** (`InstallPlan`, coquille) : la coquille compare
  l'INSTANTANÉ d'index de sa dernière installation réussie
  (`installed.apk.index`, couché à côté de l'APK au succès — jamais sur un
  échec : un instantané qui mentirait vaut pire qu'aucun) et l'index du build
  courant (`unsigned.apk.index`, écrit par le moteur à chaque empaquetage,
  décision D-34). Les verdicts : À JOUR (rien à installer — le plus rapide
  des chemins est de ne rien faire), DEX SEULS (le jeu d'entrées est
  identique, seuls des `classes*.dex` ont changé : la voie rapide — le
  dexopt des dex inchangés est DÉJÀ sauté par le système, qui clé ses
  optimisations sur les sommes de contrôle), COMPLET (ressource, manifeste
  fusionné, entrée ajoutée ou retirée — un `classes4.dex` de plus est
  structurel). Un instantané absent, illisible ou d'un autre format vaut
  COMPLET — jamais un verdict déduit d'un index qui mentirait.
- **la réinstallation silencieuse** (`ApkInstaller`, coquille) : la session
  demande `setRequireUserAction(USER_ACTION_NOT_REQUIRED)` (Android 12+) —
  le SYSTÈME arbitre : il l'accorde quand la coquille est l'installeur
  d'enregistrement de l'application (elle l'a installée une première fois,
  dialogue compris) et que la permission
  `UPDATE_PACKAGES_WITHOUT_USER_ACTION` est déclarée (elle l'est, au
  manifeste). Première installation, autre installeur, signature changée :
  le dialogue REVIENT (`PENDING_USER_ACTION`) — jamais contourné. Avant
  Android 12 : le dialogue, comme toujours.
- **le résultat n'est plus un trou noir** : le statut du système arrive à un
  récepteur (réponse finale ou exigence de dialogue, le récepteur reste
  inscrit entre les deux) — succès : l'instantané se pose ; échec : le
  message dit pourquoi. Le constat B-4 (session abandonnée après échec)
  est préservé.

*Options écartées :* le transfert par-entrée à la session (`openWrite` exige
l'APK COMPLET avant commit — le stock Android n'offre pas d'installation
différentielle aux sideloaders ; IncFS, qui streame les pages, est réservé
aux sessions Play/shell) ; embarquer bundletool ou un installeur privé
(la voie système est la seule qui installe) ; copier l'instantané au COMMIT
plutôt qu'au succès (une installation abandonnée par l'utilisateur aurait
laissé un instantané menteur).

*Conséquences :* le gain mesurable de l'étape 1 (le critère « 2× plus vite »
de la feuille de route) est un gain APPAREIL (le dialogue et l'attente
disparaissent de la boucle après S3) — la mesure exige l'appareil, le test
de fumée du chantier 7 attend le même. Le verdict DEX SEULS est AUSSI le
candidat de l'échange à chaud (étape 2, décision D-40) : c'est lui qui dira
« corps de méthode seulement → rien à réinstaller du tout ».

### D-40 — L'échange de code à chaud : l'agent JVMTI (chantier 9 étape 2, LIVRÉ)

Le modèle d'*Apply Changes* : pour une application DÉBOGABLE, voir le
changement d'un corps de méthode SANS réinstaller, SANS relancer l'activité.

- **l'agent natif** (`libforgeswap.so`, à compiler par le NDK — l'outil est
  désormais installé sur la machine de développement) :
  `Agent_OnAttach` (l'attache vient de la BIBLIOTHÈQUE INJECTÉE, par
  `Debug.attachJvmtiAgent` — API 34, ou l'amorce JDWP des débogables plus
  anciens), un fil d'écoute sur une socket locale ABSTRAITE nommée par le
  PAQUET (les espaces de noms d'adresses sont communs à l'appareil), et la
  commande JVMTI `RedefineClasses` sur les classes résolues. ART l'offre
  depuis Android 8.1 pour les applications débogables — les limites sont
  celles d'Apply Changes : corps de méthode seulement.
- **la bibliothèque injectée** (Java pur, ajoutée par le moteur aux builds
  DEBUG SEULS — « bibliothèque ajoutée automatiquement en debug seulement »,
  la feuille de route) : l'amorce (charger l'agent, l'attacher), la
  résolution des classes (`Class.forName` par le chargeur de
  l'application — le natif ne peut pas, les fils attachés résolvent par le
  chargeur système), et la passerelle vers `RedefineClasses`. Elle entre
  dans l'APK par un PROVIDER du manifeste fusionné (le geste d'AGP pour les
  amorceurs) — la seule façon de DÉMARRER du code dans un processus qui ne
  connaît pas Forge.
- **le client de la coquille** : après un build dont le plan dit DEX SEULS,
  extraire les classes redéfinies du dex changé (le moteur connaît le
  classe-par-unité du chantier 4), se connecter à la socket, envoyer les
  paires (nom de classe, dex), lire le verdict.

*Options écartées :* un client JDWP depuis la coquille (les sockets JDWP ne
sont servies que par adbd — la coquille n'y a pas accès) ; l'injection à
l'exécution sans composant déclaré (un processus ne démarre pas du code
inconnu — le provider est le geste minimal) ; Live Edit de Compose (étape
ULTÉRIEURE assumée : la recomposition exige la stabilité des deux
premières).

*Conséquences :* le critère « changement visible en moins de 2 s » exige
l'appareil (application débogable lancée). Ce qui est EN PLACE : le verdict
DEX SEULS du plan (D-39), la connaissance classe-par-unité du moteur
(chantier 4), le NDK sur la machine de développement. Ce qui SUIT : l'agent
C, la bibliothèque d'amorce, l'injection au packaging debug, le client, la
validation sur appareil.

> **As built (livré, étape 2)** — trois amendements au dessin, tous pris sur
> le fait et mesurés :
>
> 1. **`Debug.attachJvmtiAgent` est publique depuis l'API 28** (vérifié dans
>    les tables de différences publiques, pas de mémoire — la leçon javap du
>    chantier 9 étape 1) : l'amorce JDWP des débogables plus anciens n'est
>    plus nécessaire. L'échange exige Android 9+ (l'appareil, pas le minSdk
>    du projet) ; en dessous le client décline honnêtement et la
>    réinstallation silencieuse de l'étape 1 reste.
> 2. **La socket vit dans la bibliothèque Java, pas dans l'agent C.** La
>    résolution des classes DOIT déjà vivre en Java (le dessin le disait
>    lui-même : `Class.forName` par le chargeur de l'application) ; le
>    protocole et l'écoute l'y rejoignent : maintenables, débogables,
>    testables sur JVM. L'agent C garde le SEUL morceau qui exige le natif :
>    l'attache (capacité `can_redefine_classes`) et la passerelle
>    `RedefineClasses` — ~150 lignes de C sans AUCUNE dépendance libc (les
>    lots sont alloués par JVMTI, le .so est lié sans bibliothèque : zéro
>    DT_NEEDED), préconstruit pour quatre ABI (segments LOAD alignés 16 KiB,
>    la leçon du prébuilt aapt2), embarqué en ressource du moteur avec
>    contrat d'empreintes (swap/native/sha256.txt, audité par
>    SwapNativeTest).
> 3. **L'ordre System.load PUIS attachJvmtiAgent** sur le MÊME .so :
>    `JNI_OnLoad` enregistre la méthode native avec le chargeur de
>    l'APPELANT (celui de l'application) — sur un fil attaché par l'agent,
>    la résolution passerait par le chargeur système et échouerait. Et
>    l'attache est PARESSEUSE : elle ne se fait qu'au PREMIER échange
>    demandé (ajouter les capacités JVMTI fait renoncer ART à des
>    optimisations — le prix d'Apply Changes, payé par la boucle de
>    développement, jamais par chaque lancement).
>
> L'empaquetage debug injecte : le dex de la bibliothèque en FIN de séquence
> multidex (classes{N+1}.dex, groupe « d » de l'index — le verdict DEX
> SEULS de l'étape 1 en tient compte), les quatre natives
> `lib/<abi>/libforgeswap.so` NON COMPRESSÉES et alignées (groupe « n »,
> jamais changées d'un build à l'autre), et les décorations du manifeste
> fusionné (débogable + fournisseur) — la release n'en porte RIEN. La
> sémantique Apply Changes est assumée côté coquille : un échange réussi ne
> touche NI l'APK installé NI son instantané d'index (le prochain plan le
> redira honnêtement) ; la persistance reste la réinstallation. Les limites
> d'ART restent celles d'Apply Changes (corps de méthode seulement — méthode
> ajoutée, schéma changé : réponse d'erreur NOMMÉE, la coquille retombe sur
> la réinstallation). La validation sur APPAREIL (le critère « visible en
> moins de 2 s ») reste à faire — tout ce qui est testable sur JVM l'est
> (protocole croisé client/bibliothèque, session, injection complète sur
> chaîne réelle, plan DEX SEULS préservé, intégrité des prébuilts).

---

### D-41 — La porte de la phase F et les plugins compilateur `serialization` et `parcelize` (chantier 10, LIVRÉ)

La feuille de route conditionne la phase F (chantiers 10-11) à une porte
d'entrée : phases A-D terminées, banc de fidélité à ≥ 90 % `IDENTIQUE` +
`ÉQUIVALENT` sur trois exécutions consécutives, aucun défaut bloquant sur
l'import, CI verte deux semaines. **L'état au moment de la décision** (le
mainteneur ordonne l'entrée en phase F le 2026-12-08, après ses premiers tests
réels sur appareil) : phases A-D terminées et CI verte sur le corpus complet,
mais le banc n'a produit qu'une exécution PARTIELLE (huit projets : trois
références Gradle en échec sur le matériel CI, deux échecs Forge, trois
refus francs) et les deux semaines de vert sont matériellement impossibles —
le dépôt a trois jours. La décision du mainteneur prévaut (la porte dit
elle-même « constatées par le mainteneur »), et un fait la rend défendable au
fond : **les trois refus du banc sont précisément le défaut d'import que ce
chantier retire** (compose-jetchat, compose-jetnews refusés pour
`serialization`, libretube pour `parcelize` — l'import repoussait des projets
réels). Le reste des conditions de la porte reste OUVERT et suivi : le banc
complet doit passer, les échecs reference/Forge doivent se fermer, et le
chantier 11 (kapt binaire) reste GARDÉ — la porte ne s'ouvre que de la largeur
du chantier 10.

**As built** (le mécanisme du plugin Compose, v0.2.15, généralisé) :

1. **Le registre** (`KotlinCompilerPlugins`, moteur) : une entrée par plugin
   livré — l'identifiant Gradle canonique, la classe du registrar (la sonde
   de localisation sur la JVM de test), le jar dans `lib/` du moteur
   installé, et les ALIAS (les DEUX identifiants de parcelize,
   `kotlin-parcelize` et `org.jetbrains.kotlin.plugin.parcelize`, mènent au
   même plugin). `jarComposedPlugin` devient un délégué du registre.
2. **L'activation par DÉCLARATION** (la différence avec Compose, qui reste à
   la sonde du classpath) : `plugins { … }` est lu à l'import, les
   identifiants normalisés au canonique voyagent dans le modèle
   (`ForgeModule.kotlinCompilerPlugins`, round-trip forge.json compris), et
   la tâche `compileKotlin` applique le jar localisé (`-Xplugin`), le DIT en
   INFO, et refuse FRANCHEMENT un jar déclaré introuvable (un build sans le
   code généré ne peut pas tenir — le message dit la réinstallation des
   composants). La DÉCLARATION participe à l'empreinte de l'oracle
   (ajouter/retirer le plugin recompile le module).
3. **L'empaquetage** (`ComponentsPackager`, chantier 10) : les artefacts
   embarqués `kotlin-serialization-compiler-plugin-embeddable` et
   `kotlin-parcelize-compiler` (version EXACTE du compilateur livré —
   `verifyAlignmentCompiler` compare les manifestes à l'assemblage : une
   version divergente CASSE la publication, jamais un plugin chargé
   silencieusement désaligné), dexés comme le plugin Compose avec leurs
   descripteurs `META-INF/services` conservés (c'est eux que kotlinc lit),
   posés en `lib/kotlinx-serialization-compiler-plugin.jar` et
   `lib/parcelize-compiler.jar` du composant kotlin-compiler ; le RUNTIME
   `kotlin-parcelize-runtime` embarqué BRUT en
   `lib/kotlin-parcelize-runtime.jar` — une entrée de classpath de
   COMPILATION (les compilateurs lisent ses entrées `.class`), jamais un
   dex. Le test de la CI rejoue l'alignement sur le classpath
   (`KotlinCompilerPluginsTest` : manifeste du plugin == version du
   compilateur embarqué).
4. **Le runtime parcelize en compileOnly** : ajouté automatiquement au
   classpath de compilation quand le plugin est déclaré — comme le fait le
   plugin Gradle (`parcelizeRuntimeAdded`, INFO) ; l'annotation
   `@Parcelize` et les API de parcelage personnalisé y vivent. Le runtime
   `kotlinx-serialization-json` reste une dépendance NORMALE du projet,
   résolue comme les autres (le plugin compilateur ne la remplace pas).
5. **L'analyse Kotlin** (chantier 8) suit le câblage : plugins déclarés +
   runtime parcelize par les vues de la tâche porteuse ; un jar déclaré
   introuvable rend l'analyse INDISPONIBLE (des diagnostics sans le plugin
   seraient un mensonge — le build, lui, refuse nommément).
6. **L'import des alias de catalogue** : `languagePresumed` résout
   désormais `alias(libs.plugins.kotlin.jvm)` (le style catalogue — sans
   cela, la présomption voyait Java et `src/main/kotlin` restait invisible) ;
   `id('x') version 'y'` est toléré silencieusement (le numéro est
   l'affaire de Gradle — chaque déclaration versionnée des projets réels
   criait au plugin méconnu).
7. **La compatibilité KSP** (le comportement de Gradle, vérifié) : KSP2 ne
   voit pas les membres générés par le plugin compilateur — un module qui
   déclare KSP ET serialization construit, ses processeurs ne lisent pas les
   sérialiseurs synthétiques (même limite que sous Gradle, documentée).

**Les exemples** (`examples/application-serialization`,
`examples/application-parcelize`) : constructibles par le moteur ET par
Gradle (catalogue de versions portant les versions EXACTES — le Kotlin 2.2.10
du catalogue est celui du compilateur embarqué) ; l'aller-retour
`Json.encodeToString`/`decodeFromString` est un VRAI test Jupiter exécuté
par `core:test`, le `@Parcelize` va jusqu'à l'APK signé (les membres générés
— `writeToParcel`, `CREATOR` — audités dans le bytecode, le sérialiseur
`Profile$$serializer` dans les classes). Les deux exemples rejoignent le
CORPUS du banc de fidélité (la référence Gradle construite par le wrapper du
dépôt, `../gradlew assembleDebug`) — les catégories `serialization` et
`parcelize` entrent au tableau de bord.

**Critère de surcoût** (le chantier 0 le mesure) : un projet SANS déclaration
ne charge JAMAIS les jars (ils n'entrent dans les arguments que par la sonde
Compose ou la déclaration — rien d'autre), et le surcoût d'un plugin chargé
reste à surveiller au banc (objectif < 10 % de démarrage compilateur).

### D-42 — Le module `ecj-art` : Forge possède et publie son propre patch ECJ pour ART (mission forge-lsp, partie I-A)

Jusqu'à la v0.4.10, le compilateur Java du moteur était l'artefact externe
`com.github.jjoblab.code-lsp:jo-codeide-lsp-java-ecj-art` — l'ECJ 3.40.0
patché pour ART par le dépôt code-lsp, résolu depuis JitPack (l'ancienne
D-38 § « UN SEUL ECJ (8.3) »). La mission forge-lsp (prompt
`prompt-agent-forge-lsp.md`, partie I-A, lot L3) inverse le rapport : **Forge
construit et publie lui-même l'ECJ patché**, comme module Gradle autonome, et
cesse toute dépendance de build vers code-lsp — qui devient purement une
référence de comportement en lecture seule.

**Le module `:ecj-art`** vit à la racine du dépôt, sans aucune dépendance
vers `engine`, `api`, `client` ni `setup` :

- le **patcheur build-time** (Kotlin, ASM 9.7 : `ClassReader`, `ClassWriter`,
  `ClassRemapper` + visiteur de redirection) lit `org.eclipse.jdt:ecj:3.40.0`
  et remplace les API JVM absentes d'ART par des **shims** (paquet
  `jo.forge.ecjart.compat`, seules classes embarquées qui s'exécutent sur
  ART) ;
- la **liste de shims versionnée** (`liste-shims-3.40.0.txt`) est le point de
  vérité : le patcheur REFUSE tout motif sensible constaté au scan du jar
  entrant qui ne serait pas couvert par la liste, et **re-scanne le jar
  sortant** (aucune référence résiduelle tolérée) — toute montée de version
  d'ECJ exige un nouveau scan et une révision de la liste ;
- le **registre EPL-2.0** (`META-INF/ECJ-ART-MODIFICATIONS.txt`) est rédigé à
  chaque patchage : ECJ reste un jar à part, jamais fusionné (les
  obligations EPL sont détaillées dans `docs/distribution.md` §7) ;
- la **publication** est indépendante du moteur : `jo.forge:ecj-art:3.40.0-1`
  (mavenLocal) et, via le tag `3.40.0-1` du dépôt,
  `com.github.jjoblab.forge:ecj-art:3.40.0-1` sur JitPack — c'est cette
  coordonnée binaire versionnée que consomme `engine-java` du dépôt
  forge-lsp. La numérotation `<version ecj>-<révision du patch>` est
  découplée de `forgeVersion` : le tag d'un moteur n'entraîne PAS de
  re-publication d'ecj-art sous une version de moteur.

**Le patcheur reste en KOTLIN** (seul module du dépôt) : continuité avec
l'existant — les cales du jar patché déjà consommé par le moteur sont
compilées Kotlin (kotlin-stdlib reste une dépendance runtime du composant
`java-compiler`), et porter 1 570 lignes testées n'apporterait que du risque.
La reprise est fidèle (même propriétaire, Apache-2.0) : seul le paquet change
(`jo.codeide.lsp.ecjart` → `jo.forge.ecjart`), registre dans
`docs/PROVENANCE.md`.

**L'adoption dans le moteur** est immédiate : `:engine` et `:setup`
consomment la configuration sortante `sortieEcjArt` du module local (le jar
s'appelle `ecj-3.40.0-art.jar`, le préfixe `ecj-` des détections existantes
fonctionne sans changement) ; le dépôt JitPack est retiré de
`settings.gradle` — le build ne contacte plus du tout code-lsp. Les tâches
qui lisent le jar par nom (`compileLambdaStubs`, `assembleComponents`)
déclarent maintenant une dépendance explicite sur `:ecj-art:patcherEcj`
(Gradle exige la traçabilité quand le fichier devient la sortie d'une tâche
du build).

**Tests** : les 5 suites du patcheur sont reprises et vertes (patch réel du
jar ecj + re-scan + compilation de fumée, différentiel du shim Runtime.Version
contre l'oracle JVM) ; un test d'**équivalence** est ajouté : un projet de
référence compile avec le jar patché ET avec l'ECJ amont — bytecode octet
pour octet identique, mêmes diagnostics ; un mini-projet Gradle vide
(`tools/fumee-ecj-art/`) prouve en CI que l'artefact publié dans mavenLocal
est consommable tel quel. L'inventaire complet des points touchés est dans
`docs/inventaire-ecj-art.md`.

*Options écartées :* continuer à consommer l'artefact de code-lsp (contredit
la mission : le savoir-faire « bibliothèques compilateur patchées pour ART »
doit vivre dans Forge) ; porter le patcheur en Java (risque de régression
sans bénéfice — le bytecode des shims est identique, seule la chaîne de
build diffère) ; publier ecj-art sous `forgeVersion` (coupler la version du
compilateur à celle du moteur contredirait l'exigence d'indépendance et
forcerait des re-publications vides).

*Conséquences :* le dépôt code-lsp peut évoluer ou disparaître sans casser le
build de Forge ; toute montée d'ECJ se pilote ICI (re-scan + liste + test
d'équivalence) ; forge-lsp dépend d'un binaire versionné publié par ce dépôt
(décision D2 du prompt de mission), jamais de son code source ; le protocole
« espace de travail » (chantier 8) reste en place tant que la partie I-B
(émission du modèle workspace.json, lot L10) n'est pas livrée — les javadocs
qui citent le consommateur d'IDE sont marquées « code-lsp historique ».

### D-43 — Forge émet le modèle d'espace de travail : le fichier remplace le protocole (mission forge-lsp, partie I-B, LIVRÉ)

**Contexte.** La mission forge-lsp (décision D9 de son prompt) remplace le
chantier 8 de la feuille de route et `plan-refonte-code-lsp.md` : le
protocole 15 et son pont `:forge-bridge` font place à un CONTRAT NEUTRE —
`workspace-model` 1.0.0, un schéma JSON versionné possédé par le dépôt
`jjoblab/forge-lsp` (sa décision D4 : Forge en vendore une copie).

**Options.** (1) Garder le protocole 15 et traduire côté forge-lsp :
rejeté — le pont vit dans le processus du consommateur, chaque évolution
du contrat est une synchronisation de dépôts. (2) Un générateur qui
relance une résolution pour le fichier : rejeté — le prompt I-B l'interdit
(« aucune nouvelle résolution : réutiliser l'état du moteur »).
(3) L'émetteur statique `WorkspaceModelFile` : relit le modèle chargé,
les fichiers de classpath que la résolution a écrits, les racines générées
qui existent — écrit `.forge/workspace.json` de façon atomique.

**Choix.** L'option 3, avec trois engagements :

- **le déclenchement** : à l'IMPORT (l'événement INFO l'annonce quand le
  contenu change) et après le build (la résolution et les tâches qui
  changent les racines générées ont écrit — ré-émission SANS événement :
  le `BuildFinished` reste le dernier événement du build, le fait publié
  est le fichier) ; l'échec d'émission n'échoue JAMAIS le build (un fait
  publié, pas une étape) ;
- **l'honnêteté du modèle partiel** : un module qui DÉCLARE des
  dépendances Maven non résolues ({@code classpath.json} absent) porte un
  DIAGNOSTIC du contrat (« dépendances déclarées non résolues ») — le
  champ dependencies vide est un état PARTIEL annoncé, jamais un module
  « sans dépendances » (la même règle que le script Gradle du lot L7 de
  forge-lsp) ;
- **aucune classe de forge-lsp référencée** : le contrat est le FICHIER
  de schéma (vendoré sous `engine/src/main/resources`, empreinte
  SHA-256 testée par `SchemaVendoreTest` — la mise à jour est un acte
  délibéré consigné dans `VENDOR.md`) ; la validation JSON-Schema
  (networknt, en TEST seulement) prouve la conformité sur la fixture et
  quatre exemples (`application-android`, `application-compose`,
  `multi-modules-java`, `kotlin-ksp`).

**Détails tranchés.**

- La séparation java/kotlin des racines suit la CONVENTION des
  répertoires (un répertoire terminal `java` est une racine Java) — la
  compilation Forge est jointe, le contrat la rapporte comme Gradle la
  verrait.
- `resourceRoots` porte les `res/` de la facette pour un module Android
  (le miroir du script Gradle), les ressources Java sinon.
- Les processeurs du contrat sont des JARS (chemins absolus relus des
  fichiers `classpath-processors.json` / `classpath-ksp.json` — le
  miroir du script qui prend tous les fichiers de la configuration) ;
  sans résolution : listes vides.
- La fixture d'extrémité (`-Dfixture.forge.modele=<cible>`, test
  générateur du dépôt) : le modèle d'`application-compose` sous horloge
  fixe, consommé par `ModeleForgeTest` de forge-lsp — le serveur sert le
  fichier ÉMIS PAR FORGE, la garde du classpath vide y est éprouvée.

**Conséquences.** Le protocole 15 reste pour l'existant (la coquille
l'utilise) ; le fichier est la voie des serveurs LSP de forge-lsp. La
ré-émission identique est silencieuse (comparaison au fichier existant —
le silence honnête d'un état stable). L'`jdk.home` et les chemins
machine voyagent dans le fichier (contrat d'état, pas artefact
reproductible — `generatedAt` et horloge injectée documentent la
génération).

### D-44 — Forge parle Gradle : les noms AGP des modules Android, les noms des plugins JVM, la console plain (mission « parler Gradle », 2026-12-09)

**Contexte.** Le propriétaire juge — à juste titre — que le vocabulaire de
Forge ne ressemble ni à Gradle ni à AGP : `packageApk`/`signApk` contre
`packageDebug`, `dex` contre `dexBuilderDebug`, pas de tâches d'aide, une
console qui duplique ses en-têtes. La comparaison qui servait d'autorité
(REF-174) mesurait un AUTRE IDE mobile, pas Gradle : les « non-écarts »
tranchés sur cette base sont réexaminés contre l'autorité réelle. L'audit
complet, vérifié sur des sorties réelles de Gradle 8.10.2 / AGP 8.5.2 / KSP
2.2.10-2.0.2 / Hilt 2.56.2 (les versions du dépôt), vit dans
`docs/vocabulaire-gradle.md` — chaque nom cité ci-dessous y est vérifié ou
marqué « non vérifié ».

**Choix.**

- **Modules Android** (`application`) : les noms **AGP exacts de la variante
  debug** — `compileDebugKotlin`, `compileDebugJavaWithJavac`,
  `kspDebugKotlin`, `processDebugResources`, `generateDebugBuildConfig`,
  `packageDebug` (qui SIGNE, comme AGP — plus de tâche `signApk` séparée),
  `testDebugUnitTest`, `compileDebugUnitTestJavaWithJavac`… Une seule variante
  debug existe : le nom qualifié est honnête et prépare release (les tâches
  release gardent leurs suffixes : `processReleaseResources`,
  `minifyReleaseWithR8`, `packageRelease`, `bundleRelease` — déjà conformes).
- **Modules JVM** (`java-library`) : les noms des plugins Java/Kotlin de
  Gradle, SANS variante — `compileKotlin`, `compileJava`, `jar`, `test`,
  `processResources` (le sens Gradle : les ressources Java). Inchangés.
- **`dex`** : devient `dexBuilderDebug`. Le scindage en
  `dexBuilderDebug` + `mergeDexDebug` de la mission est refusé sur PREUVE :
  `mergeDexDebug` n'existe PAS en AGP 8.5.2 (le merge debug y est scindé en
  `mergeExtDexDebug`/`mergeLibDexDebug`/`mergeProjectDexDebug`) et le pipeline
  Forge dexe et assemble dans UNE tâche — deux noms pour un travail serait un
  mensonge. `dex` reste accepté en entrée comme alias.
- **`rewriteHilt`** : devient la PAIRE AGP/Hilt `hiltAggregateDepsDebug` puis
  `hiltJavaCompileDebug` — vérifié sur build réel, l'ordre AGP est
  `compileDebugKotlin` → `compileDebugJavaWithJavac` → `hiltAggregateDepsDebug`
  → `hiltJavaCompileDebug` → `dexBuilderDebug`. La réécriture Hilt de Forge
  (D-29) se découpe en ces deux étapes honnêtes : l'agrégation (le scan des
  classes annotées, aujourd'hui dans `rewriteHilt`) et la réécriture du
  bytecode.
- **`resolveDependencies`** : GARDE son nom — Gradle n'a AUCUNE tâche de
  résolution (elle y est implicite, les rapports vivent dans `dependencies` /
  `dependencyInsight`, livrés comme tâches d'aide par le chantier 2). Un nom
  Forge propre pour une étape sans équivalent, affiché dans le répertoire sous
  son groupe : l'écart est assumé et documenté.
- **Le chemin** : `:app:compileDebugKotlin` (deux-points initial) est ACCEPTÉ
  en entrée et AFFICHÉ dans la console, le répertoire et la trace. Le nom nu
  (`compileDebugKotlin`) résout contre le module demandé, la forme
  historique `app:compileDebugKotlin` reste acceptée (alias).
- **Rétrocompatibilité obligatoire** : les anciens noms (`app:compileKotlin`,
  `assemble`, `:app:dex`…) restent acceptés en ENTRÉE comme alias (le
  répertoire les affiche entre la demande et la cible effective — résolus par
  `LifecycleTasks` avant le graphe) ; les AGRÉGATS (`assemble`, `build`,
  `clean`, `check`, `classes`, `assembleDebug`, `assembleRelease`,
  `bundleRelease`, `module:assemble`…) sont inchangés. `BuildOptions.tasks`
  (protocole 5) ne change PAS : une coquille 0.4.12 qui demande
  `app:compileKotlin` obtient la tâche renommée exécutée — le nom de la cible
  dans la trace est le NOUVEAU.
- **Invalider, pas migrer** : les empreintes (`FingerprintStore`) et les
  caches indexés par nom de tâche ne sont PAS migrés — la première construction
  après renommage re-exécute les tâches (une invalidation unique, annoncée
  dans le compte rendu de version ; migrer des empreintes vers des noms
  nouveaux n'apporterait que du risque).
- **Console = plain** : le défaut de Forge devient la console `plain` de
  Gradle — UNE ligne par tâche, émise à son ISSUE, badge au bout
  (`UP-TO-DATE`, `FROM-CACHE`, `NO-SOURCE`, `SKIPPED`, `FAILED`), les lignes
  de la tâche SOUS elle, le démarrage journalisé dans la trace seule
  (post-mortem conservé). L'en-tête au démarrage (v0.4.12) vivait comme la
  console `rich` sans le dire : il devient l'option `--console=rich`
  (protocole 17). Les tâches jamais lancées après un échec ne s'affichent
  plus NI ne comptent (vérifié : Gradle n'affiche que ce qui a tourné) ; le
  décompte final « N actionable tasks : X executed, Y up-to-date »
  n'apparaît que si au moins une tâche n'a pas été exécutée. Le verdict
  `BUILD FAILED in 5m 0s` ne cite plus la tâche fautive (le bloc
  `* What went wrong` la nomme) ; la durée prend la forme compacte de Gradle
  (`5m 0s`, `10s`, `1m 13s`).
- **Tâches d'aide** (chantier 2) : `testClasses`, `tasks`, `help`,
  `projects`, `properties`, `dependencies`, `dependencyInsight`,
  `installDebug` (exécutée par le moteur : no-op honnête qui délègue à la
  coquille par la trame additive INSTALL_REQUEST — le refus d'alors était
  fondé sur la mauvaise référence). Flavors et AAR : analyse chiffrée
  seulement (`docs/limites-et-suite.md`), pas d'implémentation sans accord.
- **Options** (chantier 3) : `--rerun-tasks`, `--continue`, `--dry-run`,
  `-x`, `--tests`, `--console`, `--profile` rejoignent `BuildOptions`
  (protocole 17, additions seulement, dégradation pour coquilles anciennes :
  absentes = défauts).

**Options écartées.** Renommer sans alias (casser la coquille 0.4.12 et
JoIDE, qui demandent `assemble`/`assembleDebug` — refusé) ; scinder le dex en
deux tâches pour ressembler « plus » à AGP (mensonge : le travail est un
seul, et le vrai schème AGP est triple) ; migrer les empreintes (risque sans
bénéfice — une re-exécution annoncée est honnête) ; garder l'en-tête au
démarrage par défaut (le constat du rapport appareil : en-tête dupliqué,
NO-SOURCE invisible — la console plain de Gradle n'a ni l'un ni l'autre).

**Conséquences.** Un utilisateur de Gradle/AGP reconnaît la console, le
répertoire et la ligne de build de Forge ; la référence de comparaison
redevient Gradle/AGP (REF-174 corrigé : saveurs et AAR réanalysés sur
l'autorité Gradle) ; JoIDE et la coquille 0.4.12 continuent de fonctionner
sans changement (alias + agrégats inchangés) ; la première construction
d'un projet existant re-exécute ses tâches (invalidation unique, annoncée) ;
la console rich redevient un choix explicite.
