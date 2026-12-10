# Branche `maven` — le dépôt Maven de la face hôte de Forge

Cette branche n'est **pas du code source** : c'est un dépôt Maven servi en
lecture anonyme par GitHub (`raw.githubusercontent.com`), pour que les IDE
(JoIDE) construisent **sans cloner ni publier Forge localement** au préalable.

- Artefacts servis : `jo.forge:{api,json,client,setup}` — la face hôte du
  moteur (contrat, supervision VM, installateur signé), purs JVM Java 17 —
  et `jo.forge:ecj-art` (le compilateur ECJ 3.40.0 patché ART, EPL-2.0,
  ex-JitPack `com.github.jjoblab.forge`).
- **0.4.16 (10/12/2026)** : correctifs moteur et OUVERTURE EN PROCESSUS —
  (1) le frontal KSP2 retrouve ses ressources `.class` sur ART : le composant
  `ksp` porte deux marqueurs de ressource vides (`CompilerSystemProperties`,
  `PathUtil`) que `PathUtil.getResourcePathForClass` attend, la génération
  Hilt/Room/Moshi ne meurt plus de `Resource not found` ; (2) le fourche de
  compilation distingue un TAS épuisé (il monte à 768 Mo) d'une mémoire
  SYSTÈME manquante (il descend), et le message final dit la vraie maladie ;
  (3) le moteur peut vivre EN PROCESSUS dans l'atelier (le choix CodeAssist) :
  `InProcessEngine` sert le même protocole sur des tubes, `EngineClasspath`
  donne aux enfants de compilation le classpath des jars du moteur, et
  `BuildEngineServer` accepte le répertoire du moteur en argument — un tas
  de moins sur l'appareil. Aucun changement de contrat : api, json, client
  et setup republiés à l'identique ; `ecj-art` inchangé (3.40.0-1).
- **0.4.15 (09/12/2026)** : correctif MOTEUR seul — la SECONDE ombre d'Unsafe
  pour le paquet RELOCALISÉ du frontal KSP (rapport appareil du 09/12 :
  `di:kspDebugKotlin` mourait par `NoSuchMethodException: copyMemory` —
  l'initialiseur avide du conteneur de l'embarquable, relocalisé sous
  `ksp/` par le shading, enveloppait l'API cachée d'ART en `Error` et
  emportait tout le frontal ; l'ombre v0.2.13 couvrait le paquet du
  compilateur, pas celui-là). Aucun changement de contrat : api, json,
  client et setup republiés à l'identique, seul le moteur (release
  GitHub v0.4.15) change ; la coquille versionCode 60 l'installe.
- **0.4.14 (09/12/2026)** : api gagne les options à la Gradle et la trame
  `INSTALL_REQUEST` (protocole 17 : `BuildOptions` + 7 champs — rerunTasks,
  continueOnFailure [le DÉFAUT de Gradle : arrêt à la première tâche
  fautive], dryRun, excludedTasks, testFilter, consoleMode, profile — et la
  trame additive InstallRequest, FrameType 31, émise à l'issue d'installDebug
  quand le protocole 17 est négocié) ; une coquille 0.4.14 négocie le
  protocole 17, les plus anciennes reçoivent les DÉFAUTS de Gradle
  (MessageIO tolérant, chargement par défauts) ; json/client/setup inchangés
  (les options et les tâches d'aide vivent dans le moteur).
  **ecj-art rejoint CE dépôt** (`3.40.0-1`) : le pom de setup le référence
  sous `jo.forge` depuis 0.4.11 mais l'artefact ne vivait que chez JitPack
  (`com.github.jjoblab.forge`) — la résolution cassait les hôtes qui ne
  déclaraient pas la substitution. Désormais la référence et l'artefact
  vivent au même endroit ; l'ancien coordonné JitPack reste valable.
- **0.4.13 (09/12/2026)** : api gagne l'état de tâche `NO_SOURCE` (protocole
  16 : une tâche sans sources le DIT — compileJava/compileTestJava vides, test
  sans test — dégradé `SUCCEEDED` pour les coquilles plus anciennes, comme
  FROM_CACHE en protocole 2) ; json/client/setup inchangés (les correctifs de
  la version vivent dans le moteur : processeurs KSP dexés sur l'appareil,
  dexeur 8.13.19).
- **0.4.11 (09/12/2026)** : le setup patche le jar du compilateur Kotlin
  pour ART avant le dexage (issue #2 — les shims `jo.forge.kotlart.compat`
  du module `:ecj-art` (D-42), liste versionnée par compilateur, garde
  ciblée : les projets Kotlin construisent enfin sur l'appareil) ;
  api/json/client inchangés (javadoc seule).
- **0.4.10 (08/12/2026)** : le setup porte l'empaquetage des plugins
  compilateur serialization et parcelize (chantier 10 — jars dexés du
  composant kotlin-compiler, versions verrouillées sur le compilateur,
  runtime parcelize embarqué brut) ; api/json/client inchangés.
- **0.4.9 (07/12/2026)** : le client du protocole « espace de travail »
  (chantier 8 — Forge fournisseur de l'espace de travail pour `code-lsp`,
  protocole 15 : open/prepare/classpath/android/changed/analyzeKotlin).
  Le pont `:forge-bridge` de `jjoblab/code-lsp` consomme `client:0.4.9`
  depuis CE dépôt — la CI de code-lsp résout la dépendance ici, sans
  mavenLocal.
- Mise à jour : à chaque version, reconstruire et pousser (voir ci-dessous),
  ou passer par JitPack (`jitpack.yml` à la racine de `main`).
- Le moteur lui-même (APK signé + composants d'outils) reste distribué par les
  [releases GitHub](https://github.com/jjoblab/forge/releases) — il ne vit pas
  dans les dépendances Maven.

## Consommer depuis Gradle

```kotlin
repositories {
    maven(url = "https://raw.githubusercontent.com/jjoblab/forge/maven/") {
        content { includeGroup("jo.forge") }
    }
}
dependencies {
    implementation("jo.forge:api:0.4.10")
    implementation("jo.forge:client:0.4.10")
    implementation("jo.forge:setup:0.4.10")   // tire json transitivement
}
```

## Régénérer cette branche

```bash
./gradlew :api:publishToMavenLocal :json:publishToMavenLocal \
          :client:publishToMavenLocal :setup:publishToMavenLocal \
          -Pforge.jvmOnly=true
# puis copier ~/.m2/repository/jo/forge/ dans la branche maven et pousser
```
