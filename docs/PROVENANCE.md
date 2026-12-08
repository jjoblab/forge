# Registre de provenance — Forge

> Toute reprise de code ou de donnée d'un autre dépôt est inscrite ici
> (origine exacte, licence, nature des modifications). Forge étant une
> réimplémentation indépendante (voir `docs/REFERENCES.md` pour le registre
> de comparaison au moteur de référence), ce registre ne concerne que les
> reprises EXPLICITES et autorisées (dépôts du même propriétaire, licences
> compatibles).

| Date | Destination | Origine | Licence | Modifications |
|---|---|---|---|---|
| 2026-12-08 | `ecj-art/src/main/kotlin/jo/forge/ecjart/` (5 fichiers : `PatcheurJar.kt`, `ScanneurArt.kt`, `ListeShims.kt`, `compat/VersionJava.kt`, `compat/LectureFlux.kt`) + `ecj-art/src/main/resources/jo/forge/ecjart/liste-shims-3.40.0.txt` + `ecj-art/src/test/kotlin/jo/forge/ecjart/` (5 fichiers de test) + `ecj-art/build.gradle` (adapté du `build.gradle.kts` en Groovy) | dépôt `jjoblab/code-lsp` (même propriétaire), branche `refonte/forge-bridge`, commit `bb5d2c8`, chemin `socle/ecj-art/` — réécriture intégrale « vague 1c » (clean-room vis-à-vis de l'ancien patcheur tierce, voir l'historique du dépôt d'origine) | Apache-2.0 | Renommage du paquet `jo.codeide.lsp.ecjart` → `jo.forge.ecjart` (code et ressource) ; références documentaires adaptées (ADR du dépôt d'origine → décision D-42, mentions du registre EPL → `jjoblab/forge`) ; `build.gradle.kts` (Kotlin DSL, toolchain 21) traduit en `build.gradle` Groovy (toolchain 17, conventions Forge) ; publication GitHub Packages retirée au profit de mavenLocal/JitPack ; version fixe `3.40.0-1` indépendante de `forgeVersion`. Aucune modification de logique : les tests repris passent à l'identique. |
| 2026-12-08 | `tools/fumee-ecj-art/` (mini-projet de fumée CI) | code neuf | Apache-2.0 | — |

## Méthode

1. Noter la ligne avant de porter : chemin source exact, commit, licence
   (fait ci-dessus ; l'empreinte du contenu source est consultable dans le
   dépôt d'origine à la référence citée).
2. « Modifier » = tout écart entre la source et la destination (renommage,
   adaptation d'API, suppression de colle) — décrit ci-dessus, ligne par
   nature.
3. Les obligations de licence tierce portées par le code repris voyagent
   avec lui : pour ECJ (EPL-2.0), la notice de modifications est embarquée
   dans le jar patché (`META-INF/ECJ-ART-MODIFICATIONS.txt`) et décrite dans
   `docs/distribution.md` §7.
