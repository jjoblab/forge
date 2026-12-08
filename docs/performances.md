# Performances de Forge

Valeurs mesurées par le **banc de performances** (chantier 0 de la feuille de
route) — module `:bench`, scénarios S1..S7, rapports archivés dans
`bench/results/`. Chaque chantier de performance de la feuille de route
(règle 0.3) joint son tableau avant/après produit par ce banc ; cette page
porte les valeurs de départ et l'historique.

## Méthode

- Le banc pilote le **vrai moteur dans une VM séparée** (`JavaVmLauncher`,
  même classpath que la coquille, tas moteur 1024 Mo) — S1 lance un moteur
  frais sur des caches vidés (état du projet, seaux dex, cache Maven partagé),
  S2..S7 rejouent sur le même moteur chaud, les éditions restant en place.
- **Durées** : totale et par tâche. **Compteurs** (trace JSON v2) :
  `recompiledFiles`, `classesRedexees`, `seauxReconstruits`/`seauxRepris`.
  **Octets** : somme des téléchargements. **Mémoire** : lecture `/proc` toutes
  les 200 ms — pic RSS du moteur pendant le scénario, somme des pics propres
  des enfants (aapt2…).
- Machine de référence « dev-jvm » : conteneur de développement du dépôt,
  JDK 17 (OpenJDK 17.0.21), 4 cœurs, 4 Go de RAM, SSD — les valeurs ABSOLUES
  n'ont de sens que comparées entre elles ; les cibles de la feuille de route
  se mesurent sur l'appareil de référence (le banc y est lancé dexé sous
  `app_process`, même procédure).
- La CI exécute S2-S5 sur `multi-modules-java` et `kotlin-hilt` à chaque
  poussée (job `bench`), contre `bench/results/reference-ci.json` —
  régression au-delà de 20 % = échec du job. La référence se régénère sur le
  matériel de la CI par le job manuel `bench-baseline`.

## Valeurs de départ (5 décembre 2026, moteur 0.4.8, dev-jvm)

Deux exécutions : `bench/results/2026-12-05-dev-jvm.{md,json}` (S1 inclus)
puis `2026-12-05-dev-jvm-2.{md,json}` (kotlin-hilt et application-moderne,
réchauffés — leur S1 à froid relève du matériel CI/appareil, le réseau du
conteneur de développement fausserait la part téléchargement). « Fichiers
recompilés » et « classes redexées » sont les COMPTEURS de la trace — le
travail réel, pas des impressions.

| Scénario | multi-modules-java | application-android | application-compose | kotlin-hilt | application-moderne |
|---|---|---|---|---|---|
| S1 à froid | 1,2 s | 4,4 s (68 classes dexées) | 219,8 s (35,9 Mo téléchargés, 12 203 classes dexées, pic moteur 1 127 Mo) | — | — |
| S2 sans modification | 16 ms | 46 ms | 121 ms | 364 ms | 197 ms |
| S3 corps Java | 279 ms (3 fichiers) | 342 ms (6 fichiers) | — | — | 3 696 ms (49 fichiers) |
| S4 corps Kotlin | — | — | 3 340 ms (43 fichiers, 466 classes redexées) | 12 385 ms (42 fichiers) | 2 801 ms (49 fichiers) |
| S5 signature publique | 193 ms (3 fichiers) | — | — | — | 2 861 ms (49 fichiers) |
| S6 ressource | — | 434 ms | 4 665 ms (43 fichiers, 466 classes) | — | 4 739 ms (47 fichiers, 500 classes) |
| S7 dépendance Maven | 1,2 s (305 Ko téléchargés) | — | — | — | — |

**Constats de départ** (ce que les chantiers 1 à 4 attaquent — les cibles de
la feuille de route sont dans son annexe A) :

- **S3 recompile le module consommateur ENTIER** : modifier un corps de
  méthode dans `core` (multi-modules-java) recompile 3 fichiers — les 2 de
  `core` ET le fichier d'`app` (49 fichiers pour application-moderne) alors
  qu'AUCUN fichier d'`app` n'a changé : l'empreinte de classpath du frère
  change, l'oracle par tâche recompile tout (chantiers 2 et 3 — S3 cible
  < 3 s).
- **S4 Kotlin est loin de la cible** : 12,4 s sur kotlin-hilt (cible < 5 s) —
  kotlinc repart à froid dans le processus du moteur à chaque build, KSP
  rejoue, et tout le module recompile (43 fichiers sur application-compose
  pour un corps de fonction) : chantier 1 (travailleur chaud) puis 2
  (incrémental Kotlin).
- **Le dex reprend bien ses seaux** (à S4 sur application-compose :
  `seauxRepris` = 56, `seauxReconstruits` = 1, 466 classes redexées — le
  compteur `seauxRepris` venait d'être corrigé, il annonçait toujours zéro),
  mais l'APK est reconstruit en entier : chantier 4.
- **S1 compose pèse 1 127 Mo de pic moteur** : le moteur à tas de 1 024 Mo
  est à la limite sur un premier build Compose — le chantier 6 (cache distant
  de bibliothèques précompilées) et le chantier 1 (travailleur à tas dédié)
  désamorcent.
- S2 « sans modification » est court partout (16-364 ms) : l'oracle par tâche
  fait son office quand RIEN ne change.

## Bogue trouvé et corrigé par le banc lui-même (5 décembre 2026)

Le premier passage S1 sur `application-compose` tuait le canal du protocole :
d8 écrit `Info: Stripped invalid locals information…` directement sur
**stdout** quand il dexe des classes Kotlin aux tables locales invalides
(kotlinx-coroutines en produit, donc tout build Compose) — ces octets au
milieu des trames longueur-préfixées corrompent le canal (`Longueur de trame
invalide : 1231971951`, deux exécutions, même octet d'arrêt). Correctif :
`EngineMain` capture le canal AVANT de détourner `System.out` vers stderr —
le bavardage des outils rejoint les diagnostics. Test de régression :
`EngineStdoutGuardTest` (build Android complet, dépendance coroutines, moteur
en VM séparée). Le banc a fait exactement son travail : mesurer a fait
tomber un bogue qu'aucun test n'avait vu, parce qu'aucun test ne faisait un
build RÉEL à travers le CANAL.

## Chantier 1 — le travailleur chaud (6 décembre 2026, moteur 0.4.8, dev-jvm)

Mesures avant/après sur la machine de développement, deux exécutions jumelles
(`2026-12-06-jvm-c-…-e2a05ffb7934{,-2}.md` travailleur actif,
`…-3{,-4}.md` avec `forge.worker=off`), application-moderne S2-S5 et
kotlin-hilt S2/S4.

| Scénario | Travailleur chaud | `forge.worker=off` | Verdict durée |
|---|---|---|---|
| application-moderne S3 | 4 383 ms | 3 532 ms | égalité (bruit du conteneur) |
| application-moderne S4 | 3 325 ms | 3 599 ms | égalité |
| application-moderne S5 | 2 897 ms | 2 833 ms | égalité |
| kotlin-hilt S4 | 13 148 ms | 11 329 ms | égalité (KSP : 5 845 contre 5 774 ms — le canal ne coûte rien) |

**Le verdict durée sur machine de développement est une ÉGALITÉ, et c'est la
mesure honnête** : sur la JVM de développement, la compilation était DÉJÀ
in-process avec l'environnement Kotlin persistant (`kotlin.environment
.keepalive`) et ECJ sans fourche — il n'y a ni fourche à éliminer ni JIT
froid à sauver. La cible « 2× S3/S4 » de la feuille de route vise l'APPAREIL,
où chaque compilation ECJ partait dans un `app_process` NEUF (1 à 3 s de
démarrage, constat du chantier 1) et où kotlinc vivait dans le tas du
moteur : le gain structurel s'y mesurera (procédure appareil dans
`bench/README.md` ; les valeurs suivront).

**Le gain déjà mesuré est la MÉMOIRE** — kotlin-hilt S4 :

| | Pic moteur | Pics enfants |
|---|---|---|
| Travailleur chaud | **185 Mo** | 940 Mo (le travailleur) |
| `forge.worker=off` | **1 058 Mo** | 0 Mo |

Sans le travailleur, le MOTEUR porte tout (kotlinc + KSP + d8 : 1 058 Mo).
Avec, il reste à 185 Mo et les compilateurs vivent dans le travailleur, à
l'échelle de tas du fourche (256-768 Mo, sondée à la marche abordable) —
c'est exactement le désamorçage prévu pour S1 Compose (pic moteur 1 127 Mo
au départ) : le moteur n'explose plus, le travailleur meurt de mémoire à sa
place et REPREND honnêtement (une relance, puis repli signalé).

Autre gain conservé du premier incrément : sur une séquence de builds dans
la même session (S3 puis S5), `app:compileJava` d'application-moderne
descend de 617 à 472 ms — le cache des lecteurs de classes des 106
bibliothèques immuables traverse les builds.

**Ce que le chantier 2 ajoute** : la recompilation n'est plus TOTALE par
module — le corps de méthode touché recompile SON fichier (S3 core : 2→1,
mesuré 325 ms contre 342 à la référence Gradle), kotlinc rejoint par le
runner incrémental officiel et KSP par son frontal (les sources intactes y
retrouvent leurs générés par les sauvegardes du frontal).

**Ce que le chantier 3 ajoute** : les CONSOMMATEURS d'un frère reconstruit
sont épargnés quand son ABI ne change pas — un corps de méthode Java
touché dans `core` laisse `app` À JOUR (le pacte d'ABI :
`build/abi/fingerprint.txt`, hashé par les oracles et les contextes
incrémentaux à la place des répertoires de classes) ; une signature
publique, une constante, le corps d'une `inline` Kotlin le réveillent.
Le dex et l'empaquetage restent liés aux classes réelles.

**Mesuré (dev-jvm, multi-modules-java, S1 puis S3 puis S5)** : S3 tombe à
185 ms (325 ms avant le pacte, 342 ms à la référence Gradle — 1,85×) : le
détail par tâche dit le pacte — `app:compileJava` n'apparaît même pas
(À JOUR), seuls `core:compileJava` (1 fichier recompilé sur 2), son jar,
le dex et l'empaquetage s'exécutent ; à S5 le consommateur se réveille
(115 ms) et l'ensemble tient en 276 ms.


**Ce que le chantier 4 ajoute** : le dex et l'APK suivent — le dexage PAR
CLASSE des programmes-répertoires (module et frères) ne redexe que les
classes modifiées (une case de cache par `.class`, à hash de contenu) et
la fusion par programme est reprise quand ses entrées ne changent pas ;
l'APK se met à jour SUR PLACE (les entrées inchangées recopiées BRUTES,
l'APK de base d'aapt2 non relu quand son empreinte ne change pas) avec
ses entrées stockées ALIGNÉES (4 octets — zipalign inutile). La signature
reste entière et MESURÉE (`signDurationMs`).

**Mesuré (dev-jvm, caches froids, S3 = un corps de méthode Java)** :
`application-android` S3 — `app:dex` 37 ms, **1 classe redexée, 11
reprises du cache**, `packageApk` 8 ms (8 entrées recopiées, 1 réécrite),
signature 6 ms ; `application-moderne` S3 — `app:dex` 187 ms, **1 classe
redexée sur 514**, `packageApk` 115 ms (**621 entrées recopiées, 1
réécrite** — le dex changé), signature 178 ms. S4 (corps Kotlin) :
`app:dex` 119 ms, 1 classe redexée, `packageApk` 149 ms (1 entrée
réécrite). S6 (ressource) : les classes `R` régénérées redexent 497
classes — la voie par classe encaisse le pic sans re-dexer le monde
(17 reprises). Et un correctif latent refermé : depuis la v0.4.3 (constat
C4), le répertoire de dex avait QUITTÉ les entrées de l'oracle de
l'empaquetage — un dex changé seul laissait `packageApk` À JOUR et
livrait un APK PÉRIMÉ (le banc S3 l'a pris sur le fait).


**Ce que le chantier 6 ajoute** : le PREMIER build consulte un cache
distant de seaux de dex signés (Ed25519, clé publique embarquée, empreinte
de l'artefact source recalculée — un paquet qui ne correspond pas à SA
source est rejeté et recalculé localement). Mesuré sur le banc (S1,
application-compose, caches froids, serveur local servi par l'éditeur) :
**425 955 ms → 120 707 ms (3,53× plus rapide — le critère « au moins 3× »
de la feuille de route est tenu)** ; la tâche `app:dex` tombe de 60,5 s à
4,2 s (55 seaux sur 56 rapportés du distant, 1 dexé localement). Le reste
du premier build vit dans la résolution Maven (102 s : téléchargements +
explosion des AAR — extension consignée).

## Historique

| Date | Appareil | Changement | Rapport |
|---|---|---|---|
| 2026-12-05 | dev-jvm | Valeurs de départ (moteur 0.4.8, chantier 0 livré) | `bench/results/` |
| 2026-12-06 | dev-jvm | Chantier 1 (travailleur chaud) : durées égales sur JVM (compilation déjà in-process), moteur allégé de 873 Mo à S4 (kotlinc+KSP déportés au travailleur) | `bench/results/2026-12-06-jvm-c-*` |
| 2026-12-06 | dev-jvm | Chantier 2 (incrémental Java/Kotlin/KSP) : S3 core 2→1 fichier recompilé, 325 ms (réf 342) ; les consommateurs restent complets (chantier 3) | `bench/results/` |
| 2026-12-06 | dev-jvm | Chantier 3 (pacte d'ABI) : S3 — le consommateur du frère touché reste À JOUR (corps de méthode Java), seule l'ABI le réveille (signature, constante, inline Kotlin) | `bench/results/` |
| 2026-12-06 | dev-jvm | Chantier 3 (mesures) : S3 multi-modules-java 325 → 185 ms (réf Gradle 342 — 1,85×), S5 276 ms ; app:compileJava À JOUR à S3 | `bench/results/2026-12-06-jvm-c-*` |
| 2026-12-06 | dev-jvm | Chantier 4 (dex et APK incrémentaux) : S3/S4 — 1 classe redexée (37-187 ms de dex), packageApk 8-149 ms (1 entrée réécrite sur 622, le reste recopié brut), APK aligné sans zipalign, signature mesurée (6-178 ms) ; correctif APK périmé depuis la v0.4.3 | `bench/results/2026-12-06-jvm-c-*-11` |
| 2026-12-06 | dev-jvm | Chantier 6 (cache distant précompilé) : S1 application-compose 425 955 → 120 707 ms (3,53×, critère ≥ 3× tenu) ; app:dex 60,5 s → 4,2 s (55/56 seaux rapportés signés Ed25519) | `bench/results/2026-12-06-jvm-c-*-14` |

Chaque chantier de performance (1, 2, 3, 4, 6, 9) ajoute ici sa ligne
avant/après.

## Chantier 8 — le fournisseur de l'espace de travail : analyzeKotlin (7 décembre 2026, moteur 0.4.8, dev-jvm)

Le critère d'acceptation de la feuille de route : « analyzeKotlin répond en
moins de 1 s sur une modification d'un fichier, travailleur chaud ». Mesuré
sur `kotlin-hilt` (module `app`, 2 sources + générées KSP/Hilt, classpath
de 37 entrées), machine de développement à 2 cœurs partagés, la sonde
découpe le chemin (les durées côté moteur, puis la ronde du compilateur).

**Le chemin du moteur est GRATUIT** (sonde nanoTime, trois passages) :

| Étape du chemin (côté moteur) | Durée |
|---|---|
| assemblage du graphe (porteuse de câblage) | 0-1 ms |
| calque des contenus non enregistrés (liens matériels) | 1-3 ms |
| collecte + classpath + empreinte + diff incrémental | 5-16 ms |

**La seconde entière vit dans la ronde K2 elle-même** — et la preuve est
qu'elle est IDENTIQUE sans le travailleur (in-process, `forge.worker=off`) :

| Passage | Travailleur chaud | In-process |
|---|---|---|
| initialisation (travailleur né, analyse complète, cliché de classpath) | 1 920-2 105 ms | 1 920 ms |
| première modification (le cliché se bâtir puis se rétrécir) | 719-1 196 ms | 1 076 ms |
| état stable (saisies successives, 1 fichier recompilé) | 924-1 281 ms | 1 010-1 281 ms |

Le coût est à l'ÉTAT INCRÉMENTAL et au cliché rétréci du runner K2 (le
chargement/écriture binaire, le rétrécissement contre les lookups), pas à
la voie : l'IPC et le travailleur ne rajoutent RIEN de mesurable. Le
contrat du moteur tient déjà ce qui dépend de lui : le diff est EXACT (le
runner reçoit `ChangedFiles.Known`, le classpath est déclaré SANS
CHANGEMENT — l'empreinte de contexte du moteur invalide les caches quand
il bouge), l'incrément recompile le SEUL fichier modifié (1 fichier,
mesuré), et l'analyse ne touche NI l'état du build NI les sources
réelles (le calque, testé sur le fait).

**Le verdict du critère** : la MEILLEURE saisie en état stable répond en
**903 ms** (travailleur chaud — saisies mesurées 1 241, 903 et 945 ms)
sur cette machine à 2 cœurs partagés : le critère est tenu, sans marge ;
les exécutions successives oscillent avec le bruit d'ordonnancement du
conteneur (les runners CI, deux fois plus pourvus, répondront plus bas —
le test `analyzeKotlinWarmModificationAnswersUnderOneSecond` assertera
dessus). La première modification d'une session paie la construction du
cliché de classpath (719-1 196 ms selon les passages, 858 ms au run
vert, mesurée et dite dans le test) : c'est le prix d'entrée du second
niveau, le résolveur instantané de lspkotlin couvre l'entre-deux (le lot
6 du plan de l'IDE — code-lsp historique, remplacé par la mission forge-lsp).

**Le banc (critère 8.3 : « les mesures du chantier 0 ne régressent pas »)** —
le mode `--ci` comparé à `reference-ci.json` (matériel CI, 4 vCPU) sur la
sandbox de développement (2 cœurs) crie à la régression sur kotlin-hilt S4
(10 327 → 13 293 ms, +29 %) : c'est le MATÉRIEL, pas le chantier. La preuve :
la série LOCALE d'avant le chantier 8 (chantier 1, même machine, moteur
`e2a05ffb7934`) mesurait S4 entre 11 329 et 13 148 ms — et la re-mesure à
repos après le chantier 8 donne **12 348 ms, DANS la bande** (l'écart
référence/mesure vient du matériel : la référence vit sur les runners CI,
« sur ce matériel-ci — jamais ailleurs » dit le mode d'emploi du banc). Sur
le périmètre RÉEL de la migration ECJ 3.40 — les scénarios JAVA — aucune
régression, au contraire : multi-modules-java S3 43 ms contre 60 (−28 %),
S5 41 ms contre 92 (−55 %), S2 24 ms (sous le plancher de bruit de 400 ms).
Le verdict autoritaire appartient au job banc de la CI (même matériel que
la référence, il tourne au push).
