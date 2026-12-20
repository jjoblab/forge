# Fidélité de Forge face à Gradle

Page GÉNÉRÉE par le banc de fidélité (chantier 5) — le corpus, la méthode et les résultats d'exécution. Le taux de compatibilité publié ici est MESURÉ, jamais déclaré.

## Méthode

- Chaque projet du corpus ([fidelity/corpus.yml](../fidelity/corpus.yml), commit figé) est construit par **Gradle** (`assembleDebug`, son propre wrapper — la référence) et par **Forge** (le moteur en VM séparée, comme la coquille).
- Les APK sont comparés sur cinq axes ([fidelity/compare](../fidelity/), module `:fidelity`) : **classes** (champs et méthodes, signatures — les corps diffèrent forcément entre ECJ et javac), **manifeste** fusionné (dump aapt2 normalisé), **ressources** (table arsc + liste des res/), **contenus** (empreintes des assets et ressources Java), **natif** (lib/&lt;abi&gt;/*.so).
- Les signatures d'APK sont exclues : chaque côté signe avec sa clé de débogage.
- Variante RELEASE (chantier 7) : quand le banc tourne avec `--release`, chaque projet est AUSSI construit en `assembleRelease` des deux côtés et la LISTE DES CLASSES CONSERVÉES par R8 est comparée à la TOLÉRANCE de 5 % (l'effectif est le détecteur : une règle manquante retire des classes ENTIÈRES ; la liste exacte n'est comparable qu'à version R8 égale — l'AGP du projet et le R8 embarqué du moteur ne le sont pas). Les classes gardées NOMMÉES (composants du manifeste, enums…) manquantes sont listées dans le détail. Les verdicts release ne font PAS tomber le classement debug.
- Classement : `IDENTIQUE` (aucun écart), `ÉQUIVALENT` (écarts acceptés, listés dans [fidelity/accepted-deviations.yml](../fidelity/accepted-deviations.yml)), `ÉCART` (écart non expliqué — l'objectif zéro en fait un bug bloquant : Forge a produit un APK différent sans le dire), `NON_PRIS_EN_CHARGE_SIGNALÉ` (refus franc, message clair), `ÉCHEC` (build Forge rompu), `RÉFÉRENCE_EN_ÉCHEC` (Gradle lui-même n'a pas construit — hors décompte).

## Exécution du 2026-12-20

| Classement | Projets |
|---|---|
| IDENTIQUE | 0 |
| ÉQUIVALENT | 0 |
| ÉCART | 0 |
| NON_PRIS_EN_CHARGE_SIGNALÉ | 2 |
| ÉCHEC | 3 |
| RÉFÉRENCE_EN_ÉCHEC | 3 |

**Taux `IDENTIQUE` + `ÉQUIVALENT` : 0 %** (cible 70 %) — **écarts non expliqués : 0** (cible 0 : tout APK différent sans signal est un bug bloquant).

## Projets

| Projet | Catégories | Classement | Classes (réf./Forge) | Release | Détail |
|---|---|---|---|---|---|
| nowinandroid | kotlin, compose, hilt, ksp, room, multimodule, dsl-kotlin, catalogue | NON_PRIS_EN_CHARGE_SIGNALÉ | 0 / 0 | — | Forge a refusé : 2 tâches actionnables : 2 échouées |
| compose-jetchat | kotlin, compose | ÉCHEC | 0 / 0 | — | 1 tâche actionnable : 1 échouée ; dernières lignes :  / * Ce qui s'est passé : / Exécutio… |
| compose-jetnews | kotlin, compose | ÉCHEC | 0 / 0 | — | 1 tâche actionnable : 1 échouée ; dernières lignes :  / * Ce qui s'est passé : / Exécutio… |
| libretube | kotlin, compose, dsl-kotlin | NON_PRIS_EN_CHARGE_SIGNALÉ | 0 / 0 | — | Forge a refusé : plugin androidx.navigation.safeargs.kotlin non pris en charge : les clas… |
| grocy-android | kotlin, compose | RÉFÉRENCE_EN_ÉCHEC | 0 / 0 | — | build Gradle en échec : code 1 : ./gradlew --no-daemon -Dorg.gradle.jvmargs=-Xmx1536m --m… |
| markor | java | ÉCHEC | 0 / 0 | — | 1 tâche actionnable : 1 échouée ; dernières lignes :  / * Ce qui s'est passé : / Exécutio… |
| architecture-samples | kotlin, dsl-groovy | RÉFÉRENCE_EN_ÉCHEC | 0 / 0 | — | build Gradle en échec : code 1 : ./gradlew --no-daemon -Dorg.gradle.jvmargs=-Xmx1536m --m… |
| quickstart-messaging | kotlin, plugins-non-supportes | RÉFÉRENCE_EN_ÉCHEC | 0 / 0 | — | build Gradle en échec : code 1 : ./gradlew --no-daemon -Dorg.gradle.jvmargs=-Xmx1536m --m… |

## Par catégorie

| Catégorie | Projets | Identique+Équivalent | Signalés | Écart | Échec |
|---|---|---|---|---|---|
| kotlin | 7 | 0 | 2 | 0 | 2 |
| compose | 5 | 0 | 2 | 0 | 2 |
| hilt | 1 | 0 | 1 | 0 | 0 |
| ksp | 1 | 0 | 1 | 0 | 0 |
| room | 1 | 0 | 1 | 0 | 0 |
| multimodule | 1 | 0 | 1 | 0 | 0 |
| dsl-kotlin | 2 | 0 | 2 | 0 | 0 |
| catalogue | 1 | 0 | 1 | 0 | 0 |
| java | 1 | 0 | 0 | 0 | 1 |
| dsl-groovy | 1 | 0 | 0 | 0 | 0 |
| plugins-non-supportes | 1 | 0 | 0 | 0 | 0 |
