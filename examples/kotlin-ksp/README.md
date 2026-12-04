# Exemple « KSP » — la génération Kotlin s'exécute (v0.4.4)

La pile moderne KOTLIN dont la génération de code exige KSP : Room 2.7 en
Kotlin, la base dans sa propre bibliothèque Android.

- `db` : bibliothèque Android KOTLIN — `@Entity`, `@Dao` (non suspendus :
la plateforme perçue est Android), `@Database` ; `ksp 'androidx.room:room-compiler:2.7.0'`
s'exécute à la tâche `db:kspKotlin`, AVANT `db:compileKotlin` —
`AppDatabase_Impl.kt` et `UserDao_Impl.kt` sont GÉNÉRÉS (en Kotlin, sous
`build/db/generated/sources/ksp/kotlin/`), puis compilés comme des sources
du module ;
- `app` : application Android Kotlin qui consomme la base — le code généré
traverse la frontière du module comme une classe ordinaire, jusqu'au DEX.

## Ce que prouve l'exemple

1. **La tâche `kspKotlin`** : l'ordre du moteur de référence — la génération
   AVANT la compilation, les sources générées dans la MÊME compilation
   jointe (`.kt` générés compilés, `.java` générés parsés puis compilés par
   ECJ) ;
2. **le frontal autonome KSP2** chargé par réflexion dans un chargeur isolé
   — le moteur n'a aucune classe KSP en dépendance de compilation ;
3. **la plateforme perçue** : `android.jar` rejoint le classpath d'analyse —
   Room y admet les DAO non suspendus (sur une plateforme JVM seule, il les
   refuserait : la sémantique KMP réelle de Room 2.7) ;
4. **le chemin de processeurs n'est jamais un classpath** :
   `room-compiler` et sa fermeture Maven se résolvent dans
   `build/db/resolved/classpath-ksp.json`, le module ne les voit pas.

## L'écart assumé de la v0.4.4

La génération KSP s'exécute sur la JVM de développement et dans les tests ;
le composant appareil (frontal dexé, ~61 Mo) est le suivi documenté — la
tâche y échoue d'un message honnête, jamais d'un `NoClassDefFoundError` nu
(même précontrôle que l'apt de la v0.4.3). Hilt suit le même chemin dès que
la réécriture de bytecode de ses classes `@AndroidEntryPoint` sera livrée.
