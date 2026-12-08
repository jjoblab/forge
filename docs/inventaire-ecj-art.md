# Inventaire ecj-art — l'état des lieux de la décision D-42

> Établi le 2026-12-08 lors du chantier « module `ecj-art` propre à Forge »
> (mission forge-lsp, partie I-A, lot L3). Document de référence : il liste
> tout ce qui, dans Forge, touchait à l'ECJ patché externe AVANT le chantier,
> et ce qui a changé.

## 1. Situation avant (jusqu'à la v0.4.10)

Le compilateur Java du moteur était l'artefact **externe**
`com.github.jjoblab.code-lsp:jo-codeide-lsp-java-ecj-art:2.1.0` — l'ECJ 3.40.0
patché pour ART par le dépôt code-lsp (socle/ecj-art), publié sur JitPack.
Forge le résolvait à chaque build et l'embarquait dexé dans le composant
`java-compiler`.

### 1.1 Points de dépendance fonctionnels (build et code)

| Emplacement | Nature | Devenu |
|---|---|---|
| `settings.gradle` | dépôt `maven { url 'https://jitpack.io' }` + commentaire « un seul ECJ pour les deux dépôts » | dépôt retiré (aucune autre dépendance ne venait de JitPack) ; commentaire décision D-42 |
| `engine/build.gradle` | `implementation 'com.github.jjoblab.code-lsp:jo-codeide-lsp-java-ecj-art:2.1.0'` | `implementation project(path: ':ecj-art', configuration: 'sortieEcjArt')` |
| `engine/build.gradle` (tâche `compileLambdaStubs`) | détection du jar ECJ par préfixe `ecj-` OU `jo-codeide-lsp-java-ecj-art-` | préfixe `ecj-` seul (le jar local `ecj-3.40.0-art.jar`) |
| `engine/build.gradle` (tâche `assembleComponents`) | même double préfixe pour `--compiler` | préfixe `ecj-` seul |
| `setup/build.gradle` | `testImplementation 'com.github.jjoblab.code-lsp:…:2.1.0'` (binôme avec kotlin-stdlib pour le test d'assemblage) | `testImplementation project(path: ':ecj-art', configuration: 'sortieEcjArt')` |
| `setup/src/test/.../ComponentsPackagerTest.java` | détection du jar par double préfixe (correctif v0.4.9 : le test restait ignoré quand l'artefact avait changé de nom) | préfixe `ecj-` seul ; le commentaire historique est conservé, marqué |

### 1.2 Points documentaires (javadoc, docs)

- `setup/src/compatArt/java/javax/lang/model/util/Elements$DocCommentKind.java`
  — javadoc « l'ECJ d'ecj-art (chantier 8.3, ECJ 3.40) » → « le module
  :ecj-art de ce dépôt (décision D-42) ».
- `setup/.../ComponentsPackager.java` — javadocs des lignes 788, 836,
  1231-1235 (« les cales d'ecj-art sont Kotlin », « l'ECJ d'ecj-art lit les
  manifestes par ses cales ») → reformulées vers le module :ecj-art du dépôt.
- `docs/conception.md` D-38 (§ « UN SEUL ECJ (8.3) ») — conservée, marquée
  HISTORIQUE, remplacée par la décision D-42.
- `docs/limites-et-suite.md` (chantier 8) — mise à jour : remplacé par la
  mission forge-lsp (voir §13 du prompt de mission).
- `docs/performances.md`, `README.md` — mentions mises à jour.
- Javadocs du protocole « espace de travail » (`:api`, `:engine`, `:client`)
  — les mentions du consommateur d'espace de travail sont MARQUÉES
  « code-lsp historique » : le pont reste le consommateur réel tant que la
  partie I-B (émission du modèle `workspace.json`, lot L10) n'est pas livrée.

### 1.3 Ce qui n'a PAS changé

- Le jar **kotlin-stdlib 2.2.10** reste une dépendance `implementation` du
  moteur : les cales du jar patché (`LectureFlux`, `VersionJava`) sont
  compilées Kotlin et la stdlib doit vivre partout où ECJ tourne (JVM comme
  composant dexé `java-compiler`).
- Le mécanisme d'assemblage du composant `java-compiler` (ComponentsPackager,
  option `--compiler <ecj.jar> <stdlib.jar>`) est inchangé : seule la SOURCE
  du jar ECJ change (module local au lieu de coordonnées JitPack).
- La surface `javax` extraite du jrt, les tranches lambda, les shims
  `--compat-art`/`--compat-art-kotlin` : inchangés (orthogonaux à ecj-art).

## 2. Le module `:ecj-art` (nouveau)

Reprise fidèle du patcheur de code-lsp (même propriétaire, Apache-2.0,
registre `docs/PROVENANCE.md`) : réécriture intégrale « vague 1c », 12
fichiers, ~1 570 lignes de Kotlin testées. Seuls changements : le paquet
(`jo.codeide.lsp.ecjart` → `jo.forge.ecjart`), les références documentaires
et le registre EPL (dépôt jjoblab/forge).

Contenu :

- **Patcheur build-time** (`PatcheurJar.kt`, `ScanneurArt.kt`,
  `ListeShims.kt`) — tourne sur la machine de build : lit
  `org.eclipse.jdt:ecj:3.40.0`, réécrit le bytecode avec ASM 9.7
  (ClassRemapper + visiteur de redirection), produit le jar patché ; re-scanne
  le jar sortant (tout motif bloquant résiduel = échec).
- **Shims** (`jo.forge.ecjart.compat`) — les seules classes embarquées qui
  s'exécutent sur ART : `VersionJava` (Runtime.Version, JEP 322) et
  `LectureFlux` (readAllBytes/readNBytes sur l'API 1).
- **Liste de shims versionnée** `src/main/resources/jo/forge/ecjart/liste-shims-3.40.0.txt`
  — le point de vérité ; toute montée d'ECJ exige un re-scan et une révision
  (garde : les motifs constatés doivent correspondre EXACTEMENT à la liste).
- **Tests** (5 fichiers repris + adaptations) : parsing de la liste,
  end-to-end sur classe synthétique exécutée, intégration sur le VRAI jar ecj
  (patch + re-scan + 4 classes patchées exactement + octet-pour-octet des
  entrées non ciblées + compilation de fumée), différentiel du shim
  `VersionJava` contre l'oracle JVM, sémantique javadoc de `LectureFlux`.
- **Publication** : `jo.forge:ecj-art:3.40.0-1` (mavenLocal + JitPack via le
  tag `3.40.0-1` → `com.github.jjoblab.forge:ecj-art:3.40.0-1`). L'artefact
  publié est le JAR PATCHÉ lui-même, octet pour octet — jamais re-conditionné.
  Version indépendante de `forgeVersion` : `<version ecj>-<révision du patch>`.

## 3. Vérifications (critères d'acceptation I-A)

- `grep -ri "code-lsp"` dans le build et le code : ne renvoie plus rien hors
  marquages « historique » explicites (javadocs du protocole workspace,
  documentation citant l'historique) et `docs/` / `examples/`.
- Le build de Forge réussit sans le dépôt JitPack (retiré de
  `settings.gradle`) ni aucune coordonnée code-lsp.
- Tests du patcheur verts (`:ecj-art:test`), test d'équivalence ajouté
  (compilation identique jar patché vs ECJ amont : bytecode octet pour octet,
  mêmes diagnostics).
- Artefact consommable depuis un projet Gradle vide : testé en CI par le
  mini-projet de fumée `tools/fumee-ecj-art/` (résolution depuis mavenLocal
  + compilation réelle avec le jar patché).
