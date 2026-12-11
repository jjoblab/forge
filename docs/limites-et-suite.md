# Mission « parler Gradle » (2026-12-09, branche feat/vocabulaire-gradle) — D-44

La comparaison qui servait d'autorité (REF-174) mesurait un AUTRE IDE mobile,
pas Gradle : les « non-écarts » (saveurs, AAR, installDebug) sont RÉANALYSÉS
contre l'autorité réelle — Gradle/AGP — dans docs/vocabulaire-gradle.md (chaque
nom vérifié sur sortie réelle, AGP 8.5.2 / KSP 2.2.10-2.0.2 / Hilt 2.56.2 ;
tout non-vérifié est marqué tel quel).

14. **Le renommage D-44 est livré** (noms AGP pour les modules Android,
    plugins JVM inchangés, alias rétrocompatibles, console plain de Gradle,
    paire hiltAggregateDeps/hiltJavaCompileDebug réduite à hiltJavaCompileDebug
    — une transformation UNE étape, l'agrégation d'AGP n'a pas d'équivalent à
    offrir ; le « non-écart » AAR tombe : le VRAI nom AGP est bundleDebugAar,
    non vérifié sur build réel, l'analyse chiffrée suit) : la première
    construction d'un projet existant re-exécute ses tâches (invalidation
    unique des empreintes, annoncée). Le mur KSP java.awt tombe (frontal
    patché avant dexage, shims jo.forge.ksppart.compat auto-suffisants,
    garde PatchKspTest).
15. **installDebug** : la tâche EXISTE côté AGP (vérifié) — le refus honnête
    d'alors reposait sur la mauvaise référence. L'implémentation exige une
    trame additive (le moteur délègue l'installation à la coquille qui seule
    a le contexte de l'activité) : NON FAIT cette mission — reste ouvert.
16. **Saveurs (flavors) — analyse chiffrée** (sans implémentation, comme
    demandé) : le schème AGP <tâche><Flavor><BuildType> exige (a) un champ
    `flavorDimensions`/`productFlavors` dans le modèle (+1 import Gradle,
    +1 facette), (b) la QUALIFICATION de chaque tâche Android par la variante
    composée (le point unique des ForgeModule.taskName() la porte déjà),
    (c) le protocole inchangé (les noms voyagent comme chaînes), (d) les
    empreintes ré-indexées. Estimation : ~1 journée de code + bancs ; le
    risque réel est le DOUBLING des chaînes de tâches dans le répertoire et
    l'éditeur (le répertoire de la coquille doit regrouper par variante).
17. **AAR terminal — analyse chiffrée** : la tâche AGP bundleDebugAar (nom
    non vérifié sur build réel — documentation AGP) exige (a) une liaison
    aapt2 du manifeste de bibliothèque, (b) le packaging AAR (zip : classes,
    ressources, R.txt, manifeste), (c) le renommage du jar actuel des
    android-library en `classes.jar` interne. Estimation : ~2 jours + banc
    de fidélité (l'AAR produit doit s'ouvrir par AGP).
18. **La suite de la mission est LIVRÉE** (protocole 17, même branche) :
    les OPTIONS à la Gradle (--rerun-tasks, --continue — le DÉFAUT de Gradle
    s'applique sans lui : arrêt à la première tâche fautive —, --dry-run/-m,
    -x <tâche> et ses dépendantes transitives, --tests <filtre> à jokers,
    --console=plain|rich, --profile) rejoignent BuildOptions (additions en
    fin de charge, lecture tolérante : les coquilles anciennes reçoivent les
    défauts) ; la saisie de la coquille parle gradlew (parseLigne) ;
    testClasses (racine et module) et les TÂCHES D'AIDE (help, tasks,
    projects, properties, dependencies — exécutées SEULES, comme Gradle) ;
    installDebug S'INJECTE : packageDebug construit et signe, la trame
    INSTALL_REQUEST (protocole 17 négocié) délègue l'installation à la
    coquille ; rootProject.name est LU (INFO + rapport d'import) ; le
    relogement se dit une fois par processus et par saut, l'info « système
    de fichiers JAR de l'appareil » une fois par processus (§2.4.5) ; le
    dossier build/ de Gradle : build/resources/main (processResources — la
    tâche jar y copie puis y puise) et build/reports/tests/test/index.html.
    RESTENT ouverts : dependencyInsight (exige un argument de requête que
    le protocole ne porte pas), l'i18n du modèle (~90 messages
    GradleModelBuilder/ModelCodec), build/tmp, resources/test (le classpath
    de test lit les sources), le suffixe de version du jar — et la
    VALIDATION APPAREIL de l'ensemble (le geste habituel avant publication).

# Limites et suite

## Deuxième session (2026-12-09, même branche) : le mur KSP LEVÉ, dexeur aligné

7. **Processeurs KSP DEXÉS pour l'appareil** (`ChargeurProcesseurs`) : le mur
   documenté depuis v0.2.14 (« les octets .class d'un jar ne se définissent
   pas ») fermait la génération des projets kotlin-hilt/room/moshi SUR
   L'APPAREIL. Les jars des processeurs (Maven-résolus, versions libres —
   contrairement au moteur de référence qui les BUNDLE à versions épinglées,
   constat consigné dans docs/REFERENCES.md) sont fusionnés en un jar
   dédoublonné (premier gagne, module-info et multi-release écartés), DEXÉS
   par le d8 du moteur (in-process, minApi 26), assemblés en jar LECTURE
   SEULE (règle W^X d'Android 14), mis en cache PAR SOMME, et servis par
   DexClassLoader (réflexion — la classe n'existe que sur ART) dont le parent
   est le moteur (API KSP et stdlib dexées). La JVM de développement garde
   son chargeur d'URLs. Bancs : fusion premier-gagne, dex réel (le classes.dex
   porte la classe), cache par somme, W^X, chargeur JVM inchangé.
8. **Dexeur 8.5.35 → 8.13.19** : la table officielle AGP/D8/R8 demande
   8.10.21 minimum pour Kotlin 2.2 (le 8.5.35 ne RÉÉCRIVAIT pas les métadonnées
   2.2.0 du compilateur 2.2.10 — le bruit du constat 5) et 8.13.19 pour 2.3.
   Version d'appui : le moteur de référence exécute le 8.13.19 SUR l'appareil
   (REF-170). Le packaging du composant dexeur ramasse le jar du classpath —
   la coordonnée suffit. **Validation appareil requise avant publication.**
9. **Parallélisme borné aux processeurs** : au plus six vagues, au moins deux,
   jamais plus que les cœurs — sur une machine à deux cœurs, six fils ne
   faisaient que se disputer le temps.
10. **Décisions documentées** (comparaison du 2026-12-09 avec le moteur de
    référence, ksp/parcelize/serialization/moshi/hilt/room — voir
    docs/REFERENCES.md) : saveurs (flavors) et packaging AAR terminal n'existent
    PAS non plus chez la référence (ses bibliothèques Android s'arrêtent aux
    classes — aucun écart) ; `installDebug` reste un refus honnête côté
    coquille (l'installation exige le contexte de l'activité, la référence ne
    l'expose pas non plus comme tâche) ; les processeurs d'annotations JAVA
    (Apt ECJ) et la liberté de version des processeurs restent des AVANTAGES
    du moteur. Le banc de
    performance d'analyzeKotlin (<1 s) et ExamplesBuildTest ne passent pas
    dans la sandbox de développement (2 vCPU / 4 Go, fork de test à 2 Go) :
    leur barre reste la CI.
11. **CORRECTION (troisième session)** : la comparaison ci-dessus comptait à
    tort les OPTIONS KSP par projet parmi les restes — elles SONT livrées
    (constat F7 : `ksp { arg("clef", "valeur") }` statiques lus à l'import
    par `readKspOptions`, portés par `ForgeModule.kspOptions`, passés à
    `KspTask` par `optionsKsp(module)` ; bancs `KspIncrementalTest` et
    `BuildFeaturesReadingTest` — la référence, elle, n'a AUCUN canal
    d'options). La comparaison de la session 2 est corrigée sur ce point.
12. **NO-SOURCE LIVRÉ (troisième session, protocole 16)** : le dernier écart
    de vocabulaire Gradle — une tâche sans sources (compileJava d'un module
    Kotlin pur) dit `NO_SOURCE` au lieu de réussir silencieusement :
    énumération `api/` (code filaire 7), `markNoSource()` du contexte de
    tâche, état final de l'exécuteur, badge console « SANS SOURCE »,
    décompte final non actionnable (comme les sautées), ligne de trace seule
    (l'en-tête a été émis au démarrage), DÉGRADATION protocole : une coquille
    qui n'a pas négocié 16 reçoit SUCCEEDED (comme FROM_CACHE en protocole
    2 — l'ancien décodage refuserait le code 7). Bancs : code filaire,
    décompte, badges, marquage compileJava (l'ABI reste écrite — chantier 3),
    golden realigné (diff relu : une ligne).
13. **Relecture console de cohérence (troisième session)** : le geste Gradle
    complet — compileTestJava SANS sources de test et test SANS test
    marquent NO_SOURCE à leur tour (le décompte final « 6 actionnables :
    6 exécutées, 4 sans source » remplace l'ancien « 10 exécutées » qui
    comptait pour du travail des tâches qui n'en avaient pas). Relecture
    d'ensemble des sorties : en-têtes de tâche signés une fois, badges
    unifiés (« — À JOUR », « — SANS SOURCE », …), verdict en majuscules
    avec décompte pondéré, « Raison : » par tâche (choix documenté — plus
    bavard que Gradle, assumé), stderr réservé aux écroulements. La CI est
    SÉPARÉE (même session) : le job « build » compile et assemble SANS
    tests (signal rapide), le job « tests » porte la suite longue, la
    publication attend les TESTS.

## Troisième session (2026-12-10, rapport de 09:56 — coquille 0.4.17, moteur 0.4.18) : le dexage des processeurs BORNÉ, jar par jar

14. **Le constat des 335 minutes** : `di:kspDebugKotlin` de l'exemple
    kotlin-hilt a vécu **335 min 28 s** sans verdict (la pulsation D-17
    comptait, la tâche ne rendait rien) après DEUX morts silencieuses du
    travailleur chaud (« le travailleur est mort sans mot dire » — un
    SIGKILL du tueur mémoire du système, pas un OOM Java : le travailleur
    qui le DECLINE aurait parlé). La maladie : le repli historique dexe la
    fermeture Hilt ENTIÈRE (25 jars Maven, 16 Mo — hilt-compiler, dagger,
    guava, javapoet, les stdlib) en UN SEUL passage d8 in-process sur la
    fusion monolithique. Un tel passage est LIÉ AU RAMASSE-MIETTES dans un
    tas applicatif étroit : mesuré en JVM au tas du travailleur (768 Mo),
    il occupe ~586 Mo et prend 91 s sur un bureau — sur l'ART d'un appareil
    de 3,5 Go qui porte déjà le moteur (1024 Mo) et la coquille, il broie
    des HEURES. Le travailleur qui le tentait le premier était tué par le
    système (le même passage, un tas de moins), puis le moteur broyait.
    **Validation appareil requise avant publication.**
15. **Le remède — le DEXAGE BORNÉ, jar par jar** (le geste du moteur de
    référence pour son dexeur ART : un passage monolithique sur une grosse
    fermeture y est lié au ramasse-miettes ; sa construction préfère un
    dexage BORNÉ par bibliothèque) : chaque jar de processeurs est ASSAINI
    SEUL (module-info, multi-release, classfiles vides, doublons du même
    jar — les règles de la fusion, appliquées à un jar seul), puis DEXÉ
    SEUL — le pic de mémoire devient celui du PLUS GROS jar, jamais celui
    de la fermeture entière ; d8 court en outre sur DEUX fils sur ART (le
    tas du moteur est étroit, les fils internes de d8 multiplient sa
    pointe). Le `DexClassLoader` reçoit tous les jars dexés joints par le
    séparateur de chemins : le PREMIER gagne à la résolution, la
    sémantique de la fusion. Le CACHE PAR SOMME devient PAR JAR : une
    fermeture qui s'agrandit ne re-dexe que les jars nouveaux. Deux gardes
    honnêtes : (1) le jar de MARQUEURS sans aucune classe après
    assainissement (le `listenablefuture-9999.0-empty-to-avoid-conflict-
    with-guava` du rapport coquille du 2026-12-10, et les deux
    `kotlin-stdlib-jdk7/jdk8` qui ne portent qu'un
    `META-INF/versions/9/module-info.class`) ne se dexe PAS et ne fait
    SURTOUT pas tomber la fermeture dans le repli monolithique ; (2) un
    jar que d8 refuse SEUL ramène TOUTE la fermeture au passage fusionné
    historique (dit en console), et un refus de d8 par le gestionnaire de
    diagnostics est traduit en échec franc d'IOException — le repli
    l'attrape, d8 reste l'autorité. Mesuré en JVM (tas 768 Mo) : la
    fermeture réelle de hilt-compiler 2.56.2 passe de 91 s (monolithique)
    à 49 s (bornée), 22 jars dexés, 3 marqueurs écartés. Bancs : chaque
    jar dans SON jar dexé (vrai dex, W^X), cache par jar, fermeture
    élargie qui réutilise les jars déjà dexés, marqueur écarté SANS
    repli, repli dit et échec franc quand une classe morte refuse le
    passage.
16. **Le même rapport côté HÔTE (l'atelier qui embarque le moteur, journal
    du 2026-12-10)** : « moteur mort sans verdict après 3 tentatives (sans
    code de sortie) » huit secondes après le lancement d'un build — le
    moteur VIVAIT (code null : le processus n'était pas mort), le verdict
    attendait derrière la fenêtre de grâce de 2 s que l'hôte posait APRÈS
    L'ACCUSSÉ DE DÉMARRAGE (un build réel dure des minutes : modèle,
    résolution, compilation, KSP). Les trois tentatives renvoyaient la
    même requête à un moteur qui construisait déjà (le serveur ignore un
    identifiant déjà en cours — l'accusé repart, le verdict continue
    orphelin), et l'empilement d'engins finissait en crash « code=2 »
    (l'`InvocationTargetException` du journal : la pile d'un serveur tué
    par un second build concurrent sur les mêmes fichiers d'état).
    Le remède vit chez l'hôte : attendre le verdict TANT QUE LE CANAL
    VIT (le différé est clos par le verdict OU par la MORT RÉELLE — EOF,
    tueur du système), la grâce de 2 s ne jouant qu'après une mort
    avérée pour un verdict déjà en vol. Côté moteur, le contrat est FIXÉ
    par banc (`SortiesMoteurReelTest`, client) : le vrai moteur en
    processus séparé, deux builds (le travail puis l'incrémental), chaque
    invariant d'une hôte audité — identifiant du build sur chaque
    événement, cycle de vie des tâches (démarrée : STARTED puis UN
    terminal ; UP-TO-DATE/SKIPPED : jamais démarrée), progression
    monotone close au total, lignes « > Task » composées PAR le moteur
    (D-21), verdict TOUJOURS dernier, modèle d'espace de travail lisible
    (protocole 15), canal intact après le verdict, arrêt propre code 0.
    **Validation appareil requise avant publication.**

## Quatrième session (2026-12-10, rapport de 18:43 — coquille 0.4.17, moteur 0.4.19) : le patch ART des processeurs À L'EXÉCUTION, et le harnais « vrai mobile ART »

17. **Le dexage borné a tenu, le mur suivant est un mur de CONTRAT
    d'API** : le build de 335 minutes est mort — 5 min 21 s, un verdict
    FRANC, un arrêt propre (code 0). `di:kspDebugKotlin` échoue
    maintenant de « No virtual method trySetAccessible()Z in class
    java.lang.reflect.Constructor ». L'appel vient de la FERMETURE DU
    PROCESSEUR (le `dagger-spi` 2.56.2 porte trois lambdas de Room
    ombrées, `typeVarName*`, qui lisent des noms de variables de types
    par réflexion). La méthode vit sur la JVM depuis Java 9 ; la
    plate-forme Android ne l'a JAMAIS portée (la référence publique ne
    la compte pas, l'android.jar du SDK non plus). La JVM du bac à
    sable est trop clémente pour voir le mur — et la leçon d'écriture :
    `javap -cp android.jar` résout `java.*` depuis SON PROPRE JDK avant
    le classpath, il MONTRAIT la méthode ; un vidage ASM des octets du
    stub dit la vérité (deux `setAccessible`, un `isAccessible`, rien
    d'autre).
18. **Le remède — le PATCH des jars de processeurs, À L'EXÉCUTION** : le
    frontal KSP vit dans un COMPOSANT patché à l'assemblage (décision
    D-42), mais les processeurs sont des coordonnées Maven libres,
    résolues SUR l'appareil au premier build — leur mur se lève là où
    leur jar arrive. `PatchProcesseursArt` (ASM 9.7, dexé AVEC le cœur
    du moteur dans engine-core — le jar ASM rejoint le composant) :
    pré-tri par octets (le nom vit au pool de constantes), réécriture
    CIBLÉE des seules classes qui INVOQUENT la méthode (le `Invokable`
    de guava DÉCLARE la sienne — il repart octet pour octet), la
    redirection `X.trySetAccessible()` → `AccessibleArt.trySet(X)` (le
    récepteur devient premier argument, pile identique, `setAccessible`
    est l'API publique niveau 1), et la GARDE de re-scan : toute
    invocation résiduelle fait échouer le dexage, jamais un build muet.
    Le patch vit dans `jarSeulDexé`, AVANT le passage d8 — chaque
    redirection se DIT en console.
19. **Le harnais « vrai mobile ART »** (la demande du terrain : que le
    bac à sable agisse comme l'appareil) — `ContratArt` (banc, client
    des tests du moteur) : l'AUDIT des références d'un jar contre la
    surface de liaison d'un android.jar RÉEL, lu en octets par ASM (pas
    javap : il préfère son JDK), avec la marche du chargeur — la
    plate-forme d'abord (le parent), la FERMETURE elle-même ensuite
    (javax.inject vit dans les jars, pas dans Android). Mesuré sur la
    fermeture réelle de hilt-compiler 2.56.2 (25 jars) : **3
    trySetAccessible** (Constructor, Field, Method — la table de
    propriétaires du patcheur les couvre toutes), 6 autres méthodes
    absentes sur des chemins morts de guava (MethodHandle.invokeExact,
    getAnnotatedReturnType/ParameterTypes), 1145 classes absentes — le
    chemin javac de dagger-compiler (javax.lang.model, javax.tools)
    que KSP n'exécute jamais. Le banc `ContratArtTest` prouve la
    boucle : l'audit DIT l'absence du terrain sur la fermeture réelle
    (propriété `-Dforge.contrat.art.fermeture=<répertoire de jars>`),
    le patch la LÈVE, l'audit se TAIT, et la classe patchée
    s'EXÉCUTE. **Validation appareil requise avant publication.**

## Cinquième session (2026-12-11, la demande du terrain : « lance les chantiers restants du fichier limite ») : le lot i18n du modèle

20. **Le chantier 0 de la feuille de route, LIVRÉ** — la suite de D-26
    (voir « Prochaines étapes », point 0, ci-dessus, marqué FAIT en
    `v0.4.21`). L'inventaire d'ouverture : 86 sites d'émission dans
    `GradleModelBuilder`, 27 lancements d'exception dans `ModelCodec`,
    3 messages au chargeur — tous en français codé en dur, la langue du
    build ne les atteignait pas (« ils ne passent pas par la console de
    tâches »). Le lot dédié dans `Texts` : ~90 méthodes fr/en (les
    messages gardent leur voix française à l'octet près — les or
    existants ne bougent pas). Le câblage traverse le lecteur statique
    entier, y compris la carte historique des plugins générateurs de
    code (ses chaînes françaises devenaient des méthodes localisées).
    Le banc `ImportLangueTest` : un projet bavard (plugin méconnu, dépôt
    ivy, BOM, kapt, alias sans catalogue, processeur mal formé, feature
    aidl, condition jamais évaluée, variante ignorée) importé dans les
    DEUX langues — chaque famille se dit dans la langue demandée, aucune
    trace accentuée ne reste dans le rapport anglais, les exceptions de
    validation traduisent le VERBE et citent le champ fautif tel quel.
    Les autres chantiers restants de la feuille de route restent ce
    qu'ils sont : les validations appareil (le terrain), l'incrémental
    fin Kotlin, les notices de licences, A-8/A-9/A-10 du registre —
    aucun n'était lancable du bac à sable sans risque ce jour-ci, la
    priorité est allée au seul chantier entièrement local et testable.

## Sixième session (2026-12-11, rapport de 22:06 — coquille 0.4.17, moteur 0.4.21) : le dexage des bibliothèques en LOTS (D-20), le mur de dexBuilder tombé

21. **Le diagnostic du rapport de 22:06, complet** — la chaîne tient de
    bout en bout sur l'appareil (KSP, kotlinc 2.2.10 joint, ECJ, hilt
    UP-TO-DATE), l'i18n de la 0.4.21 s'y voit (« KSP processor read »,
    « project name ») — mais `app:dexBuilderDebug` avance à ~73 s par
    BIBLIOTHÈQUE (37 bibliothèques : ~45 minutes), et jspecify (quelques
    octets d'annotations) coûte comme kotlin-stdlib : le coût est FIXE
    par invocation d8. Le coupable : la voie finale (minSdk 28 par
    défaut) dexe chaque jar dans UNE invocation séparée qui recharge la
    bibliothèque de RÉFÉRENCE — tout `android.jar` de la plate-forme 34
    — et sur le moteur dexé, interprété, de l'appareil, cette analyse
    répétée 37 fois domine tout.
22. **D-20 livrée (v0.4.22) : les bibliothèques Maven se groupent en
    LOTS** — tri stable par (nom, taille), remplissage glouton borné
    par les OCTETS CUMULÉS d'entrées (plafond 8 Mo, au plus 64
    membres : l'esprit de D-16 garde la frontière de mémoire — le pic
    d'une invocation reste borné par le plafond du lot, jamais par la
    fermeture entière) — et UNE invocation d8 par lot : la référence
    est analysée une fois par lot au lieu d'une fois par jar. La clé du
    seau devient l'empreinte des empreintes de contenu des membres
    (triées) : un membre change, SON lot seul se re-dexe ; l'ordre des
    membres ne compte pas. Le cache distant (chantier 6, D-36) reste au
    protocole PAR JAR : tous les membres servis → le seau de lot se
    SYNTHÉTISE par copie renumérotée des seaux rapportés, sans d8 (les
    seaux rapportés atterrissent à leur clé de contenu habituelle et
    re-servent). Les programmes (module, frères) gardent leurs seaux
    par jar : l'ordre APK les garde distincts, ils sont peu nombreux,
    et leurs anciens seaux reprennent. Attente sur le projet du
    rapport : 37 invocations → ~6 lots, ~45 min → ~8 min au premier
    build, puis reprise ; l'assemblage par copie (D-19) ne bouge pas.
    Bancs : trois nouveaux à `LibraryDexTaskTest` (bornes et
    déterminisme des lots, insertion à la place de tri ; voie finale —
    une invocation, toutes les classes des membres définies, reprise
    immédiate, re-dex au seul changement d'un membre ; voie
    intermédiaire — un .dex par classe de l'union, vérifiés tous) et
    les cinq anciens repassent tels quels.

    **L'incident de la première 0.4.22, attrapé par le banc CI et
    corrigé** : l'échauffement de kotlin-hilt tombait
    (`app:dexBuilderDebug` : `NoSuchFileException`) dès que les seaux
    PAR JAR des membres existaient déjà — le cas d'un cache de seaux
    restauré d'une version précédente (la CI restaure le cache du
    foyer du banc ; le distant y est actif par défaut, et les seaux
    membres existants court-circuitent sa consultation) : la synthèse
    copiait dans le répertoire du lot… qui n'était pas encore créé.
    Reproduit au bac à sable à l'identique (cache 0.4.21 pur + séquence
    `--ci` complète + moteur 0.4.22 — la trace nommait la pile), la
    synthèse POSSÈDE désormais son répertoire (créée avant d'y copier)
    et toute anomalie vaut calcul local ; le banc
    `synthèseDuLotParCopieQuandLesSeauxMembresExistent` couvre le
    chemin (seaux membres existants → lot par copie sans d8 ; un
    membre manquant au distant muet → lot dexé localement). Au passage,
    la mesure croisée sur la MÊME machine : S4 de kotlin-hilt sous
    0.4.21 = 13 506-13 815 ms, sous 0.4.22 = 12 651-12 937 ms — les
    lots sont PLUS RAPIDES, l'alerte « +25 % » du bac à sable est le
    bruit de la machine face à une référence du 2026-12-05.

## Septième session (2026-12-11, rapport de 22:50 — coquille 0.4.17, moteur 0.4.21) : le répertoire temporaire garanti au démarrage

23. **Le diagnostic du rapport de 22:50** (projet kotlin-ksp) :
    `db:kspDebugKotlin` meurt — room-compiler 2.7.0 embarque
    sqlite-jdbc, qui EXTRAIT SA BIBLIOTHÈQUE NATIVE dans le répertoire
    temporaire et le VALIDE avant : `The temp dir [/tmp] needs to be a
    directory, must be readable, writable and allow executables…
    'org.sqlite.tmpdir'`. Sur Android, un processus applicatif n'a PAS
    de `/tmp` — et c'est sqlite-jdbc qui lit le répertoire
    (`org.sqlite.tmpdir` à défaut `java.io.tmpdir`), pas nous : aucun
    correctif local possible. Le précédent v0.4.9 (même `/tmp` absent,
    `packageApk` mort, corrigé DANS SwapLibrary) annonçait le remède
    systémique : le garantir au démarrage du PROCESSUS moteur.
24. **Livré (v0.4.23)** : `bootstrap/Temporaire.garantir()` appelé par
    `EngineMain.main` avant tout serveur — le défaut de
    `java.io.tmpdir` est validé (répertoire, lisible, inscriptible,
    EXÉCUTABLE — l'exigence du message de sqlite-jdbc) ; inutilisable →
    un répertoire dédié est créé sous le FOYER
    (`FORGE_ENGINE_DIR` = `<foyer>/engines/<version>` → `<foyer>/tmp`,
    l'espace applicatif garanti exécutable) et les DEUX propriétés y
    pointent (`java.io.tmpdir` pour tous les outils,
    `org.sqlite.tmpdir` pour sqlite-jdbc, cité nommément par son
    erreur). Sur JVM (bac à sable, CI), `/tmp` existe : no-op franc,
    aucune écriture. Sans foyer connu : le manque est DIT au stderr,
    rien n'est inventé. Bancs : `TemporaireTest` — le remplaçant créé
    sous le foyer avec les quatre droits ; la propriété
    `forge.engineDir` en repli de l'env ; sans foyer : null ;
    `garantir` détourne les deux propriétés vers le remplaçant quand
    le défaut est inutilisable, ne touche RIEN quand il est utilisable.

    **Au passage, le flacon de la course CI 232 (même commit que la
    course 233 verte)** : `SortiesMoteurReelTest` (« la progression ne
    recule jamais ») est tombé — un événement done=1 rendu APRÈS un
    done ≥ 2. La cause est une COURSE dans l'émission de progression
    de `TaskExecutor` : le compte (terminé + bloqué, deux atomiques
    monotones lus en deux temps) et l'envoi au canal partaient de fils
    concurrents SANS ordre — le compte ne fait que croître, mais un
    événement calculé tôt pouvait atteindre le fil APRÈS un plus
    récent. Corrigé sur main (pas encore publié au tag 0.4.23 — la
    prochaine version l'embarque) : `emitProgress` lit le compte et
    l'émet sous UN MÊME verrou — l'ordre du verrou devient l'ordre
    des valeurs ; les quatre sites d'émission passent par lui.

## Correctifs du rapport appareil v0.4.12 (2026-12-09) — branche fix/bugs-rapport-appareil-0.4.12

1. **Résolution parallèle par vagues** (rapport : 135 paquets / 8-10 Mo en plus
   de dix minutes) : descripteurs d'une vague chargés en parallèle (six fils),
   artefacts retenus téléchargés en parallèle, ordre des classpaths et premier
   échec inchangés (déterminisme de la marche séquentielle conservé) ;
   épuisement du flux d'erreur des sondes de somme absentes → les connexions
   deviennent réutilisables (plus une poignée de main TLS par 404).
2. **KSP sur ART (kotlin-hilt)** : l'échec de chargement mourait
   ClassCastException brut (ART jette au lieu du NoClassDefFoundError
   documenté) — le catch élargi fait parler le mur honnête des processeurs
   bénis ; le bloc d'échec de la console dit la cause même sans diagnostic
   (première ligne ERROR du journal).
3. **Stdlib Kotlin implicite (application-parcelize)** : injectée quand le
   moteur ne la sert pas (appareil dexé — jarOfClazz null), jamais en doublon
   d'une stdlib déclarée ; la fermeture runtime des frères l'apporte aux
   consommateurs Java.
4. **Version kotlinc « 0.0 »** : manifeste absent du jar dexé — repli à la
   constante compilée kotlin.KotlinVersion.CURRENT.
5. **Bruit d8 (métadonnées Kotlin 2.2.0)** : DexerDiagnostics résume (une ligne
   honnête, occurrences DEBUG sans pile, infos capturées au journal au lieu de
   l'erreur standard du moteur). L'alignement du composant dexeur reste un
   écart consigné.
6. **Console (parité Gradle)** : en-tête de tâche au DÉMARRAGE (les
   téléchargements vivent sous leur tâche), issues à badge signées, tests non
   exécutés sur ART dits pour le mur du dexage du classpath de test.

S'y ajoutent : l'agrégat `classes` (racine et module:classes — compilation sans
packaging, la cible de vérification rapide), et la coquille arrête le moteur
AVANT de fermer son exécuteur (écroulement RejectedExecutionException du fil
main sur un BuildFinished post-onDestroy), avec submitSafely en filet.


Suivi des manques, hypothèses et travaux restants. Règle du projet : aucun TODO silencieux —
tout écart est consigné ici.

## État des phases

| Phase | État | Livrable |
|---|---|---|
| 0 — Exploration | **Fait** | Dépôt de référence cloné hors du dépôt de travail, SHA épinglé, licence vérifiée et consignée, hooks anti-référence en place. |
| 1 — Analyse | **Fait** | [`analyse-moteur-build.md`](analyse-moteur-build.md) (13 sections, cartographie avec REF-xxx). |
| 2 — Revue critique | **Fait** | [`revue-moteur-build.md`](revue-moteur-build.md) (4 axes, 46 constats numérotés, compatibilité Android, comparaison Gradle). |
| 3 — Conception | **Fait** (2026-11-20) | [`conception.md`](conception.md) (12 décisions D-01..D-12 justifiées, registre des améliorations priorisées, ordre d'implémentation) et [`distribution.md`](distribution.md) (Play exclu, GitHub Releases + F-Droid, clés, licences, guidance appareil). |
| 4 — Implémentation | **Fait** (étapes 1-13, 2026-11-20) | Détail ci-dessous ; moteur Java ET Android jusqu'à l'APK signé, chaîne de publication complète. |
| Post-4 — Assistant, jonction, exemples | **Fait** (2026-11-20) | Étape 14 du tableau ci-dessous : assistant d'installation câblé, jonction des outils, exemples embarqués, publications `v0.2.0` puis `v0.2.1` (clé d'essai stable). |
| Post-4 — Diagnostic sur appareil | **Fait** (2026-11-20) | Étape 15 du tableau ci-dessous : stderr du moteur capturé, journaux copiables, moteurs successifs arrêtés, publication `v0.2.2`. |
| Post-4 — Correctif d'ouverture | **Fait** (2026-11-21) | La `v0.2.2` plantait à l'ouverture (boutons de journaux non branchés à leurs vues) ; correctif + journal d'écroulements de la coquille dans le rapport + garde de câblage des vues dans les tests + appels limités à l'API 28 (`List.of`/`String.lines`/`Files.readString` écartés), publication `v0.2.3`. |
| Post-4 — Correctif ECJ sur ART | **Fait** (2026-11-21) | Constat `v0.2.3` (rapport de diagnostic copié depuis l'appareil) : `core:compileJava` échoue par `Can't find bundle for base name …batch.messages, locale fr_HT` — d8 ne convertit que les classes, les ressources d'ECJ (bundles de messages, tables `.rsc` du parseur et du scanner, ~1,04 Mo) étaient perdues au dexage, et sur JVM les tests ne le voyaient pas (jar complet au classpath). Correctif : les jars dexés conservent toute entrée non-classe des jars sources (manifeste et signatures du jar d'origine écartés — ils ne signent plus rien une fois fusionnés ; `about.html` d'ECJ conservé, notice EPL-2.0 exigée à la redistribution §7), car le classloader d'ART sert les entrées zip d'un jar du classpath (`DexPathList`/`ClassPathURLStreamHandler`, API 28+). Doublons identiques dédupliqués, conflits de contenu refusés, ordre et horodatages fixes (déterminisme des composants). Publication `v0.2.4`. |
| Post-4 — Code de sortie honnête | **Fait** (2026-11-21) | Constat `v0.2.3` : le rapport disait « code de sortie : inconnu (processus encore vivant ou code non encore publié) » d'un moteur pourtant à l'arrêt. Deux causes : (1) `codeSortie()` ne publiait que ce que la sentinelle rapportait — une sentinelle muette (interrompue) laissait le code à `null` pour toujours ; il se guérit désormais seul (processus fini sans publication = `waitFor` immédiat, testé avec connexion sans aucun fil) ; (2) le sondage de mort (2,5 s) tournait sur la file mono-fil de la coquille et retardait l'arrêt du moteur mis en file derrière lui — le moteur restait vivant pendant qu'on l'attendait. La mort est publiée sur son propre fil, et un canal fermé sans code s'affiche désormais comme tel (« canal du moteur fermé, processus encore vivant ») au lieu de prétendre à un arrêt. Publication `v0.2.5`. |
| Post-4 — API `java.compiler` sur ART | **Fait** (2026-11-21) | Constat `v0.2.5` (rapport de diagnostic depuis l'appareil) : `core:compileJava` échoue par `Failed resolution of: Ljavax/lang/model/SourceVersion;`. Audit des pools de constantes d'ECJ 3.36 : 63 classes référencées dans `javax.lang.model`/`javax.annotation.processing`/`javax.tools` — exactement le module `java.compiler` qu'Android n'embarque pas (`batch/FileSystem` appelle `SourceVersion.valueOf` à CHAQUE compilation, hors processeurs d'annotations) ; aucune référence `sun.*`/`jdk.*`/`Runtime$Version` (le relogement de la référence, REF-155, n'est pas nécessaire à cette version d'ECJ). Correctif : le composant `java-compiler` embarque l'API du module, extraite de l'image `jrt` de la JVM d'assemblage à chaque assemblage (JDK épinglé en CI), MOINS `javax.lang.model.SourceVersion`, réécrit pour ART — l'original lit `Runtime.version()` dans son initialiseur, classe absente d'ART et non redéfinissable (`java.*` interdit dans un dex) — et compilé par ECJ lui-même avec `android.jar` en chemin d'amorçage ; garde-fou d'assemblage : toute classe de l'API référencée par ECJ doit être servie par le jar produit (échec nommé sinon, jamais un composant incomplet en production). Audit des autres composants : apksig propre (0 référence absente), r8 en porte 4 (voir « Manques »). Même correctif de franchise : un `LinkageError` ne s'affiche plus « probablement un manque de mémoire » — classification par famille (`SevereErrorMessages`) et diagnostic structuré dans la trace (elle était vide). Publication `v0.2.6`. |
| Post-4 — Outils Android distribués, chaîne Android sur ART | **Fait — APK signé validé** (2026-11-20/21, `v0.2.7`-`v0.2.9`) | `v0.2.7` publie `platform-34` (android.jar, ~24 Mo — sans lui ECJ ne résout pas `java.lang.Object` sur ART) et le chemin de compilation sans image (plate-forme au classpath de tout module, tranches lambda, correctif varargs) ; `v0.2.8` publie `aapt2-arm64-v8a` (~4,7 Mo, prébuilt Android de ReVanced/aapt2, segments alignés 16 Ko — pages 4 Ko ET 16 Ko) et fait porter son VERDICT final au journal du build (le rapport « jamais terminé » du 2026-11-20 était un faux négatif : la réimportation des exemples effaçait les traces). Rapports appareil du 2026-11-21 : l'exemple `multi-modules-java` construit de bout en bout (6 tâches, 801 ms), et `application-android` valide sur ART `processResources` (PREMIER `exec` d'un binaire téléchargé depuis le stockage privé — W^X, D-04 : le bit exécutable est réparé avant la première exécution), `compileJava` avec R générées, `dex` et `packageApk` (APK non signé produit) ; `signApk` échouait sur `Cannot run program keytool` (binaire du JDK, absent d'ART) — corrigé en `v0.2.9` (ligne suivante). **Rapport `v0.2.9` du 2026-11-21 : la chaîne COMPLETE est validée sur l'appareil** — 9 tâches en 3155 ms, `signApk` compris (APK signé v1+v2 : la clé de débogage en pur Java tient sur ART). |
| Post-4 — Économie de données mobiles | **Fait** (2026-11-21, `v0.2.9`) | Constat utilisateur `v0.2.8` : chaque publication re-téléchargeait TOUT (platform-34 ~24 Mo et aapt2 compris) même quand le contenu n'avait pas changé — la version du composant était celle du moteur. Le manifeste porte désormais une EMPREINTE DE CONTENU par composant (SHA-256 canonique des fichiers extraits) ; l'installateur conserve ces fichiers sous `forge/cache/composants/<empreinte>` et les LIE par lien dur dans le nouveau moteur quand le manifeste réclame la même empreinte : zéro octet réseau pour un contenu identique. Le cache est amorcé depuis le moteur en place avant remplacement (la mise à jour `v0.2.8` → `v0.2.9` économise déjà platform-34 et aapt2), survit aux mises à jour et désinstallations, se vérifie par sommes et se purge explicitement. La publication s'aligne : versions des composants d'OUTILS dérivées de leur contenu (`<base>.<somme8>`, ex. `34.0.0.dba22cde`), release GitHub pérenne « outils » (un manifeste futur pointe les archives existantes sans les re-téléverser), l'assembleur accepte plusieurs `classes*.dex` (préalable au composant Kotlin), et la coquille annonce le volume réel (« déjà téléchargé — aucun octet », Mo évités). |
| Post-4 — Clé de signature de débogage en pur Java | **Fait** (2026-11-21, `v0.2.9`) | Constat `v0.2.8` (rapport appareil, `application-android`) : `app:signApk` mourait par `Cannot run program keytool: error=2` — keytool est un binaire du JDK, ART n'en a pas. La paire RSA et le certificat X.509 auto-signé sont générés EN PROCESSUS (`SelfSignedCertificate`) : encodage DER minimal écrit à la main, signature SHA256withRSA par les seules API publiques de `java.security` (présentes sur JVM comme sur ART), certificat revalidé par `CertificateFactory` et `X509Certificate.verify` à la sortie. Stockage `.forge/debug-key.forge` (conteneur maison : certificat DER + clé PKCS#8) — le lecteur PKCS12 d'ART ne déchiffre pas les clés PBES2/PBKDF2 qu'écrit un keytool moderne (constat d'interopérabilité pris au moteur de référence) ; le p12 hérité de la chaîne `v0.2.8` reste LU là où la plate-forme l'accepte (un projet démarré sur JVM garde sa signature). Chaque projet garde SA clé (un APK de débogage ne doit pas être remplaçable par un APK construit ailleurs). Tests : certificat relu et vérifié (y compris GeneralizedTime au-delà de 2050), conteneur identique relu, p12 repris, APK signé v1+v2 vérifié par ApkVerifier, deux projets deux clés. |
| Post-4 — Kotlin sur JVM (feuille de route langages) | **Fait sur JVM, EXPÉRIMENTAL sur ART** (2026-11-21, `v0.2.9`) | Composant `kotlin-compiler` publié (marqué expérimental) : `kotlin-compiler-embeddable` 2.0.21 + ses dépendances runtime du POM (stdlib, reflect, script-runtime, daemon, coroutines, trove4j — l'embarquable SEUL meurt à l'exécution : `NoClassDefFoundError kotlinx/coroutines/CoroutineScope` constaté), 8 jars dexés en 6 `classes*.dex` (~19 Mo zippé) ; la fusion des ressources du dexage gagne les conflits `META-INF/*.kotlin_module` par PREMIER jar (la distribution Kotlin livre les mêmes modules dans plusieurs jars — 11 chemins en conflit mesurés, même gagnant qu'un classpath de bureau), le tas de d8 est borné à 2 Go (3 Go tuait le processus par tueur OOM sur les machines de 4 Go — code 137 muet, désormais nommé dans le message d'échec). Moteur : champ `language` du module (`java` par défaut, `kotlin` → tâche `compileKotlin` AVANT `compileJava`, même répertoire de classes — le Java du module compile CONTRE les classes Kotlin ; une dépendance de projet dépend de la tâche du LANGAGE de son frère ; Android+Kotlin refusé explicitement, message actionnable — Compose suivra), conventions `src/main/kotlin` puis `src/main/java`, compilateur appelé EN PROCESSUS par réflexion sur les seules API publiques stables (`K2JVMCompiler`, `MessageCollector` proxyfié — diagnostics structurés fichier/ligne/colonne), stdlib de compilation posée depuis le classpath du moteur (JVM) ou en dépendance Maven du module (appareil — le classloader d'ART ne sert pas les entrées `.class` d'un jar dexé). Exemple `examples/kotlin-simple` (mixte Kotlin+Java, stdlib en dépendance Maven). Validé sur JVM : câblage du graphe, build complet avec EXÉCUTION du résultat, diagnostic structuré d'une erreur, module sans source `.kt`. Restait à mener : l'audit ART dédié et la compilation jointe Kotlin→Java du même module — **tous deux LIVRÉS en `v0.2.11`** (ligne suivante). |
| Post-4 — POM sûrs sur ART | **Fait** (2026-11-21, `v0.2.10`) | Constat `v0.2.9` (rapport appareil, `kotlin-simple`) : `kalc:resolveDependencies` mourait par `POM invalide … http://apache.org/xml/features/disallow-doctype-decl` — le parseur POM exigeait des fonctionnalités de durcissement Xerces que le parseur DOM d'ART (KXml) ne reconnaît pas (`setFeature` y lève `ParserConfigurationException(URI)`) ; jamais vu en tests JVM (Xerces les connaît toutes) ni avant sur l'appareil (AUCUN build appareil n'avait de dépendance Maven — kotlin-stdlib fut la première). Correctif, plus fort que le motif du moteur de référence (`runCatching` autour de `setFeature` + résolveur d'entités vide) : DOCTYPE rejeté par SCAN DU PROLOGUE en octets bruts (absolu et portable — même position que Maven, bombe à entités comprise, BOM traversé), garde-fous Xerces/JAXP posés UN PAR UN au mieux (un absent ne tue plus la résolution), résolveur d'entités vide (interface standard des deux runtimes) et franchise du diagnostic : un POM téléchargé mais rejeté est dit INVALIDE (et effacé du cache), plus « introuvable ». Le POM réel de kotlin-stdlib 2.0.21 est re-validé par le nouveau parseur (1 dépendance, `org.jetbrains:annotations:13.0`). |
| Post-4 — Premier `compileKotlin` sur ART + Android+Kotlin | **`v0.2.13` VALIDÉ (`copyMemory` mort par OMBRE) ; mur suivant — StAX — corrigé en `v0.2.14` (ligne suivante)** (2026-11-21, rapports appareil `v0.2.10`, `v0.2.11`, `v0.2.12`) | Constat `v0.2.10` (rapport appareil, `kotlin-simple`) : `kalc:compileKotlin` meurt en 221 ms par `IllegalStateException: Resource not found: /org/jetbrains/kotlin/utils/PathUtil.class` — le compilateur s'auto-localise par `ClassLoader.getResource("….class")`, or le jar dexé du composant ne porte PLUS d'entrées `.class` (remplacées par les dex) ; la résolution Maven, elle, avait réussi (correctif `v0.2.10` : 1 dépendance au classpath, 2 à l'exécution). AUDIT par lecture du bytecode 2.0.21 : DEUX auto-localisations distinctes tuent l'exécution sur ART — `computeKotlinPaths` (chemins du « Kotlin home ») et le démarrage de l'environnement (`KotlinCoreEnvironment`, configuration des points d'extension). Correctif par ARGUMENTS PUBLICS uniquement, aucune passe bytecode (divergence assumée d'avec la référence REF-133, qui RECOMPILE le compilateur : son jar dexé — vérifié sur l'assemblage réel, 134 métadonnées conservées — GARDE `META-INF/extensions/compiler.xml`, les `.kotlin_builtins` et les `.kotlin_module`, lus par `java.util.zip.ZipFile`, disponible sur ART) : `-kotlin-home <racine du composant>` (répertoire EXISTANT exigé par le bytecode) court-circuite la première, `-Xintellij-plugin-root <lib/kotlin-compiler.jar>` (argument caché documenté du compilateur) désigne le jar réel qui porte la configuration d'extensions. Politique consolidée : `-no-stdlib` TOUJOURS (la stdlib vient du classpath — jar localisé sur la JVM de test, dépendance Maven du module sur l'appareil ; l'absence est un AVERTISSEMENT actionnable, le Kotlin builtins-only compile mais l'exécution exigera la stdlib), `-no-jdk` dès qu'une plate-forme est fournie (`android.jar` au classpath — motif du moteur de référence : pas de JDK hôte à emprunter sur ART), `kotlin.environment.keepalive` posée avant la première compilation (l'environnement du compilateur survit aux builds — miroir de `KotlinEnvironmentKeepAlive`). DEUXIÈME bug corrigé au passage, trouvé par sonde du worker de test : le décodage d'URL jar de `jarOfClazz` gardait le schéma interne (`file:/…`) et renvoyait donc null PARTOUT, même sur JVM — la stdlib n'était JAMAIS posée au classpath de compilation, seuls les builtins (servis par le chargeur, pas par un « home ») permettaient de compiler : les tests `v0.2.9` passaient par accident. COMPILATION JOINTE (v0.2.11) : les sources `.java` du module accompagnent les `.kt` en arguments libres — kotlinc les PARSE pour la résolution de symboles (le Kotlin voit le Java du MÊME module, le `R.java` généré d'une application Android compris) sans jamais les émettre ; ECJ compile ensuite le Java CONTRE les classes Kotlin. ANDROID+KOTLIN (v0.2.11) : le refus du modèle est levé — `application` et `android-library` enchaînent `compileKotlin` (après `processResources`, R joint) avant `compileJava`, même répertoire de classes (le dexeur n'y voit qu'un module) ; l'exemple `examples/application-kotlin` (activité Kotlin + objet Kotlin + classe Java visiteuse + module `core` Java + stdlib Maven) est VALIDÉ sur JVM de bout en bout : 10 tâches jusqu'à l'APK signé, résolution Maven RÉELLE de kotlin-stdlib (téléchargée puis dexée). Tests : ART simulé avec composant installé (`SimulationArtTest`), compilation jointe avec exécution du résultat, maison/racine explicites, message d'absence de stdlib, chaîne Android+Kotlin jusqu'à l'APK signé vérifié par ApkVerifier. CONSTAT `v0.2.11` (rapports appareil du 2026-11-20, moto g06, Android 15 — `kotlin-simple` ET `application-kotlin`) : le crash `PathUtil` est INTACT (même pile, `INTERNAL_ERROR` en ~200 ms) — le compte d'arguments (12 et 14 selon le projet) et l'absence de la ligne de console « maison Kotlin » prouvent que `-kotlin-home` n'était JAMAIS posé : `jarComponent` cherchait `components/kotlin-compiler/lib/kotlin-compiler.jar`, un chemin que le packaging NE PRODUIT PAS (le zip du composant s'extrait à plat en `lib/kotlin-compiler.jar`, comme java-compiler, dexeur et signeur ; seuls platform-34 et aapt2-arm64-v8a vont dans `components/`) — `computeKotlinPaths` retombait dans l'auto-localisation qui tue ART. LES TESTS NE L'AVAIENT PAS VU : `SimulationArtTest` et `KotlinPipelineTest` FABRIQUAIENT eux-mêmes le chemin `components/…`, une convention inventée dans le test, jamais celle de l'installation réelle — leçon consignée : une simulation doit reproduire la convention du PACKAGING (relire le zip publié), pas celle qu'on croit. Correctif `v0.2.12` : `jarComponent` cherche `lib/kotlin-compiler.jar` (convention réelle ; la maison est alors le répertoire moteur lui-même, existant), GARDE FRANCHE sur ART (compilateur chargé mais jar composant introuvable → erreur nommée avec la réparation, jamais le crash obscur — politique de franchise du projet), et les deux tests posent le jar à la convention réelle, `KotlinPipelineTest` vérifiant de surcroît que le pipeline LOCALISE le jar posé (sinon le test ne testerait rien, silencieusement). Mise à jour appareil `v0.2.11` → `v0.2.12` : seul engine-core change de contenu (~116 Ko), tous les autres composants gardent leur empreinte (cache local, aucun octet réseau). CONSTAT `v0.2.12` (rapport appareil du 2026-11-20, même moto g06) : LE CORRECTIF TIENT — la ligne « maison Kotlin : /data/…/engines/0.2.12 » figure dans le journal, 18 arguments, le crash `PathUtil` est MORT ; le compilateur avance jusqu'à `KotlinCoreApplicationEnvironment.<init>` et meurt sur un mur NOUVEAU : `java.lang.Error: NoSuchMethodException: copyMemory [Object, long, Object, long, long]` — le conteneur `Unsafe` du cœur IntelliJ embarqué résout AVIDEMENT dix handles de `sun.misc.Unsafe` à son initialisation et enveloppe tout échec en `Error` ; or `copyMemory` est une API CACHÉE d'ART (le chargeur la voit inexistante), et sa mort emporte `ConcurrentLongObjectHashMap` → `CoreProgressManager` → tout `KotlinCoreEnvironment`. L'ordre du rapport (échec sur la DERNIÈRE recherche, les neuf précédentes passées — compareAndSwap*, get/putObjectVolatile, getAndAddInt, objectFieldOffset, arrayBase/IndexScale résolvent sur l'appareil) et le balayage du jar (seul appelant réel de `copyMemory` : `ByteBufferUtil`, couche d'E/S hors du chemin de compilation par lots) bornent le problème exactement. Correctif `v0.2.13` — OMBRE Forge (`engine/src/main/java/org/jetbrains/kotlin/com/intellij/util/containers/Unsafe.java`) : même paquet, même nom, même API publique EXACTE (dix méthodes, épinglées par balayage des sites d'appel), mais recherche TOLÉRANTE (handle introuvable = `null`, jamais `Error` — motif `UnsafeFindTolerantPass` de la référence, REF-137), replis honnêtes (`getAndAddInt` par boucle CAS sur `getIntVolatile`/`compareAndSwapInt` pour l'API cachée `max-target-r`, `copyMemory` par `System.arraycopy` pour tableaux de même type), aucune référence de compilation à `sun.misc` (réflexion pure, dexage propre). La mise en œuvre est une OMBRE de classpath (technique de l'ORIGINAL du moteur de référence — le fork l'a remplacée par des passes ASM uniquement pour la maintenance, REF-135) : l'ombre vit dans `engine.jar`, PREMIER du classpath moteur (`EngineSession.specFor`), le chargeur d'ART la retient à la place de l'originale — le COMPOSANT kotlin-compiler reste OCTET POUR OCTET IDENTIQUE (économie de données : les 19 Mo restent en cache, seul le cœur re-descend). Garde franche : sur ART, `KotlinCompiler.compiler` vérifie par le champ marqueur `SHADOW_FORGE` que c'est bien l'ombre chargée (échec nommé avec la réparation sinon) ; `UnsafeShadowTest` prouve l'ordre sur JVM (les suites existantes compilent dès lors À TRAVERS l'ombre — couverture réelle) et le contrat de maintenance est consigné : toute montée de version du compilateur doit re-balayer les sites d'appel et ré-auditer l'ombre. Au passage : `-Xintellij-plugin-root` prend la forme `=` (avertissement « obsolete form » du rapport v0.2.12). Mise à jour appareil `v0.2.12` → `v0.2.13` : encore seul engine-core (~116 Ko). |
| Post-4 — StAX et surface javax pour le compilateur Kotlin sur ART | **Fait** (2026-11-21, `v0.2.14`) | Constat `v0.2.13` (rapport appareil, `kotlin-simple`, moto g06) : le correctif `Unsafe` TIENT (le compilateur franchit le conteneur) et meurt un mur plus loin, dans la CRÉATION de son environnement : `PluginDescriptorLoader.loadDescriptorFromJar` → `NoClassDefFoundError: javax/xml/stream/XMLStreamException` — le cœur IntelliJ embarqué lit ses descripteurs de plugins (`-Xintellij-plugin-root`) avec l'API StAX, présente dans le JDK desktop (d'où des tests JVM verts) mais absente d'Android (ART fournit SAX/DOM/XmlPullParser, pas StAX) ; la simulation ART ne pouvait pas l'attraper : elle ne feinte que `java.vm.name`, le compilateur restant servi par le classpath de test complet. Correctif `v0.2.14` : (1) l'API StAX STANDALONE JSR-173 (`javax.xml.stream:stax-api:1.0-2`, double CDDL-1.0/GPLv2 — redistribution retenue sous CDDL-1.0) + implémentation aalto (`com.fasterxml:aalto-xml:1.3.0`, Apache-2.0) + `org.codehaus.woodstox:stax2-api:4.2.1` (BSD 2-clauses ; épinglé 4.2.1, le POM d'aalto demandant 4.2 en transitif) rejoignent la configuration `kotlinCompiler` → le composant dexé (12 jars, ~19,3 Mo, 6 dex) : le FactoryFinder du jar autonome trouve l'usine aalto par `META-INF/services` (entrées conservées par le dexage), contrairement à celui du JDK qui appelle des classes com.sun/jdk.xml inexistantes sur ART ; (2) le packager embarque la surface javax que le compilateur exige AU CHARGEMENT — audit du jar 2.0.21 : `DummyIcon`/`ScalableIcon`/`ReplaceableIcon`/`CompositeIcon` étendent `javax.swing.Icon`, `LowMemoryWatcherManager$3` implémente `javax.management.NotificationListener` — extraite de l'image `jrt` (Icon de `java.desktop`, NotificationListener/NotificationFilter/Notification de `java.management` ; NotificationEmitter délibérément ÉCARTÉ : un seul corps de méthode jamais exécuté headless, et il tirerait la chaîne NotificationBroadcaster → MBeanNotificationInfo) ; (3) shims headless compilés par ECJ contre `android.jar` (nouvelle option `--compat-art-kotlin`, même plomberie que `--compat-art`) : `javax.swing.SwingUtilities` (TROIS membres exactement, épinglés par audit des pools : `invokeLater`/`invokeAndWait`/`isEventDispatchThread` — touchés dès l'enregistrement des points d'extension) et `jdk.jfr.*` (10 classes no-op, PRÉVENTIVES : l'audit de notre jar 2.0.21 montre ZÉRO référence, le registre de compatibilité de la référence en rencontre sur sa plateforme plus récente — le contrat de maintenance « toute montée de version ré-audite la surface » les rendra nécessaires le jour venu) ; (4) garde-fou d'assemblage `verifyReferencesStax` : toute classe `javax/xml/stream/` référencée par l'ensemble doit être servie par l'un de ses jars — le crash v0.2.13 devient impossible à PUBLIER, pas seulement corrigé une fois ; (5) test « StAX sur ART simulé » (`SimulatedArtStaxTest`) comblant le maillon manquant : stax-api+aalto+stax2 chargés dans un classloader qui CACHE `javax.xml.stream` du JDK et revendique aalto/stax2 (la situation d'un appareil où le composant dexé est la seule source) — `XMLInputFactory.newInstance()` rend l'usine aalto et LIT un descripteur de plugin, le chemin exact du crash ; (6) fusion des ressources : les `META-INF/LICENSE` divergents (aalto Apache-2.0, stax2 BSD 2-clauses) ne se refusent plus — copie du premier jar au chemin canonique (même gagnant qu'un classpath de bureau), copies divergentes sous `META-INF/licenses/<jar>/…` : aucune notice de licence perdue (§7). Notices embarquées `notice-stax.txt` et `about-openjdk-javax-kotlin.txt`. Mise à jour appareil `v0.2.13` → `v0.2.14` : engine-core + kotlin-compiler seulement (platform-34 garde son empreinte `34.0.0.dba22cde`, aucun octet réseau pour lui). |
| Post-4 — Compose (feuille de route langages) | **Fait sur JVM, EXPÉRIMENTAL sur ART** (2026-11-21, `v0.2.15`) | **Résolution** : métadonnées de module Gradle (`GradleMetadata` — parse du `*.module` publié à côté des POMs, SÉLECTION de variante par attributs : `-android` pour un module Android, `-jvm` sinon, filtres durs + barème du moteur de référence REF-159) : les POMs pont d'androidx ne sont PAS consommables par un résolveur Maven pur (versions placeholder `[1.9.2]` — réduites comme plages exactes — et pins obsolètes, ex. runtime 1.0.1 corrigés par les métadonnées) ; `available-at` porté par le mécanisme de RELOGEMENT existant ; contraintes d'alignement et dépendances de PLATE-FORME (`org.gradle.category=platform`, ex. kotlinx-coroutines-bom) participent à la médiation SANS tirer de nœud ; médiation PAR FAMILLE de capacités (passerelle ↔ variante = UN module, la plus récente gagne — sans cela `annotation:1.2.0` POM coexiste avec `annotation-jvm:1.8.0` GMM et d8 meurt de « defined multiple times », bug constaté sur la fermeture RÉELLE et couvert par un test de régression) ; le FICHIER de variante est respecté au téléchargement (`ui-release.aar`, mise en cache sous le nom Maven conventionnel). **AAR** : téléchargés, vérifiés (SHA-1), EXPLOSÉS atomiquement dans le cache (`ExplodedAar`, garde zip-slip, marqueur en dernier, jar vide valide pour un AAR sans classes) — classes.jar (+`libs/*.jar`) au classpath de compilation ET au dex, `res/` compilé puis lié par aapt2 AVANT celui du module (priorité du projet), `assets/` empaquetés, manifeste FUSIONNÉ (`ManifestMerger`, DOM : app prioritaire, permissions/composants par nom, intent-filters additionnés, `uses-sdk` de lib ignoré, noms relatifs étendus — REF-157/158), paquets des libs → `--extra-packages` (R de chaque bibliothèque régénéré avec les identifiants finaux — REF-160), borne `minCompileSdk` des métadonnées AAR refusée nettement si supérieure au targetSdk du module (échec de build, pas d'exécution). **Portées** : correction de sémantique — une racine `implementation` expose sa fermeture au classpath de compilation de SON PROPRE module (parité Gradle ; sans cela le code d'une application compose ne résout pas les types api de ses bibliothèques) ; l'export aux frères reste le propre d'`api`. **Plugin compilateur Compose** : `kotlin-compose-compiler-plugin-embeddable` 2.0.21 (VERROUILLÉ sur le compilateur embarqué, livré par la même distribution Kotlin) — second jar dexé du composant kotlin-compiler (`lib/compose-compiler.jar`, ses `META-INF/services` conservés par le dexage : c'est le descripteur que kotlinc lit dans le fichier passé à `-Xplugin=` ; ses classes sont servies par le classpath moteur — la session pose tout `lib/*.jar` — la DÉLÉGATION PARENTE du chargeur de plugins fait le reste sur ART, motif REF-136) ; ACTIVATION PAR SONDE : `androidx/compose/runtime/Composable.class` au classpath de compilation → plugin appliqué, aucune configuration (REF-136) ; absence du plugin à sonde positive = diagnostic actionnable ; garde-fou d'assemblage (`verifyPluginComposed` : registrar + descripteurs de services présents, sinon la PUBLICATION casse, pas le build appareil). **Dexage** : les `module-info.class` des jars runtime (six dans la fermeture compose) sont écartés avant d8 (`DexTask.assainir` — refusés par d8, et dupliqués entre jars ils le tuent — REF-161). **Tas moteur** : 512 Mo → 1024 Mo (le dexage de ~22 Mo de classes compose EN PROCESSUS ne tient pas dans 512 ; la coquille passe le mode basse mémoire sous 2,5 Go de RAM — D-02 revisitée). **Validation JVM** : fermeture RÉELLE de l'exemple résolue contre Maven Central + Google Maven (56 artefacts, 41 AAR, ~22 Mo de classes, versions alignées — annotation-jvm 1.8.0, collection-jvm 1.4.0, zéro classe en double hormis module-info) ; compilation du `MainActivity.kt` de l'exemple avec le VRAI plugin contre la VRAIE fermeture + android.jar — TRANSFORMATION CONFIRMÉE (les classes émises référencent `androidx/compose/runtime/Composer`) ; chaîne AAR complète (résolution → explosion → aapt2 fusionné → dex → APK signé) testée bout en bout avec un AAR fixture (provider fusionné, R de lib généré et compilé, classe dexée). **Exemple** : `examples/application-compose` (MaterialTheme/Surface/Text, dépôts Central + Google Maven, targetSdk 34 — compose 1.7.1/material3 1.3.0 exigent minCompileSdk 34). Appareil : `resolveDependencies` RÉUSSIT désormais (rapport `v0.2.16` — 56 dépendances dont 41 AAR explosés, relogements en ordre ; le mur `ProcessHandle` de `v0.2.15` est tombé) ; le piège Xerces/ART du manifeste est corrigé (`v0.2.17`) et le rapport `v0.2.17` confirme le manifeste LU (41 AAR, 3 entrées fusionnées) — le build meurt désormais à la LIAISON aapt2 (« unbound prefix » ligne 10 : `tools:node` du provider d'androidx.startup, préfixe non lié) ; correctif `v0.2.18` par reproduction locale sur les manifestes réels (directives `tools:` éliminées/honorées, marqueurs `${applicationId}` substitués, meta-data fusionné, canonisation des préfixes — constat dédié ci-dessous). Rapport `v0.2.19` : la fusion s'exécute (`processResources` `UP_TO_DATE` au second passage — l'accolade ICU est morte) et `compileKotlin` démarre ENFIN (1 fichier Kotlin + 42 Java en compilation jointe, sonde Compose POSITIVE) — et meurt au plugin compilateur INTROUVABLE : la chaîne de publication décrivait dans le manifeste signé un composant SANS plugin (entrée calculée AVANT l'ajout tardif du jar à l'archive) ; le cache de l'appareil servait ce contenu périmé sans jamais télécharger — et le bouton Réparer avec, indéfiniment ; une installation à froid, elle, échouait sur la somme de l'archive publiée. Correctif `v0.2.20` : empaquetage en une seule passe (ajouteur tardif d'entrée SUPPRIMÉ, entrée de manifeste calculée sur l'archive FINALE), garde-fou installateur (empreinte de l'archive téléchargée vérifiée contre le manifeste signé AVANT extraction), test de cohérence manifeste ↔ archive — chaque appareil re-télécharge kotlin-compiler UNE fois (~19,6 Mo : le contenu a réellement changé ; constat dédié ci-dessous). Restent à valider sur appareil `compileKotlin` complet (plugin désormais servi), `dex`, `packageApk`, `signApk` — minutes de dexage sur moto g06 au premier build, cache ensuite immédiat ; la prévisualisation relève de la coquille. |
| Post-4 — La pile moderne réelle : apt exécuté, mur kapt/KSP, correctifs moteur (D-27) | **Fait** (2026-12-04, `v0.4.3`) | Demande du 4 décembre 2026 : éprouver le moteur sur un projet réel multi-module (Hilt, Dagger, Room, Compose, Java). Nouvel exemple `application-moderne` (app Compose Kotlin+Java, core Kotlin+Java, data Room JAVA, di Dagger JAVA, export `api` de :data par :di) construit jusqu'à l'APK signé en CI. **Livré** : `annotationProcessor` exécuté par ECJ sur les DEUX chemins (frontal `-processorpath`, compilateur interne + passeur `/apt-runner.jar` chargé par réflexion — motif du composant Kotlin ; `CompilerOptions.storeAnnotations` le drapeau décisif, mesuré : sans lui les tours voient des racines vides) ; sources générées lisibles sous `build/<module>/generated/sources/annotations/`, classes dans `classes/`, chemin de processeurs dans `resolved/classpath-processors.json` ; kapt/KSP lus au modèle (`kaptProcessors`) avec échec de compilation HONNÊTE qui cite les processeurs (fini le mur de références non résolues trois tâches plus tard) ; test unitaire par VRAI processeur hors ligne sur les deux chemins + audit ART propre (javax.* confiné au jar-ressource). **Bugs moteur corrigés par l'épreuve** : (1) empaquetage Maven « bundle » (OSGi) refusé à tort — tuait la résolution des processeurs (guava par Room) ; (2) `inlineJsrBytecode` désactivé dans les options brutes du compilateur interne : TOUT `try/finally` Java compilé contre une bibliothèque de plate-forme mourait de « SANITY CHECK: Invalid opcode -88 » (jsr émis, 0xA8 — bug depuis l'origine du compilateur interne, exposé par le code généré de Room) ; (3) fermeture `api` des frères manquante aux modules ANDROID (un frère exportant un frère : classes invisibles du consommateur — échec de compilation ET absence du DEX) ; (4) chargeur de découverte des processeurs isolé sur la plate-forme (le compilateur Kotlin embarqué porte un processeur javaslang, tisseur de bytecode, qui corrompait les unités générées) ; (5) diagnostic sans fichier (message global d'apt) tuait la capture — NPE `file`. **Écart assumé d'ECJ (documenté dans l'exemple)** : ECJ complète les types référencés là où javac est paresseux — `InvalidationTracker` (Room) expose `androidx.lifecycle.LiveData` : la dépendance doit être déclarée explicitement sous Forge (l'exemple le fait et le commente). |
| Post-4 — KSP s'exécute : le frontal autonome KSP2, le mur kapt seul (D-28) | **Fait** (2026-12-04, `v0.4.4`) | Suite directe de la v0.4.3 (« l'apt sur l'appareil suivra le composant thin-KSP ») : la génération KOTLIN s'exécute DÉSORMAIS sur la JVM de développement. Tâche `<module>:kspKotlin` avant les compilations, sources générées sous `build/<module>/generated/sources/ksp/{kotlin,java,resources}` dans la MÊME compilation jointe (`.kt` générés compilés par kotlinc, `.java` générés parsés puis compilés par ECJ) ; frontal autonome KSP2 (`symbol-processing-aa-embeddable` 2.0.21-1.0.28, la ligne du compilateur embarqué, API d'analyse RELOCALISÉE `ksp/`) chargé par RÉFLEXION dans un chargeur isolé — zéro dépendance de compilation ; découverte `META-INF/services` sur les jars originaux, journal qui COMPTE les erreurs (une erreur comptée échoue la tâche même si le code de sortie dit OK), locale FORMAT épinglée sur ROOT le temps du passage ; chemin de processeurs résolu Maven dans `resolved/classpath-ksp.json` (jamais sur le classpath du module) ; modèle : `kspProcessors` séparé de `kaptProcessors` (kapt reste le mur, message qui dit le remède). **Prouvé** : test unitaire par VRAI processeur KSP compilé dans le test (génération, contrat d'erreurs, échec honnête sans fournisseur) + exemple `kotlin-ksp` (Room 2.7.0 en KOTLIN, bibliothèque Android + application, jusqu'à l'APK signé, code généré dans le DEX). **Correctifs moteur par l'épreuve** : dépendances de variante sans version (KMP — Room 2.7) : version du POM puis du graphe ; empaquetage « pom » = porte-métadonnées (aucune classe) ; cache négatif marqué à l'absence PARTOUT (le premier 404 empoisonnait une résolution sœur parallèle — course mesurée). |
| Post-4 — Hilt s'exécute : la réécriture post-compilation, le composant ksp, la publication sérialisée (D-29) | **Fait** (2026-12-04, `v0.4.5`) | Suite directe de la v0.4.4 (« Hilt suit dans la foulée dès que la réécriture post-compilation sera livrée ») : le rôle du plugin Gradle de Hilt, tenu PAR LE MOTEUR. **La tâche `<module>:rewriteHilt`** (activation par SONDE : un artefact hilt au chemin `ksp` — motif du plugin Compose, aucune configuration à exiger) : une COPIE de la sortie de compilation (`build/<module>/classes-hilt/`), JAMAIS en place (l'original reste l'oracle d'empreinte des compilations) ; les superclasses des classes `@AndroidEntryPoint`/`@HiltAndroidApp` permutées vers les bases `Hilt_` GÉNÉRÉES par le processeur, ET les appels `invokespecial AncienneBase.<init>` redirigés (le vérificateur de la JVMS REFUSE le seul échange d'attribut — `VerifyError` mesuré), ET l'élément `value` de l'annotation posé (le descripteur `Lpaquet/Hilt_Nom;` en `CONSTANT_Utf8`, la convention des compilateurs réels — le lecteur ASM du frontal Kotlin CRASHAIT sur la forme « entrée Class » du premier essai, mesuré) ; l'option `dagger.hilt.android.internal.disableAndroidSuperclassValidation` passée AU processeur par le moteur (la promesse tenue, pas posée) ; le dexeur, le jar et les consommateurs aval collectent la COPIE ; la garde du silence d'injection : des points d'entrée SANS processeur hilt rendent un AVERTISSEMENT (l'injection qui n'arriverait jamais). **Le composant `ksp`** (frontal autonome dexé, `lib/ksp.jar`, la convention du moteur — la sonde par classe ne voit pas un jar dexé) : la tâche KSP y localise le frontal de l'appareil installé, chargé par délégation parente. **Frontal 2.1.10-1.0.31** : la ligne 2.0.21-1.0.28 ne rendait PAS les fichiers générés au tour N visibles aux requêtes de PAQUET du tour N+1 — la racine agrégée `_App` jamais lue, le composant `DaggerApp_HiltComponents_SingletonC` jamais généré (mesuré au sondage : le marqueur visible au tour 2 sous 2.1.10, jamais sous 2.0.21) ; hilt-compiler 2.56.2 dépend lui-même de la ligne 2.1.10. **Publication durcie** : la séquence anti-recul signée = le MAXIMUM des manifestes PUBLIÉS + 1 (lue des releases existantes), JAMAIS le numéro d'exécution GitHub (deux étiquettes poussées en une commande sont traitées dans un ordre ARBITRAIRE — course MESURÉE le 2026-12-04 : v0.4.4 signa 113 APRÈS une 114 publiée, republiée seule en 115) ; les publications SÉRIALISÉES (`concurrency` sur le job de publication). **Prouvé** : test unitaire de la chirurgie (fixture compilée dans le test, vérificateur JVM, lecteur ASM du frontal, robustesse sur les classes réelles du frontal) + exemple `kotlin-hilt` (hilt-compiler 2.56.2 VRAI, `@HiltAndroidApp` + `@AndroidEntryPoint` applicatif ET de bibliothèque, jusqu'à l'APK signé : l'original INTACT, la copie permutée, le DEX portant les classes permutées). **Restent** : les processeurs bénis dexés pour l'appareil (les processeurs téléchargés n'y se chargent pas — message honnête), le thin-KSP sur l'Analysis API embarquée (le frontal entier ~59 Mo est encore le composant), `kspTest` signalé non exécuté. |
| Post-4 — Les scripts Gradle, source du modèle (lots L0-L4, D-24) | **Fait** (2026-12-03, `v0.2.30` à `v0.3.1`) | Rapport d'analyse du 3 décembre 2026 (constats F-1 à F-8) : `ProjectModelLoader` branche l'import (`settings.gradle[.kts]` présent → import statique ; sinon `forge.json` déprécié, retrait v0.5.0) ; correctifs F-1 (KTS parenthésé), F-2 (interpolation ne tronque plus), F-4 (dépôts du `dependencyResolutionManagement`), F-5 (include multi-lignes, `:libs:core` → `libs/core`), F-8 (commentaires) ; lot L1 : `GradleLexer`/`GradleScriptParser`/`GradleModelBuilder`/`ImportReport` (jetons localisés, arbre tolérant, les deux DSL, avertissements `fichier:ligne:colonne`) ; lot L2 : `GradleProperties` (gradle.properties/ext/val, `${v}`) et `VersionCatalog` (`libs.versions.toml`, `libs.x`, `alias()`) ; lot L3 : source set `test` (modèle + codec + `testImplementation` importée + tâches `compileTestJava`/`test` — JUnit 4 et 5 par réflexion ; agrégats `test`/`build` existants) ; lot L4 : cache dérivé `.forge/model/<sha>.json`, mode strict `forge.strict=true`, exemples migrés (tests de parité, critères 6.7.1/6.7.3/6.7.5). BOM `platform()` et KSP restent signalés, `buildTypes`/`signingConfigs` hors périmètre documenté. |
| Post-4 — Génération de code + fusion durcie | **Fait** (2026-11-22, `v0.2.18`) | Correctif du rapport `v0.2.17` (aapt2 « unbound prefix ») : directives `tools:` éliminées à l'import, `tools:node="remove"` honoré, marqueurs `${clef}` substitués (inconnu = erreur nette), `<meta-data>` fusionné dans les composants connus, canonisation des préfixes et versions passées à aapt2 — diagnostic par reproduction locale sur les manifestes réels de la fermeture compose (startup/profileinstaller/core). Génération à la AGP : `generateBuildConfig` (constantes + champs personnalisés, application ET bibliothèque) et `generateViewBinding` (classes `<Layout>Binding` compilables, runtime auto-ajouté), opt-in `buildFeatures` (position AGP 8), sources générées au chemin des DEUX compilateurs et dans l'empreinte de `compileJava` ; modèle étendu (versions, `buildConfigFields`, `manifestPlaceholders`, `buildFeatures`) et import Gradle étendu (buildFeatures/buildConfigField/versions/placeholders/compileOptions → niveau Java, plugin Kotlin → langage, conventions de sources déclarées — l'import Android compile désormais ses sources). Exemple `application-android` mis à jour (scénario appareil) ; test réseau opt-in (`-Dforge.exempleRéseau=1`). |
| Post-4 — Régression ICU des regex (rapport v0.2.18) | **Corrigé** (2026-11-22, `v0.2.19`) | Les TROIS exemples meurent à `processResources` d'un `ExceptionInInitializerError` juste après « ressources compilées », sans un mot de la fusion : l'initialiseur statique de `ManifestMerger` compilait `"\$\{([^}]+)}"` — l'accolade fermante NON ÉCHAPPÉE. OpenJDK la tient pour un littéral (les 191 tests JVM passaient) ; ART compile ses regex par ICU NATIF, qui la REFUSE (`U_REGEX_RULE_SYNTAX` — hors classe de caractères, l'accolade n'y a AUCUN état littéral). Correctif : accolade échappée, plus une GARDE `SurfaceRegexIcuTest` qui audite TOUTES les regex littérales du composant engine-core contre la règle ICU (accolades échappées ou quantificateurs valides — divergence désormais attrapable sur JVM, donc attrapée). Diagnostic débloqué au passage : `SevereErrorMessages` DÉPLIE la chaîne des causes (classe racine, message, trame du moteur) — le rapport v0.2.18 aurait nommé `PatternSyntaxException` et le motif fautif tout seul. |
| Post-4 — Plugin compilateur Compose jamais servi à l'appareil (rapport v0.2.19) | **Corrigé** (2026-11-22, `v0.2.20`) | `compileKotlin` démarre enfin sur l'appareil (fusion `UP_TO_DATE`, 1 Kotlin + 42 Java, sonde positive) puis meurt : « plugin compilateur Compose introuvable — `lib/compose-compiler.jar` attendu ». Vérification octet par octet sur la release publiée : le manifeste signé décrit le composant SANS plugin (taille 19 271 872 ≠ 19 606 962 octets réels, sommes divergentes, empreinte du manifeste = exactement celle de l'archive sans plugin) — l'assembleur calculait l'entrée de manifeste AVANT d'ajouter le plugin à l'archive. Un appareil SANS cache échouait l'installation sur la somme ; un appareil AVEC cache servait SILENCIEUSEMENT le contenu périmé (empreinte identique → aucun téléchargement, aucune erreur, bouton Réparer impuissant) — le plugin manque depuis `v0.2.15`, invisible tant qu'aucune tâche n'exigeait le compilateur sur l'appareil. Correctif structurel : empaquetage en une seule passe (jar du plugin dexé AVANT l'assemblage, embarqué dans la même écriture atomique `zipFiles`, ajouteur tardif d'entrée SUPPRIMÉ, manifeste calculé sur l'archive FINALE) ; garde-fou installateur (`verifyFingerprint` : archive dont l'empreinte diverge du manifeste signé = refus nommé AVANT extraction, état intact) ; test de cohérence manifeste ↔ archive (taille, somme, empreinte couvrant le plugin). Conséquence : l'empreinte du composant change — chaque appareil re-télécharge kotlin-compiler UNE fois (~19,6 Mo, contenu réellement changé) ; les entrées de cache périmées ne servent plus jamais. |
| Post-4 — Cache de résolution, progression des téléchargements, console de build, sync | **Fait** (2026-11-22, `v0.2.21`) | Constat utilisateur du 2026-11-22 : (1) « l'impression que la résolution re-télécharge à chaque build » — la réplique Maven évitait les FICHIERS re-téléchargés mais chaque build re-marchait le graphe (des centaines de lectures de POM/`.module`, chacune potentiellement réseau) ; (2) « un long silence de plusieurs minutes sans savoir ce qui se passe » sur `application-compose` — aucune ligne de téléchargement n'existait, l'annulation ne coupait pas un transfert en cours (interruption de fil impuissante sur une lecture socket) ; (3) le format du journal ne suivait pas les conventions des consoles de build (une ligne par tâche AVEC issue, décompte final) ; (4) pas de sync. **Correctifs** : (D-13) cache de RÉSULTAT de résolution par module (`.forge/résolutions/<hex(module)>.json`, clé SHA-256 racines+dépôts+cible+médiation, lecture valable seulement si tous les artefacts restent en réplique, SNAPSHOT contournés, relecture marquée `FROM_CACHE` — échec de relecture = retombe sur la marche) ; (D-14) chaque transfert observable (`DownloadProgress`, avancement borné 128 Kio) et ANNULABLE au tampon près (`HttpTransport.Annulée` → `TaskCancelledException`, testée aussi à chaque nœud de la marche), événement `DownloadEvent` du protocole 2 avec dégradation propre en protocole 1 (une entrée INFO par fichier terminé), décompte final par issue (« build réussi — 24 tâches : 5 exécutées, 12 à jour, 2 du cache, 5 sautées ») ; état de tâche `FROM_CACHE` (protocole 2, dégradé `SUCCEEDED`) ; (D-15) trame `SYNC_BUILD` (protocole 2) : graphe filtré aux tâches `:resolveDependencies`, la coquille refuse d'émettre vers un moteur < 2 (une trame inconnue tuerait son lecteur). **Coquille** : lignes de tâches à la Gradle (`> Tâche app:compileKotlin À JOUR`, rien pour une tâche exécutée), bouton de verbosité (essentiel / détaillé / tout — les téléchargements vivent en détaillé, la ligne du résumé suit le fichier en cours), bouton Synchroniser, verdict final décompté. Tests : empreinte (stabilité, sensibilité), aller-retour et corruption du cache de résolution, relecture SANS réseau (dépôt arrêté), invalidation aux entrées différentes, annulation avant/pendant téléchargement, progression observée, `FROM_CACHE` + décompte à l'exécuteur, sync de bout en bout sur le canal (capacité annoncée, aucune tâche de compilation, build après sync voit la résolution à jour). |
| Post-4 — Dexage par bibliothèque, pulsation, caches partagés (mort 137 du dexage Compose) | **Fait** (2026-11-22, `v0.2.22`) | Constat appareil du 2026-11-21 (trois rapports `v0.2.21`, `application-compose`, moto g06 / Android 15 / 3,7 Go) : (1) le build meurt par **signal 9 (code 137)** après `compileJava` — la lecture croisée des rapports nomme la tâche fautive : `compileJava` a RÉUSSI (ligne sans badge, puis `À JOUR` au build suivant), c'est `:dex` qui meurt — une invocation d8 MONOLITHIQUE sur ~45 jars (~30 Mo) dans un tas de 1 024 Mo, des minutes de silence, puis le tueur de processus Android 12+ (D-02) ; (2) après fermeture/réouverture de la coquille, la résolution RE-MARCHE tout le graphe — diagnostic : le projet avait été RÉIMPORTÉ (la trace du sync, présente au rapport 2, est « (aucune) » au rapport 3 ; la réimportation efface `.forge/` : réplique + résolutions + empreintes + traces), et les re-téléchargements étaient INVISIBLES car la verbosité — champ en mémoire non persisté — retombait à « essentiel » au redémarrage (preuve : la ligne INFO « build de … » a disparu du journal du rapport 3) ; (3) silence total pendant les tâches CPU longues. **Correctifs** : (D-16) dexage PAR BIBLIOTHÈQUE en seaux à hash de contenu scellés par sentinelle (`LibraryDexTask`, modèle `DexingTransform` d'AGP et `SharedLibraryDexer` du moteur de référence) : chaque invocation d8 ne voit qu'un jar (pic mémoire borné), chaque seau scellé SURVIT à une mort brutale (reprise au seau près), exactitude vérifiée (chaque classe dexable a son `.dex` — un dexeur peut réussir en silenciant des classes), fusion par lots ≤ 6 000 classes en `classes*.dex` multidex natif (dès minSdk 21 ; sous 21 un seul lot), `packageApk` embarque tous les `classes*.dex` ; clé de contenu seul dès minApi 26, empreinte d'univers sous 26 ; (D-17) événement `HeartbeatEvent` du protocole 3 : l'exécuteur PULSE chaque tâche en cours (30 s au plus) avec son dernier message de progression (`TaskContext.progression`) et son temps écoulé, la coquille l'affiche en ligne vivante du résumé ; verbosité de la coquille PERSISTÉE (préférences partagées) ; (D-18) caches de build PARTAGÉS entre projets sous `<forgeHome>/cache/` (maven, résolutions, dex — dérivés du répertoire moteur) : une réimportation ne perd plus rien, la résolution est relue `FROM_CACHE` sans réseau, le fichier de résolution est préfixé par son empreinte (deux projets au même nom de module coexistent). Tests : seaux repris après mort brutale simulée (sentinelle amputée = re-dex de CE seau seul, l'autre inchangé), fusion d'en-tête dex valide, multidex/minSdk, pulsation observée avec message de progression, aller-retour filaire `HeartbeatEvent`, cache partagé entre deux projets au réseau COUPÉ (résolution `FROM_CACHE`, compilation contre la réplique commune), suite de régression complète (pipelines Java/Android/Kotlin/Compose jusqu'à l'APK signé). |
| Post-4 — Dex final sans fusion, reprise automatique (mort du moteur au premier build v0.2.22) | **Fait** (2026-11-22, `v0.2.23`) | Constat appareil du 2026-11-22 (deux rapports `v0.2.22`, `application-compose`, moto g06 / Android 15 / 3,7 Go) : le PREMIER build meurt encore (code de sortie inconnu — tueur de processus D-02), puis le retry réussit en 108 s ; la lecture croisée déplace le coupable : les 57 seaux de dex ont SURVÉCU (« 57 reprise(s) du cache de dex » au rapport 2) et les tâches de compilation passent `À JOUR` — c'est la FUSION, dernière longue passe CPU, qui tue, et même réussie elle COÛTE (103,8 s sur les 108 s du retry, À CHAQUE build non à jour) ; l'utilisateur faisait lui-même la reprise (« j'ai appuyé sur build de nouveau et réussi »). Bug connexe du même rapport : `Empreinte impossible pour app:packageApk : Entrée non régulière` — la tâche déclarait le RÉPERTOIRE de dex en entrée FICHIER, jamais `À JOUR`, avertissement à chaque build. **Correctifs** : (D-19) dès `minApi 26` (frontière sans désucrage de D-16 — les lambdas restants sont LOCAUX à leur bibliothèque), chaque seau est dexé UNE FOIS en forme FINALE (`OutputMode.DexIndexed`, d8 découpant seul au-delà de 64 k références) et l'assemblage multidex devient une COPIE renumérotée — module d'abord (`classes.dex`, ses classes ombragent les bibliothèques), puis dépendances et bibliothèques Maven (`classes2.dex`, `classes3.dex`…) — PLUS AUCUNE fusion d8 : le goulot de 104 s devient une copie de fichiers, le premier build n'a plus de longue traîne CPU où le tueur frappe ; exactitude vérifiée sur les classes DÉFINIES (`DexDefinedClasses` : lecture minimale des `class_defs` de l'en-tête dex, échec nommé sur incohérence) ; seaux finaux sous `minApi<N>-final-v1` (jamais mélangés aux intermédiaires, voie D-16 INTÉGRALE sous 26) ; propriété d'empreinte « dexeur » et version de tâche 3 ; (D-20) REPRISE AUTOMATIQUE dans la coquille : une mort inattendue du moteur pendant un build relance le moteur et re-soumet le build (3 tentatives au plus), journal explicite (« reprise automatique du build (tentative 2 sur 3) »), fenêtre fermée par tout verdict `BuildFinished` (réussite, échec, annulation) et par une annulation utilisateur — les caches (D-13/D-16/D-18) font converger les tentatives ; (correctif connexe) le répertoire de dex devient une entrée RÉPERTOIRE de `packageApk` (la tâche peut enfin passer `À JOUR`), l'oracle hache récursivement tout répertoire déclaré comme fichier, tri NUMÉRIQUE des `classes*.dex` dans l'APK (`classes10` après `classes9`). Tests : voie finale (copies EXACTES octet pour octet des seaux, ordre module d'abord par classes DÉFINIES, ré-assemblage déterministe, mort brutale = re-dex du seul seau amputé), voie intermédiaire inchangée sous 26, répertoire-déclaré-fichier (aucun refus, À JOUR au second passage, contenu modifié = rejoue), test réseau opt-in de bout en bout (Maven réel + aapt2 + dex final + signature), régression complète 349 tests de tous les modules + coquille. |

### Phase 4 : détail par étape

| Étape | État | Contenu livré |
|---|---|---|
| 1. Squelette | **Fait** | Build Gradle multi-modules (`api`, `client`, `setup`, `engine`, `app`), wrapper 8.10.2, AGP 8.5.2, CI build+tests+APK, coquille minimale (cible API 34, `targetSdk` 28 assumé). |
| 2. Contrat + moteur factice | **Fait** | Trames stdio, négociation de version, messages et événements scellés ; moteur factice (ping, état, builds scriptés, annulation) ; client (lanceurs `app_process`/`java`, connexion, corrélation) ; test d'intégration avec VRAI processus séparé. |
| 3. Installateur | **Fait** | JSON strict maison, manifeste signé ECDSA P-256 (octets exacts), HTTPS exigé, téléchargeur reprenable (Range, rejet des 206 non sollicités), extracteur anti-zip-slip plafonné, installation atomique (staging + renommage + lecture seule), mise à jour/réparation/désinstallation/hors ligne. Tests avec serveurs HTTP locaux réels (coupure à mi-corps puis reprise vérifiée). |
| 4. Chargement réel | **Fait** | `EngineSession` (description de VM depuis l'état installé, refus clair si incomplet), `ForgeHostService` (service premier plan), interface branchée ; test de bout en bout : le VRAI moteur installé comme composant puis lancé et interrogé. |
| 5. Moteur de tâches | **Fait** | Graphe (Kahn par niveaux, cycle cité, ordre déterministe, dépendances explicites), contrat `Task` avec entrées/sorties déclarées. |
| 6. Exécuteur | **Fait** | File de prêtes, parallélisme plafonné calculé, échec bloquant transitif, branches saines menées à terme, annulation par interruption immédiate des threads, événements en flux. |
| 7. Empreintes et magasin | **Fait** | Empreintes par contenu (fichiers, répertoires en flux, propriétés triées, version de code), magasin atomique versionné à somme de contrôle, noms injectifs, corruption = périmé, sorties revérifiées ; incrémentalité prouvée par test (toucher un fichier ne relance que sa tâche). |
| 8. Pipeline Java | **Fait** | Modèle déclaratif `forge.json` strict (codec testé), ECJ en processus avec diagnostics par l'API (fichier/ligne/colonne/code), tâches `compileJava`/`jar` câblées par portées (fermeture `api`), jar déterministe (testé octet par octet), **vrai serveur de build** câblé dans `EngineMain` (défaut ; `--fake` garde le moteur scripté pour les tests de contrat), exemple `examples/multi-modules-java`, benchmark complet vs incrémental (première mesure : 6/6 → 4/6 tâches). Parseur JSON extrait dans le module `json/` partagé. |
| 9. Résolveur | **Fait** | Résolution Maven complète : POM effectifs (parents, propriétés, gestion, nomenclatures importées, relogements), exclusions, optionnelles, médiation trois politiques (échec-sur-conflit réel, chemins cités), comparateur aligné Maven, cache réplique à écritures atomiques + cache négatif TTL, intégrité sha1, HTTPS strict (boucle locale pour les tests), bornes avec diagnostic, hors ligne, convergence en deux passes ; tâche `resolveDependencies` câblée dans le pipeline (le classpath résolu est une entrée d'empreinte de la compilation) ; 16 tests sur un vrai dépôt HTTP local. **Bonus : correction d'une course réelle dans l'exécuteur** (double soumission d'une tâche par la boucle des racines, détectée par le benchmark incrémental, corrigée et re-vérifiée 5 fois). |
| 10. Pipeline Android | **Fait** | Chaîne `application` complète jusqu'à l'**APK signé v1+v2 vérifié par apksig**, testée avec de VRAIS outils (aapt2 officiel extrait du dépôt Maven, android.jar API 34, d8 et apksig en processus) : `processResources` (aapt2 borné 5 min, annulation par destruction, autotest, diagnostics localisés), `compileJava` (R générées au chemin des sources, `android.jar` au classpath), `dex` (d8 en processus, diagnostics par l'API, classes emballées en jar déterministe), `packageApk` (déterministe, arsc STORED, noms traversants refusés), `signApk` (clé de débogage générée par keytool borné, aucun secret en ligne de commande) ; `android-library` v1 = classes+jar contre android.jar (ressources/AAR non livrés, consigné) ; incrémentalité testée (source modifiée → ressources à jour ; ressource modifiée → chaîne aval relancée) ; exemple `examples/application-android`. |
| 11. Diagnostics et console | **Fait** | Rédaction de secrets au point de sortie (D-09, heuristique consignée), parseur générique de sortie d'outils (repli sans API), journal circulaire borné par build (P-7), trace JSON exportable par build sous `.forge/traces/` (A-13, atomique, testée), écran de build complet dans la coquille (chemin du projet, progression, journal + diagnostics en flux, annulation, installation de l'APK avec confirmation système). |
| 12. Packaging et publication | **Fait** | Chaîne complète : `ComponentsPackager` (setup) assemble les six composants dexés (engine-core 93 Ko, java-compiler 1,2 Mo, dexeur 3,2 Mo, signeur 165 Ko, aapt2-arm64-v8a 4,7 Mo — prébuilt ReVanced depuis v0.2.8, binaire d'essai de 2,2 Mo avant —, platform-34 24 Mo) en zips déterministes + manifeste JSON via le codec de l'installateur ; signature ECDSA P-256 du manifeste (outil `ManifestTool` : génération, signature, vérification — round-trip testé avec le vérificateur de la coquille) ; **clé de production générée et épinglée** (publique : `ForgeKeys` dans la coquille ; privée : jeton CI `FORGE_MANIFEST_KEY`, posé par l'API GitHub, jamais versionnée) ; tâche `:engine:assembleComponents` ; job CI `release` sur étiquette `vX.Y.Z` (assemblage, signature, vérification contre la clé épinglée, version GitHub). La chaîne a été exécutée en entier dans le bac à sable : signature vérifiée VALIDE. |
| 13. Import Gradle statique (optionnel) | **Fait** | Lecteur STATIQUE des scripts Groovy (aucun code évalué — même limite que la référence, assumée) : `include` du settings, plugins, dépôts (`google()`, `mavenCentral()`), dépendances (portées Gradle, notation `g:a:v` et `project(':x')`), bloc `android` (namespace, applicationId, min/target/compileSdk) ; blocs sur une ligne normalisés ; constructions inconnues ignorées AVEC avertissement ; le modèle produit passe le codec officiel (testé) ; application sans namespace refusée avec message actionnable. |
| 14. Assistant, jonction, exemples (post-4) | **Fait** (2026-11-20) | Canal signé (`EngineChannel` : manifeste + signature vérifiés contre la clé épinglée, HTTPS strict, plafonds) ; assistant d'installation dans la coquille (composants par ABI avec tailles, avertissement données mobiles, progression globale, annulation avec reprise, réparation, désinstallation) ; `FORGE_ENGINE_DIR` transmis au moteur (outils Android localisés dans le moteur installé) ; layout des composants publiés conforme à la convention d'installation (engine.jar, lib/, components/ — l'ancien layout à plat aurait écrasé les classes.dex à l'extraction) ; exemples embarqués en assets et importables sans permission ; publications `v0.2.0` puis `v0.2.1` SANS composants redistribuables du SDK (garde juridique §7), APK de test signé de la clé d'essai STABLE joint (jetons CI `FORGE_APK_KEYSTORE_B64`/`FORGE_APK_KEYSTORE_MDP` — sans elle, chaque exécutant éphémère signerait différemment et aucune version ne s'installerait sur la précédente) ; déclencheur CI des étiquettes corrigé (le job release ne se serait jamais exécuté). |
| 15. Diagnostic sur appareil (post-4) | **Fait** (2026-11-20) | Constat de départ : premier test sur appareil (`v0.2.1`) — le moteur meurt au milieu de `compileJava` sans laisser de trace, et aucun journal ne sort de l'appareil. Livré : **capture continue du stderr du moteur** par le client (`EngineLog` borné 500 lignes, consommateur en flux, sentinelle du **code de sortie** — la trace qui survit à une mort brutale du processus, et le drainage évite qu'un tube non lu bloque un moteur bavard) ; **rapport copiable/partageable** dans la coquille (contexte versions/appareil, journal de build, journal du moteur, dernière trace JSON, description du code de sortie : propre / signal du tueur de mémoire / explicite) ; à la mort inattendue du moteur, code de sortie et dernières lignes de stderr sont affichés dans le journal (la génération du moteur distingue mort attendue et mort à signaler) ; **moteurs successifs arrêtés** (avant chaque build, à la fin du build, et dans le service hôte — des VM oisives s'accumulaient : un `app_process` de 512 Mo par build/test, mémoire saturée, tueur de processus déclenché au pire moment) ; **filet de sécurité du serveur** contre les `Error` avant les tâches (échec propre au lieu d'un fil mort en silence). Tests : capture de stderr de bout en bout dans un vrai processus (code 7), bornage du journal, moteur factice (code 0), rapport complet/vides/troncature/codes (JVM). |

## Manques et limites constatés (Phases 3-4, étapes 1-14)

- **Écarts du pipeline Java avec le moteur de référence** (détail dans la section
  « Comparaison après implémentation » de [`REFERENCES.md`](REFERENCES.md)) :
  processeurs d'annotations désactivés (parité, à documenter comme décision), compilation
  incrémentale fine par fichier et cache d'ABI absents (améliorations A-8/A-10 non livrées —
  l'up-to-date par tâche et l'empreinte de classpath par contenu donnent déjà l'essentiel),
  `processResources` Java fusionné dans le jar (v1), chaîne de tests par module non livrée.
  Le compilateur sans image pour ART est LIVRÉ (`v0.2.7`, REF-155/156) — avec le correctif
  `originalSourceLevel` que la référence n'a pas (ses expansions varargs binaires échouent).
  Suivi possible : le cœur Java filtré (android.jar moins `android.*`) pour les projets
  purement Java, comme la référence le dérive pour ses applications console.
- **AAR et métadonnées Gradle : LIVRÉS (v0.2.15)** : le résolveur télécharge, vérifie et EXPLOSE les AAR (`ExplodedAar` — classes/res/assets/manifeste/métadonnées), les métadonnées de module Gradle `.module` sont consommées (sélection de variante par attributs, `available-at` porté par le relogement, contraintes d'alignement, plateformes sans tirer de nœud, fichier de variante respecté) et la médiation par FAMILLE de capacités aligne passerelle et variante d'un même module. Restent non livrés : les classifieurs (hors fichier de variante), les SNAPSHOTS, la parallélisation par vagues et la reprise des téléchargements d'artefacts (petits artefacts — la reprise existe pour les composants du moteur) ; les empaquetages autres que `jar`/`aar` restent refusés nettement. Le premier build Compose d'un appareil descend ~100 Mo (56 artefacts dont 41 AAR), le cache rend ensuite la résolution immédiate.
- **Artefacts Android non consommés** : `jni/` des AAR (bibliothèques natives —
  Compose n'en exige pas, consigné REF-157), les classifieurs d'ABI et le multidex
  par buckets ne sont pas livrés.
- **Écarts du pipeline Android avec le moteur de référence** (détail dans la section
  « Comparaison après implémentation » de [`REFERENCES.md`](REFERENCES.md)) :
  ressources = granularité tâche (A-9 par fichier non livré), pas de ViewBinding,
  BuildConfig, AIDL, minification R8/L8, bundle, multidex, caches dex à trois
  niveaux, fusion de manifestes multi-modules (manifeste du module application
  seul), R générées en SOURCE et non en bytecode (REF-065), signature de production
  (débogage seul), installation sur appareil (étape 11, côté coquille).
- **Résolution des outils Android (aapt2, android.jar)** : la jonction est FAITE
  (post-4, étape 14) — le moteur installé localise ses outils via `FORGE_ENGINE_DIR`
  (composants par ABI et par API, localisateur testé sur JVM). Depuis `v0.2.7`, le
  composant `platform-34` (android.jar) est publié : c'est lui qui permet à ECJ de
  résoudre `java.lang.Object` sur ART (correctif du build appareil — un module
  sans facette Android reçoit la plate-forme la plus haute installée, un projet
  mixte suit le `targetSdk` de ses modules Android). Depuis `v0.2.8`, le composant
  `aapt2-arm64-v8a` est publié aussi : prébuilt Android du projet ReVanced/aapt2
  (source AOSP Apache-2.0, segments LOAD alignés 16 Ko — se charge sur les appareils
  à pages de 4 Ko ET de 16 Ko) ; le prébuilt x86_64 des build-tools Google reste
  le repli des machines de développement. Exécution du binaire depuis le stockage
  privé **VALIDÉE sur appareil** (`v0.2.8`, rapport du 2026-11-21 : `processResources`
  passe, le bit exécutable est réparé avant la première exécution — W^X, D-04).
- **Écran de build et installation** : l'assistant d'installation est CÂBLÉ depuis
  l'étape 14 (canal, composants, tailles, avertissement données mobiles, progression,
  reprise, réparation, désinstallation). Restent non vérifiés sur appareil réel :
  l'installation par PackageInstaller de l'APK construit et le lancement
  `app_process` du moteur. La rédaction de secrets reste heuristique (étiquettes
  usuelles FR/EN, porteurs) — un secret sans étiquette passe (limite consignée).

- **Vérifications sur appareil réel (ART)** — la chaîne vit ses premiers passages depuis
  `v0.2.2` (moto g06, Android 15, arm64) : lancement `app_process` + `CLASSPATH` **validé**
  (le moteur démarre, répond et meurt proprement, D-01), arrêt des moteurs successifs
  **validé**, `resolveDependencies` **validé** (deux modules en parallèle), capture du
  stderr et rapports **validés** (c'est eux qui ont livré chaque diagnostic des
  correctifs `v0.2.3`→`v0.2.7`). **Build Java complet validé** depuis `v0.2.7` :
  l'exemple `multi-modules-java` construit de bout en bout sur l'appareil (rapports du
  2026-11-20 — `compileJava` des deux modules, `jar`, sortie propre du moteur, 801 ms ;
  le premier rapport « jamais terminé » était un faux négatif : la réimportation des
  exemples avait effacé les traces, corrigé en `v0.2.8` par le verdict final dans le
  journal). **Chaîne Android validée jusqu'à `packageApk`** depuis `v0.2.8` (rapports du
  2026-11-21, exemple `application-android`) : `processResources` (PREMIER `exec` d'un
  binaire téléchargé depuis le stockage privé — W^X, D-04, le bit exécutable est réparé
  avant la première exécution), `compileJava` avec R générées, `dex`, `packageApk` —
  et **`signApk` VALIDÉ** depuis `v0.2.9` (rapport du 2026-11-21 : `application-android` réussit de bout
  en bout, 9 tâches en 3155 ms, APK signé v1+v2 — la clé de débogage en pur Java, correctif `v0.2.9`, tient
  sur ART). Restent à constater : l'installation par PackageInstaller de l'APK produit, le tueur de
  processus Android 12+ (D-02) et la validation appareil du `compileKotlin` — la maison est POSÉE depuis
  la `v0.2.12` (rapport appareil), le mur `copyMemory` corrigé en `v0.2.13` (ombre tolérante), nouvelle
  validation attendue. Le repli `DexClassLoader` reste conçu mais non câblé.
- **Kotlin (v0.2.9-v0.2.11) — périmètre et limites assumés** : modules `java-library`
  ET Android (`application`, `android-library` — admis depuis la `v0.2.11` :
  `compileKotlin` en compilation jointe précède `compileJava`, même répertoire de
  classes ; Compose attendra) ; compilation MIXTE dans les DEUX sens depuis la
  `v0.2.11` — le Java du module voit les classes Kotlin, et le Kotlin voit le Java
  du même module (sources `.java` parsées par kotlinc, `R.java` généré compris,
  jamais émises par lui) ; la stdlib de COMPILATION vient du classpath du
  moteur sur la JVM de test et d'une dépendance Maven du module sur l'appareil (le
  classloader d'ART ne sert pas les entrées `.class` d'un jar dexé — le composant ne
  peut pas la porter en classes lisibles par kotlinc ; son ABSENCE est un
  avertissement actionnable depuis la `v0.2.11`, l'exécution l'exigera de toute
  façon) ; processeurs d'annotations
  (KAPT/KSP) non livrés (parité avec le pipeline Java, où ils sont désactivés). Sur
  ART, le composant est publié EXPÉRIMENTAL : l'audit dédié est MENÉ (`v0.2.11` —
  lecture du bytecode, deux auto-localisations neutralisées par arguments publics,
  AUCUNE passe bytecode contrairement à la référence REF-133 : le jar dexé conserve
  sa configuration d'extensions) ; le rapport appareil `v0.2.11` a reçu le correctif INCOMPLET
  (`-kotlin-home` jamais posé — le jar composant était cherché sous `components/`, chemin
  que le packaging ne produit pas), corrigé en `v0.2.12` (chemin réel `lib/kotlin-compiler.jar`
  + garde franche sur ART), validation attendue. La RÉSOLUTION Maven des
  dépendances Kotlin est corrigée sur ART en `v0.2.10` : le parseur POM durcissait son DOM par des
  fonctionnalités Xerces inconnues d'ART, et `kotlin-stdlib` (première dépendance Maven d'un build
  appareil) tuait `resolveDependencies` — DOCTYPE désormais rejeté par scan du prologue (portable),
  durcissement au mieux (motif `runCatching` de la référence) ; le crash `compileKotlin` du rapport
  `v0.2.10` (`Resource not found: …/PathUtil.class`, 221 ms) est corrigé en `v0.2.12` — le
  correctif `v0.2.11` (arguments publics) était sain mais sa MAISON n'était jamais posée : le jar
  du composant était cherché sous `components/` alors que l'installation l'extrait à plat dans
  `lib/` (rapport appareil `v0.2.11`, même crash, ligne « maison Kotlin » absente du journal).
- **Kotlin sur ART — inconnues restantes (v0.2.14)** : le correctif StAX est validé sur JVM
  et par le test dédié « StAX sur ART simulé » (`SimulatedArtStaxTest` : classloader qui
  CACHE `javax.xml.stream` du JDK — le maillon que la simulation moteur ne pouvait pas
  couvrir, elle ne feint que `java.vm.name`), l'ombre `Unsafe` et la maison/racine
  explicites restent couverts (`SimulationArtTest`, `UnsafeShadowTest` — la suite
  compile à travers l'ombre). La boucle empirique continue : le rapport `v0.2.12` a
  fait franchir `PathUtil`, le `v0.2.13` `copyMemory`, le prochain dira si StAX était le
  DERNIER mur avant la première compilation réelle. Anticipés par lecture du jar 2.0.21
  et le registre de passes de la référence (REF-135/155, son contexte éditeur est plus
  large que notre compilation par lots — rien ne se corrige avant constat) :
  (1) la PREMIÈRE exécution réelle de kotlinc sur ART — le rapport `v0.2.13` n'en est
  PAS un : le compilateur mourait dans `PluginDescriptorLoader`, AVANT toute
  compilation (tas du moteur 512 Mo — le chargement des 6 dex et de l'environnement
  du compilateur est le gros poste ; le keepalive de l'environnement devrait amortir
  les builds suivants) ; (2) le comportement du SECOND build dans le même processus
  moteur (l'environnement applicatif est conservé — `kotlin.environment.keepalive` —
  mais sa survie à un `dispose` du lot précédent n'est prouvée que sur JVM) ; (3) la
  compilation jointe d'un `R.java` volumineux (l'exemple n'en a qu'un exemplaire
  minuscule) ; (4) murs ART suivants POSSIBLES : `javax.swing.Icon` et
  `javax.management.Notification*` sont désormais SERVIS par le composant (exigés au
  chargement — audit du jar : les interfaces DummyIcon/ScalableIcon/ReplaceableIcon/
  CompositeIcon étendent Icon, `LowMemoryWatcherManager$3` implémente
  NotificationListener — et `SwingUtilities` a son shim), MAIS l'abonnement JMX de
  `LowMemoryWatcherManager$2.run` touche `java.lang.management` (absent d'ART, non
  définissable : `java.*` interdit dans un dex) SI ce chemin s'exécute un jour — la
  référence le vide par passe ASM, nous attendons le constat ; `javax.swing.text.html.*`
  et `RepaintManager` ne sont PAS embarqués : référencés par un seul convertisseur HTML
  et une seule couche EDT, hors du chemin de compilation par lots ; `ClassValue`/
  `VarHandle` dans des caches internes restent au registre — rien ne se corrige avant
  constat, la boucle empirique (rapport appareil → une correction ciblée par mur)
  est la méthode consignée de la référence elle-même.
- **Compose sur ART — premier rapport (`v0.2.15`, corrigé `v0.2.16`)** : le premier
  build `application-compose` sur appareil (moto g06, DNS revenu — le rapport de
  10 h 32 échouait proprement par « Unable to resolve host », aucun code en cause)
  meurt à `app:resolveDependencies` par « Failed resolution of:
  Ljava/lang/ProcessHandle; » : `ExplodedAar`, NOUVEAU de la v0.2.15, nommait son
  répertoire provisoire d'explosion par `ProcessHandle.current().pid()` — API de
  bureau (Java 9) que la JVM de test porte mais qu'ART n'a pas, MÊME famille que
  le crash StAX de `v0.2.13` (correctif `v0.2.14`) et même aveuglement : les tests
  JVM ne voient jamais ces manques, la JVM porte tout. Correctif `v0.2.16`,
  trois mesures : (1) le provisoire passe à `Files.createTempDirectory` (API 26+,
  portée par ART), UNIQUE PAR APPEL — un pid est de toute façon CONSTANT dans un
  processus et n'aurait pas distingué deux explosions concurrentes de la même
  coordonnée (tâches `resolveDependencies` de modules frères parallèles), qui
  partageaient donc le MÊME provisoire et se corrompaient ; (2) SÉRIALISATION par
  verrou in-process par coordonnée (motif du moteur de référence : provisoire
  unique + réutilisation du vainqueur de la course, REF-162) ; (3) AUDIT DE
  SURFACE ART (`SurfaceArtTest`) : les pools de constantes des quatre modules du
  composant engine-core (engine, api, json, client) sont balayés et toute classe
  `java.*`/`javax.*`/`jdk.*`/`sun.*` référencée absente d'android.jar ET des
  tranches lambda fait ÉCHOUER la CI — contre-essai mené : le bug réintroduit,
  le test le NOMME (`java.lang.ProcessHandle ← engine (…/AarExplodé.class)`) ;
  portée honnête : CLASSES seulement, pas les méthodes manquantes d'une classe
  présente. La référence ne connaît pas ce mur : son moteur EST une application
  Android compilée contre android.jar — la garde y est structurelle ; notre moteur
  est compilé contre le JDK de bureau, sa surface doit être auditée. Au passage :
  le message des erreurs de liaison (`SevereErrorMessages`) distingue désormais
  les DEUX familles (composant incomplet — réparable par l'assistant — OU API de
  bureau absente d'ART), le rapport v0.2.15 accusait à tort « composant
  probablement incomplet ».
- **Compose sur ART — deuxième rapport (`v0.2.16`, corrigé `v0.2.17`)** : le
  correctif ProcessHandle tient — `app:resolveDependencies` RÉUSSIT sur le moto g06
  (511 s, 56 dépendances dont 41 AAR explosés, relogements en ordre) — et le build
  meurt UNE TÂCHE plus loin : `app:processResources` par « manifeste illisible :
  http://apache.org/xml/features/disallow-doctype-decl ». `ManifestMerger` (nouveau
  de la v0.2.15) posait ce garde-fou Xerces EN DUR alors que le parseur DOM d'ART
  (KXml) lève `ParserConfigurationException(URI)` sur toute fonctionnalité inconnue —
  RÉCIDIVE EXACTE du crash POM de la v0.2.9 : le correctif v0.2.10 (`PomParser`,
  garde-fous « au mieux ») n'était PAS généralisé et la fusion de manifestes a recodé
  le piège. Même aveuglement : la JVM de test porte Xerces (qui reconnaît tout) et
  l'audit de classes v0.2.16 ne peut pas voir ce cas — `DocumentBuilderFactory`
  EXISTE sur ART, c'est son COMPORTEMENT qui tue. Correctif `v0.2.17`, trois
  mesures : (1) durcissement CENTRALISÉ dans `SafeDom` (nouveau paquet `util`) —
  DOCTYPE refusé par SCAN DU PROLOGUE en octets bruts (absolu et portable),
  garde-fous Xerces/JAXP posés UN PAR UN au mieux, résolveur d'entités vide —
  consommé par `PomParser` ET `ManifestMerger` ; le moteur de référence enveloppe
  chacune de ses `setFeature` de `runCatching` pour la même raison (REF-163), mais
  le scan est PLUS FORT : `runCatching` aurait ignoré le garde-fou, le scan refuse
  le document ; (2) SÉRIALISATION SANS `javax.xml.transform` : le rapport n'est pas
  mort si loin, mais le Transformer est peu fiable sur ART et le moteur de référence
  écrit son manifeste fusionné À LA MAIN (éléments à attributs, échappement,
  indentation stable — REF-163) — la fusion fait de même désormais ; (3) GARDE
  STRUCTURELLE `SurfaceXmlArtTest` : dans les pools de constantes des quatre modules
  du composant engine-core, seules les classes de `SafeDom` peuvent référencer les
  fabriques DOM/SAX ou porter les URI de fonctionnalités Xerces/SAX, et PERSONNE ne
  peut référencer `javax.xml.transform` ; contre-essai mené : le bug réintroduit, le
  test le NOMME (`fabrique javax.xml.parsers.DocumentBuilderFactory ← engine
  (…/FusionManifestes.class)`).
- **Compose sur ART — troisième rapport (`v0.2.17`, corrigé `v0.2.18`)** : le
  correctif DomSûr tient — le manifeste fusionné est désormais LU sur l'appareil
  (41 AAR, 3 entrées ajoutées) — et le build meurt à la LIAISON : « aapt2 a échoué
  … /merged/AndroidManifest.xml:10 — unbound prefix ». Diagnostic mené par
  REPRODUCTION LOCALE sur les manifestes RÉELS de la fermeture compose (AAR
  téléchargés, manifestes extraits, fusion exécutée sur JVM : la ligne 10 est le
  `<provider>` d'androidx.startup, porteur de `tools:node="merge"` — le manifeste
  applicatif ne déclare PAS `xmlns:tools`, et le préfixe non lié tue aapt2/expat).
  Deux pièges DORMANTS sont apparus dans la même reproduction, prêts pour le
  rapport suivant : les marqueurs `${applicationId}` (autorisés du provider
  d'androidx.startup, permission `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`
  d'androidx.core — aapt2 les passe tels quels, l'APK s'installe avec des chaînes
  littérales cassées) et le `<meta-data>` du profileinstaller, perdu par une fusion
  qui n'additionnait que les intent-filters (l'initialisateur ne s'exécuterait
  jamais). Correctif `v0.2.18`, quatre mesures : (1) les attributs d'espace de noms
  étranger (`tools:*`, `dist:*`…) sont ÉLIMINÉS à l'import — ce sont des directives
  AU FUSIONNEUR, jamais du contenu pour aapt2 (AGP ne les laisse pas dans sa sortie
  non plus), et un élément ÉTRANGER entier est écarté ; (2) `tools:node="remove"`
  est HONORÉ (sémantique AGP : l'élément est retiré de la fusion — un tel marqueur
  sert précisément à retirer ce qu'une autre bibliothèque demande) ; (3) les
  marqueurs `${clef}` sont SUBSTITUÉS dans tout le document (application comprise)
  — `applicationId` fourni (applicationId ou namespace), marqueurs du projet par
  `manifestPlaceholders`, marqueur INCONNU = erreur nette (même verdict qu'AGP :
  des autorités littérales « ${…} » cassent l'APK en silence) ; (4) le
  `<meta-data>` d'un composant CONNU fusionne par `android:name` comme les
  intent-filters. L'écrivain maison CANONISE en plus : tout attribut android sous
  le préfixe `android:` quel que soit son préfixe source, `xmlns:android` garanti
  sur la racine, et AUCUN préfixe non lié ne sort (diagnostic qui nomme le préfixe,
  pas l'« unbound prefix » d'aapt2). `--version-code/--version-name` passent
  désormais les versions du modèle à aapt2. Tests : la chaîne réelle
  startup+profileinstaller+core (manifestes Apache-2.0 d'AOSP en fixtures),
  remove, marqueur inconnu, préfixe canonique — et la reproduction locale
  rejouée : 3 ajouts, ligne 10 propre, zéro `tools:`, zéro `${`.
- **Compose sur ART — quatrième rapport (`v0.2.18`, corrigé `v0.2.19`) : la
  régression ICU des regex.** Le correctif de fusion est mort AVANT de servir :
  les TROIS exemples (`application-android`, `application-kotlin`,
  `application-compose`) tombent à `processResources` d'une
  `ExceptionInInitializerError` juste après « ressources compilées : res », sans
  le moindre message de fusion — et le rapport ne dit RIEN de la cause
  (« signalez le problème »). Reproduction sur JVM impossible A PRIORI : tout
  passe (191 tests verts à la v0.2.18, chaîne réseau complète jusqu'à l'APK
  signé). Le coupable tient en UN caractère : l'initialiseur statique de
  `ManifestMerger` compilait `"\$\{([^}]+)}"` — l'accolade fermante finale
  NON ÉCHAPPÉE. **OpenJDK tient l'accolade orpheline hors classe pour un
  littéral ; ART compile ses expressions rationnelles par ICU NATIF** (la
  façade `java.util.regex` d'Android délègue la compilation à ICU4C via
  `PatternNative.create`), et ICU la REFUSE : sa table d'états n'a AUCUNE
  transition littérale pour une accolade hors classe — l'ensemble des
  caractères littéraux y est le complément de `*?+[(){}^$|\.` — et elle
  retombe dans `errorDeath doRuleError` (`U_REGEX_RULE_SYNTAX`). Le premier
  chargement de la classe meurt donc d'un `ExceptionInInitializerError` :
  motif de la même famille que StAX (v0.2.13), ProcessHandle (v0.2.15) et
  `disallow-doctype-decl` (v0.2.17) — la JVM de bureau tolère, ART non —
  MAIS celle-ci était ATTRAPABLE sur JVM. Trois mesures : (1) l'accolade est
  ÉCHAPPÉE (`\}`) — sémantiquement identique sur les deux machines ; (2) la
  GARDE `SurfaceRegexIcuTest` audite TOUTES les regex littérales des quatre
  modules du composant engine-core (mêmes unités que `SurfaceArtTest`) contre
  la règle ICU — hors classe de caractères, une accolade doit être échappée
  ou former un quantificateur valide `{n}`/`{n,}`/`{n,m}` — avec un seuil
  plancher de sites pour que la garde crie si le scanneur se casse ;
  (3) `SevereErrorMessages` DÉPLIE désormais la CHAÎNE DES CAUSES (classe
  racine, message racine plafonné, première trame du moteur) : sur ART
  l'`ExceptionInInitializerError` n'a PAS de message, mais son exception
  portée en avait un — le rapport v0.2.18 aurait nommé
  `java.util.regex.PatternSyntaxException`, le motif fautif ET l'index tout
  seul, sans reproduction. Vérification : la référence, elle, ne tient ce mur
  que par discipline d'écriture — l'audit de ses 84 regex littérales au SHA
  épinglé montre zéro accolade orpheline (quantificateurs ou `Regex.escape()`
  uniquement), sans mécanisme qui l'impose (REF-170) ; nous, la garde
  l'impose. Suite attendue sur appareil : la fusion s'exécute ENFIN (message
  « N entrée(s) de manifeste ajoutée(s) » de retour), puis `application-android`
  et `application-kotlin` visent l'APK signé (chaîne validée sur JVM par le
  test réseau), et `application-compose` attaque `compileKotlin` — où le mur
  ANTICIPÉ des R en source (ci-dessous) attend son verdict.
- **Compose sur ART — cinquième rapport (`v0.2.19`, corrigé `v0.2.20`) : le
  plugin compilateur que la chaîne de publication n'a JAMAIS livré.** Le
  correctif ICU tient : `processResources` repasse `UP_TO_DATE` et
  `compileKotlin` démarre — 1 fichier Kotlin + 42 Java (les R des 41 AAR en
  compilation jointe), sonde Compose POSITIVE. Puis le diagnostic honnête du
  moteur : « plugin compilateur Compose introuvable — lib/compose-compiler.jar
  attendu ». Or l'appareil avait installé ses moteurs v0.2.15 → v0.2.19 SANS
  AUCUNE erreur d'installation. VÉRIFICATION OCTET PAR OCTET sur la release
  publiée : le manifeste signé v0.2.19 décrit un composant kotlin-compiler SANS
  plugin (taille 19 271 872 ≠ 19 606 962 octets réels, sommes divergentes, et
  l'empreinte du manifeste égale EXACTEMENT celle de l'archive sans plugin)
  pendant que l'archive publiée porte les DEUX jars — l'assembleur calculait
  l'entrée de manifeste AVANT d'ajouter le plugin à l'archive
  (`ajouterÀArchive`, v0.2.15). Deux défaillances en cascade, AUCUNE ne
  s'affichait : (a) un appareil SANS cache (première installation) échouait sur
  la somme de l'archive — les manifestes v0.2.15 à v0.2.19 n'ont jamais permis
  d'installation à froid du composant ; (b) un appareil AVEC cache (le moto g06,
  qui suit les versions depuis v0.2.9) servait SILENCIEUSEMENT le contenu
  périmé : l'empreinte du manifeste (sans plugin) correspondant au contenu déjà
  en cache (celui de v0.2.14), le téléchargement — et sa vérification de somme
  — n'avait JAMAIS lieu, et le bouton Réparer re-servait le même cache
  indéfiniment. Le plugin manque donc depuis la v0.2.15, invisible tant
  qu'aucune tâche n'exigeait le compilateur Kotlin sur l'appareil. Correctif
  `v0.2.20`, STRUCTUREL : (1) empaquetage en une seule passe — le jar du plugin
  est dexé AVANT l'assemblage du composant et embarqué dans la même écriture
  atomique (`zipFiles`) ; l'ajouteur tardif d'entrée est SUPPRIMÉ (une
  archive déclarée au manifeste n'est plus modifiable après coup : l'erreur
  d'ordre ne peut plus se réécrire) ; l'entrée de manifeste est calculée sur
  l'archive FINALE ; (2) garde-fou installateur `verifyFingerprint` — toute
  archive téléchargée dont l'empreinte de contenu diverge du manifeste signé est
  REFUSÉE nommément AVANT extraction (état intact) : une chaîne de publication
  incohérente casse désormais à l'installation sur TOUT appareil, pas
  seulement ceux qui n'ont pas de cache ; (3) test de régression de cohérence
  manifeste ↔ archive publiée (taille, somme, empreinte couvrant le plugin —
  l'empreinte du contenu sans plugin doit DIFFÉRER de celle du manifeste).
  Leçon consignée, miroir de la leçon v0.2.11 (« une simulation doit reproduire
  la convention du packaging ») : les tests du packager éprouvaient
  `packJarDexed` et le garde-fou `verifyPluginComposed` EN ISOLATION —
  aucun ne confrontait l'entrée de manifeste à l'archive réellement produite ;
  désormais le test de cohérence cloue les trois valeurs (taille, somme,
  empreinte) à l'archive publiée. Conséquence de la correction : l'empreinte du
  composant change (le contenu a réellement changé), chaque appareil
  re-télécharge kotlin-compiler UNE fois (~19,6 Mo) ; les entrées de cache
  périmées (empreintes sans plugin) ne servent plus jamais — elles occupent de
  l'espace jusqu'à la purge explicite du cache.
- **Génération de code à la AGP (`v0.2.18`)** : `generateBuildConfig` et
  `generateViewBinding` sont LIVRÉS, opt-in par `buildFeatures` (position d'AGP 8 :
  un projet qui n'a rien demandé n'obtient pas de classes surprises). BuildConfig
  : `DEBUG` (par `Boolean.parseBoolean`, pas replié — comme AGP), `APPLICATION_ID`
  ou `LIBRARY_PACKAGE_NAME`, `BUILD_TYPE`, `VERSION_CODE`/`VERSION_NAME`
  (application), puis les `buildConfigFields` du projet (expression Java verbatim,
  sémantique `buildConfigField` d'AGP) ; la source est une fonction PURE du modèle
  — l'empreinte de la tâche est le texte lui-même. ViewBinding : une classe
  `<namespace>.databinding.<Layout>Binding` par layout (union des ids des variantes
  de configuration, `tools:viewBindingIgnore`, include du module → liaison incluse,
  balises résolues comme l'inflater, `<merge>` → racine View) — du Java COMPILABLE
  (champs typés, `inflate`/`bind` avec contrôle de présence, `getRoot` covariant,
  interface `androidx.viewbinding.ViewBinding`) ; le runtime
  `androidx.databinding:viewbinding` est AJOUTÉ à la résolution comme AGP le fait
  (8.13.2 épinglée, sauf déclaration explicite du projet qui gagne). Les sources
  générées rejoignent le chemin des DEUX compilateurs (compilation jointe Kotlin
  comprise) ET l'empreinte de `compileJava` (v0.2.18 : les racines générées
  participent à l'empreinte PAR LEUR CONTENU — un BuildConfig modifié ou un layout
  renommé recompile le module, l'oracle ne voit que les entrées déclarées).
  ViewBinding reste refusé nettement pour une `android-library` (chaîne de
  ressources non livrée) ; BuildConfig y est admis (`LIBRARY_PACKAGE_NAME`). Hors
  périmètre : DataBinding (le double XML de layout — jamais demandé à ce jour),
  ViewStubProxy (le champ ViewStub garde le type brut — compilable, sans
  re-liaison automatique à l'inflation).
- **Room, Hilt et processeurs d'annotations — position `v0.4.5`** : KSP
  S'EXÉCUTE (tâche `<module>:kspKotlin`, D-28) et HILT AUSSI (tâche
  `<module>:rewriteHilt`, D-29) ; kapt reste NON livré (il exige
  le pipeline APT de javac et des
  stubs, lourd sur appareil — la référence a tranché pareil, REF-167). Le chemin de
  la référence est documenté et PARTIELLEMENT prouvé : KSP2 par l'entrée
  programmatique `KotlinSymbolProcessing` (tourne comme un appel de bibliothèque),
  « thin KSP » de ~776 Ko extrait du runner officiel et monté sur l'Analysis API
  déjà embarquée (Room 2.8.4 réel exécuté sur JVM), processeurs bénis livrés DANS
  l'APK (le dexage à l'exécution d'un jar téléchargé violerait la politique Play
  de chargement dynamique — leur chargement par `DexClassLoader` est retiré du
  code). Les
  dépendances `ksp`/`kapt` des scripts Gradle importés sont aujourd'hui écartées
  avec AVERTISSEMENT (« dépendance non reconnue » — l'import statique ne connaît
  que les portées Forge). **v0.4.3 (épreuve réelle du 2026-12-04, D-27)** :
  l'import les RECONNAÎT désormais (`kaptProcessors` au modèle, avertissement
  localisé qui dit le mur) et la compilation du module échoue d'un DIAGNOSTIC
  HONNÊTE qui cite les processeurs — jamais d'un mur de références non
  résolues ; `annotationProcessor` (Java), lui, S'EXÉCUTE (passeur
  `/apt-runner.jar` chargé par réflexion, sources générées sous
  `build/<module>/generated/sources/annotations/`, testé par un vrai processeur
  hors ligne + l'exemple `application-moderne` : Room et Dagger en Java,
  jusqu'à l'APK signé). Le mur de l'appareil : l'API `java.compiler` est
  absente du runtime Android — l'apt s'exécute sur la JVM de développement,
  le précontrôle le dit ; l'apt SUR l'appareil suivra le composant thin-KSP
  ci-dessus (servir l'API + les processeurs dexés, même architecture de
  passeur). **v0.4.4 (D-28)** : KSP s'exécute pareillement sur la JVM de
  développement (tâche `<module>:kspKotlin`, frontal autonome KSP2 chargé par
  réflexion, sources générées dans la compilation jointe — exemple
  `kotlin-ksp` : Room 2.7.0 Kotlin jusqu'à l'APK signé). **v0.4.5 (D-29)** :
  le composant `ksp` (frontal dexé, `lib/ksp.jar`) est PUBLIÉ — la tâche KSP
  de l'appareil installé y localise le frontal (la sonde par classe ne voit
  pas un jar dexé : ses entrées `.class` ont disparu au dexage — le moteur
  localise le FICHIER par convention, chargé par délégation parente) ; le
  mur suivit est celui des PROCESSEURS téléchargés (les octets `.class` d'un
  jar ne se définissent pas sur ART — message honnête ; la liste bénie des
  processeurs dexés à l'avance est le suivi, motif de la référence) ; Hilt
  S'EXÉCUTE (exemple `kotlin-hilt` : hilt-compiler 2.56.2 VRAI jusqu'à l'APK
  signé — la réécriture post-compilation livrée, l'option promise tenue PAR
  le moteur, la valeur d'annotation posée au descripteur, l'original JAMAIS
  réécrit en place) ; le frontal monte en 2.1.10-1.0.31 : la ligne 2.0.21 ne
  rendait PAS les fichiers générés au tour N visibles aux requêtes de
  PAQUET du tour N+1 (mesuré : la racine agrégée `_App` jamais lue, le
  composant `DaggerApp_HiltComponents_SingletonC` jamais généré). Restent :
  la liste bénie dexée des processeurs, le thin-KSP sur l'Analysis API
  embarquée (le frontal entier ~59 Mo est encore le composant), le test ART
  dédié, `kspTest` signalé non exécuté.
- **Configuration du moteur — surface `v0.2.18`** : le modèle déclaratif porte
  les réglages que Gradle met dans les scripts, et l'import les y reporte :
  `javaRelease` PAR MODULE (niveau Java d'ECJ `--release` ET cible JVM de
  kotlinc `-jvm-target` ; défaut 17 ; importé depuis
  `compileOptions.sourceCompatibility` — `VERSION_1_8` → 8), versions
  d'application (`versionCode`/`versionName`, passées à aapt2 et BuildConfig),
  identifiant (`applicationId`, sinon le namespace), marqueurs de manifeste,
  fonctionnalités de génération et champs BuildConfig. La position de la
  référence est plus riche (niveau de langage injecté selon l'hôte — 17 sur
  bureau, 8 sur l'appareil ; module.toml persistant éditable depuis les
  réglages, REF-169) : notre défaut uniforme 17 EST valide sur ART depuis que
  d8 désucre les constructions modernes, et le choix 8 reste disponible par
  module. Hors périmètre : `kotlinOptions.jvmTarget` distinct du niveau Java
  (notre modèle n'a QU'UNE cible — un module qui les sépare dans Gradle est
  importé au niveau `compileOptions`, écart consigné), `targetCompatibility`
  (suivie de `sourceCompatibility` dans les faits AGP).
- **Risque ANTICIPÉ compose : les R en SOURCE (REF-065/REF-165)** — le moteur de
  référence a frappé le mur avant nous : avec `--extra-packages` sur la fermeture
  compose (41 paquets), aapt2 émet des R.java par MILLIONS de lignes et ECJ en
  processus OOM sur le tas borné de l'appareil ; leur réponse est le R en BYTECODE
  (`R.jar`, AGP fait pareil). Notre `compileKotlin` appareil approche ce mur
  (compilation jointe qui PARSE les R.java des 41 paquets). Deux issues, à
  décider sur le prochain rapport : ne passer au `compileKotlin` que les R.java du
  module (les R des bibliothèques par le CLASSPATH — kotlinc les lit depuis les
  .class du jar, jamais en source), ou générer le R en bytecode comme la
  référence. Consigné, pas tranché : la dépense ne se justifie que si le mur est
  constaté sur appareil.
- **Audit ART des composants distribués (v0.2.6)** — mêmes outils d'audit que pour ECJ
  (lecture des pools de constantes) : `apksig` **propre** (0 classe référencée absente
  d'ART) ; `r8` en porte **4**, toutes hors du chemin D8 du dexage simple que Forge
  exécute sur l'appareil : `sun.misc.Unsafe` (5 classes internes — la classe existe dans
  le runtime Android, cachée), `javax.xml.stream` (rétrécisseur de ressources R8, jamais
  appelé : Forge ne minifie pas ; depuis la `v0.2.14` le composant kotlin-compiler porte
  StAX pour le COMPILATEUR — le dexeur, lui, continue de s'en passer tant qu'on ne
  minifie pas) et `com.sun.management.HotSpotDiagnosticMXBean`
  (diagnostics HotSpot, inexistants sur ART). Ces portes se refermeront si le pipeline
  Android sur appareil en touche une — à reprendre dans la trace de tout échec
  `app:dex` sur ART ; aucune action avant cela.
- **Watchdog des sous-processus (D-09, constat S-8)** : pas encore implémenté. Précision
  après l'étape 8 : ECJ compile **en processus** (aucun sous-processus à surveiller) ; le
  watchdog et le registre des enfants viennent donc avec l'étape 10 (aapt2 natif). L'annulation
  des threads est, elle, en place et testée.
- **Écarts assumés avec le moteur de référence** (voir la section « Comparaison après
  implémentation » de [`REFERENCES.md`](REFERENCES.md)) : pas de `mustRunAfter`/
  `mustRunBefore`, pas de statut `NO-SOURCE`, pas d'arêtes inférées producteur→consommateur
  (refus délibéré, constat C-5) — les pipelines livrés n'en ont pas eu besoin.
- **Le serveur de build réel est câblé depuis l'étape 8** : `EngineMain` lance par défaut le
  `BuildEngineServer` (modèle `forge.json` → pipeline → graphe → exécuteur → trames) ; le moteur
  factice reste accessible par l'option `--fake` (tests de contrat du canal).
- **Éditeur/gestion de projets dans la coquille** : minimal — état du moteur,
  assistant d'installation, import des exemples embarqués, écran de build. Un
  véritable éditeur (création de projets, import depuis le stockage partagé,
  arborescence) reste à construire ; les exemples embarqués rendent le premier build
  immédiat sans aucune permission.
- **Licence de Forge choisie : Apache-2.0** (décision propriétaire du 2026-11-20, appliquée
  au dépôt entier — fichier `LICENSE` ; voir `distribution.md` §7 pour les notices des
  dépendances embarquées, dont la génération reste à produire à la publication).
- **Clé de signature de manifeste** : **générée et épinglée** (étape 12) — clé
  publique dans `ForgeKeys` (coquille, test de format), clé privée en jeton CI
  `FORGE_MANIFEST_KEY` (posé le 2026-11-20 par l'API GitHub, jamais versionnée) ;
  la rotation reste à documenter opérationnellement (`distribution.md` §4).
- **Redistribution de `android.jar` et du binaire `aapt2`** : `platform-34` (android.jar
  du SDK) est publié depuis `v0.2.7` et `aapt2-arm64-v8a` depuis `v0.2.8` — prébuilt
  Android du projet ReVanced/aapt2 (redistribution validée le 2026-11-20 : source AOSP
  Apache-2.0, pratique établie des IDE sur appareil — la référence embarque ce même
  prébuilt dans son APK). Le binaire x86_64 des build-tools Google ne quitte jamais la
  chaîne (développement et tests JVM seulement) ; `android.jar` sert au DEXAGE côté
  publication ET est redistribué comme composant de compilation.
- **Stabilité CI — flocons résolus le 2026-11-20** (échecs intermittents des étapes
  8-13 sur GitHub Actions, reproduits localement en boucle ~1/25) : deux causes
  racines, toutes deux corrigées. (1) Le serveur de build écrivait ses trames depuis
  plusieurs threads dont les files de tâches, éphémères : `PipedInputStream` lève
  « Write end dead » dès que le dernier écrivain du tube meurt — tout le canal passe
  désormais par un fil rédacteur unique et durable (file FIFO, ordre d'émission
  préservé, vidange à l'arrêt). (2) L'exécuteur laissait mourir silencieusement un
  runnable écroulé hors de ses zones protégées (le `Future` avalait l'exception :
  comptage rompu, sous-graphe jamais soumis, build fini sans tâche fautive) — un
  filet de sécurité convertit désormais tout throwable résiduel en échec propre
  (état FAILED, tâche fautive, dépendants bloqués) et `finish` est idempotent ;
  les enregistreurs des tests, appelés depuis les threads du pool, utilisent des
  collections concurrentes. Validation : 85 exécutions de la suite complète sans
  échec (contre ~1 échec sur 20 avant correctifs).
- **CI rouge v0.2.11 — alignement de version oublié, corrigé le 2026-11-21** : la bump
  `v0.2.11` (`4f618c5`) a mis à jour les `build.gradle` des six modules mais a oublié
  `EngineVersion.CURRENT` (resté `"0.2.10"`) — le test de chargement `EngineSessionTest`
  cherche le jar du moteur PAR NOM (`engine-<CURRENT>.jar`) sur le classpath de test
  et ne trouvait que `engine-0.2.11.jar` : 2 tests sur 18 rouges sur GitHub Actions
  (étape « Tests de la coquille », run `44859033060`), alors que la suite locale
  paraissait verte (`UP-TO-DATE` d'un cache antérieur — repris avec
  `--rerun-tasks` pour reproduire). Le même oubli dans l'étape release de la CI
  (classpath en dur `setup-0.2.10.jar` → cassait la prochaine étiquette) est
  éliminé à la racine : la version des jars y est DÉRIVÉE d'`EngineVersion.java`
  (même constante que les tests, `sed` + garde d'existence, échec nommé sinon) —
  plus rien à mettre à jour dans la CI lors d'une bump. Leçon consignée : la bump
  de version touche SIX `build.gradle` + `EngineVersion.java` + `versionCode`/
  `versionName` de la coquille ; les tests locaux cache-chaud ne prouvent rien
  après un changement de version, `--rerun-tasks` s'impose.

## Hypothèses retenues (Phases 0-3)

1. **`targetSdk 28`** pour la coquille (D-04) : préserve l'exécution des binaires
   téléchargés depuis le stockage privé ; cohérent avec une distribution hors magasin.
2. **Transport stdio + VM enfant** (D-01) : remplacé par `DexClassLoader` + tubes si un
   appareil bloque `app_process` — seul le lanceur change.
3. **ECDSA P-256** pour la signature du manifeste : Ed25519 n'est disponible qu'à partir
   de l'API 33, hors de notre `minSdk` 28.
4. **Le moteur est pur Java** : aucune API Android dans `engine/`, `client/`, `setup/`,
   `api/` — paramètres d'environnement injectés par la coquille.
5. **Répertoire de travail du moteur de référence** : cloné hors du dépôt, SHA épinglé
   `1b1a3052168a52f38a91ea03c87831a0d94c1fff`, jamais copié ni référencé hors de
   `docs/REFERENCES.md`.

## Procédure de test sur appareil (v0.2.11)

La chaîne est testable de bout en bout depuis la publication `v0.2.11` (la `v0.2.3`
compilait encore son premier projet Java en échec : ressources d'ECJ perdues au
dexage, `Can't find bundle … locale fr_HT` — corrigé en `v0.2.4` ; le code de
sortie du moteur est honnête depuis la `v0.2.5` ; le crash `SourceVersion` sur
ART — API `java.compiler` absente d'Android — est corrigé en `v0.2.6` ;
`v0.2.7` corrige l'échec « The type java.lang.Object cannot be resolved »
(plate-forme `platform-34` publiée, compilation sans image, tranches lambda,
correctif varargs) ; `v0.2.8` publie `aapt2-arm64-v8a` et porte le verdict final
dans le journal du build ; `v0.2.9` ajoute l'économie de données (cache par
empreinte de contenu — la mise à jour depuis `v0.2.8` ne re-télécharge PAS
platform-34 ni aapt2), la clé de signature de débogage en pur Java (le crash
keytool d'ART — rapport `v0.2.8`, `app:signApk` — est corrigé) et le composant
`kotlin-compiler`, expérimental sur ART ; `v0.2.10` corrige le parseur POM sur
ART (crash Xerces du rapport `v0.2.9`, première résolution Maven d'un build
appareil) ; `v0.2.11` corrige le premier `compileKotlin` sur ART (crash
`PathUtil` du rapport `v0.2.10`, le jar dexé ne porte plus d'entrées `.class` —
maison et racine de configuration posées par arguments publics, stdlib par Maven,
compilation jointe, Android+Kotlin admis) ; `v0.2.14` sert StAX et la surface
javax au compilateur sur ART (crash `XMLStreamException` du rapport `v0.2.13`) :

1. **Installer la coquille** : APK signé de la clé d'essai joint à la version GitHub
   `v0.2.11` (`app-debug.apk`), installation par chargement latéral (autoriser les
   sources inconnues). Les versions de test successives s'installent l'une sur
   l'autre (clé d'essai stable, jetons CI) ; une installation antérieure signée
   autrement (clé de débogage éphémère d'un exécutant, comme l'APK d'artefact des
   builds de branche) doit d'abord être désinstallée. Une `v0.2.1`-`v0.2.9` déjà
   installée se met à jour directement par-dessus. Une `v0.2.10` déjà installée se met à jour
   par-dessus (seul le cœur, ~0,1 Mo, passe par le réseau — voir l'étape suivante).
2. **Mettre à jour le moteur** : section *Installation du moteur* — *Charger le
   manifeste* puis *Réinstaller (mise à jour ou réparation)* : les composants de la
   `v0.2.14` remplacent ceux des versions antérieures — le cache par empreinte de
   contenu (économies de données, `v0.2.9`) fait que seuls les composants au contenu
   RÉELLEMENT changé passent par le réseau : la mise à jour `v0.2.13` → `v0.2.14`
   ne re-télécharge que le cœur (~0,1 Mo — le moteur n'a pas bougé d'API) et le
   `kotlin-compiler` (~19,3 Mo — StAX et surface javax y vivent désormais), car
   `java-compiler`, `dexer` et `signer` sont de contenu IDENTIQUE
   (même empreinte → liaison locale, aucun octet), et `platform-34`/`aapt2` résident sur
   la release pérenne « outils » (empreinte inchangée `34.0.0.dba22cde`). Le composant
   `kotlin-compiler` (~19,3 Mo, 6 dex, expérimental sur ART) est proposé depuis la
   `v0.2.9`. Rappels : le journal du build porte son verdict final depuis la
   `v0.2.8` ; la `v0.2.7` avait apporté `platform-34` (~24 Mo, android.jar) et le
   chemin de compilation sans image ; la `v0.2.6` l'API `java.compiler` pour ART,
   la `v0.2.4` le correctif des ressources, la `v0.2.5` le client au code de
   sortie auto-guéri.
3. **Construire l'exemple Java** : bouton *Importer les projets d'exemple* (stockage
   privé, aucune permission), puis *Construire* — le moteur démarre dans son propre
   processus (`app_process`, tas dédié), ECJ compile sur ART, les jar sortent dans
   `<projet>/build/`. Un second build doit être presque entièrement *à jour*
   (incrémentalité par empreintes). Depuis la `v0.2.2`, le moteur du build
   précédent est arrêté avant chaque lancement et à la fin du build (plus de VM
   oisives qui s'accumulent). **Validé sur appareil le 2026-11-20** (`v0.2.7`) :
   l'exemple `multi-modules-java` construit de bout en bout — attention, la
   réimportation des exemples EFFACE sorties, empreintes et traces du projet.
4. **Construire l'exemple Android** : même parcours avec le chemin
   `application-android` — premier passage COMPLET de la chaîne Android sur ART
   (`processResources` par le binaire `aapt2` du composant, `compileJava` avec les R
   générées, `dex` par d8 en processus, `packageApk`, `signApk`), puis bouton
   *Installer l'APK* sur l'artefact produit. **VALIDÉ DE BOUT EN BOUT** (rapport
   `v0.2.9` du 2026-11-21) : les 9 tâches réussissent en 3155 ms, `signApk` compris —
   APK signé v1+v2, la clé de débogage en pur Java tient sur ART (le crash keytool
   de la `v0.2.8` est bien mort). Le point restant est le bouton *Installer l'APK*
   (PackageInstaller) : premier test réel d'installation de l'APK produit.
5. **Construire l'exemple Kotlin** : même parcours avec le chemin
   `kotlin-simple` — exige le composant `kotlin-compiler` (assistant, ~19,3 Mo ; si la
   `v0.2.13` était installée, SEUL le nouveau composant passe par le réseau — le cœur
   et les autres composants gardent leur empreinte ou changent de ~0,1 Mo).
   Le module `kalc` mélange Kotlin (`src/main/kotlin`) et Java (`src/main/java`) : la
   chaîne est `resolveDependencies` (télécharge `kotlin-stdlib` depuis Maven
   Central — corrigé sur ART en `v0.2.10`) → `compileKotlin` (crash `PathUtil`
   corrigé en `v0.2.11`, crash `copyMemory` par ombre en `v0.2.13`, crash
   `XMLStreamException` par StAX embarqué en `v0.2.14` : l'API JSR-173 standalone,
   l'implémentation aalto et la surface javax `Icon`/`Notification*` vivent dans le
   composant, avec les shims `SwingUtilities`/`jdk.jfr` — compilation JOINTE, le
   Kotlin voit le Java du module) → `compileJava` → `jar`. **État `v0.2.14` :
   correctifs validés sur JVM, ART simulé et simulation StAX dédiée — LE PREMIER
   `compileKotlin` RÉEL sur ART est le point à
   observer** (premier chargement des 6 dex du compilateur dans le tas moteur de
   512 Mo, second build dans le même processus) ; tout échec ici reste précieux :
   joindre le rapport (journal du moteur, trace JSON).
6. **Construire l'exemple Android Kotlin** : même parcours avec le chemin
   `application-kotlin` (nouveau, `v0.2.11`) — application Android écrite en
   Kotlin : activité Kotlin + objet Kotlin + classe Java visitant l'objet + module
   `core` Java + `kotlin-stdlib` en dépendance Maven (résolue puis DEXÉE dans
   l'APK). La chaîne complète `resolveDependencies` → `processResources` →
   `compileKotlin` (R joint) → `compileJava` → `dex` → `packageApk` → `signApk`
   est VALIDÉE sur JVM (10 tâches, APK signé v1+v2 vérifié) ; sur ART, elle suit
   le sort du point précédent (même compilateur, mêmes arguments).
7. **En cas de problème (débogage)** : bouton *Copier les journaux* (presse-papiers)
   ou *Partager* (courriel, notes…) — le rapport contient le contexte (versions,
   appareil, projet), le journal du build (qui porte son verdict final depuis la
   `v0.2.8`), le **journal du moteur** (stderr capturé
   en continu : la seule trace qui survit à une mort brutale du processus), les
   **écroulements de la coquille** (depuis `v0.2.3` : piles d'appels des exceptions
   non attrapées, écrites dans un journal borné avant la fermeture du processus —
   un « force close » laisse donc sa trace) et la dernière trace JSON. Si le moteur
   meurt en cours de build, le journal affiché reçoit automatiquement le **code de
   sortie** (0 = propre ; -9 ou 137 = tué par le signal 9, typiquement le tueur de
   mémoire du système face à des VM oisives — corrigé en `v0.2.2` ; positif = échec
   interne, la trace stderr dit lequel) et les dernières lignes de stderr. C'est ce
   rapport qu'il faut joindre à tout ticket.

Points observés par ce test : lancement `app_process` avec `CLASSPATH` (D-01),
jars dexés en lecture seule, tueur de processus Android 12+ (D-02). Le premier
`exec` du binaire `aapt2` téléchargé (W^X, D-04) est VALIDÉ (`v0.2.8`, rapport du
2026-11-21), la chaîne complète jusqu'à l'APK signé v1+v2 est VALIDÉE (`v0.2.9`,
rapport du 2026-11-21) ; restent observables : l'installation par PackageInstaller,
l'économie de données des mises à jour (message « déjà téléchargé — aucun octet »,
Mo évités) et le premier `compileKotlin` RÉEL sur ART (correctifs `v0.2.11`-`v0.2.14` :
maison/racine, ombre `Unsafe`, StAX et surface javax — JVM, ART simulé et simulation
StAX dédiée verts ; voir les inconnues listées dans « Manques »).

## Prochaines étapes (après la Phase 4)

0. **i18n du modèle (suite de D-26)** — **FAIT en `v0.4.21`** (chantier
   lancé à la demande du terrain le 2026-12-11) : la langue des sorties du
   moteur est un argument depuis `v0.4.2` (protocole 8 : catalogue
   `Texts`, français/anglais, fichiers d'or des deux langues). Le lot
   dédié est livré : les AVERTISSEMENTS D'IMPORT du modèle (les 86 sites
   d'émission de `GradleModelBuilder` — plugins, dépôts, dépendances,
   processeurs, catalogues, sourceSets, buildTypes, android, features,
   placeholders, constructions — plus les 3 du chargeur) et les
   EXCEPTIONS de validation (`ModelCodec` : les 27 lancements + les six
   rendus de type trouvé, `GradleModelBuilder` : les refus d'import) se
   composent dans la langue du build. Le câblage : `GradleModelBuilder`
   porte un `Texts` (`on(racine, texts)`), `ImportGradle.importWarned`
   et `ModelCodec.parse/read` gagnent leurs surcharges localisées (les
   anciennes restent françaises — la compatibilité des or), la CLÉ DU
   CACHE DÉRIVÉ comprend la langue (un build anglais ne relit pas des
   avertissements écrits en français), et le banc `ImportLangueTest`
   prouve qu'un même projet bavard parle chaque langue SEULE — aucune
   trace accentuée dans le rapport anglais, le champ fautif reste cité
   tel quel dans les exceptions.
1. **Vérification sur appareil réel (ART)** — le build Java complet est validé
   (`multi-modules-java`, `v0.2.7`, rapports du 2026-11-20 ; re-confirmé `v0.2.8`,
   801 ms) et **la chaîne Android complète est validée jusqu'à l'APK signé**
   (`v0.2.9`, rapport du 2026-11-21 : 9 tâches, 3155 ms, `signApk` compris — la clé
   en pur Java tient sur ART). Restent : l'installation PackageInstaller de l'APK
   produit, le tueur de processus Android 12+ (D-02) et la VALIDATION APPAREIL du
   `compileKotlin` corrigé (la boucle empirique a fait tomber les murs
   successifs — `PathUtil` v0.2.11, maison posée v0.2.12, `copyMemory` v0.2.13
   par ombre, StAX + surface javax v0.2.14 — chaque correctif validé sur JVM,
   ART simulé et, depuis la v0.2.14, simulation StAX dédiée ; sur
   l'appareil : `kotlin-simple` puis `application-kotlin`, premier ET second build).
   Chaque échec restant se lira dans un
   rapport qui classe les erreurs graves par famille depuis la `v0.2.6` et dont le
   journal porte le verdict final depuis la `v0.2.8` ; les mises à jour successives
   permettent aussi de constater l'économie de données (seul le contenu changé
   passe par le réseau).
2. **Prébuilt `aapt2` ANDROID** — **FAIT en `v0.2.8`** : le composant
   `aapt2-arm64-v8a` est publié (prébuilt du projet ReVanced/aapt2, source AOSP
   Apache-2.0, segments LOAD alignés 16 Ko — la construction AOSP dédiée envisagée
   n'est plus nécessaire ; validation de redistribution dans `distribution.md` §7).
   Les autres ABI (armeabi-v7a, x86, x86_64) suivront à la demande — même source,
   même chaîne CI.
3. **Feuille de route langages — Kotlin, Compose, multiplate-forme** (état :
   Kotlin LIVRÉ sur JVM en `v0.2.9` — modules `java-library`, mixte Java/Kotlin,
   composant `kotlin-compiler` publié EXPÉRIMENTAL sur ART ; la référence prouve
   chaque maillon, voir REF-130..136 et REF-145 ; `v0.2.11` corrige le premier
   `compileKotlin` sur ART, livre la compilation jointe et admet Android+Kotlin) :
   - *Kotlin (cibles JVM/Android)* — **FAIT pour la cible JVM en `v0.2.9`** (composant
     dexé multi-dex de ~19 Mo : `kotlin-compiler-embeddable`
     2.0.21 + dépendances runtime de son POM — l'embarquable seul meurt par
     `NoClassDefFoundError` coroutines ; tâche `compileKotlin` avant `compileJava`,
     même répertoire de classes ; stdlib de compilation par le classpath du moteur
     (JVM) ou en dépendance Maven du module (appareil) ; exemple `kotlin-simple`).
     L'AUDIT ART dédié est MENÉ en `v0.2.11` (lecture du bytecode : deux
     auto-localisations neutralisées par arguments publics — `-kotlin-home`,
     `-Xintellij-plugin-root` — SANS les passes bytecode de la référence
     REF-133/135, le jar dexé conservant sa configuration d'extensions) ; la
     compilation jointe Kotlin→Java du même module est LIVRÉE (les deux sens,
     `R.java` compris) ; le câblage Android+Kotlin est LIVRÉ (`application` et
     `android-library`, exemple `application-kotlin` validé sur JVM jusqu'à l'APK
     signé). Restent : la validation APPAREIL des trois (voir le point 1),
     l'incrémental fin (REF-131/REF-132), puis KSP plutôt que KAPT pour Room/Hilt
     (choix de la référence
     également ; les processeurs d'annotations sont désactivés, parité Java). La
     bibliothèque standard et les coroutines passent par le résolveur Maven livré.
   - *Compose* : **LIVRÉ sur JVM en `v0.2.15`, EXPÉRIMENTAL sur ART** (voir la
     ligne « Post-4 — Compose » du tableau) : plugin compilateur dexé dans le
     composant kotlin-compiler (`lib/compose-compiler.jar`, `-Xplugin=`,
     activation par sonde `Composable.class` — REF-136), résolution des
     bibliothèques `androidx.compose.*` par les métadonnées Gradle (REF-159),
     AAR explosés (classes/res/assets/manifestes — REF-157/158), R des
     bibliothèques par `--extra-packages` (REF-160), entrées non dexables
     écartées (REF-161) ; exemple `application-compose`. Les marqueurs `tools:`
     du fusionneur et les placeholders `${applicationId}` sont LIVRÉS en
     `v0.2.18` (constat du rapport appareil `v0.2.17` — voir la section
     dédiée). La LIAISON est validée sur appareil (rapport `v0.2.19` :
     `processResources` `UP_TO_DATE`, `compileKotlin` démarre — le plugin
     compilateur, absent de l'appareil par le vice de publication corrigé en
     `v0.2.20` — voir le constat dédié —, est désormais servi). Restent : la
     validation APPAREIL de `compileKotlin` complet (risque R en source
     consigné), et à la demande — `jni/` des
     AAR (bibliothèques natives, non exigé par compose). La prévisualisation à
     l'édition relève de la coquille, pas du moteur.
   - *Kotlin Multiplateforme* : les cibles Android/JVM seront couvertes par le travail
     Kotlin ci-dessus ; les cibles **native** (chaîne LLVM complète, hors de portée
     d'un moteur embarqué) et **JS** (chaîne Node) ne sont PAS prévues sur appareil.
     Un projet KMP se construirait sur ses cibles Android/JVM uniquement — écart à
     assumer explicitement dans le modèle (la référence importe KMP une cible à la
     fois, REF-145 ; son pliage des ensembles de sources `dependsOn` et son option
     `-Xcommon-sources` pour expect/actual sont le modèle à suivre le jour venu).
4. **Signature de production** de la coquille (clé d'essai stable aujourd'hui,
   jetons CI — les APK de test successifs s'installent l'un sur l'autre ; la clé de
   production et sa rotation restent à produire) et génération des notices de
   licences des dépendances embarquées (§7).
5. Améliorations priorisées restantes du registre de la conception : A-8 (cache de
   sorties par contenu), A-9 (ressources incrémentales par fichier), A-10 (empreintes
   d'ABI), AAR, multidex.
6. Éditeur/gestion de projets dans la coquille (création, import, arborescence).
7. Premier benchmark sur projet Android complet sur appareil.

## Feuille de route d'amélioration — chantier 0 : banc de performances (2026-12-06)

Le chantier 0 de la feuille de route est livré : le banc mesure avant qu'on
optimise.

- **Livré** : module `:bench` (une seule commande, `bench/README.md`),
  scénarios S1..S7 scriptés sur cinq projets d'exemples, compteurs dans la
  trace JSON (format v2 — `recompiledFiles`, `classesRedexees`,
  `seauxReconstruits`/`seauxRepris`), mesure mémoire par lecture `/proc`
  (pic RSS du moteur par scénario, pics propres des enfants), rapports
  `bench/results/<date>-<appareil>.{md,json}` comparables, valeurs de
  départ dans [`performances.md`](performances.md).
- **CI** : job `bench` (S2-S5 sur `multi-modules-java` et `kotlin-hilt` à
  chaque poussée) contre la référence `bench/results/reference-ci.json`
  (alerte au-delà de 20 % ET au-delà d'un plancher ABSOLU de 400 ms — le
  constat du 2026-12-06 : S3 multi-modules-java a rendu 60, 141, 154 puis
  246 ms d'un run à l'autre SUR LE MÊME code, la variance d'un exécutant
  partagé dépassait la tolérance relative sur les scénarios courts) ; la
  référence se régénère sur le matériel de la
  CI par le job manuel `bench-baseline` (workflow `bench-baseline.yml`) —
  jamais sur la machine d'un développeur.
- **Bogues tombés au passage** :
  - *d8 écrivait sur stdout* (`Info: Stripped invalid locals information…`
    dès qu'il dexe des classes Kotlin aux tables locales invalides —
    kotlinx-coroutines, donc tout build Compose) : les octets bruts
    corrompaient le canal du protocole, le build mourait côté coquille, le
    moteur continuait seul. Correctif : `EngineMain` capture le canal puis
    détourne `System.out` vers stderr ; test de régression
    `EngineStdoutGuardTest` (build Android complet, moteur en VM séparée,
    dépendance coroutines). Aucun test ne l'avait vu : aucun ne faisait un
    build réel À TRAVERS le canal.
  - *le compte de « reprises » du dexage annonçait toujours zéro* :
    `DexTask` lisait une sentinelle au mauvais nom (` .seau-complet ` contre
    ` .bucket-complete `) ; `bucketOfDetaille` dit maintenant
    reconstruit/repris, et les compteurs mesurent le travail réel.
- **Limites assumées** :
  - la première exécution du banc SUR APPAREIL (dexé, lancé par
    `app_process`, pilotage `DeviceVmLauncher`) reste à faire — le banc est
    pur Java et ART-compatible, la procédure est décrite dans
    `bench/README.md` ; les valeurs appareil de `performances.md` suivront ;
  - `sommePicsEnfantsMo` est une borne haute (deux enfants successifs
    s'additionnent même s'ils n'ont jamais cohabité) — la sémantique est
    écrite dans chaque rapport ;
  - la machine `dev-jvm` des valeurs de départ est un conteneur de
    développement : ses valeurs absolues ne se comparent qu'entre elles.

## Feuille de route d'amélioration — chantier 5 : banc de fidélité (2026-12-06)

Le chantier 5 est livré : le taux de compatibilité avec Gradle se MESURE.

- **Livré** : module `:fidelity` (pipeline clone→Gradle→Forge→comparer→classer,
  une seule commande, voir `fidelity/README.md` s'il existe et l'aide de
  `FidelityMain`), corpus de 34 projets open source FIGÉS au commit
  (`fidelity/corpus.yml`, épinglés le 2026-12-05), comparaison d'APK sur cinq
  axes (`fidelity/compare` — lecteur dex maison, dumps aapt2 normalisés,
  empreintes hors signatures), classement
  IDENTIQUE/ÉQUIVALENT/ÉCART/NON_PRIS_EN_CHARGE_SIGNALÉ/ÉCHEC/RÉFÉRENCE_EN_ÉCHEC,
  écarts acceptés consignés avec leur raison (`fidelity/accepted-deviations.yml`,
  vide au départ par décision D-31), page générée `docs/fidelite.md`,
  workflow `fidelite.yml` (veille hebdomadaire de 8 projets, corpus complet
  en déclenchement manuel « tout », six lots parallèles, fusion et
  consignation du tableau de bord).
- **Tests** : le lecteur dex et la comparaison contre de vrais APK (un APK
  Forge du banc, posé en ressource de test) ; le corpus (commits épinglés,
  catégories, schéma) ; la grille de classement ; le tableau de bord.
- **Limites assumées** :
  - le test de fumée à l'EXÉCUTION (installer l'APK Forge sur un émulateur,
    lancer l'activité principale, filtrer `logcat` sur `FATAL EXCEPTION`) est
    un DEUXIÈME TEMPS explicitement prévu par la feuille de route — non livré,
    à brancher dans le workflow quand le corpus de comparaison sera stabilisé ;
  - la première exécution du corpus complet (34 projets) relève de la CI
    (workflow manuel « tout ») : les résultats nourriront
    `fidelity/accepted-deviations.yml` un écart à la fois, avec leurs raisons ;
  - les dumps aapt2 (manifeste, arsc) comparent les deux APK avec le MÊME
    binaire : une divergence de VERSION d'aapt2 entre Gradle et Forge
    n'est PAS mesurée (elle n'existe pas encore — les deux utilisent la
    8.5.x) ; le jour où Forge embarquera une version différente, la
    normalisation des dumps devra s'en saisir ;
  - les projets du corpus marqués `plugins-non-supportes` (safeargs,
    google-services, kapt) attendus en `NON_PRIS_EN_CHARGE_SIGNALÉ` : le
    détecteur lit le vocabulaire des murs d'import du moteur — si un mur
    change de formulation, le test du corpus le dira (la classe attendue
    deviendrait ÉCHEC, jamais l'inverse).

## Feuille de route d'amélioration — chantier 1 : travailleur chaud (2026-12-06)

Le chantier 1 est livré : ECJ, kotlinc et KSP vivent dans un processus
persistant à tas dédié, le moteur redevient léger, la pression mémoire se
relaye de la coquille.

- **Livré** : `CompilerWorkerMain` (le travailleur : canal privé
  `WorkerChannel` sur ses flux standards, documents texte du fourche
  réutilisés, garde des 75 % après GC, chien de garde d'inactivité 10 min —
  `forge.worker.idle-timeout-s`), `CompilerWorker` (démarrage paresseux,
  sonde PING/PONG, échelle de tas du fourche reprise, UNE reprise puis repli
  franc SIGNALÉ, refroidissement 5 min, `forge.worker=off`),
  `JarCache` (lecteurs ECJ des jars immuables, empreinte
  chemin+taille+date), kotlinc et KSP dans le travailleur (documents
  d'arguments/résultats dédiés, `KotlinCompilerTask`/`KotlinTestCompilerTask`/`
  KspTask` passent par le travailleur d'abord, repli local honnête), le
  relais de pression mémoire (trame `MEMORY_PRESSURE`, protocole 13 :
  `MainActivity.onTrimMemory` → moteur → `WarmWorker.pressionMemoire`
  — vidage des caches, ou arrêt franc si critique), l'opération `TOOL` de la
  trace ENFIN émise (`ToolTrace` : chaque tâche de compilation y ouvre
  l'opération de son outil, `worker=warm|froid`, attente, compilation,
  caches). Décision D-32 dans `conception.md`.
- **Tests** : `CompilerWorkerTest` (persistance du MÊME processus à travers
  les builds, deux classpaths sans contamination, mort en pleine requête →
  reprise transparente, échappatoire `off`, KOTLIN par le travailleur sans
  contamination de l'environnement persistant, round-trip exact des
  documents — chemins exotiques compris), `BuildEngineServerTest`
  (`MEMORY_PRESSURE` refusée sous le protocole 13, acceptée SANS réponse à
  13 avec canal vivant), la suite engine complète (423 tests, dont
  `ExamplesBuildTest` : tous les builds d'exemples passent PAR le
  travailleur).
- **Mesures** (`performances.md`) : durées ÉGALES sur la machine de
  développement (honnête : la compilation y était déjà in-process avec
  keepalive, il n'y a pas de fourche à éliminer) ; le moteur passe de
  1 058 Mo à 185 Mo de pic à S4 kotlin-hilt (kotlinc et KSP déportés dans
  l'échelle de tas du travailleur, avec reprise en cas de mort de mémoire).
  Le gain de DURÉE vise l'appareil (fin des fourches 1-3 s PAR compilation
  ECJ) — mesure appareil à faire.
- **Limites levées** : « chaque compilation ECJ repart à froid » (constat du
  chantier 1) sur APPAREIL ; « kotlinc sous la contrainte du tas du moteur »
  (le tas du travailleur est dédié, l'échelle sondée) ; l'opération TOOL
  définie jamais émise.
- **Limites assumées** :
  - la mesure DURÉE sur appareil (fourche contre travailleur) reste à faire
    — le banc y est ART-compatible, procédure dans `bench/README.md` ;
  - le cache du chargeur KSP par ensemble de jars processeurs est ÉCARTÉ
    (D-32) : l'isolation des processeurs passe par un chargeur JETABLE par
    passage — le gain de rechargement ne vaut pas le risque d'un état statique
    partagé entre deux builds ;
  - la voie du travailleur est UNIQUE : deux modules qui compilent en
    parallèle passent l'un après l'autre (l'attente est mesurée et dite dans
    l'opération TOOL) — la mémoire d'un appareil est le goulot, pas la
    parallélisation ;
  - une coquille ANCIENNE (protocole < 13) ne peut pas envoyer
    `MEMORY_PRESSURE` : le relais n'existe que pour les coquilles livrées
    avec ce moteur (elles négocient toujours une version commune — une
    installation mixte coupe le canal, le moteur redémarre) ;
  - le travailleur n'accélère PAS la recompilation totale par module —
    mais le chantier 2 (incrémental Java, Kotlin, KSP) est LIVRÉ : à S3 le
    module touché recompile SON fichier, KSP rejoint par son frontal
    incrémental (les sources intactes y retrouvent leurs générés par les
    sauvegardes du frontal — le geste du plugin Gradle) ;
  - l'incrémental KSP de KSP2 2.2.10 vit dans l'ANALYSE, pas dans la
    préservation des sorties (le TODO assumé du plugin Gradle : la racine
    des générés est purgée à chaque passage, le frontal rétablit les
    intacts depuis ses sauvegardes) — quand l'amont le fera, le geste du
    moteur suivra ;
  - le pacte d'ABI du chantier 3 épargne les CONSOMMATEURS d'un frère
    reconstruit sans changer d'ABI (corps de méthode Java touché : À
    JOUR), mais son ABI Kotlin est CONSERVATRICE sur les corps publics
    (les délier de l'inline exigerait de parser les métadonnées protobuf)
    — un corps public Kotlin touché recompile les consommateurs ; l'ABI
    d'une classe Kotlin compte aussi ses métadonnées ENTIERES (une
    signature PRIVÉE ajoutée les change).

## Feuille de route d'amélioration — chantier 4 : dex et APK incrémentaux (2026-12-06)

- **Livré** : le dex PAR CLASSE des programmes-répertoires (module et
  frères — `ModuleClassDexer` : case de cache à hash de contenu par
  `.class`, UN passage d8 `DexFilePerClassFile` pour le lot des
  manquantes, fusion d8 bornée au programme reprise par sentinelle
  d'empreinte, repli honnête au jar complet sur synthétiques globaux) ;
  la mise à jour SUR PLACE de l'APK (`AlignedZipWriter` + `ApkEntryIndex`
  : entrées inchangées RECOPIÉES BRUTES, base d'aapt2 non relue quand son
  empreinte ne change pas, entrées stockées ALIGNÉES sur 4 octets —
  16 KiB pour un `.so` non compressé, zipalign inutile) ; la signature
  mesurée (compteur `signDurationMs` — elle reste ENTIÈRE, le geste
  incrémental d'apksig n'existe pas en API publique). Décision D-35 dans
  `conception.md`.
- **Tests** : `ModuleClassDexerTest` (équivalence OCTET PAR OCTET du
  passage incrémental contre le passage complet, reprise du cache ET de
  la fusion, suppression d'une classe — elle disparaît du dex fusionné,
  frontière minSdk 24/28 des voies de l'oracle), `IncrementalApkTest`
  (zip aligné lisible par `java.util.zip`, APK incrémental = APK complet
  octet par octet et entrée par entrée, APK signé qui passe
  `apksigner verify` v1+v2 avec alignement préservé), suite engine
  complète verte.
- **Compteurs du banc** : `classesRedexees` (les classes réellement
  repassées par d8 — le critère S3/S4 de la feuille de route),
  `moduleClassesCached`, `apkEntriesCopied`, `apkEntriesWritten`,
  `signDurationMs`.
- **Correctif latent refermé** : depuis la v0.4.3 (constat C4), le
  répertoire de dex avait QUITTÉ les entrées de l'oracle de
  l'empaquetage — un dex changé seul laissait `packageApk` À JOUR et
  livrait un APK PÉRIMÉ. Le banc S3 l'a pris sur le fait
  (`packageApk` n'apparaissait plus dans les tâches exécutées) ;
  le répertoire revient dans les entrées, mesuré.
- **Limites levées** : « un changement de corps redexe TOUT le module »
  (le jar entier de D-19) ; « l'empaquetage réécrit l'APK entier à chaque
  dex changé » ; « pas d'alignement (zipalign inutile, non embarqué —
  mais absent aussi) » ; « APK périmé sur un changement de dex seul »
  (le correctif C4 ci-dessus).
- **Limites assumées** :
  - la voie par classe est bornée à `minApi ≥ 26` (la frontière SANS
    désucrage de D-16/D-19) : sous 26, le désucrage dépend de l'univers
    des jars et émettrait des synthétiques globaux — les seaux D-16
    demeurent (le repli honnête existe AUSSI à ≥ 26 si d8 en émet un
    jour pour une construction non prévue) ;
  - la FUSION du programme repasse à chaque changement de SES classes
    (d8 indexé sur les cases, borné au programme) — elle est reprise
    telle quelle quand rien n'y change, mais un programme qui change
    re-fusionne toutes ses classes : c'est le prix de l'exactitude
    multidex (d8 redécoupe seul au-delà de 64 k références) ;
  - les `.so` de l'APK de base restent COMPRESSÉS (la règle historique) :
    l'écrivain SAIT aligner sur 16 KiB, mais stocker un `.so` non
    compressé n'a de sens qu'avec `extractNativeLibs=false` au manifeste
    — la politique viendra avec la décision, pas avant ;
  - l'index d'APK (`unsigned.apk.index`) n'est PAS une sortie de l'oracle
    (c'est un cache) : sa perte ou sa corruption vaut reconstruction
    complète, jamais un faux résultat — et un APK produit par une version
    antérieure n'a pas d'index : premier build complet, les suivants
    incrémentaux ;
  - la copie brute des entrées inchangées suppose que l'APK précédent a
    été écrit PAR cet écrivain (même déflateur, même niveau) : la
    comparaison se fait sur l'empreinte du CONTENU, jamais sur les octets
    compressés — un index qui mentirait (décalage illisible) échoue
    nommément et la reconstruction complète reprend.

## Feuille de route d'amélioration — chantier 6 : cache distant de bibliothèques précompilées (2026-12-06)

- **Livré** : la consultation du cache distant AVANT le dexage local
  (`RemoteDerivedCache` : seaux à clé de contenu seul — minApi ≥ 26, voie
  finale D-19 — téléchargés, VÉRIFIÉS de bout en bout (signature Ed25519 du
  manifeste, clé publique EMBARQUÉE dans le moteur, empreinte SHA-256
  complète de l'ARTEFACT SOURCE recalculée, empreinte de chaque fichier)
  et dépaquetés avec leur sentinelle). Toute anomalie vaut calcul local DIT
  en WARN ; un 404 n'est pas une anomalie (cache négatif mémoire : une clé
  absente n'est pas re-sondée). `BuildOptions.remoteCache=false` et le mode
  hors ligne coupent la consultation (protocole 14, dégradation : une
  coquille ancienne laisse le cache consulté). Les événements DOWNLOAD
  portent `fileKind=PREDEX` (protocole 14). L'éditeur :
  `RemoteCachePublisher` (tâche `:engine:publishRemoteCache`), alimenté par
  le workflow `cache-precompile.yml` (chaque lundi) sur la branche
  `cache-precompile`, avec la liste `cache/bibliotheques.txt` — résolution
  par le MÊME résolveur CIBLE ANDROID que le moteur (la leçon de la mesure :
  un résolveur à variante JVM ratait 32 seaux sur 56), dexage par la MÊME
  voie finale, paquets signés avec la clé du secret
  `FORGE_CACHE_ED25519`. Décision D-36 dans `conception.md`.
- **Tests** : `RemoteDerivedCacheTest` (serveur HTTP local : paquet valide
  rapporté avec événements PREDEX, signature falsifiée rejetée, paquet d'un
  AUTRE artefact source rejeté — le critère exact de la feuille de route,
  charge utile falsifiée rejetée, manifeste signé d'une autre clé rejeté,
  clé absente sondée UNE fois, options qui coupent, protocole 14 en
  round-trip + dégradation d'une coquille ancienne).
- **Compteur du banc** : `seauxDistaux` (les seaux rapportés du distant).
- **Mesures** (banc, S1 application-compose, caches froids, serveur local
  servi par l'éditeur) : 425 955 ms → 120 707 ms = **3,53× plus rapide**
  (critère « au moins 3× » tenu) ; `app:dex` 60,5 s → 4,2 s (55 seaux sur
  56 rapportés, 1 dexé localement — 463 classes) ; le temps restant vit
  dans `resolveDependencies` (102 s : téléchargements Maven + explosion des
  AAR, hors périmètre de ce chantier).
- **Limites assumées** :
  - seuls les seaux `minApi ≥ 26` (clé de contenu seul) sont consultables —
    sous 26, la clé embarque l'univers des jars DU PROJET (D-16), la
    consultation n'a pas de sens ; l'AAR explosé et les snapshots de
    classpath Kotlin (désactivés depuis 2.B) restent locaux — extensions
    consignées (l'explosion est un dézip, le gain serait petit) ;
  - la branche `cache-precompile` n'existe pas encore : jusqu'à la première
    exécution du workflow, chaque consultation reçoit 404 et retombe sur le
    calcul local (gratuit, silencieux — le cache négatif mémoire borne le
    coût) ;
  - la rotation de la clé de signature impose une publication moteur (la
    clé publique est embarquée) : un moteur ancien face à un cache signé
    d'une nouvelle clé retombe en calcul local complet, WARN par paquet ;
  - le niveau d'API de la publication (26/28/30/33 par défaut) fixe les
    seaux servis : un projet à minSdk 27 reçoit 404 (clé minApi27 absente)
    — la liste des niveaux publiés s'allongera avec la demande.

## Feuille de route d'amélioration — chantier 7 : le chemin de publication (2026-12-06)

- **Livré** : la variante RELEASE complète — le modèle lit
  `buildTypes.release` (minifyEnabled, shrinkResources, proguardFiles, le
  signingConfig RÉFÉRENCÉ résolu dans signingConfigs — les MOTS DE PASSE
  par l'ENVIRONNEMENT du processus, jamais dans le modèle) ; la liaison
  release emporte les règles de conservation du manifeste
  (`aapt2 link --proguard`, le geste d'AGP) ; la minification R8
  (`minifyReleaseWithR8`) réduit le programme ENTIER avec les règles du
  manifeste + les DÉFAUTS d'AGP embarqués + les règles du projet + les
  règles CONSOMMATEUR des AAR (extraites par `ExplodedAar` v3), et pose le
  trio d'AGP (`outputs/mapping/release/` : mapping.txt, seeds.txt,
  usage.txt) ; l'empaquetage et la signature release (le keystore du
  signingConfig, la clé de débogage sinon — AVERTISSEMENT DIT) ; le bundle
  AAB (`linkResourcesBundle` en proto + `bundleRelease` : la disposition
  du bundle, `BundleConfig.pb` encodé à la main, la signature JAR v1 du
  Play). L'ISOLATION : `assemble` et la demande vide restent la variante
  debug, `assembleRelease`/`bundleRelease`/`app:assembleRelease` demandent
  explicitement la chaîne. `getDefaultProguardFile` est reconnu (les
  règles par défaut d'AGP sont EMBARQUÉES). Décision D-37 dans
  `conception.md`.
- **Tests** : `ReleasePipelineTest` — l'exemple de référence
  `application-moderne` (Kotlin + Compose + Room + Hilt, minifyEnabled
  true) construit debug + release + bundle dans le MÊME build : la
  minification s'exécute et pose le trio, l'APK release est PLUS PETIT
  que le debug, il passe `apksigner verify`, l'AAB suit la disposition du
  bundle et passe `bundletool validate` (test JVM) ; l'isolation des
  variantes (graphe seul : la demande vide et assemble n'exécutent aucune
  tâche release, les alias l'agrègent, bundle/bundleDebug gardent leur
  refus dédié qui cite bundleRelease). L'exemple porte désormais son bloc
  `buildTypes.release` (et `proguard-rules.pro`). Le banc de fidélité
  gagne la comparaison release (`ReleaseComparisonTest` : la tolérance
  inclusive à la frontière, les obfusquées qui diffèrent sans faire
  tomber le verdict, la règle consommateur manquante DÉTECTÉE par
  l'effectif, la vue JSON) et le workflow la câble sur la veille
  hebdomadaire.
- **Limites assumées** :
  - la chaîne release RÉUTILISE les classes de la variante debug : les
    `buildConfigField` de `buildTypes.release` sont lus et signalés mais
    n'entrent pas dans la compilation (une seconde compilation par build
    pour des constantes différentes — le choix d'AGP pour les sources
    partagées, documenté) ;
  - `shrinkResources` est LU mais pas encore appliqué : le mode complet
    exige le graphe de ressources de bundletool, le mode simplifié viendra
    avec la demande (l'énoncé est signalé à l'import) ;
  - le test de FUMÉE à l'installation (am start + logcat filtré sur
    FATAL EXCEPTION) exige un émulateur : il attend le chantier 9 (où
    l'installation devient le geste de la coquille) ;
  - `bundletool validate` est un test JVM (bundletool en dépendance de
    test) : le moteur produit ses bundles SEUL, la validation sur
    l'appareil n'est pas embarquée (l'outil ne vit pas dans le moteur) ;
  - le banc de fidélité compare AUSSI la variante release depuis ce
    chantier (`--release`, activé sur le lot de VEILLE du workflow
    Fidélité) : `assembleRelease` des deux côtés, LISTE DES CLASSES
    CONSERVÉES comparée à la TOLÉRANCE de 5 % — R8 est déterministe à
    version égale, mais l'AGP du projet et le R8 embarqué du moteur ne le
    sont PAS : l'EFFECTIF est le détecteur (une règle consommateur
    manquante retire des classes ENTIÈRES), les classes gardées NOMMÉES
    manquantes sont listées dans le détail, et le verdict release ne fait
    PAS tomber le classement debug (bloc `release` du JSON + colonne du
    tableau de bord). Le corpus complet (« tout ») ne la compare PAS :
    34 projets × R8 des deux côtés épuiserait le quota Actions pour un
    signal que la veille hebdomadaire donne déjà ;
  - la signature v3 (rotation de clé) n'est pas posée (v1+v2, comme la
    debug) : le Play accepte v2, la rotation viendra avec la demande.

## Feuille de route d'amélioration — chantier 8 : le fournisseur de l'espace de travail (2026-12-07 — REMPLACÉ PAR LA MISSION forge-lsp)

> **Remplacé** (décision du mainteneur, 2026-12-08) : Forge émet le modèle
> d'espace de travail (`workspace.json`, partie I-B de la mission forge-lsp,
> lot L10) et **publie `ecj-art`** (partie I-A, décision D-42 — LIVRÉE) ; les
> serveurs LSP vivent désormais dans le dépôt `jjoblab/forge-lsp`, indépendants
> du moteur de build. Le protocole 15 ci-dessous reste EN PLACE et consommé
> tant que la partie I-B n'est pas livrée ; le pont `:forge-bridge` de code-lsp
> (code-lsp historique — le dépôt est en lecture seule) en est le consommateur
> d'origine. Le plan de refonte de l'IDE est remplacé par le prompt de mission
> `forge-lsp`.

- **Livré** : le protocole 15 — les demandes `workspace/open` (le modèle
  vu par l'éditeur), `workspace/classpath` (entrées ordonnées sha256
  compris, par portée compile/test/ksp/processors), `workspace/android`
  (champ pour champ `ContractAndroidEngine` de lspjava, plus `android.jar`
  et par AAR son répertoire explosé, son manifeste, son `res/`, son
  `R.txt` — `ExplodedAar` format v4), `workspace/prepare` (les générations
  utiles à l'éditeur SEULES : résolution, BuildConfig, ViewBinding, KSP,
  la clôture de leurs exigences — jamais compilation propre ni dex) et
  `workspace/analyzeKotlin` (K2 incrémentale sans écriture de sortie,
  contenus non enregistrés par CALQUE stable, version du document) ; les
  notifications `workspace/changed` et `workspace/diagnosticsBuild`
  suivent les builds. La bibliothèque cliente vit dans `:client`
  (publiée avec forge-api — le pont `:forge-bridge` de code-lsp la
  consomme). La migration ECJ 3.40 `ecj-art` (un seul ECJ pour les deux
  dépôts, JitPack — les correctifs 3.36 qui meurent amont sont documentés
  dans le code, la stdlib des cales rejoint le composant `java-compiler`).
  Décision D-38 dans `conception.md`.
- **Tests** : `WorkspaceProtocolTest` (sept aller-retours binaires) ;
  `WorkspaceContractTest` (les CINQ fichiers d'or du contrat versionnés
  sous `contract/workspace/` — modèle, classpath compile, android,
  prepare, analyse — comparés champ à champ, chemins normalisés,
  mesures figées : un fichier d'or absent est ÉCRIT puis le test échoue
  pour qu'on relise le diff avant de le committer) ; `WorkspaceServiceTest`
  (huit : prepare sur `kotlin-hilt` ET `application-compose` — critères
  d'acceptation —, classpath ordonné avec AAR explosés, les champs
  `ContractAndroidEngine`, open, analyzeKotlin avec diagnostics sur
  contenu non enregistré SANS toucher la source réelle, la MEILLEURE des
  saisies en état stable sous la seconde, module inconnu refusé) ;
  `BuildEngineServerTest` (+quatre : open sur le canal, classpath vide
  avant résolution n'est pas une erreur, trame workspace sans protocole 15
  refusée et canal fermé, les notifications suivent le build) ;
  `WorkspaceClientTest` (trois, avec `FakeWorkspaceEngine` en fixture).
- **Limites assumées** :
  - `workspace/classpath` sert les entrées RÉSOLUES seules (jars Maven,
    AAR explosés) : les classes des FRÈRES et la PLATE-FORME n'y vivent
    pas — les frères viennent du modèle (le graphe des modules, leurs
    sorties), `android.jar` de `workspace/android` ; le pont assemble ;
  - la PREMIÈRE modification d'une session d'analyse paie la construction
    du cliché de classpath du runner K2 (mesurée et dite dans le test,
    ~0,7-1,2 s sur la machine de développement à 2 cœurs) : le critère
    « moins d'une seconde » porte sur la MEILLEURE des saisies en état
    stable — le coût vit dans la ronde K2 elle-même (mesuré IDENTIQUE en
    processus : état incrémental, cliché rétréci), pas dans la voie du
    moteur (~20 ms) ;
  - le service `analyzeJava` partagé (8.5) n'est PAS construit : il ne se
    construit que si le lot 7 du plan code-lsp (topologie des processus)
    montre que deux ECJ chargés dépassent le budget mémoire — la décision
    explicite reste à consigner le cas échéant ;
  - l'analyse ne SÉRIALISE pas les correctifs rapides de K2 (seuls les
    diagnostics traversent) : l'info immédiate et les correctifs restent
    au résolveur instantané de lspkotlin, l'analyse est le second niveau
    « faisant autorité » (le lot 6 du plan code-lsp) ;
  - les diagnostics de l'analyse sur contenus non enregistrés portent le
    chemin RÉEL du fichier (le calque est invisible au rapport) — un
    éditeur qui afficherait le chemin du calque serait un bogue du pont,
    le contrat le documente ;
  - `workspace/prepare` peut compiler des FRÈRES quand les générations
    l'exigent (KSP contre les classes du frère) : le flot du pont est
    prepare-puis-lectures, le contrat le dit.

## Feuille de route d'amélioration — chantier 9 : le déploiement sans réinstallation complète, étape 1 (2026-12-07)

- **Livré (étape 1)** : le PLAN D'INSTALLATION (`InstallPlan` — l'instantané
  d'index de la dernière installation réussie contre l'index du build
  courant : À JOUR / DEX SEULS / COMPLET, les replis honnêtes : absent,
  illisible, format étranger → COMPLET) et la RÉINSTALLATION SILENCIEUSE
  (`ApkInstaller` — `setRequireUserAction(USER_ACTION_NOT_REQUIRED)` sur
  Android 12+, le SYSTÈME arbitre : installeur d'enregistrement + permission
  `UPDATE_PACKAGES_WITHOUT_USER_ACTION` déclarée, le dialogue revient quand
  il doit ; avant Android 12 : le dialogue) ; le résultat d'installation
  n'est plus un trou noir (récepteur de statut, instantané posé au SUCCÈS
  seul). Décision D-39 dans `conception.md`. L'étape 2 (l'agent JVMTI) est
  DESSINÉE — décision D-40 : l'agent natif `libforgeswap.so` (NDK désormais
  installé sur la machine de développement), la bibliothèque injectée
  (debug seul, amorce par provider du manifeste fusionné), le client de la
  coquille ; le verdict DEX SEULS du plan en est le déclencheur.
- **Tests** : `InstallPlanTest` (sept : première installation sans
  instantané, index identiques À JOUR, un dex changé → la voie rapide avec
  le NOM du dex, ressource changée → structurel, entrée ajoutée/retirée →
  structurel — un multidex qui grandit est structurel, instantané
  illisible → complet, format étranger → complet) ; la coquille s'assemble
  (permission nouvelle au manifeste, chaînes FR).
- **Limites assumées** :
  - le critère « réinstallation après S3 au moins 2× plus rapide » est une
    mesure APPAREIL (le dialogue et l'attente disparaissent de la boucle ;
    le dexopt des dex inchangés est déjà sauté par le système) : la mesure
    attend l'appareil, comme le test de fumée du chantier 7 (am start +
    logcat) qui attend ce chantier ;
  - le transfert par-entrée à la session est IMPOSSIBLE côté stock Android
    (l'APK complet est exigé avant commit ; IncFS streame pour Play/shell,
    pas pour les sideloaders) : la voie rapide livrée attaque les VRAIS
    coûts de la boucle (ne rien faire quand rien n'a changé, pas de
    dialogue quand le système l'accorde) — le transfert par-dex de l'étape
    2 le remplace là où il compte ;
  - avant Android 12 (API 31) : le dialogue système reste à CHAQUE
    installation (l'API de dispense n'existe pas avant) — la coquille
    promet minSdk 28, le repli est total ;
  - la coquille devient INSTALLEUR D'ENREGISTREMENT des applications
    qu'elle installe (c'est le prix de la voie silencieuse — un autre
    installeur reprend la main en les mettant à jour lui-même, le dialogue
    revient alors) ;
  - l'instantané d'index vit à côté de l'APK construit (le répertoire de
    sortie du projet) : effacer `build/` rede la première installation
    complète — honnête, jamais un verdict déduit du néant.

## Feuille de route d'amélioration — chantier 9 : le déploiement sans réinstallation complète, étape 2 — l'échange de code à chaud (2026-12-07)

- **Livré** : l'agent JVMTI `libforgeswap.so` (décision D-40, as built dans
  `conception.md`) — ~150 lignes de C SANS dépendance libc (les lots sont
  alloués par JVMTI, le .so est lié sans bibliothèque : zéro DT_NEEDED),
  préconstruit pour quatre ABI (`swap/src/main/resources/native/`, segments
  LOAD alignés 16 KiB — la leçon du prébuilt aapt2), reconstruit par
  `swap/native/build.sh` (NDK + jvmti.h du JDK), embarqué en RESSOURCE du
  jar du moteur (`/swap/classes.jar` + `/swap/native/<abi>.so`, le motif de
  `/apt-runner.jar`) avec CONTRAT D'EMPREINTES (`swap/native/sha256.txt`,
  audité par `SwapNativeTest` : magie ELF, machine attendue de chaque ABI,
  alignement, empreintes). Le module `:swap` (jamais publié, désactivé en
  `forge.jvmOnly` comme la coquille) porte la bibliothèque injectée :
  `ForgeSwapProvider` (le point d'entrée du manifeste fusionné, garde
  non-débogable honnête), `ForgeSwapServer` (socket locale ABSTRAITE
  `forgeswap-<paquet>`, séquentielle assumée, l'attache JVMTI PARESSEUSE au
  premier échange — jamais au démarrage : ajouter les capacités fait
  renoncer ART à des optimisations), `ForgeSwapAgent` (System.load PUIS
  `Debug.attachJvmtiAgent` sur le MÊME .so — publique depuis l'API 28,
  vérifié dans les tables publiques : l'amorce JDWP du dessin initial n'est
  plus nécessaire), `SwapSession`/`SwapWire` (protocole « FSW1 » pur Java,
  borné). L'EMPAQUETAGE DEBUG injecte : le dex de la bibliothèque en FIN de
  séquence multidex (`classes{N+1}.dex`, groupe « d » — le verdict DEX
  SEULS de l'étape 1 en tient compte), les quatre natives
  `lib/<abi>/libforgeswap.so` NON COMPRESSÉES et alignées 16 KiB (groupe
  « n », jamais changées d'un build à l'autre — recoPIÉES brutes), et les
  DÉCORATIONS du manifeste fusionné (débogable — le geste d'AGP, posé
  seulement si le manifeste ne dit rien — et le fournisseur, autorité
  `<paquet>.forgeswap` ; idempotents). La RELEASE n'en porte RIEN. Le
  CLIENT vit dans le module `client` PUBLIÉ (l'application officielle qui
  consomme Forge l'emporte tel quel) : la moitié cliente du protocole, la
  lecture des classes définies par un dex (`DexClassList`, le jumeau client
  de l'analyseur D-19), et `HotSwapClient` (connecteur abstrait : la
  coquille branche `LocalSocket`, les tests une socket TCP). Le plan
  d'installation a déménagé de la coquille vers le client pour la même
  raison (`jo.forge.client.install.InstallPlan`). La COQUILLE tente
  l'échange AVANT la réinstallation sur un verdict DEX SEULS : appliqué →
  rien à réinstaller (sémantique Apply Changes : l'APK installé et son
  instantané ne bougent PAS, le prochain plan le redira honnêtement) ;
  application absente ou refus → la réinstallation (silencieuse quand le
  système l'accorde) — l'échange est une optimisation, jamais une
  obligation.
- **Tests** : `SwapWireTest`/`SwapSessionTest` (module :swap, JVM : le
  format borné, les trois statuts, l'atomicité du lot, les classes
  ABSENTES) ; `SwapWireCrossTest` (module client : la moitié cliente relue
  par la moitié serveur et réciproquement, À L'OCTET — c'est lui qui tient
  les deux moitiés ensemble) ; `HotSwapClientTest` (bout en bout contre la
  SESSION RÉELLE du module :swap branchée sur une socket TCP — le
  connecteur seul change entre le test et l'appareil) ; `DexClassListTest`
  (un dex RÉEL de 11 classes, les contenus pastichés refusés nommément) ;
  `ManifestDecorationTest` (débogable posé/gardé, fournisseur armé/jamais
  deux fois/sans ressource, `<application>` créé au besoin) ;
  `SwapNativeTest` (magie ELF, machine par ABI, alignement 16 KiB,
  empreintes vs contrat, source et script au dépôt) ; `SwapInjectionTest`
  (la chaîne RÉELLE : l'APK debug porte le dex de la bibliothèque et les
  quatre natives non compressées, le manifeste est débogable et armé, la
  signature reste vérifiable, un corps de méthode seul rend DEX SEULS au
  plan avec la bibliothèque RECOPIÉE brute, la release ne porte RIEN) ;
  `ImportGradleTest` étendu (le neuvième module, la dépendance android.jar
  par fichier qualifiée) ; le banc de fidélité qualifie les AJOUTS debug
  (`accepted-deviations.yml` : classes `jo.forge.swap.*`, fournisseur,
  débogable, natives — raisons écrites).
- **Limites assumées** :
  - le critère « changement visible en moins de 2 s » est une mesure
    APPAREIL (application débogable lancée, Android 9+ — `attachJvmtiAgent`
    y est publique) : tout ce qui est testable sur JVM l'est, le geste
    appareil reste (am start, modification, échange, logcat — le même
    protocole que le test de fumée du chantier 7) ;
  - les limites d'ART restent celles d'Apply Changes : CORPS DE MÉTHODE
    seulement — méthode ajoutée ou retirée, schéma ou hiérarchie changés :
    réponse d'erreur NOMMÉE (le code JVMTI traduit), la coquille retombe
    sur la réinstallation ; une classe AJOUTÉE au dex changé n'est pas
    chargeable : verdict PARTIEL, même repli ;
  - l'échange exige l'appareil Android 9+ (API 28) : en dessous le client
    décline et la réinstallation silencieuse de l'étape 1 reste ; le minSdk
    21 du PROJET construit n'y change rien (le dex de la bibliothèque
    rejoint le multidex natif — sous 21 l'injection est ÉCARTÉE, message
    dit) ;
  - l'attache fait renoncer ART à des optimisations (le prix d'Apply
    Changes) : elle ne se fait qu'au PREMIER échange demandé, jamais au
    démarrage du processus — une session sans échange ne paie rien ;
  - un échange réussi ne PERSISTE pas (sémantique Apply Changes : le code
    changé vit dans le processus lancé, l'APK installé reste le précédent —
    l'instantané d'index ne bouge pas, le prochain plan le redit
    honnêtement) ; la persistance reste la réinstallation, la boucle
    « modifier, voir » n'attend plus qu'elle ;
  - la socket est séquentielle (UNE connexion à la fois — la coquille est
    l'unique cliente, elle se connecte, envoie, lit, ferme) et connectable
    par toute application de l'appareil : le protocole est borné (64 dex,
    128 Mo, 100 000 classes) et les comptes délirants sont refusés
    nommément — un garde-fou de délai de lecture suivra la mesure
    appareil ;
  - la bibliothèque d'échange embarque les QUATRE ABI (~12 Ko au total)
    dans chaque APK debug : la coquille ne connaît pas l'ABI de l'appareil
    cible au moment du build — le tri par ABI viendrait du filtre
    `abiFilters` du modèle (évolution consignée) ;
  - Compose Live Edit (recomposition) reste l'étape ULTÉRIEURE assumée (le
    dessin D-40 l'écarte : la recomposition exige la stabilité des deux
    premières étapes).

## Feuille de route d'amélioration — chantier 10 : les plugins compilateur Kotlin `serialization` et `parcelize` livrés (2026-12-08)

- **Livré** (décision D-41 de `conception.md`, phase F) : les jars
  compilateur `kotlin-serialization-compiler-plugin-embeddable` et
  `kotlin-parcelize-compiler` (version EXACTE du compilateur embarqué,
  2.2.10) sont DEXÉS dans le composant kotlin-compiler
  (`lib/kotlinx-serialization-compiler-plugin.jar`,
  `lib/parcelize-compiler.jar` — le mécanisme du plugin Compose :
  descripteurs `META-INF/services` conservés, classes servies par le
  classpath moteur, délégation parente du chargeur de plugins sur ART), et
  le runtime `kotlin-parcelize-runtime` embarqué BRUT
  (`lib/kotlin-parcelize-runtime.jar` — une entrée de classpath de
  COMPILATION, jamais un dex). L'ACTIVATION est par DÉCLARATION dans
  `plugins { … }` (le comportement du plugin Gradle — Compose garde sa
  sonde du classpath) : l'import normalise les identifiants (les DEUX
  identifiants de parcelize mènent au même plugin), la déclaration voyage
  dans le modèle (`ForgeModule.kotlinCompilerPlugins`, round-trip
  `forge.json`), la tâche `compileKotlin` applique le jar localisé par
  `-Xplugin` et le DIT en INFO ; un jar déclaré introuvable est un refus
  FRANC (réinstaller les composants). Le runtime parcelize est ajouté
  AUTOMATIQUEMENT en compileOnly (comme le fait le plugin Gradle, dit en
  INFO) ; `kotlinx-serialization-json` reste une dépendance NORMALE du
  projet. L'ALIGNEMENT des versions est vérifié DEUX fois :
  `verifyAlignmentCompiler` à l'assemblage (manifeste du plugin ==
  manifeste du compilateur, une divergence CASSE la publication) et
  `KotlinCompilerPluginsTest` dans la CI (le classpath de test rejoue
  l'alignement). L'import gagne au passage : les ALIAS de catalogue
  portant un plugin Kotlin sont résolus par la présomption de langage
  (`alias(libs.plugins.kotlin.jvm)` — `src/main/kotlin` restait invisible
  sinon), et `id('x') version 'y'` est toléré silencieusement.
- **Tests** : `KotlinCompilerPluginsTest` (résolution des identifiants et
  alias, localisation par registrar sur le classpath, ALIGNEMENT des
  manifestes avec le compilateur) ; `PluginClassificationTest` réécrit
  (serialization/parcelize PRIS EN CHARGE et dits en INFO, la déclaration
  dans le modèle, les deux identifiants de parcelize normalisés) ;
  `ExamplesBuildTest` (les deux exemples jusqu'à l'APK signé : le
  sérialiseur `Profile$$serializer` GÉNÉRÉ, l'aller-retour JSON exécuté par
  le VRAI test Jupiter `core:test`, `writeToParcel` et `CREATOR` GÉNÉRÉS
  audités dans le bytecode de `Score`, le runtime compileOnly annoncé) ;
  `ExamplesParityTest` (les deux nouveaux exemples, import == forge.json,
  zéro avertissement) ; `ImportGradleTest` (les configurations propres du
  moteur — serializationCompilerPlugin, parcelizeCompilerPlugin,
  parcelizeRuntime — dans la liste blanche du dépôt lui-même).
- **Corpus** : les exemples `application-serialization` et
  `application-parcelize` entrent au banc de fidélité (référence Gradle par
  le wrapper du dépôt, catégories `serialization` et `parcelize`) — et les
  trois projets du corpus REFUSÉS jusqu'ici pour ces plugins
  (compose-jetchat, compose-jetnews, libretube) redeviennent mesurables.
- **Limites assumées** :
  - le critère « surcoût de démarrage du compilateur avec un plugin chargé
    < 10 % » est une mesure du BANC (chantier 0) sur le corpus étendu —
    un projet sans déclaration ne charge JAMAIS les jars (ils n'entrent
    dans les arguments que par la sonde Compose ou la déclaration) ;
  - la validation « Parcel écrit puis relu dans un test instrumenté » de la
    feuille de route reste une mesure APPAREIL (l'activité de l'exemple
    l'écrit à l'écran au lancement) — tout ce qui est testable sur JVM
    l'est (membres générés audités dans le bytecode, APK signé) ;
  - KSP2 ne voit pas les membres générés par le plugin compilateur — le
    comportement de Gradle, documenté (un processeur qui voudrait lire un
    sérialiseur synthétique doit passer par la réflexion, comme sous
    Gradle) ;
  - les versions des plugins sont VERROUILLÉES sur le compilateur : toute
    montée de version du compilateur embarqué monte les deux plugins dans
    le même mouvement (les configurations `serializationCompilerPlugin` et
    `parcelizeCompilerPlugin` d'`engine/build.gradle` portent la même
    version, et l'assemblage le vérifie).

## L'émission du modèle d'espace de travail (mission forge-lsp, partie I-B)

- **L'état PARTIEL annoncé** : l'émission d'import (avant toute
  résolution) écrit un modèle dont les `dependencies` sont vides — le
  diagnostic du contrat le dit (« N dépendance(s) Maven déclarée(s) non
  résolue(s) ») et la ré-émission d'après-build les remplit. Un
  consommateur qui lit entre les deux voit un modèle PARTIEL, jamais un
  modèle menteur.
- **La plateforme `android.jar` n'entre dans le modèle que si elle est
  TROUVÉE** (`AndroidToolsLocator`, les mêmes règles que le moteur) :
  absent du fichier sur une machine sans SDK — le consommateur dégrade
  honnêtement de son côté.
- **Le protocole 15 reste** (workspace/open, classpath, android,
  prepare) pour la coquille qui l'utilise ; le fichier
  `.forge/workspace.json` est la voie des serveurs LSP de forge-lsp —
  le jour où la coquille migre, le service pourra être retiré (suite
  possible, pas planifiée).
- **La fraîcheur** : le fichier ne porte pas d'empreinte de fichiers de
  build (champs `freshness` du contrat laissés au consommateur, qui les
  calcule de son côté — le fournisseur « file » de forge-lsp
  fingerprint les fichiers de build lui-même).
