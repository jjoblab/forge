# Exemple application-parcelize (chantier 10)

Application Android à un module construite par le moteur Forge, avec le plugin
compilateur **parcelize** DÉCLARÉ dans `plugins { … }` par son ALIAS court
`kotlin-parcelize` (l'identifiant complet `org.jetbrains.kotlin.plugin.parcelize`
mène au même plugin — l'exemple couvre la normalisation des deux) :

- la classe `@Parcelize` reçoit ses `writeToParcel` et `CREATOR` GÉNÉRÉS par le
  plugin compilateur livré avec le moteur (version alignée sur le compilateur) ;
- le runtime `kotlin-parcelize-runtime` est ajouté AUTOMATIQUEMENT au classpath
  de compilation en COMPILE ONLY, comme le fait le plugin Gradle (dit en INFO) ;
- l'activité écrit puis relit un `Parcel` à l'écran — la validation à
  l'exécution du chantier 10 (sur l'appareil).

La référence Gradle du banc de fidélité construit le même projet
(`../gradlew :app:assembleDebug`) avec les versions EXACTES du catalogue — le
Kotlin 2.2.10 du catalogue est celui du compilateur embarqué.
