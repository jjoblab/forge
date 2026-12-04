# Exemple « Hilt » — la réécriture post-compilation (v0.4.5, D-29)

L'injection de dépendances Hilt 2.56 en KOTLIN : le processeur tourne à la
tâche `<module>:kspKotlin` et GÉNÈRE les bases `Hilt_`, puis la tâche
`<module>:rewriteHilt` PERMUTE les superclasses — le rôle du plugin Gradle
de Hilt, tenu par le moteur.

- `di` : bibliothèque Android KOTLIN — le `@Module` (`@InstallIn
  SingletonComponent`, un `@Provides Greeter`), ET une activité
  `@AndroidEntryPoint` de bibliothèque (`LibraryActivity`) : sa base
  `Hilt_LibraryActivity` est générée par `di:kspKotlin`, sa superclasse
  permutée par `di:rewriteHilt` dans la COPIE
  (`build/di/classes-hilt/`) — jamais dans la sortie de compilation ;
- `app` : application Android Kotlin — `@HiltAndroidApp App` (permutée vers
  `Hilt_App` par `app:rewriteHilt`) et `@AndroidEntryPoint MainActivity`
  (permutée vers `Hilt_MainActivity`) avec `@Inject lateinit var greeter` :
  le composant généré agrège le module de `:di`, l'activité reçoit le
  `Greeter` au `onCreate`, jusqu'à l'APK signé.

## Ce que prouve l'exemple

1. **La réécriture post-compilation (D-29)** : le swap de `super_class` ET
   des appels de constructeur super (`invokespecial Base.<init>` devient
   `invokespecial Hilt_Base.<init>` — le vérificateur de la JVMS refuse le
   seul échange d'attribut) ;
2. **la promesse tenue** : l'option
   `disableAndroidSuperclassValidation` est passée au processeur PAR le
   moteur quand sa sonde voit hilt sur le chemin `ksp` — la poser sans
   réécrire échangerait un échec de build contre une application qui
   n'injecte jamais rien (l'écriture de D-28) ;
3. **la copie, jamais en place** : la sortie de compilation reste l'oracle
   d'empreinte des tâches de compilation — le dexeur, le jar et les
   consommateurs aval collectent `classes-hilt` quand la transformation est
   active ;
4. **la frontière du module** : l'activité de bibliothèque est réécrite dans
   la copie de `:di`, et le DEX de l'application l'embarque permutée.

## L'exécuter

```
forge assemble
```

L'APK signé sort sous `build/app/outputs/app-debug.apk` ; à l'installation,
l'activité affiche le texte du `Greeter` injecté — la preuve à l'exécution.
