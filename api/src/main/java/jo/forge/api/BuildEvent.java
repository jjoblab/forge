package jo.forge.api;

/**
 * Événement d'un build en cours, envoyé en flux par le moteur (trame {@code BUILD_EVENT}).
 *
 * <p>Hiérarchie fermée : chaque sous-type est un type d'événement précis. L'ordre des
 * événements d'un même build est préservé de bout en bout (écriture synchronisée côté
 * moteur, distribution dans l'ordre d'arrivée côté coquille).</p>
 */
public sealed interface BuildEvent permits
        BuildEvent.LogEvent,
        BuildEvent.DiagnosticEvent,
        BuildEvent.TaskStateEvent,
        BuildEvent.ProgressEvent,
        BuildEvent.DownloadEvent,
        BuildEvent.HeartbeatEvent,
        BuildEvent.BuildFinished,
        BuildEvent.OperationEvent {

    /**
     * Identifiant du build auquel se rattache l'événement.
     *
     * @return l'identifiant non nul.
     */
    String buildId();

    /** Niveau de journal d'une entrée de log. */
    enum LogLevel {
        /** Détail de diagnostic, utile uniquement en mode bavard. */
        DEBUG(1, 1),
        /** Information normale de progression. */
        INFO(2, 2),
        /**
         * Ligne de vie de la console (protocole 4) : tâches, verdict, annonces de
         * build. Le niveau par défaut d'une console de build — l'équivalent du
         * {@code LIFECYCLE} de Gradle, entre INFO et avertissement : ce que la
         * coquille doit afficher sans rien demander, l'essentiel du déroulé.
         */
        LIFECYCLE(5, 3),
        /** Avertissement : le build continue. */
        WARN(3, 4),
        /** Erreur : le build échouera ou a échoué. */
        ERROR(4, 5);

        private final int wireCode;
        private final int severity;

        LogLevel(int wireCode, int severity) {
            this.wireCode = wireCode;
            this.severity = severity;
        }

        /** Code filaire stable du niveau. */
        public int wireCode() {
            return wireCode;
        }

        /**
         * Sévérité ordonnée pour le filtrage : {@code DEBUG < INFO < LIFECYCLE <
         * WARN < ERROR}. Ce n'est PAS le code filaire (identifiant stable, sans
         * ordre) : la sévérité est la grandeur physique que borne un niveau de
         * console — une entrée est émise si sa sévérité atteint celle demandée.
         *
         * @return la sévérité (1 à 5).
         */
        public int severity() {
            return severity;
        }

        /**
         * Retrouve le niveau depuis son code filaire.
         *
         * @param wireCode code lu sur le canal.
         * @return le niveau correspondant.
         * @throws ProtocolException si le code est inconnu.
         */
        public static LogLevel fromWire(int wireCode) {
            for (LogLevel level : values()) {
                if (level.wireCode == wireCode) {
                    return level;
                }
            }
            throw new ProtocolException("Niveau de journal inconnu : " + wireCode);
        }
    }

    /**
     * Entrée de journal du build.
     *
     * <p>À partir du protocole 4, ces entrées portent AUSSI les lignes de la console
     * elle-même (lignes de tâches, verdict — niveau {@code LIFECYCLE}) : le format
     * de la console appartient au moteur, la coquille affiche ce qu'elle reçoit
     * (décision D-21, parité avec Gradle qui dicte ses sorties).</p>
     *
     * @param buildId    identifiant du build.
     * @param timestamp  horodatage côté moteur (millisecondes epoch).
     * @param level      niveau de l'entrée.
     * @param message    texte du journal, jamais nul (les secrets y sont déjà rédigés).
     */
    record LogEvent(String buildId, long timestamp, LogLevel level, String message)
            implements BuildEvent {
    }

    /** Sévérité d'un diagnostic structuré. */
    enum Severity {
        /** Information. */
        INFO(1),
        /** Avertissement. */
        WARNING(2),
        /** Erreur bloquante. */
        ERROR(3);

        private final int wireCode;

        Severity(int wireCode) {
            this.wireCode = wireCode;
        }

        /** Code filaire stable de la sévérité. */
        public int wireCode() {
            return wireCode;
        }

        /**
         * Retrouve la sévérité depuis son code filaire.
         *
         * @param wireCode code lu sur le canal.
         * @return la sévérité correspondante.
         * @throws ProtocolException si le code est inconnu.
         */
        public static Severity fromWire(int wireCode) {
            for (Severity severity : values()) {
                if (severity.wireCode == wireCode) {
                    return severity;
                }
            }
            throw new ProtocolException("Sévérité inconnue : " + wireCode);
        }
    }

    /**
     * Diagnostic structuré : position exacte dans un fichier, exploitable par l'éditeur
     * (saut à l'erreur). Parité assumée avec le format du moteur de référence
     * (voir {@code REFERENCES.md}, entrées du pipeline de diagnostics).
     *
     * @param buildId   identifiant du build.
     * @param timestamp horodatage côté moteur.
     * @param severity  sévérité du diagnostic.
     * @param file      fichier concerné (chemin relatif au projet), éventuellement nul.
     * @param line      ligne (1-based, 0 si inconnue).
     * @param column    colonne (1-based, 0 si inconnue).
     * @param code      code machine du diagnostic (ex. {@code javac:cannot-find-symbol}),
     *                  éventuellement nul.
     * @param message   message humain, jamais nul.
     * @param tool      outil émetteur (ex. {@code java-compiler}), jamais nul.
     */
    record DiagnosticEvent(String buildId, long timestamp, Severity severity, String file,
                           int line, int column, String code, String message, String tool)
            implements BuildEvent {
    }

    /** État d'une tâche du graphe. */
    enum TaskState {
        /** La tâche démarre. */
        STARTED(1),
        /** La tâche s'est terminée avec succès (travail effectué). */
        SUCCEEDED(2),
        /** La tâche a échoué. */
        FAILED(3),
        /** La tâche a été sautée (non demandée, condition non remplie). */
        SKIPPED(4),
        /** La tâche était à jour : aucun travail nécessaire. */
        UP_TO_DATE(5),
        /** La tâche s'est exécutée en relisant un cache (aucun travail recalculé). */
        FROM_CACHE(6),
        /**
         * La tâche n'avait AUCUNE SOURCE : rien à compiler (ex. compileJava
         * d'un module Kotlin pur) — le travail est trivial, l'état le DIT
         * (protocole 16 ; dégradé SUCCEEDED pour les coquilles plus anciennes).
         */
        NO_SOURCE(7);

        private final int wireCode;

        TaskState(int wireCode) {
            this.wireCode = wireCode;
        }

        /** Code filaire stable de l'état. */
        public int wireCode() {
            return wireCode;
        }

        /**
         * Retrouve l'état depuis son code filaire.
         *
         * @param wireCode code lu sur le canal.
         * @return l'état correspondant.
         * @throws ProtocolException si le code est inconnu.
         */
        public static TaskState fromWire(int wireCode) {
            for (TaskState state : values()) {
                if (state.wireCode == wireCode) {
                    return state;
                }
            }
            throw new ProtocolException("État de tâche inconnu : " + wireCode);
        }
    }

    /**
     * Changement d'état d'une tâche du graphe de build.
     *
     * <p><b>Protocole 11 (additif, constat §5 du rapport d'analyse)</b> :
     * {@code cancelled} qualifie l'échec d'une tâche INTERROMPUE PAR
     * L'ANNULATION du build — le fil garde l'état {@code FAILED} (un lecteur
     * ancien le lit comme avant), la CONSOLE dit « — ANNULÉE » au lieu du
     * mensonge « — ÉCHOUÉE » : une annulation n'est pas un échec. Champ en fin
     * de charge, lecture tolérante (faux pour un moteur ancien).</p>
     *
     * @param buildId    identifiant du build.
     * @param timestamp  horodatage côté moteur.
     * @param taskName   nom complet de la tâche (ex. {@code app:compileJava}).
     * @param state      nouvel état.
     * @param durationMs durée d'exécution (0 pour {@code STARTED}).
     * @param cancelled  la tâche a été interrompue par l'annulation du build.
     */
    record TaskStateEvent(String buildId, long timestamp, String taskName, TaskState state,
                          long durationMs, boolean cancelled) implements BuildEvent {

        /**
         * Forme héritée (protocoles 1 à 10) : sans information d'annulation.
         *
         * @param buildId    identifiant du build.
         * @param timestamp  horodatage côté moteur.
         * @param taskName   nom de la tâche.
         * @param state      état final (ou {@code STARTED}).
         * @param durationMs durée d'exécution en millisecondes.
         */
        public TaskStateEvent(String buildId, long timestamp, String taskName,
                              TaskState state, long durationMs) {
            this(buildId, timestamp, taskName, state, durationMs, false);
        }
    }

    /**
     * Progression globale du build.
     *
     * @param buildId   identifiant du build.
     * @param timestamp horodatage côté moteur.
     * @param tasksTotal nombre total de tâches du graphe.
     * @param tasksDone  nombre de tâches terminées (quel que soit leur état final).
     */
    record ProgressEvent(String buildId, long timestamp, int tasksTotal, int tasksDone)
            implements BuildEvent {
    }

    /**
     * Progression d'un téléchargement de dépendance (protocole 2).
     *
     * <p>Émis par la résolution Maven : au début (0 octet), à intervalle pendant le
     * transfert (fréquence bornée par le moteur) et à la fin. {@code done} distingue la
     * progression partielle ({@code false}) du téléchargement terminé ({@code true}).
     * La ressource est identifiée par son fichier court (lisible dans une console) ;
     * {@code bytesTotal} vaut {@code -1} quand le serveur ne l'annonce pas.</p>
     *
     * <p><b>Protocole 9 (additif, constats B1-B3 du rapport d'analyse)</b> : chaque
     * événement porte l'{@code id} unique du téléchargement (rattachement fiable quand
     * plusieurs transferts tournent en parallèle — la ressource n'est plus jamais
     * vide en cours de transfert), la {@code taskName} qui le télécharge, sa
     * {@code coordinate} Maven et son {@code repository} d'origine (vides si
     * inconnus), et {@code failed} : un téléchargement {{@code done} et
     * {@code failed}} est CLOS sur échec (réseau, intégrité refusée, annulation) —
     * une application ne garde plus jamais une barre orpheline. Les quatre champs
     * sont additifs en fin de charge : un lecteur plus ancien les ignore, un moteur
     * plus ancien ne les écrit pas (valeurs par défaut).</p>
     *
     * @param buildId         identifiant du build.
     * @param timestamp       horodatage côté moteur.
     * @param resource        fichier téléchargé (ex. {@code ui-android-1.7.1.aar}),
     *                        jamais nul.
     * @param bytesDownloaded octets reçus à ce stade.
     * @param bytesTotal      taille totale annoncée, ou {@code -1} si inconnue.
     * @param done            {@code true} quand le téléchargement est terminé.
     * @param id              identifiant unique du téléchargement (protocole 9).
     * @param taskName        tâche qui télécharge (ex. {@code app:resolveDependencies}).
     * @param coordinate      coordonnée Maven ({@code g:a:v}), vide si inconnue.
     * @param failed          {@code true} : le téléchargement est clos sur ÉCHEC.
     * @param fileKind        nature du fichier (protocole 14, chantier 6) :
     *                        vide pour un artefact Maven, {@code PREDEX} pour un
     *                        seau de dex précompilé du cache distant.
     */
    record DownloadEvent(String buildId, long timestamp, String resource,
                         long bytesDownloaded, long bytesTotal, boolean done,
                         long id, String taskName, String coordinate, boolean failed,
                         String fileKind)
            implements BuildEvent {

        /**
         * Forme héritée (protocoles 2 à 8) : sans identifiant, tâche, coordonnée
         * ni issue d'échec.
         *
         * @param buildId         identifiant du build.
         * @param timestamp       horodatage côté moteur.
         * @param resource        fichier téléchargé.
         * @param bytesDownloaded octets reçus à ce stade.
         * @param bytesTotal      taille totale annoncée, ou {@code -1} si inconnue.
         * @param done            {@code true} quand le téléchargement est terminé.
         */
        public DownloadEvent(String buildId, long timestamp, String resource,
                             long bytesDownloaded, long bytesTotal, boolean done) {
            this(buildId, timestamp, resource, bytesDownloaded, bytesTotal, done,
                    0, "", "", false, "");
        }

        /**
         * Forme du protocole 9 à 13 : avec contexte, sans nature de fichier.
         *
         * @param buildId         identifiant du build.
         * @param timestamp       horodatage côté moteur.
         * @param resource        fichier téléchargé.
         * @param bytesDownloaded octets reçus à ce stade.
         * @param bytesTotal      taille totale annoncée, ou {@code -1} si inconnue.
         * @param done            {@code true} quand le téléchargement est terminé.
         * @param id              identifiant unique du téléchargement.
         * @param taskName        tâche qui télécharge.
         * @param coordinate      coordonnée Maven ({@code g:a:v}).
         * @param failed          {@code true} : le téléchargement est clos sur ÉCHEC.
         */
        public DownloadEvent(String buildId, long timestamp, String resource,
                             long bytesDownloaded, long bytesTotal, boolean done,
                             long id, String taskName, String coordinate,
                             boolean failed) {
            this(buildId, timestamp, resource, bytesDownloaded, bytesTotal, done,
                    id, taskName, coordinate, failed, "");
        }
    }

    /**
     * Pulsation d'une tâche longue (protocole 3) : la tâche est VIVANTE et son
     * exécution dure — le silence n'est plus interprétable comme un plantage.
     *
     * <p>Émis par l'exécuteur au plus toutes les 30 secondes pour CHAQUE tâche en
     * cours d'exécution (jamais pour les tâches à jour ou sautées) : temps écoulé
     * depuis le début de la tâche, et dernier message de progression posé par la
     * tâche elle-même (ex. {@code « dexage : 12/41 bibliothèques »} — vide si la
     * tâche n'en expose pas). Une coquille protocole 3 l'affiche en ligne vivante ;
     * une coquille plus ancienne ne le reçoit pas (dégradation : rien — le silence
     * était la norme avant).</p>
     *
     * @param buildId   identifiant du build.
     * @param timestamp horodatage côté moteur.
     * @param taskName  nom de la tâche en cours.
     * @param message   dernier message de progression de la tâche (peut être vide).
     * @param elapsedMs temps écoulé depuis le début de la tâche, en millisecondes.
     */
    record HeartbeatEvent(String buildId, long timestamp, String taskName,
                          String message, long elapsedMs)
            implements BuildEvent {
    }

    /**
     * Fin d'un build : toujours le dernier événement du build.
     *
     * @param buildId    identifiant du build.
     * @param timestamp  horodatage côté moteur.
     * @param success    {@code true} si le build a réussi.
     * @param failedTask nom de la tâche fautive, ou {@code null} en cas de succès.
     * @param durationMs durée totale du build en millisecondes.
     * @param message    message de synthèse, jamais nul.
     * @param cancelled  {@code true} si le build s'est terminé par une ANNULATION
     *                  (protocole 7, R3 : champ TYPÉ — la nature de la fin ne
     *                  dépend plus du texte du message, constat L-4 : un échec
     *                  dont le message contient « annulé » était affiché comme
     *                  une annulation).
     */
    record BuildFinished(String buildId, long timestamp, boolean success, String failedTask,
                         long durationMs, String message, boolean cancelled) implements BuildEvent {

        /**
         * Forme héritée sans information d'annulation (annulation = non).
         *
         * @param buildId    identifiant du build.
         * @param timestamp  horodatage côté moteur.
         * @param success    {@code true} si le build a réussi.
         * @param failedTask nom de la tâche fautive, ou {@code null}.
         * @param durationMs durée totale du build en millisecondes.
         * @param message    message de synthèse, jamais nul.
         */
        public BuildFinished(String buildId, long timestamp, boolean success,
                             String failedTask, long durationMs, String message) {
            this(buildId, timestamp, success, failedTask, durationMs, message, false);
        }
    }

    /** Nature d'une opération de l'arbre (protocole 12, §10 du rapport d'analyse). */
    enum OperationKind {
        /** Le build entier (racine de l'arbre). */
        BUILD(1),
        /** Une tâche du graphe. */
        TASK(2),
        /** La résolution d'une configuration de dépendances. */
        RESOLVE(3),
        /** Le téléchargement d'un fichier Maven. */
        DOWNLOAD(4),
        /** Un outil invoqué par une tâche (ECJ, d8, aapt2…). */
        TOOL(5);

        private final int wireCode;

        OperationKind(int wireCode) {
            this.wireCode = wireCode;
        }

        /** Code filaire stable de la nature. */
        public int wireCode() {
            return wireCode;
        }

        /**
         * Retrouve la nature depuis son code filaire.
         *
         * @param wireCode code lu sur le canal.
         * @return la nature correspondante.
         * @throws ProtocolException si le code est inconnu.
         */
        public static OperationKind fromWire(int wireCode) {
            for (OperationKind kind : values()) {
                if (kind.wireCode == wireCode) {
                    return kind;
                }
            }
            throw new ProtocolException("Nature d'opération inconnue : " + wireCode);
        }
    }

    /** Issue d'une opération terminée (protocole 12). */
    enum OperationOutcome {
        /** L'opération a réussi. */
        SUCCESS(1),
        /** L'opération a échoué (la cause accompagne l'événement). */
        FAILED(2),
        /** L'opération a été interrompue par l'annulation du build. */
        CANCELLED(3),
        /** La tâche était à jour : aucun travail nécessaire. */
        UP_TO_DATE(4),
        /** La tâche s'est exécutée en relisant un cache. */
        FROM_CACHE(5),
        /** L'opération n'a pas tourné (non demandée, bloquée). */
        SKIPPED(6);

        private final int wireCode;

        OperationOutcome(int wireCode) {
            this.wireCode = wireCode;
        }

        /** Code filaire stable de l'issue. */
        public int wireCode() {
            return wireCode;
        }

        /**
         * Retrouve l'issue depuis son code filaire.
         *
         * @param wireCode code lu sur le canal.
         * @return l'issue correspondante.
         * @throws ProtocolException si le code est inconnu.
         */
        public static OperationOutcome fromWire(int wireCode) {
            for (OperationOutcome outcome : values()) {
                if (outcome.wireCode == wireCode) {
                    return outcome;
                }
            }
            throw new ProtocolException("Issue d'opération inconnue : " + wireCode);
        }
    }

    /** Unité de la grandeur progressée d'une opération (protocole 12). */
    enum ProgressUnit {
        /** La progression se compte en octets. */
        BYTES(1),
        /** La progression se compte en éléments (fichiers, bibliothèques…). */
        ITEMS(2);

        private final int wireCode;

        ProgressUnit(int wireCode) {
            this.wireCode = wireCode;
        }

        /** Code filaire stable de l'unité. */
        public int wireCode() {
            return wireCode;
        }

        /**
         * Retrouve l'unité depuis son code filaire.
         *
         * @param wireCode code lu sur le canal.
         * @return l'unité correspondante.
         * @throws ProtocolException si le code est inconnu.
         */
        public static ProgressUnit fromWire(int wireCode) {
            for (ProgressUnit unit : values()) {
                if (unit.wireCode == wireCode) {
                    return unit;
                }
            }
            throw new ProtocolException("Unité de progression inconnue : " + wireCode);
        }
    }

    /**
     * Événement d'une opération de l'arbre de build (protocole 12, §10 du
     * rapport d'analyse — constats B1-B8) : le moteur expose un ARBRE
     * d'opérations typé — {@code BUILD → TASK → RESOLVE → DOWNLOAD} — chaque
     * nœud avec un début, une progression cadencée et une issue GARANTIE. Une
     * application peut afficher « Build › app:resolveDependencies ›
     * ui-android-1.7.1.aar — 2,1/4,2 Mio », plusieurs barres en parallèle, un
     * débit — sans dépendre de l'analyse du texte.
     *
     * <p>Règles du contrat : tout {@code OperationStarted} a EXACTEMENT UN
     * {@code OperationFinished}, même en échec ou en annulation ; la
     * progression est cadencée dans le temps (au plus 250 ms entre deux
     * émissions) et close par l'issue ; chaque événement porte l'identifiant
     * de SON opération (règle 3, constat B1-B2).</p>
     *
     * <p>Hiérarchie fermée des trois moments d'une opération. Les coquilles
     * plus anciennes ne reçoivent AUCUN de ces événements (le moteur ne les
     * émet qu'après négociation du protocole 12) : le {@link DownloadEvent}
     * existant continue d'être dérivé des mêmes opérations pour elles.</p>
     */
    sealed interface OperationEvent extends BuildEvent permits
            OperationStarted, OperationProgress, OperationFinished {

        /**
         * Identifiant de l'opération concernée — unique dans le flux du build.
         *
         * @return l'identifiant (jamais 0).
         */
        long id();
    }

    /**
     * Début d'une opération de l'arbre.
     *
     * @param buildId   identifiant du build.
     * @param timestamp horodatage côté moteur.
     * @param id        identifiant unique de l'opération.
     * @param parentId  identifiant de l'opération PARENT (0 : la racine, le
     *                  build lui-même).
     * @param kind      nature de l'opération (build, tâche, résolution,
     *                  téléchargement, outil).
     * @param label     libellé court (ex. {@code app:compileJava},
     *                  {@code compileClasspath}, {@code ui-android-1.7.1.aar}).
     * @param taskName  tâche à laquelle l'opération se rattache (vide pour le
     *                  build lui-même).
     * @param details   résumé du contexte (coordonnée Maven et dépôt pour un
     *                  téléchargement, compte de nœuds pour une résolution).
     */
    record OperationStarted(String buildId, long timestamp, long id, long parentId,
                            OperationKind kind, String label, String taskName,
                            String details) implements OperationEvent {
    }

    /**
     * Progression d'une opération — émise au plus toutes les 250 ms, et
     * toujours close par l'issue de l'opération.
     *
     * @param buildId   identifiant du build.
     * @param timestamp horodatage côté moteur.
     * @param id        identifiant de l'opération progressée.
     * @param done      grandeur atteinte (octets ou éléments).
     * @param total     grandeur totale attendue, ou {@code -1} si inconnue.
     * @param unit      unité de la grandeur.
     * @param message   message de progression (peut être vide) — ex.
     *                  {@code dexage : 12/41 bibliothèques}.
     */
    record OperationProgress(String buildId, long timestamp, long id, long done,
                             long total, ProgressUnit unit, String message)
            implements OperationEvent {
    }

    /**
     * Issue d'une opération : GARANTIE pour tout début, même en échec ou en
     * annulation (règle 1, constat B3 — plus jamais de barre orpheline).
     *
     * @param buildId    identifiant du build.
     * @param timestamp  horodatage côté moteur.
     * @param id         identifiant de l'opération close.
     * @param outcome    l'issue (réussite, échec, annulation, à jour, du
     *                   cache, sautée).
     * @param durationMs durée de l'opération en millisecondes.
     * @param failure    cause lisible d'un échec (vide sinon).
     */
    record OperationFinished(String buildId, long timestamp, long id,
                             OperationOutcome outcome, long durationMs, String failure)
            implements OperationEvent {
    }
}
