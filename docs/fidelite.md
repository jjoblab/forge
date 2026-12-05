# Fidélité de Forge face à Gradle

Page GÉNÉRÉE par le banc de fidélité (chantier 5) — le corpus, la méthode et les résultats d'exécution. Le taux de compatibilité publié ici est MESURÉ, jamais déclaré.

## Méthode

- Chaque projet du corpus ([fidelity/corpus.yml](../fidelity/corpus.yml), commit figé) est construit par **Gradle** (`assembleDebug`, son propre wrapper — la référence) et par **Forge** (le moteur en VM séparée, comme la coquille).
- Les APK sont comparés sur cinq axes ([fidelity/compare](../fidelity/), module `:fidelity`) : **classes** (champs et méthodes, signatures — les corps diffèrent forcément entre ECJ et javac), **manifeste** fusionné (dump aapt2 normalisé), **ressources** (table arsc + liste des res/), **contenus** (empreintes des assets et ressources Java), **natif** (lib/&lt;abi&gt;/*.so).
- Les signatures d'APK sont exclues : chaque côté signe avec sa clé de débogage.
- Classement : `IDENTIQUE` (aucun écart), `ÉQUIVALENT` (écarts acceptés, listés dans [fidelity/ecarts-acceptes.yml](../fidelity/ecarts-acceptes.yml)), `ÉCART` (écart non expliqué — l'objectif zéro en fait un bug bloquant : Forge a produit un APK différent sans le dire), `NON_PRIS_EN_CHARGE_SIGNALÉ` (refus franc, message clair), `ÉCHEC` (build Forge rompu), `RÉFÉRENCE_EN_ÉCHEC` (Gradle lui-même n'a pas construit — hors décompte).

## Exécution du 2026-12-05

| Classement | Projets |
|---|---|
| IDENTIQUE | 0 |
| ÉQUIVALENT | 0 |
| ÉCART | 0 |
| NON_PRIS_EN_CHARGE_SIGNALÉ | 0 |
| ÉCHEC | 2 |
| RÉFÉRENCE_EN_ÉCHEC | 0 |

**Taux `IDENTIQUE` + `ÉQUIVALENT` : 0 %** (cible 70 %) — **écarts non expliqués : 0** (cible 0 : tout APK différent sans signal est un bug bloquant).

## Projets

| Projet | Catégories | Classement | Classes (réf./Forge) | Détail |
|---|---|---|---|---|
| markor | java | ÉCHEC | 0 / 0 | 2 tâches actionnables : 1 du cache, 1 échouée, 2 sautées (non actionnables) ; dernières l… |
| architecture-samples | kotlin, dsl-groovy | ÉCHEC | 0 / 0 | 5 tâches actionnables : 2 exécutées, 2 du cache, 1 échouée, 12 sautées (non actionnables)… |

## Par catégorie

| Catégorie | Projets | Identique+Équivalent | Signalés | Écart | Échec |
|---|---|---|---|---|---|
| java | 1 | 0 | 0 | 0 | 1 |
| kotlin | 1 | 0 | 0 | 0 | 1 |
| dsl-groovy | 1 | 0 | 0 | 0 | 1 |
