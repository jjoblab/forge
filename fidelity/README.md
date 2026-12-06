# fidelity — le banc de fidélité face à Gradle (chantier 5)

Le banc mesure le taux de compatibilité de Forge avec Gradle : chaque projet
du corpus (commits FIGÉS) est construit par **Gradle** (`assembleDebug`, la
référence) et par **Forge** (le moteur en VM séparée), les deux APK sont
comparés sur cinq axes et le résultat est classé. Le tableau de bord
[`docs/fidelite.md`](../docs/fidelite.md) est GÉNÉRÉ — le taux publié est
mesuré, jamais déclaré.

## Une seule commande

```bash
# Tout le corpus (34 projets — prévoir des heures et le réseau) :
./gradlew :fidelity:run

# Un projet précis :
./gradlew :fidelity:run --args="--projects markor"

# Comparer deux APK directement (l'outil fidelity/compare) :
./gradlew :fidelity:run --args="--compare reference.apk forge.apk"
```

Prérequis : `JAVA_HOME` (17), `ANDROID_HOME` (aapt2 + android.jar), `git`,
le réseau. Les journaux de chaque commande vont dans
`fidelity/build/fidelity/journaux/`.

## Le corpus (`corpus.yml`)

34 projets Android open source représentatifs, épinglés au commit par
`git ls-remote` au jour de l'ajout — jamais HEAD : la reproductibilité d'une
exécution à l'autre est la raison d'être du banc. Catégories couvertes :
Java, Kotlin, Compose, Hilt, Room, multimodule, DSL Groovy, DSL Kotlin,
catalogues de versions, natif (`.so`), et des **sondeurs de refus franc**
(safeargs, google-services, kapt) : pour eux la classe attendue est
`NON_PRIS_EN_CHARGE_SIGNALÉ` — un `ÉCHEC` serait une régression de
l'honnêteté du moteur.

## La comparaison (`compare`)

Cinq axes, un lecteur dex MAISON (aucun outil externe, déterministe) :

| Axe | Ce qui est comparé |
|---|---|
| `classes` | La carte des classes dex : champs et méthodes, SIGNATURES seules (les corps divergent par construction entre ECJ et javac) |
| `manifeste` | Le manifeste fusionné, dumpé par le MÊME aapt2 (`dump xmltree`), lignes normalisées |
| `ressources` | La table `resources.arsc` (`dump resources`) et la liste des entrées `res/` |
| `contenus` | Empreintes SHA-256 des entrées hors signatures, dex, arsc et `res/` : `assets/`, `kotlin/`, `META-INF/services/`… |
| `natif` | `lib/<abi>/*.so` : présence et empreinte |

Les signatures d'APK (`META-INF/*.SF|*.RSA|*.EC`, `MANIFEST.MF`) sont
exclues : chaque côté signe avec sa clé de débogage — écart par
construction, pas un défaut.

## Le classement

`IDENTIQUE` · `ÉQUIVALENT` (écarts acceptés, chaque règle de
`accepted-deviations.yml` porte sa RAISON) · `ÉCART` (non expliqué — l'objectif
zéro en fait un bug bloquant : un APK différent sans signal) ·
`NON_PRIS_EN_CHARGE_SIGNALÉ` (refus franc) · `ÉCHEC` (build Forge rompu) ·
`RÉFÉRENCE_EN_ÉCHEC` (Gradle lui-même n'a pas construit — hors décompte).

## La CI (fidelite.yml)

- **Chaque dimanche 03:00 UTC** : le sous-ensemble de veille (8 projets
  représentatifs, un exécutant) ;
- **Manuellement** (workflow_dispatch) : une sélection précise, ou `tout`
  pour le corpus complet en six lots parallèles — le dépôt est privé, les
  minutes d'Actions ne sont pas illimitées : le corpus complet à chaque
  poussée épuiserait le quota en trois nuits (décision consignée D-31) ;
- Le job `tableau` fusionne les résultats, régénère
  [`docs/fidelite.md`](../docs/fidelite.md) et le consigne dans le dépôt avec
  le JSON de résultats.

## Ajouter un projet

1. Épingler le commit : `git ls-remote <url> HEAD` ;
2. Ajouter l'entrée dans `corpus.yml` (nom, url, commit, repertoire —
   sous-répertoire portant le `settings.gradle`, `.` si racine —, module
   application, catégories) ;
3. Le test `CorpusTest` valide le schéma au build suivant.
