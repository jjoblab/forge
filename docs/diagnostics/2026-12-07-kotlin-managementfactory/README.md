# Diagnostics appareil du 2026-12-07 — échec de `compileKotlin` sur ART (`java.lang.management`)

Quatre rapports de diagnostic produits sur appareil (Samsung SM-A235M, Android 14 / SDK 34,
arm64-v8a, 3 589 Mo) par la coquille **0.4.9** (versionCode 55) et le moteur **0.4.10**,
entre 17:04:39 et 17:09:52 (heure locale appareil).

> Suivi de la correction : **issue #2**. Correction prévue plus tard ou en parallèle
> des lots **L3 / L4 / L7** de la mission `forge-lsp` (`jjoblab/forge-lsp`) — L3 y publie
> le savoir-faire « bibliothèques compilateur patchées pour ART » (`ecj-art`).

## Résultats

| Projet | Résultat | Détail |
|---|---|---|
| `kotlin-simple` | ÉCHEC | `kalc:compileKotlin` — *Failed resolution of: Ljava/lang/management/ManagementFactory;* |
| `application-kotlin` | ÉCHEC | `app:compileKotlin` — même erreur (2 Kotlin + 2 Java en résolution jointe) |
| `application-android` | **SUCCÈS** | APK signé 101,3 Ko — 13 tâches, Java pur, aucun source Kotlin |
| `application-bibliotheque` | ÉCHEC | `ui:compileKotlin` — même erreur |

Tout le reste du pipeline est sain sur l'appareil : `resolveDependencies` (cache complet,
aucune requête réseau), `processResources` (fournisseur hot-swap injecté), `compileJava`
(ECJ), `jar`, `test`, `dex` (reprise de cache), `packageApk`, `signApk` (v1+v2). Seule la
compilation **Kotlin** échoue, systématiquement, dès le premier fichier Kotlin.

## Symptôme

```
error: le compilateur Kotlin a échoué : Failed resolution of: Ljava/lang/management/ManagementFactory;

java.lang.IllegalStateException : <module> Kotlin compilation failed: 1 error — see the diagnostics
    at jo.forge.engine.pipeline.java.KotlinCompilerTask.execute(KotlinCompilerTask.java:499)
```

Message ART typique d'un `NoClassDefFoundError` : `java.lang.management.ManagementFactory`
n'existe pas sur Android — le package `java.lang.management` est une API JVM de bureau. Le
compilateur Kotlin embarqué (`kotlin-compiler-embeddable` dexé sur l'appareil) référence
cette classe et la résolution échoue au premier appel effectif.

Remarque connexe : les journaux affichent « Compiling Kotlin with kotlinc 0.0 » — la version
du compilateur n'est pas lue correctement (à corriger au passage).

## Pistes de correction (résumé — détail dans l'issue #2)

Même famille d'écart JVM ↔ ART que celui déjà traité pour ECJ (`ecj-art`) :

1. identifier l'appelant exact (trace complète dans `.forge/traces/` côté appareil) ;
2. stub du package `java.lang.management` dans les bibliothèques dexées livrées au
   compilateur Kotlin, ou patch de `kotlin-compiler-embeddable` neutralisant ces usages ;
3. ajouter un projet Kotlin minimal au banc de fidélité appareil (`kotlin-simple`, qui
   échoue déjà, est le cas de test idéal — 1 fichier Kotlin + 1 Java) ;
4. afficher la vraie version de kotlinc au lieu de « 0.0 ».

## Fichiers

- `rapport-1-kotlin-simple.txt` — 17:04:39, échec `kalc:compileKotlin`
- `rapport-2-application-kotlin.txt` — 17:06:39, échec `app:compileKotlin`
- `rapport-3-application-android.txt` — 17:07:30, SUCCÈS (référence Java pur)
- `rapport-4-application-bibliotheque.txt` — 17:09:52, échec `ui:compileKotlin`
