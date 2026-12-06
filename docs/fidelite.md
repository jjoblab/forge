# Fidélité de Forge face à Gradle

Page GÉNÉRÉE par le banc de fidélité (chantier 5) — le corpus, la méthode et les résultats d'exécution. Le taux de compatibilité publié ici est MESURÉ, jamais déclaré.

## Méthode

- Chaque projet du corpus ([fidelity/corpus.yml](../fidelity/corpus.yml), commit figé) est construit par **Gradle** (`assembleDebug`, son propre wrapper — la référence) et par **Forge** (le moteur en VM séparée, comme la coquille).
- Les APK sont comparés sur cinq axes ([fidelity/compare](../fidelity/), module `:fidelity`) : **classes** (champs et méthodes, signatures — les corps diffèrent forcément entre ECJ et javac), **manifeste** fusionné (dump aapt2 normalisé), **ressources** (table arsc + liste des res/), **contenus** (empreintes des assets et ressources Java), **natif** (lib/&lt;abi&gt;/*.so).
- Les signatures d'APK sont exclues : chaque côté signe avec sa clé de débogage.
- Verdicts : `IDENTIQUE` (aucun écart), `ÉQUIVALENT` (écarts acceptés, listés dans [fidelity/accepted-deviations.yml](../fidelity/accepted-deviations.yml)), `ÉCART` (écart non expliqué — l'objectif zéro en fait un bug bloquant : Forge a produit un APK différent sans le dire), `NON_PRIS_EN_CHARGE_SIGNALÉ` (refus franc, message clair), `ÉCHEC` (build Forge rompu), `RÉFÉRENCE_EN_ÉCHEC` (Gradle lui-même n'a pas construit — hors décompte).

## Exécution du 2026-12-05

| Verdicts | Projets |
|---|---|
| IDENTIQUE | 0 |
| ÉQUIVALENT | 0 |
| ÉCART | 0 |
| NON_PRIS_EN_CHARGE_SIGNALÉ | 1 |
| ÉCHEC | 0 |
| RÉFÉRENCE_EN_ÉCHEC | 0 |

**Taux `IDENTIQUE` + `ÉQUIVALENT` : 0 %** (cible 70 %) — **écarts non expliqués : 0** (cible 0 : tout APK différent sans signal est un bug bloquant).

## Projets

| Projet | Catégories | Verdicts | Classes (réf./Forge) | Détail |
|---|---|---|---|---|
| compose-jetnews | kotlin, compose | NON_PRIS_EN_CHARGE_SIGNALÉ | 0 / 0 | Forge a refusé : plugin org.jetbrains.kotlin.plugin.serialization non pris en charge : le… |

## Par catégorie

| Catégorie | Projets | Identique+Équivalent | Signalés | Écart | Échec |
|---|---|---|---|---|---|
| kotlin | 1 | 0 | 1 | 0 | 0 |
| compose | 1 | 0 | 1 | 0 | 0 |
