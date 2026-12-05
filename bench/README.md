# bench — le banc de performances (chantier 0)

Le banc mesure la boucle « je modifie → l'application tourne » sur les projets
d'exemples, avec des scénarios fixes et des rapports comparables d'une
exécution à l'autre. Il pilote le VRAI moteur lancé dans une VM séparée, par
le contrat du module `client` — exactement comme la coquille.

## Une seule commande

```bash
# Tout le catalogue, tous les scénarios applicables (dev) :
./gradlew :bench:run

# Un projet, deux scénarios :
./gradlew :bench:run --args="--projets multi-modules-java --scenarios S2,S3"

# Le mode CI (S2-S5 sur multi-modules-java et kotlin-hilt, comparaison à la
# référence, sortie 1 si régression > 20 % ET > 400 ms absolus — sous ce
# plancher c'est la variance d'un exécutant partagé, pas le build ;
# 2 si un scénario échoue) :
./gradlew :bench:run --args="--ci"
```

Prérequis machine de développement : `JAVA_HOME` (17) et `ANDROID_HOME`
(aapt2 des build-tools, android.jar des platforms — la résolution tolérante
du moteur fait le reste).

**Machine peu dotée (≤ 4 Go)** : le démon Gradle (2 Go de tas) et la VM
moteur (1 Go) se disputent la mémoire — le tueur du noyau peut abattre le
moteur en plein build Compose (mesuré au premier passage du banc). Lancez le
banc SANS Gradle dans le dos :

```bash
./gradlew :bench:installDist
bench/build/install/bench/bin/bench --args="--projets application-compose"
```

## Les scénarios

| Code | Scénario |
|---|---|
| S1 | Build à froid : caches vidés (projet ET cache Maven partagé), moteur fraîchement lancé |
| S2 | Build sans modification (moteur chaud, état déjà bâti) |
| S3 | Corps de méthode modifié — fichier Java d'un module feuille |
| S4 | Corps de méthode modifié — fichier Kotlin |
| S5 | Signature publique AJOUTÉE dans un module consommé (l'ABI change) |
| S6 | Ressource modifiée (`strings.xml`) |
| S7 | Dépendance Maven ajoutée (`com.google.code.gson:gson:2.10.1`) |

Les modifications sont scriptées par projet (`ProjetBanc.java`) : chaque
marqueur doit exister exactement une fois dans l'exemple — le test
`ProjetBancTest` attrape une cible cassée avant la mesure, jamais pendant.

S1 lance un moteur fraîchement démarré sur des caches vidés ; sans S1, le
banc bâtit d'abord un échauffement NON MESURÉ (S2 n'a de sens que sur un état
chaud). Toutes les éditions restent en place d'un scénario au suivant — comme
un développeur qui n'annule pas ses changements. Un scénario qui échoue
arrête son projet : les suivants sont consignés « abandonnés », jamais
mesurés sur un état cassé.

## Ce qui est mesuré

- **durées** : totale et par tâche (événements `TaskStateEvent` + trace) ;
- **compteurs** (trace JSON du moteur, format version 2) : `fichiersRecompiles`
  (`compileJava`/`compileKotlin`), `classesRedexees`,
  `seauxReconstruits`/`seauxRepris` (`dex`) ;
- **octets téléchargés** : somme des `DownloadEvent` terminés ;
- **mémoire** : lecture `/proc` toutes les 200 ms — pic RSS du moteur pendant
  le scénario, et somme des pics propres des enfants vus (aapt2, et demain le
  travailleur compilateur). Sans `/proc` : `-1`, dit dans le rapport.

## Les rapports

`bench/resultats/<date>-<appareil>.md` (lisible) et `.json` (comparable,
même structure à chaque exécution). Deux exécutions le même jour ne
s'écrasent pas (`-2`, `-3`…). Les valeurs de départ et l'historique vivent
dans `docs/performances.md`.

## La référence CI et l'alerte de régression

Le mode `--ci` compare chaque scénario à `bench/resultats/reference-ci.json`
(20 % de tolérance sur la durée). La référence se régénère **sur le matériel
de la CI** avec le job manuel `bench-baseline` du workflow `ci.yml` — une
référence mesurée ailleurs comparerait des machines, pas des builds. Sans
référence, le job compare rien et le dit.

## Sur appareil

Le banc est pur Java (lecture `/proc`, aucune API de bureau, Java 17
désucrable) : dexé avec le moteur, il se lance sous `app_process` avec le
même classpath que la coquille. Le pilotage `JavaVmLauncher` devient
`DeviceVmLauncher` (`client/`) et l'appareil se nomme (`--appareil
pixel-7`). La procédure appareil complète est décrite dans
`docs/limites-et-suite.md` ; la première exécution appareil validera les
mesures mémoire (les `VmRSS`/`VmHWM` d'ART se lisent comme ceux de Linux).
