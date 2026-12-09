package jo.forge.api;

/**
 * Type d'une trame échangée sur le canal de contrôle.
 *
 * <p>Le code filaire est explicite (jamais l'ordinal de l'énumération) : il est stable
 * d'une version de protocole à l'autre et sert de contrat binaire.</p>
 */
public enum FrameType {

    /** Poignée de main moteur → coquille : version du moteur, plage de protocole, capacités. */
    HELLO(1),

    /** Poignée de main coquille → moteur : version de la coquille, version choisie. */
    CLIENT_HELLO(2),

    /** Sonde de vie coquille → moteur. */
    PING(3),

    /** Réponse du moteur à {@link #PING}. */
    PONG(4),

    /** Demande d'état et de version du moteur. */
    STATUS_REQUEST(5),

    /** Réponse du moteur : état, version, capacité, durée de vie. */
    STATUS(6),

    /** Demande de lancement d'un build (charge utile : requête de build). */
    START_BUILD(7),

    /** Accusé du moteur : build accepté, identifiant acté. */
    BUILD_STARTED(8),

    /** Événement de build en flux (journal, diagnostic, état de tâche, progression, fin). */
    BUILD_EVENT(9),

    /** Demande d'annulation d'un build en cours. */
    CANCEL_BUILD(10),

    /** Accusé d'annulation : le build est arrêté, plus aucune travailleuse n'est vivante. */
    CANCELLED(11),

    /** Demande d'arrêt propre du moteur. */
    SHUTDOWN(12),

    /** Erreur de protocole (version non négociée, trame invalide) : le canal se ferme ensuite. */
    PROTOCOL_ERROR(13),

    /** Erreur interne du moteur non liée à un build (le moteur reste vivant). */
    INTERNAL_ERROR(14),

    /** Demande d'un sync : résolution des dépendances et modèle, sans compilation
     *  (protocole 2 ; la charge utile est une requête de build, la réponse un flux
     *  d'événements terminé par {@code BuildFinished}). */
    SYNC_BUILD(15),

    /** Demande de la liste des tâches d'un projet (protocole 5 ; charge utile :
     *  {@code TasksRequest} — racine seule, jamais exécuté). Réponse en une trame
     *  {@link #TASKS} : le moteur décrit CE QUI PEUT TOURNER, la coquille affiche. */
    TASKS_REQUEST(16),

    /** Réponse du moteur à {@link #TASKS_REQUEST} : les descripteurs de tâches
     *  ({@code TasksResponse}) — noms, groupes, descriptions, dépendances, tâches
     *  de cycle de vie ({@code assemble}, {@code clean}). */
    TASKS(17),

    /** Notification coquille → moteur : la MÉMOIRE de l'appareil est sous
     *  pression (protocole 13, chantier 1) — {@code onTrimMemory} traduit en
     *  trame. Charge utile : un booléen « critique » (arrêt franc du travailleur
     *  de compilation) ou non (vidage des caches). SANS réponse : le moteur
     *  n'accuse jamais réception, la coquille n'attend rien. */
    MEMORY_PRESSURE(18),

    /** Demande d'OUVERTURE de l'espace de travail d'un projet (protocole 15,
     *  chantier 8) : le modèle VU PAR L'ÉDITEUR — modules, langages, racines de
     *  sources (générées comprises), niveau Java, Kotlin (Compose, plugins),
     *  écarts d'import. Charge utile : {@code WorkspaceOpen} (racine seule).
     *  Réponse en une trame {@link #WORKSPACE_MODEL} : une LECTURE, jamais un
     *  build — le consommateur d'espace de travail (pont :forge-bridge, code-lsp historique) s'en nourrit. */
    WORKSPACE_OPEN(19),

    /** Réponse du moteur à {@link #WORKSPACE_OPEN} : {@code WorkspaceModel} —
     *  modules (racines sources/générées, dépendances entre modules), langage,
     *  niveau Java, Kotlin (Compose actif, plugins compilateur), écarts d'import
     *  du rapport (constructions Gradle non comprises). */
    WORKSPACE_MODEL(20),

    /** Demande du CLASSPATH ordonné d'un module pour une portée (protocole 15) —
     *  {@code compile}, {@code test}, {@code ksp} ou {@code processors}. Charge
     *  utile : {@code WorkspaceClasspathRequest}. Réponse en une trame
     *  {@link #WORKSPACE_CLASSPATHS} : entrées ordonnées, sha256 par entrée,
     *  répertoire d'explosion pour les AAR. */
    WORKSPACE_CLASSPATH(21),

    /** Réponse du moteur à {@link #WORKSPACE_CLASSPATH} :
     *  {@code WorkspaceClasspaths} — la table du lot 1 du plan d'espace de travail (code-lsp historique) :
     *  {@code --jar} / {@code replaceContextModule(jars)} et l'empreinte de
     *  contenu du résolveur Kotlin. */
    WORKSPACE_CLASSPATHS(22),

    /** Demande des données ANDROID d'un module (protocole 15) — champ pour
     *  champ celles de {@code ContractAndroidEngine} de lspjava. Charge utile :
     *  {@code WorkspaceAndroidRequest}. Réponse en une trame
     *  {@link #WORKSPACE_ANDROID_DATA}. */
    WORKSPACE_ANDROID(23),

    /** Réponse du moteur à {@link #WORKSPACE_ANDROID} :
     *  {@code WorkspaceAndroidData} — namespace, applicationId,
     *  min/target/compileSdk, dossiers res, manifeste, viewBinding, dataBinding,
     *  buildConfig, nonTransitiveRClass, nonFinalResIds, resValues,
     *  buildConfigFields ; s'y ajoutent {@code android.jar} et, pour chaque
     *  AAR, son répertoire explosé, son manifeste, son {@code res/} et son
     *  {@code R.txt}. */
    WORKSPACE_ANDROID_DATA(24),

    /** Demande de PRÉPARATION de l'espace de travail (protocole 15) : exécuter
     *  UNIQUEMENT les générations utiles à l'éditeur — résolution (AAR explosés,
     *  R.txt compris), BuildConfig, ViewBinding, KSP, Hilt — SANS compilation ni
     *  dex. Charge utile : {@code WorkspacePrepareRequest}. Réponse en une trame
     *  {@link #WORKSPACE_PREPARED} : les racines générées, par module. */
    WORKSPACE_PREPARE(25),

    /** Réponse du moteur à {@link #WORKSPACE_PREPARE} : {@code WorkspacePrepared}
     *  — par module, les racines générées existantes (BuildConfig, ViewBinding,
     *  KSP, Hilt) : l'éditeur ouvre ses sessions avec TOUT déjà résolu. */
    WORKSPACE_PREPARED(26),

    /** Notification moteur → coquille (protocole 15, SANS réponse) : ce qui a
     *  CHANGÉ dans un module à l'issue d'un build — classpath, sources générées,
     *  modèle, données android. Le pont reconfigure À CHAUD le seul module
     *  touché, sans réinitialiser sa session. */
    WORKSPACE_CHANGED(27),

    /** Notification moteur → coquille (protocole 15, SANS réponse) : les
     *  diagnostics de build GROUPÉS PAR FICHIER ({@code WorkspaceDiagnosticsBuild})
     *  — le pont les relaie aux serveurs LSP comme diagnostics de build. */
    WORKSPACE_DIAGNOSTICS(28),

    /** Demande d'ANALYSE KOTLIN faisant autorité (protocole 15, chantier 8.4) :
     *  la compilation K2 incrémentale SANS écriture de sortie, exécutée dans le
     *  travailleur chaud — fichiers modifiés et CONTENUS NON ENREGISTRÉS
     *  compris. Charge utile : {@code WorkspaceAnalyzeKotlin}. Réponse en une
     *  trame {@link #WORKSPACE_KOTLIN_ANALYSIS} : les diagnostics K2 avec la
     *  version du document (un document qui a bougé entre-temps est PÉRIMÉ — le
     *  pont jette la réponse, lot 6 du plan d'espace de travail (code-lsp historique)). */
    WORKSPACE_ANALYZE_KOTLIN(29),

    /** Réponse du moteur à {@link #WORKSPACE_ANALYZE_KOTLIN} :
     *  {@code WorkspaceKotlinAnalysis} — diagnostics, version du document,
     *  durée, fichiers réellement recompilés, voie (travailleur chaud ou repli). */
    WORKSPACE_KOTLIN_ANALYSIS(30),

    /** Notification moteur → coquille (protocole 17, D-44) : la demande
     *  d'INSTALLATION de l'APK ({@code InstallRequest}) — la tâche
     *  {@code installDebug} a construit le paquet, la COQUILLE SEULE a le
     *  contexte de l'activité pour l'installer (PackageInstaller). Une
     *  coquille qui n'a pas négocié 17 ne la reçoit jamais (la négociation
     *  protège l'ancien décodage). */
    INSTALL_REQUEST(31);

    private final int wireCode;

    FrameType(int wireCode) {
        this.wireCode = wireCode;
    }

    /**
     * Code filaire stable de ce type de trame.
     *
     * @return le code utilisé dans l'en-tête de trame.
     */
    public int wireCode() {
        return wireCode;
    }

    /**
     * Retrouve le type de trame depuis son code filaire.
     *
     * @param wireCode code lu sur le canal.
     * @return le type correspondant.
     * @throws ProtocolException si le code est inconnu de cette version du contrat.
     */
    public static FrameType fromWire(int wireCode) {
        for (FrameType type : values()) {
            if (type.wireCode == wireCode) {
                return type;
            }
        }
        throw new ProtocolException("Type de trame inconnu : " + wireCode);
    }
}
