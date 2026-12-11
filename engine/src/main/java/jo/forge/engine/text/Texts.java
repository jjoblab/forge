package jo.forge.engine.text;

import java.util.List;

/**
 * LE catalogue des messages du moteur, en français et en anglais (protocole 8).
 *
 * <p>La langue des sorties du moteur est un ARGUMENT, comme le niveau de
 * console (décision D-25) : la coquille — ou la ligne de lancement
 * ({@code --lang=fr|en}, {@code FORGE_LANG}) — choisit, le moteur compose,
 * la coquille AFFICHE sans rien retoucher (D-21 : le moteur dicte ses
 * sorties, comme le moteur de référence). Chaque texte émis sur le canal de
 * build, sur stderr de diagnostic ou dans la trace JSON (les VALEURS du
 * journal — les CLÉS du fichier restent le format filaire stable) passe par
 * CE catalogue : une méthode par message, DEUX textes par méthode, jamais
 * de constante au-dehors.</p>
 *
 * <p>Défaut : le français — la langue historique du moteur, celle des
 * coquilles installées (aucune ne voit ses sorties changer sans demander
 * {@code en}). La sélection par build ({@code BuildOptions.language}) prime
 * sur le défaut du processus ; le défaut du processus ({@code --lang} puis
 * {@code FORGE_LANG}) prime sur le français pour les messages hors build
 * (répertoire des tâches, écroulements stderr) et les coquilles anciennes
 * qui n'envoient pas la langue.</p>
 *
 * <p>Charte des textes anglais : la console du moteur de référence —
 * {@code > Task :app:compileJava}, {@code BUILD SUCCESSFUL in 12s},
 * {@code FAILURE: Build failed with a task.}, {@code * What went wrong:},
 * {@code 8 tasks: 7 up-to-date, 1 failed, 4 skipped (non-actionable)}.</p>
 */
public enum Texts {

    /** Le français — la langue historique du moteur. */
    FRENCH("fr"),

    /** L'anglais — la console du moteur de référence. */
    ENGLISH("en");

    /** Le code filaire ({@code fr} / {@code en}). */
    private final String code;

    /** Le défaut du processus : {@code --lang}, puis {@code FORGE_LANG}, puis le français. */
    private static volatile Texts defaultLanguage = FRENCH;

    Texts(String code) {
        this.code = code;
    }

    /**
     * Le code filaire de la langue, échangé dans {@code BuildOptions.language}.
     *
     * @return {@code "fr"} ou {@code "en"}.
     */
    public String code() {
        return code;
    }

    /**
     * Résout une langue demandée : {@code fr} ou {@code en}, insensible à la
     * casse — toute demande illisible retombe sur le français (stable, jamais
     * nul : le moteur compose toujours).
     *
     * @param requested la demande (peut être nulle ou illisible).
     * @return la langue, français par défaut.
     */
    public static Texts of(String requested) {
        if (requested != null) {
            for (Texts language : values()) {
                if (language.code.equalsIgnoreCase(requested.trim())) {
                    return language;
                }
            }
        }
        return FRENCH;
    }

    /**
     * Le défaut du PROCESSUS : posé au lancement ({@code --lang=fr|en}, puis
     * la variable d'environnement {@code FORGE_LANG}), français sinon. Il
     * sert les messages HORS build (répertoire des tâches, stderr
     * d'écroulement) et les coquilles anciennes qui n'envoient pas la langue.
     *
     * @return le défaut du processus (jamais nul).
     */
    public static Texts engineDefault() {
        return defaultLanguage;
    }

    /**
     * Pose le défaut du processus (lancement : {@code --lang}, FORGE_LANG).
     *
     * @param requested la demande (illisible : français ; nulle : ignorée).
     */
    public static void setEngineDefault(String requested) {
        if (requested != null && !requested.isBlank()) {
            defaultLanguage = of(requested);
        }
    }

    // ------------------------------------------------------------------
    // Console de build (BuildConsole) — lignes de tâches, verdict, bloc.
    // ------------------------------------------------------------------

    /** La ligne d'une tâche : {@code > Tâche :app:compileDebugKotlin} — le
     *  chemin complet de Gradle, deux-points initial (D-44 ; défensif : un
     *  nom déjà préfixé ne se double pas). */
    public String taskLine(String taskName) {
        String path = taskName.startsWith(":") ? taskName : ":" + taskName;
        return this == FRENCH ? "> Tâche " + path : "> Task " + path;
    }

    /** Le badge d'une tâche à jour. */
    public String badgeUpToDate() {
        return this == FRENCH ? " — À JOUR" : " — UP-TO-DATE";
    }

    /** Le badge d'une tâche relue d'un cache. */
    public String badgeFromCache() {
        return this == FRENCH ? " — DU CACHE" : " — FROM-CACHE";
    }

    /** Le badge d'une tâche sans source. */
    public String badgeNoSource() {
        return this == FRENCH ? " — SANS SOURCE" : " — NO-SOURCE";
    }

    /** Le badge d'une tâche sautée. */
    public String badgeSkipped() {
        return this == FRENCH ? " — SAUTÉE" : " — SKIPPED";
    }

    /** Le badge d'une tâche échouée. */
    public String badgeFailed() {
        return this == FRENCH ? " — ÉCHOUÉE" : " — FAILED";
    }

    /** Le badge d'une tâche interrompue par l'ANNULATION du build (§5). */
    public String taskBadgeCancelled() {
        return this == FRENCH ? " — ANNULÉE" : " — CANCELLED";
    }

    /**
     * La marque du pluriel français (constat §7) : « s » au-delà de 1, rien
     * sinon — l'accord se fait enfin (« 1 fichier, 2 fichiers », plus jamais
     * « 1 fichier(s) » ni « 1 entrées »).
     *
     * @param count le compte qui décide.
     * @return « s » ou la chaîne vide.
     */
    private static String s(long count) {
        return count > 1 ? "s" : "";
    }

    // ------------------------------------------------------------------
    // Résolveur et transport (constat §6 : plus de français codé en dur —
    // le mode anglais dit l'anglais, JUSQU'AU résolveur et au transport).
    // ------------------------------------------------------------------

    /** Un relogement suivi (avertissement du résolveur). */
    public String relocation(String coordinate, String target) {
        return this == FRENCH
                ? "relogement : " + coordinate + " -> " + target
                : "relocation: " + coordinate + " -> " + target;
    }

    /** Une dépendance sans version, résolue par la version du graphe. */
    public String dependencyWithoutVersion(String target, String by, String version) {
        return this == FRENCH
                ? "dépendance sans version " + target + " (requise par " + by
                        + ") : version " + version + " adoptée du graphe"
                : "versionless dependency " + target + " (required by " + by
                        + "): version " + version + " adopted from the graph";
    }

    /** Une plage de versions Maven, non supportée. */
    public String mavenRangeUnsupported(String version) {
        return this == FRENCH
                ? "plage de versions Maven non supportée : " + version
                        + " — déclarez une version exacte de la dépendance"
                : "Maven version range not supported: " + version
                        + " — declare an exact version of the dependency";
    }

    /** Un artefact introuvable, dépôts essayés à l'appui. */
    public String artifactNotFound(String packaging, String coordinate, String errors) {
        return this == FRENCH
                ? "Artefact " + packaging + " introuvable pour " + coordinate
                        + " — dépôts essayés : " + errors
                : packaging + " artifact not found for " + coordinate
                        + " — repositories tried: " + errors;
    }

    /** Un artefact introuvable, sans détail. */
    public String artifactNotFound(String coordinate) {
        return this == FRENCH
                ? "Artefact introuvable pour " + coordinate
                : "Artifact not found for " + coordinate;
    }

    /** Un cycle de parents POM. */
    public String pomParentCycle(String coordinate, String chain) {
        return this == FRENCH
                ? "Cycle de parents POM à " + coordinate + " — chaîne : " + chain
                : "POM parent cycle at " + coordinate + " — chain: " + chain;
    }

    /** Une chaîne de parents POM trop longue. */
    public String pomParentChainTooLong(String coordinate) {
        return this == FRENCH
                ? "Chaîne de parents POM trop longue (> 20) à " + coordinate
                : "POM parent chain too long (> 20) at " + coordinate;
    }

    /** Une profondeur de parents POM trop grande. */
    public String pomParentsTooDeep(String coordinate) {
        return this == FRENCH
                ? "Profondeur de parents POM trop grande à " + coordinate
                : "POM parents too deep at " + coordinate;
    }

    /** Une nomenclature (BOM) relogée, non supporté. */
    public String bomRelocated(String bom) {
        return this == FRENCH
                ? "Nomenclature " + bom + " relogée — non supporté"
                : "BOM " + bom + " relocated — not supported";
    }

    /** Un POM absent du cache en mode hors ligne. */
    public String pomAbsentOffline(String coordinate) {
        return this == FRENCH
                ? "POM de " + coordinate + " absent du cache et mode hors ligne actif"
                : "POM of " + coordinate + " absent from the cache and offline mode is on";
    }

    /** Une propriété POM inconnue, laissée telle quelle. */
    public String pomUnknownProperty(String value) {
        return this == FRENCH
                ? "propriété POM inconnue laissée telle quelle : " + value
                : "unknown POM property left as is: " + value;
    }

    /** Une dépendance racine non résolue. */
    public String rootDependencyUnresolved(String coordinate) {
        return this == FRENCH
                ? "Dépendance racine non résolue : " + coordinate
                : "Root dependency unresolved: " + coordinate;
    }

    /** La borne de nœuds du graphe dépassée. */
    public String nodesBounded(int bound, String last) {
        return this == FRENCH
                ? "Dépendances : borne de " + bound + " nœuds dépassée"
                        + " (graphe trop large ou cyclique) — dernières"
                        + " coordonnées : " + last
                : "Dependencies: bound of " + bound + " nodes exceeded"
                        + " (graph too wide or cyclic) — last coordinates: " + last;
    }

    /** La profondeur du graphe dépassée. */
    public String depthExceeded(int depth, String to, String chain) {
        return this == FRENCH
                ? "Dépendances : profondeur " + depth + " dépassée à " + to
                        + " — chaîne : " + chain
                : "Dependencies: depth " + depth + " exceeded at " + to
                        + " — chain: " + chain;
    }

    /** Une dépendance sans version ni entrée de gestion. */
    public String versionlessWithoutEntry(String target, String by) {
        return this == FRENCH
                ? "Dépendance sans version et sans entrée de gestion pour " + target
                        + " (requise par " + by + ") : ajoutez une version"
                        + " ou une nomenclature"
                : "Versionless dependency without managed entry for " + target
                        + " (required by " + by + "): add a version or a BOM";
    }

    /** Un dépôt refusé (HTTPS exigé). */
    public String repositoryRefused(String url) {
        return this == FRENCH
                ? "Dépôt refusé (HTTPS exigé, HTTP toléré uniquement en boucle"
                        + " locale) : " + url
                : "Repository refused (HTTPS required, HTTP tolerated on the"
                        + " loopback only): " + url;
    }

    /** Une URL de dépôt invalide. */
    public String repositoryUrlInvalid(String url) {
        return this == FRENCH
                ? "URL de dépôt invalide : " + url
                : "Invalid repository URL: " + url;
    }

    /** Une intégrité refusée (somme publiée contre somme calculée). */
    public String integrityRefused(String url, String algorithm, String expected,
                                   String computed) {
        return this == FRENCH
                ? "Intégrité refusée pour " + url + " : " + algorithm
                        + " attendu " + expected + ", calculé " + computed
                : "Integrity refused for " + url + ": " + algorithm
                        + " expected " + expected + ", computed " + computed;
    }

    /** Aucune somme publiée — intégrité par HTTPS seul. */
    public String noChecksumPublished(String url) {
        return this == FRENCH
                ? "aucune somme publiée pour " + url
                        + " — intégrité assurée par HTTPS seul"
                : "no checksum published for " + url
                        + " — integrity carried by HTTPS alone";
    }

    /** Un code HTTP inattendu. */
    public String httpCode(int code, String url) {
        return this == FRENCH
                ? "HTTP " + code + " pour " + url
                : "HTTP " + code + " for " + url;
    }

    /** Une somme illisible. */
    public String checksumUnreadable(String url, String cause) {
        return this == FRENCH
                ? "somme illisible pour " + url + " (" + cause
                        + ") — téléchargement non vérifié"
                : "checksum unreadable for " + url + " (" + cause
                        + ") — download left unverified";
    }

    /** Une ressource introuvable (signal interne du transport). */
    public String resourceNotFound(String url) {
        return this == FRENCH ? "introuvable : " + url : "not found: " + url;
    }

    /** Un téléchargement annulé (signal interne du transport). */
    public String downloadCancelled(String url) {
        return this == FRENCH
                ? "téléchargement annulé : " + url
                : "download cancelled: " + url;
    }

    /** Une redirection qui dégrade le transport. */
    public String redirectRefused(String from, String next) {
        return this == FRENCH
                ? "redirection refusée pour " + from + " : « " + next
                        + " » dégrade le transport (HTTPS exigé, HTTP toléré"
                        + " uniquement en boucle locale)"
                : "redirect refused for " + from + ": '" + next
                        + "' degrades the transport (HTTPS required, HTTP"
                        + " tolerated on the loopback only)";
    }

    /** Une redirection illisible. */
    public String redirectUnreadable(String from, String location) {
        return this == FRENCH
                ? "redirection illisible pour " + from + " : " + location
                : "unreadable redirect for " + from + ": " + location;
    }

    /** Une redirection sans Location. */
    public String redirectWithoutLocation(String target, int code) {
        return this == FRENCH
                ? "HTTP " + code + " sans Location pour " + target
                : "HTTP " + code + " without Location for " + target;
    }

    /** Trop de redirections suivies. */
    public String tooManyRedirects(String url, String last) {
        return this == FRENCH
                ? "plus de redirections que la limite pour " + url
                        + " (dernière : " + last + ")"
                : "more redirects than the limit for " + url
                        + " (last: " + last + ")";
    }

    /** Une tentative transitoire qui échoue, réessayée. */
    public String retryAttempt(int attempt, int max, String resource, String cause) {
        return this == FRENCH
                ? "tentative " + attempt + "/" + max + " échouée pour " + resource
                        + " (" + cause + ") — nouvelle tentative"
                : "attempt " + attempt + "/" + max + " failed for " + resource
                        + " (" + cause + ") — retrying";
    }

    /** La dépréciation de forge.json (avertissement du chargeur). */
    public String forgeJsonDeprecated() {
        return this == FRENCH
                ? "forge.json est déprécié depuis v0.3.0 : les scripts Gradle"
                        + " (settings.gradle, build.gradle) sont la source du"
                        + " modèle ; forge.json cessera d'être lu à la v0.5.0"
                        + " — migrez"
                : "forge.json is deprecated since v0.3.0: the Gradle scripts"
                        + " (settings.gradle, build.gradle) are the source of"
                        + " the model; forge.json will stop being read at"
                        + " v0.5.0 — migrate";
    }

    /** Une classe de test non chargeable (avertissement, jamais fatal). */
    public String testClassUnloadable(String name) {
        return this == FRENCH
                ? "classe de test non chargeable : " + name
                : "test class not loadable: " + name;
    }

    /** Des classes de test présentes mais non chargeables (cause du mur ART). */
    public String testClassesUnloadable(int count) {
        return this == FRENCH
                ? count + " classe" + s(count) + " de test non chargeable" + s(count)
                : count + " test class(es) not loadable";
    }

    /** Un jar assaini pour d8 (module-info écarté) — DEBUG. */
    public String jarSanitizedForD8(String jar) {
        return this == FRENCH
                ? "jar assaini pour d8 (module-info écarté) : " + jar
                : "jar sanitized for d8 (module-info dropped): " + jar;
    }

    /**
     * Métadonnées Kotlin plus récentes que le dexeur (rapport appareil
     * v0.4.12) : dites UNE fois, sans pile — le dex produit est sain, seules
     * les réécritures de renommage sont impossibles (le mode debug ne renomme
     * rien) ; l'alignement du composant dexeur est un écart consigné.
     */
    public String d8KotlinMetadata() {
        return this == FRENCH
                ? "d8 : métadonnées Kotlin plus récentes que ce dexeur —"
                        + " laissées telles quelles, sans effet sur le bytecode"
                        + " (l'alignement du composant dexeur est consigné)"
                : "d8: Kotlin metadata newer than this dexer — left as-is,"
                        + " no effect on bytecode (dexer component alignment"
                        + " is tracked)";
    }

    /**
     * La raison d'une tâche À JOUR (constat §5) : pourquoi elle peut être
     * sautée — entrées inchangées, sorties présentes.
     */
    public String reasonUpToDate() {
        return this == FRENCH
                ? "Raison : à jour — entrées inchangées depuis le dernier passage"
                : "Reason: up-to-date — inputs unchanged since the last run";
    }

    /**
     * La raison d'une EXÉCUTION (constat §5, l'équivalent du « Task ':x' is
     * not up-to-date because: … » de Gradle en -i) : première exécution,
     * entrée modifiée (laquelle), propriété modifiée (laquelle) ou sortie
     * absente.
     *
     * @param cause  la cause typée.
     * @param detail le détail (chemin, clé de propriété — peut être vide).
     * @return la ligne « Raison : … ».
     */
    public String reasonRun(jo.forge.engine.exec.UpToDateOracle.Cause cause,
                            String detail) {
        String readable = detail == null ? "" : detail;
        return switch (cause) {
            case INPUT_CHANGED -> this == FRENCH
                    ? "Raison : entrée modifiée — " + readable
                    : "Reason: input changed — " + readable;
            case PROPERTY_CHANGED -> this == FRENCH
                    ? "Raison : propriété modifiée — " + readable
                    : "Reason: property changed — " + readable;
            case OUTPUT_MISSING -> this == FRENCH
                    ? "Raison : sortie absente — reconstruite"
                    : "Reason: output missing — rebuilt";
            default -> this == FRENCH
                    ? "Raison : première exécution"
                    : "Reason: first run";
        };
    }

    /** La raison d'une re-exécution forcée ({@code --rerun-tasks},
     *  protocole 17, D-44) — le pendant INFO du « not up-to-date because ». */
    public String reasonRerun() {
        return this == FRENCH
                ? "Raison : re-exécution demandée (--rerun-tasks)"
                : "Reason: rerun requested (--rerun-tasks)";
    }

    /** La ligne d'une tâche en SIMULATION ({@code --dry-run}, protocole 17,
     *  D-44) : la forme TERSE de Gradle, sans préfixe ni tiret. */
    public String dryRunLine(String taskName) {
        return taskName + " SKIPPED";
    }

    /** Le verdict de réussite — la forme de Gradle, la tâche fautive vit
     *  dans le bloc d'échec, le décompte est une LIGNE SÉPARÉE (D-44). */
    public String buildSuccess(String duration) {
        return this == FRENCH
                ? "BUILD RÉUSSI en " + duration
                : "BUILD SUCCESSFUL in " + duration;
    }

    /** Le verdict d'annulation — la forme de Gradle. */
    public String buildCancelled(String duration) {
        return this == FRENCH
                ? "BUILD ANNULÉ en " + duration
                : "BUILD CANCELLED in " + duration;
    }

    /** Le verdict d'échec — comme Gradle : la tâche fautive vit dans le bloc
     *  {@code What went wrong}, pas dans la ligne de verdict (D-44). */
    public String buildFailed(String duration) {
        return this == FRENCH
                ? "BUILD ÉCHOUÉ en " + duration
                : "BUILD FAILED in " + duration;
    }

    /** La description de l'agrégat testClasses (D-44). */
    public String testClassesDescription(int count) {
        return this == FRENCH
                ? "Assemble les classes de test (" + count + " tâche"
                        + (count > 1 ? "s" : "") + " de test)"
                : "Assembles the test classes (" + count + " test task"
                        + (count > 1 ? "s" : "") + ")";
    }

    /** L'entête du rapport de la tâche help (protocole 17, D-44). */
    public String helpWelcome() {
        return this == FRENCH
                ? "Pour lancer un build : la cible (assemble, :app:compileDebugKotlin,"
                        + " core:testClasses) et ses options (--dry-run, -x,"
                        + " --rerun-tasks, --continue…). Le répertoire complet :"
                        + " tasks."
                : "To run a build: the target (assemble, :app:compileDebugKotlin,"
                        + " core:testClasses) and its options (--dry-run, -x,"
                        + " --rerun-tasks, --continue...). The full directory:"
                        + " tasks.";
    }

    /** L'entête du rapport de la tâche tasks. */
    public String tasksHeader() {
        return this == FRENCH
                ? "Les tâches exécutables de ce projet :"
                : "The runnable tasks of this project:";
    }

    /** L'entête du rapport de la tâche projects. */
    public String projectsHeader() {
        return this == FRENCH
                ? "Les modules de ce projet :"
                : "The modules of this project:";
    }

    /** L'entête du rapport de la tâche properties. */
    public String propertiesHeader() {
        return this == FRENCH
                ? "Les propriétés de ce projet :"
                : "The properties of this project:";
    }

    /** L'entête du rapport de la tâche dependencies (l'écart y est dit :
     *  l'arbre RÉSOLU vit dans resolveDependencies). */
    public String dependenciesHeader() {
        return this == FRENCH
                ? "Les dépendances DÉCLARÉES par module (l'arbre résolu vit"
                        + " dans la tâche resolveDependencies) :"
                : "The DECLARED dependencies per module (the resolved tree"
                        + " lives in the resolveDependencies task):";
    }

    /** Le journal de la tâche installDebug : la délégation honnête à la
     *  coquille (protocole 17, D-44) — le paquet est construit et signé,
     *  l'installation est le geste de la coquille, dit tel quel. */
    public String installDelegated() {
        return this == FRENCH
                ? "installation déléguée à la coquille — l'APK signé est"
                        + " prêt, la demande d'installation part à l'issue"
                        + " du build (PackageInstaller est le geste de la"
                        + " coquille, pas du moteur)"
                : "installation delegated to the shell — the signed APK is"
                        + " ready, the install request follows the build"
                        + " (PackageInstaller is the shell's gesture, not"
                        + " the engine's)";
    }

    /** La première ligne du bloc d'échec : la forme de Gradle, tâche non
     *  citée (la ligne suivante la nomme). */
    public String failureAtTask(String task) {
        return this == FRENCH
                ? "ÉCHEC : le build a échoué d'une exception."
                : "FAILURE: Build failed with an exception.";
    }

    /** La première ligne du bloc d'échec sans tâche. */
    public String failureBeforeTasks() {
        return this == FRENCH
                ? "ÉCHEC : le build a échoué avant toute tâche."
                : "FAILURE: Build failed before any task.";
    }

    /** La ligne « ce qui s'est passé » du bloc d'échec : la tâche fautive,
     *  comme Gradle (« Execution failed for task ':x'. ») — le chemin
     *  complet, deux-points initial (D-44). */
    public String executionFailedForTask(String task) {
        return this == FRENCH
                ? "Exécution échouée pour la tâche ':" + task + "'."
                : "Execution failed for task ':" + task + "'.";
    }

    /** Le titre du bloc « ce qui s'est passé » — la forme de Gradle. */
    public String whatHappenedTitle() {
        return this == FRENCH ? "* Ce qui s'est passé :" : "* What went wrong:";
    }

    /**
     * La CAUSE du bloc d'échec, ligne « &gt; » de Gradle : la cause seule
     * (première ligne), le décompte CORRECT à ses côtés — un écrasement ne
     * vaut plus « 33 erreurs » pour une pile de 33 lignes (rapport appareil
     * v0.4.13, §2.4.6 : la pile va au journal DEBUG, la cause se compte UNE
     * fois).
     */
    public String whatHappenedCause(String cause, long errors, long warnings) {
        String readable = cause == null ? "" : cause.trim();
        String counts = errors <= 1 && warnings == 0
                ? "" : " (" + errors + (errors > 1
                        ? this == FRENCH ? " erreurs" : " errors"
                        : this == FRENCH ? " erreur" : " error")
                + (warnings > 0
                        ? ", " + warnings + (this == FRENCH
                                ? " avertissement" + (warnings > 1 ? "s" : "")
                                : " warning" + (warnings > 1 ? "s" : ""))
                        : "") + ")";
        return readable.isBlank() ? ">" + counts
                : "> " + readable + counts;
    }

    /**
     * La ligne « essayez » du bloc d'échec (constat §7 : HONNÊTE — la pile
     * n'est visible qu'en DEBUG, le texte ne le laissait pas croire).
     */
    public String tryRerunVerbose() {
        return this == FRENCH
                ? "* Essayez : relancer en mode détaillé (INFO) pour le contexte, "
                        + "en mode complet (DEBUG) pour la pile — la trace "
                        + "complète reste dans .forge/traces/"
                : "* Try: rerun with the verbose (INFO) console level for context, "
                        + "the full (DEBUG) level for the stack — the complete "
                        + "trace stays in .forge/traces/";
    }

    /** La ligne d'un téléchargement fini. */
    public String downloadLine(String resource, String size) {
        return "↓ " + resource + " (" + size + ")";
    }

    /**
     * Une durée lisible au FORMAT COMPACT de Gradle (D-44) : « 240ms »,
     * « 45s », « 1m 13s », « 5m 0s » — la forme exacte des verdicts
     * constatée sur les builds réels.
     */
    public String durationReadable(long durationMs) {
        if (durationMs < 1000) {
            return durationMs + "ms";
        }
        long seconds = durationMs / 1000;
        if (seconds < 60) {
            return seconds + "s";
        }
        return seconds / 60 + "m " + seconds % 60 + "s";
    }

    /** Une taille lisible : octets, kio, Mio (une décimale à partir du Mio). */
    public String sizeReadable(long bytes) {
        if (bytes < 1024) {
            return this == FRENCH ? bytes + " o" : bytes + " B";
        }
        if (bytes < 1024L * 1024) {
            return bytes / 1024 + (this == FRENCH ? " Kio" : " KiB");
        }
        return String.format(java.util.Locale.ROOT, "%.1f", bytes / (1024.0 * 1024.0))
                .replace('.', this == FRENCH ? ',' : '.')
                + (this == FRENCH ? " Mio" : " MiB");
    }

    // ------------------------------------------------------------------
    // Exécuteur (TaskExecutor) — échecs, annulation, décompte, piles.
    // ------------------------------------------------------------------

    /** L'échec d'une tâche, cause citée. */
    public String taskFailed(String taskName, String cause) {
        return this == FRENCH
                ? "Échec de " + taskName + " : " + cause
                : taskName + " failed: " + cause;
    }

    /** Une tâche annulée pendant son exécution. */
    public String taskCancelled(String taskName) {
        return this == FRENCH
                ? "Tâche " + taskName + " annulée"
                : "Task " + taskName + " cancelled";
    }

    /** Une erreur non attrapée dans une tâche (filet de sécurité). */
    public String uncaughtError(String taskName, String type, String cause) {
        return this == FRENCH
                ? "Erreur non attrapée dans " + taskName + " (" + type + ") : " + cause
                : "Uncaught error in " + taskName + " (" + type + "): " + cause;
    }

    /**
     * Le préfixe d'une cause chaînée dans une pile (§7) : le format STANDARD
     * de la JVM — « Caused by: » — les outils (IDE, analyseurs) le reconnaissent.
     */
    public String stackCausedBy() {
        return "Caused by: ";
    }

    /**
     * Le préfixe d'un cadre de pile (§7) : « at », le format STANDARD de la
     * JVM — la pile reste reconnaissable par les outils, dans TOUTES les
     * langues (KspRunner l'appliquait déjà ; l'exécuteur traduisait « à »).
     */
    public String stackFrameAt(String frame) {
        return "    at " + frame;
    }

    /**
     * Le décompte final du build : « 8 tâches : 7 à jour, 1 échouée,
     * 2 sans source, 4 sautées (non actionnables) » — les sautées et les sans
     * source ne sont pas actionnables, elles n'entrent pas dans le compte des
     * tâches utiles.
     *
     * @param executed  tâches exécutées.
     * @param upToDate  tâches à jour.
     * @param fromCache tâches relues d'un cache.
     * @param failed    tâches échouées.
     * @param skipped   tâches sautées (non actionnables).
     * @param noSource  tâches sans source (non actionnables : rien à faire).
     * @return la ligne de décompte.
     */
    public String summaryCounts(int executed, int upToDate, int fromCache,
                                int failed, int skipped, int noSource) {
        int actionable = executed + upToDate + fromCache + failed;
        StringBuilder text = new StringBuilder().append(actionable);
        if (this == FRENCH) {
            // Constat §7 : « actionnables » — les sautées ne comptent pas,
            // « 3 tâches : 3 exécutées » ressemblait à une erreur d'addition.
            text.append(" tâche").append(actionable > 1 ? "s" : "")
                    .append(" actionnable").append(actionable > 1 ? "s" : "")
                    .append(" : ");
        } else {
            text.append(" actionable task").append(actionable == 1 ? "" : "s")
                    .append(": ");
        }
        List<String> parts = new java.util.ArrayList<>();
        if (executed > 0) {
            parts.add(executed + (this == FRENCH
                    ? " exécutée" + (executed > 1 ? "s" : "")
                    : " executed"));
        }
        if (upToDate > 0) {
            parts.add(upToDate + (this == FRENCH ? " à jour" : " up-to-date"));
        }
        if (fromCache > 0) {
            parts.add(fromCache + (this == FRENCH ? " du cache" : " from cache"));
        }
        if (noSource > 0) {
            parts.add(noSource + (this == FRENCH ? " sans source" : " no-source"));
        }
        if (failed > 0) {
            parts.add(failed + (this == FRENCH
                    ? " échouée" + (failed > 1 ? "s" : "")
                    : " failed"));
        }
        if (parts.isEmpty()) {
            text.append(this == FRENCH ? "aucune" : "none");
        } else {
            text.append(String.join(", ", parts));
        }
        if (skipped > 0) {
            text.append(", ").append(skipped);
            if (this == FRENCH) {
                text.append(" sautée").append(skipped > 1 ? "s" : "")
                        .append(" (non actionnables)");
            } else {
                text.append(" skipped (non-actionable)");
            }
        }
        return text.toString();
    }

    // ------------------------------------------------------------------
    // Serveur (BuildEngineServer) — messages du build et du canal.
    // ------------------------------------------------------------------

    /** Le nom du projet lu de rootProject.name (INFO, D-44 : lu, plus
     *  jamais « ignoré »). */
    public String projectNamed(String name) {
        return this == FRENCH
                ? "nom du projet : " + name + " (lu de rootProject.name)"
                : "project name: " + name + " (read from rootProject.name)";
    }

    /** L'annonce d'un build (INFO). */
    public String building(String root) {
        return this == FRENCH ? "build de " + root : "building " + root;
    }

    /** L'annonce d'un sync (INFO). */
    public String syncing(String root) {
        return this == FRENCH ? "sync de " + root : "syncing " + root;
    }

    /** Le préfixe des avertissements d'import du modèle (WARN). */
    public String modelImport(String warning) {
        return this == FRENCH ? "import du modèle : " + warning
                : "model import: " + warning;
    }

    /** L'émission du modèle d'espace de travail (INFO, partie I-B). */
    public String workspaceModelEmitted() {
        return this == FRENCH
                ? "modèle d'espace de travail émis : .forge/workspace.json"
                : "workspace model emitted: .forge/workspace.json";
    }

    /** L'annonce du nombre de modules d'un sync (INFO). */
    public String syncModules(int count) {
        return this == FRENCH
                ? "sync : " + count + " module" + s(count) + " à résoudre"
                : "sync: " + count + " module" + s(count) + " to resolve";
    }

    /** L'annonce de la cible demandée et de sa clôture (INFO). */
    public String requestedTargets(List<String> targets, int closure) {
        return this == FRENCH
                ? "cible demandée : " + targets + " — " + closure
                        + " tâche" + s(closure) + " dans la clôture"
                : "requested target: " + targets + " — " + closure + " task" + s(closure) + " in the closure";
    }

    /** Le préfixe des avertissements du magasin d'empreintes (WARN). */
    public String fingerprintStore(String warning) {
        return this == FRENCH ? "magasin d'empreintes : " + warning
                : "fingerprint store: " + warning;
    }

    /** L'échec interne du moteur (message de fin propre, jamais un écroulement). */
    public String engineInternalError(String type, String message) {
        return this == FRENCH
                ? "erreur interne du moteur : " + type + " — " + message
                : "engine internal error: " + type + " — " + message;
    }

    /** Le projet est illisible (répertoire des tâches). */
    public String projectUnreadable(String message) {
        return this == FRENCH ? "Projet illisible : " + message
                : "Unreadable project: " + message;
    }

    /** L'échec du répertoire des tâches (répertoire impossible). */
    public String tasksListingImpossible(String type, String message) {
        return this == FRENCH
                ? "répertoire de tâches impossible : " + type
                        + (message == null || message.isEmpty() ? "" : " — " + message)
                : "task listing impossible: " + type
                        + (message == null || message.isEmpty() ? "" : " — " + message);
    }

    /** Le stderr d'écroulement du canal de contrôle (EngineMain). */
    public String channelCrash(String message) {
        return this == FRENCH
                ? "Écroulement du canal de contrôle : " + message
                : "Control channel crash: " + message;
    }

    /** Le stderr d'erreur de protocole (EngineMain). */
    public String protocolErrorCrash(String message) {
        return this == FRENCH
                ? "Erreur de protocole : " + message
                : "Protocol error: " + message;
    }

    // ------------------------------------------------------------------
    // Import du modèle — le lecteur statique (suite de D-26) : les
    // constructions Gradle non comprises, localisées (chantier 0 de la
    // feuille de route de limites-et-suite.md).
    // ------------------------------------------------------------------

    /** Aucun settings.gradle : le répertoire n'est pas un projet Gradle. */
    public String importNoSettings(String root) {
        return this == FRENCH
                ? "Aucun settings.gradle dans " + root
                        + " : ce n'est pas un projet Gradle"
                : "No settings.gradle in " + root + ": not a Gradle project";
    }

    /** Un include non compris (WARN). */
    public String importIncludeIgnored(String rendered) {
        return this == FRENCH
                ? "include non compris, ignoré : " + rendered
                : "unrecognized include, ignored: " + rendered;
    }

    /** Le settings.gradle sans aucun module (échec d'import). */
    public String importNoModules() {
        return this == FRENCH
                ? "settings.gradle n'inclut aucun module"
                : "settings.gradle includes no module";
    }

    /** Les dépôts d'un bloc settings importés (INFO). */
    public String importRepositoriesImported(String name) {
        return this == FRENCH
                ? "dépôts de « " + name + " » importés (s'appliquent à tous"
                        + " les modules)"
                : "repositories of '" + name + "' imported (they apply to"
                        + " all modules)";
    }

    /** Une tâche personnalisée déclarée, non exécutée (WARN). */
    public String importCustomTaskNotRun(String name, String type,
            String dependence) {
        return this == FRENCH
                ? "tâche personnalisée « " + name + " » (" + type
                        + ") non exécutée — " + dependence
                        + " ; les sorties peuvent différer de Gradle"
                : "custom task '" + name + "' (" + type + ") not run — "
                        + dependence + "; outputs may differ from Gradle";
    }

    /** Aucune tâche du build ne dépend d'une tâche personnalisée. */
    public String importCustomTaskNoHook() {
        return this == FRENCH
                ? "aucune tâche du build n'en dépend"
                : "no build task depends on it";
    }

    /** Les tâches du build qui dépendent d'une tâche personnalisée. */
    public String importCustomTaskHook(String hooks) {
        return this == FRENCH
                ? hooks + " en dépend"
                : hooks + " depends on it";
    }

    /** La rupture safeargs : les classes de navigation non générées. */
    public String importPluginNavigationBreakage() {
        return this == FRENCH
                ? "les classes Directions/Args de la navigation ne seront"
                        + " pas générées — la compilation échouera sur ces"
                        + " symboles"
                : "the navigation Directions/Args classes will not be"
                        + " generated — the compilation will fail on these"
                        + " symbols";
    }

    /** La rupture google-services : les ressources Firebase non générées. */
    public String importPluginGoogleServicesBreakage() {
        return this == FRENCH
                ? "les ressources Firebase ne seront pas générées depuis"
                        + " google-services.json — Firebase échouera à"
                        + " l'exécution"
                : "the Firebase resources will not be generated from"
                        + " google-services.json — Firebase will fail at"
                        + " runtime";
    }

    /** Une déclaration de tâche au nom non lisible (WARN). */
    public String importTaskDeclarationNoName(String rendered) {
        return this == FRENCH
                ? "déclaration de tâche non exécutée (nom non lisible) : "
                        + rendered
                : "task declaration not run (unreadable name): " + rendered;
    }

    /** pluginManagement, hors périmètre (INFO). */
    public String importPluginManagementIgnored() {
        return this == FRENCH
                ? "pluginManagement ignoré (dépôts de plugins hors"
                        + " périmètre)"
                : "pluginManagement ignored (plugin repositories out of"
                        + " scope)";
    }

    /** Un module sans build.gradle (WARN). */
    public String importModuleNoBuildGradle(String name) {
        return this == FRENCH
                ? "module " + name + " : aucun build.gradle, module"
                        + " java-library vide supposé"
                : "module " + name + ": no build.gradle, empty java-library"
                        + " module assumed";
    }

    /** Un module Kotlin Multiplatform, import best-effort (WARN). */
    public String importKmpNotDelivered(String name) {
        return this == FRENCH
                ? "module " + name + " : Kotlin Multiplatform non livré"
                        + " — import best-effort comme un module Kotlin"
                        + " (ensembles de sources non reconnus)"
                : "module " + name + ": Kotlin Multiplatform not delivered"
                        + " — best-effort import as a Kotlin module (source"
                        + " sets unrecognized)";
    }

    /** Un énoncé ksp non compris (WARN). */
    public String importKspStatementUnrecognized(String rendered) {
        return this == FRENCH
                ? "énoncé ksp non compris (seuls arg(\"clef\", \"valeur\")"
                        + " statiques sont lus) : " + rendered
                : "unrecognized ksp statement (only static"
                        + " arg(\"key\", \"value\") are read): " + rendered;
    }

    /** Un plugin non reconnu (WARN). */
    public String importPluginUnrecognized(String rendered) {
        return this == FRENCH
                ? "plugin non reconnu, ignoré : " + rendered
                : "unrecognized plugin, ignored: " + rendered;
    }

    /** Un plugin dont le compilateur est livré avec le moteur (INFO). */
    public String importPluginCompilerBundled(String id, String idGradle) {
        return this == FRENCH
                ? "plugin " + id + " pris en charge : le plugin compilateur "
                        + idGradle + " est livré avec le moteur"
                        + " (chantier 10)"
                : "plugin " + id + " supported: compiler plugin " + idGradle
                        + " ships with the engine (worksite 10)";
    }

    /** Un plugin qui casse : l'import refuse un build qui ne peut pas
     *  tenir (échec d'import). */
    public String importPluginRefused(String id, String breakage,
            String script) {
        return this == FRENCH
                ? "plugin " + id + " non pris en charge : " + breakage
                        + " (supprimez-le ou migrez — l'import refuse un"
                        + " build qui ne peut pas tenir ; script " + script
                        + ")"
                : "plugin " + id + " not supported: " + breakage
                        + " (remove or migrate it — the import refuses a"
                        + " build that cannot hold; script " + script + ")";
    }

    /** Le plugin kapt, non livrable (WARN). */
    public String importPluginKapt(String id) {
        return this == FRENCH
                ? "plugin " + id + " non pris en charge : kapt n'est pas"
                        + " livrable sous Forge (KSP est le chemin exécuté"
                        + " — les kapt(…) sont signalés séparément)"
                : "plugin " + id + " not supported: kapt is not deliverable"
                        + " under Forge (KSP is the executed path —"
                        + " kapt(…) entries are reported separately)";
    }

    /** Un plugin sans effet sous Forge (WARN). */
    public String importPluginNoEffect(String id) {
        return this == FRENCH
                ? "plugin " + id + " non pris en charge — aucun effet sous"
                        + " Forge : le build peut différer de Gradle"
                : "plugin " + id + " not supported — no effect under Forge:"
                        + " the build may differ from Gradle";
    }

    /** mavenLocal, non importé (WARN). */
    public String importMavenLocalIgnored() {
        return this == FRENCH
                ? "mavenLocal non importé (le moteur a sa réplique locale)"
                : "mavenLocal not imported (the engine has its local"
                        + " replica)";
    }

    /** Un dépôt maven importé (INFO). */
    public String importMavenRepositoryImported(String url) {
        return this == FRENCH
                ? "dépôt maven importé : " + url
                : "maven repository imported: " + url;
    }

    /** Un dépôt maven sans URL lisible (WARN). */
    public String importMavenRepositoryNoUrl() {
        return this == FRENCH
                ? "dépôt maven sans URL lisible, ignoré : dépôts"
                        + " personnalisés hors périmètre"
                : "maven repository without a readable URL, ignored:"
                        + " custom repositories out of scope";
    }

    /** Un dépôt ivy non reconnu (WARN). */
    public String importIvyRepositoryIgnored(String url) {
        String suffixe = url == null ? "" : " (URL " + url + ")";
        return this == FRENCH
                ? "dépôt ivy non reconnu, ignoré" + suffixe
                        + " : dépôts personnalisés hors périmètre"
                : "unrecognized ivy repository, ignored" + suffixe
                        + ": custom repositories out of scope";
    }

    /** Un dépôt non reconnu (WARN). */
    public String importRepositoryUnrecognized(String rendered) {
        return this == FRENCH
                ? "dépôt non reconnu, ignoré : " + rendered
                : "unrecognized repository, ignored: " + rendered;
    }

    /** Un processeur d'annotations lu (INFO). */
    public String importAnnotationProcessorRead(String coordinate) {
        return this == FRENCH
                ? "processeur d'annotations lu : " + coordinate
                        + " (exécuté à la compilation Java du module)"
                : "annotation processor read: " + coordinate
                        + " (run at the module's Java compilation)";
    }

    /** testAnnotationProcessor, non exécuté (WARN). */
    public String importTestAnnotationProcessorNotRun(String rendered) {
        return this == FRENCH
                ? "testAnnotationProcessor n'est pas exécuté (pas d'apt au"
                        + " source set de test — limite documentée) : "
                        + rendered
                : "testAnnotationProcessor is not run (no apt on the test"
                        + " source set — documented limit): " + rendered;
    }

    /** Un processeur KSP lu (INFO). */
    public String importKspProcessorRead(String coordinate) {
        return this == FRENCH
                ? "processeur KSP lu : " + coordinate
                        + " (exécuté à la tâche kspKotlin du module)"
                : "KSP processor read: " + coordinate
                        + " (run at the module's kspKotlin task)";
    }

    /** Un énoncé KSP de test, non exécuté (WARN). */
    public String importKspTestNotRun(String name, String coordinate) {
        return this == FRENCH
                ? name + " n'est pas exécuté (pas de génération KSP au"
                        + " source set de test — limite documentée) : "
                        + coordinate
                : name + " is not run (no KSP generation on the test source"
                        + " set — documented limit): " + coordinate;
    }

    /** Un énoncé kapt lu mais jamais exécuté (WARN). */
    public String importKaptNeverRun(String name, String coordinate) {
        return this == FRENCH
                ? name + " lu mais jamais exécuté — kapt exige le frontal"
                        + " javac et sa génération de stubs, non livrable"
                        + " ici : " + coordinate + " ; la compilation du"
                        + " module échouera d'un diagnostic honnête —"
                        + " déclarez le processeur en ksp(...) (le chemin"
                        + " KSP s'exécute, lui) ou voir"
                        + " docs/limites-et-suite.md"
                : name + " read but never run — kapt requires the javac"
                        + " frontend and its stub generation, not"
                        + " deliverable here: " + coordinate + "; the"
                        + " module compilation will fail with an honest"
                        + " diagnostic — declare the processor with"
                        + " ksp(...) (the KSP path does run) or see"
                        + " docs/limites-et-suite.md";
    }

    /** Une dépendance non reconnue (WARN). */
    public String importDependencyUnrecognized(String rendered) {
        return this == FRENCH
                ? "dépendance non reconnue, ignorée : " + rendered
                : "unrecognized dependency, ignored: " + rendered;
    }

    /** Un sous-bloc de configuration non importé (WARN). */
    public String importUnderBlockNotImported(String name) {
        return this == FRENCH
                ? "sous-bloc non importé : " + name
                : "sub-block not imported: " + name;
    }

    /** Un processeur sans argument (WARN). */
    public String importProcessorNoArgument(String display) {
        return this == FRENCH
                ? "processeur sans argument, ignoré : " + display
                : "processor without argument, ignored: " + display;
    }

    /** Un processeur non reconnu (WARN). */
    public String importProcessorUnrecognized(String display) {
        return this == FRENCH
                ? "processeur non reconnu, ignoré : " + display
                : "unrecognized processor, ignored: " + display;
    }

    /** Un processeur par catalogue, sans catalogue (WARN). */
    public String importProcessorCatalogMissing(String display) {
        return this == FRENCH
                ? "processeur par catalogue non résolu (pas de"
                        + " gradle/libs.versions.toml) : " + display
                : "catalog-based processor unresolved (no"
                        + " gradle/libs.versions.toml): " + display;
    }

    /** Une version d'alias manquante au catalogue (WARN). */
    public String importCatalogVersionMissing(String accessor) {
        return this == FRENCH
                ? "version manquante pour l'alias libs." + accessor
                        + " — ajoutez-la au catalogue"
                : "version missing for alias libs." + accessor
                        + " — add it to the catalog";
    }

    /** Un alias de catalogue inconnu (WARN). */
    public String importCatalogAliasUnknown(String accessor, List<String> known) {
        return this == FRENCH
                ? "alias de catalogue inconnu : libs." + accessor
                        + " (connus : " + known + ")"
                : "unknown catalog alias: libs." + accessor
                        + " (known: " + known + ")";
    }

    /** Un ensemble de sources hors périmètre (INFO). */
    public String importSourceSetIgnored(String name) {
        return this == FRENCH
                ? "ensemble de sources " + name + " hors périmètre, ignoré"
                : "source set " + name + " out of scope, ignored";
    }

    /** Un énoncé sourceSets non compris (WARN). */
    public String importSourceSetStatementUnrecognized(String sourceSet,
            String name) {
        return this == FRENCH
                ? "sourceSets." + sourceSet + "." + name
                        + " non compris, ignoré"
                : "sourceSets." + sourceSet + "." + name
                        + " unrecognized, ignored";
    }

    /** Un énoncé sourceSets appliqué (INFO). */
    public String importSourceSetStatementApplied(String sourceSet,
            String name, String directories) {
        return this == FRENCH
                ? "sourceSets." + sourceSet + "." + name + " appliqué : "
                        + directories
                : "sourceSets." + sourceSet + "." + name + " applied: "
                        + directories;
    }

    /** Une dépendance sans argument (WARN). */
    public String importDependencyNoArgument(String display) {
        return this == FRENCH
                ? "dépendance sans argument, ignorée : " + display
                : "dependency without argument, ignored: " + display;
    }

    /** Un BOM non importé (WARN). */
    public String importBomNotImported(String display) {
        return this == FRENCH
                ? "BOM non importé (contraintes d'alignement à venir) : "
                        + display
                : "BOM not imported (alignment constraints to come): "
                        + display;
    }

    /** Une dépendance par catalogue, sans catalogue (WARN). */
    public String importDependencyCatalogMissing(String display) {
        return this == FRENCH
                ? "dépendance par catalogue non résolue (pas de"
                        + " gradle/libs.versions.toml) : " + display
                : "catalog-based dependency unresolved (no"
                        + " gradle/libs.versions.toml): " + display;
    }

    /** Un alias non résolu — le catalogue absent ou sans l'alias (WARN). */
    public String importAliasUnresolved(boolean catalogueAbsent,
            String rendered) {
        String motif = catalogueAbsent
                ? (this == FRENCH
                        ? "absent : gradle/libs.versions.toml"
                        : "missing: gradle/libs.versions.toml")
                : (this == FRENCH ? "sans cet alias"
                                  : "without this alias");
        return this == FRENCH
                ? "alias non résolu (catalogue " + motif + ") : " + rendered
                : "unresolved alias (catalog " + motif + "): " + rendered;
    }

    /** Un alias de plugin inconnu (WARN). */
    public String importPluginAliasUnknown(String accessor) {
        return this == FRENCH
                ? "alias de plugin inconnu : libs.plugins." + accessor
                : "unknown plugin alias: libs.plugins." + accessor;
    }

    /** Une version interpolée non résolue (WARN). */
    public String importInterpolatedVersion(String coordinate) {
        return this == FRENCH
                ? "version interpolée non résolue (" + coordinate
                        + ") — déclarez la valeur dans gradle.properties,"
                        + " ext ou val ; la coordonnée passe telle quelle"
                : "interpolated version unresolved (" + coordinate
                        + ") — declare the value in gradle.properties, ext"
                        + " or val; the coordinate passes as is";
    }

    /** Une propriété booléenne non comprise (WARN). */
    public String importBooleanPropertyUnrecognized(String key,
            String cleaned, String fallback) {
        return this == FRENCH
                ? "propriété " + key + " non comprise : " + cleaned
                        + " (booléen attendu) — le défaut " + fallback
                        + " suit"
                : "property " + key + " unrecognized: " + cleaned
                        + " (boolean expected) — default " + fallback
                        + " follows";
    }

    /** buildTypes.release lu (INFO). */
    public String importReleaseRead() {
        return this == FRENCH
                ? "buildTypes.release lu (chantier 7) — minification,"
                        + " règles ProGuard et signature release construites"
                : "buildTypes.release read (worksite 7) — minification,"
                        + " ProGuard rules and release signing built";
    }

    /** minifyEnabled non compris (WARN). */
    public String importMinifyUnrecognized(String rendered) {
        return this == FRENCH
                ? "minifyEnabled non compris : " + rendered
                : "minifyEnabled unrecognized: " + rendered;
    }

    /** shrinkResources non compris (WARN). */
    public String importShrinkUnrecognized(String rendered) {
        return this == FRENCH
                ? "shrinkResources non compris : " + rendered
                : "shrinkResources unrecognized: " + rendered;
    }

    /** getDefaultProguardFile lu (INFO). */
    public String importDefaultProguardRead() {
        return this == FRENCH
                ? "getDefaultProguardFile lu — les règles par défaut d'AGP"
                        + " sont EMBARQUÉES dans le moteur"
                : "getDefaultProguardFile read — AGP's default rules are"
                        + " EMBEDDED in the engine";
    }

    /** Une règle proguard non comprise (WARN). */
    public String importProguardRuleUnrecognized(String rendered) {
        return this == FRENCH
                ? "règle proguard non comprise : " + rendered
                : "proguard rule unrecognized: " + rendered;
    }

    /** signingConfig non compris (WARN). */
    public String importSigningConfigUnrecognized(String rendered) {
        return this == FRENCH
                ? "signingConfig non compris : " + rendered
                : "signingConfig unrecognized: " + rendered;
    }

    /** Un buildConfigField de release non compris (WARN). */
    public String importReleaseBuildConfigFieldUnrecognized(String rendered) {
        return this == FRENCH
                ? "buildConfigField de release non compris : " + rendered
                : "release buildConfigField unrecognized: " + rendered;
    }

    /** Un resValue de release non compris (WARN). */
    public String importReleaseResValueUnrecognized(String rendered) {
        return this == FRENCH
                ? "resValue de release non compris : " + rendered
                : "release resValue unrecognized: " + rendered;
    }

    /** Un énoncé buildTypes.release non compris (INFO). */
    public String importReleaseStatementIgnored(String rendered) {
        return this == FRENCH
                ? "énoncé buildTypes.release non compris, ignoré : "
                        + rendered
                : "unrecognized buildTypes.release statement, ignored: "
                        + rendered;
    }

    /** Un énoncé signingConfig non compris (INFO). */
    public String importSigningStatementIgnored(String configuration,
            String rendered) {
        return this == FRENCH
                ? "énoncé signingConfig." + configuration + " non compris"
                        + " (les mots de passe arrivent par l'environnement)"
                        + " : " + rendered
                : "unrecognized signingConfig." + configuration
                        + " statement (passwords arrive through the"
                        + " environment): " + rendered;
    }

    /** Un énoncé viewBinding non compris (WARN). */
    public String importViewBindingUnrecognized(String rendered) {
        return this == FRENCH
                ? "énoncé viewBinding non compris (seul enabled est lu) : "
                        + rendered
                : "unrecognized viewBinding statement (only enabled is"
                        + " read): " + rendered;
    }

    /** buildTypes.debug lu (INFO). */
    public String importDebugRead() {
        return this == FRENCH
                ? "buildTypes.debug lu (Forge construit la variante debug)"
                        + " — champs, resValue et suffixe d'identifiant"
                        + " appliqués"
                : "buildTypes.debug read (Forge builds the debug variant)"
                        + " — fields, resValue and identifier suffix"
                        + " applied";
    }

    /** Une variante non construite (INFO). */
    public String importBuildTypeIgnored(String name) {
        return this == FRENCH
                ? "buildTypes." + name + " ignoré — Forge construit les"
                        + " variantes debug et release, cette variante"
                        + " n'existera pas"
                : "buildTypes." + name + " ignored — Forge builds the debug"
                        + " and release variants, this variant will not"
                        + " exist";
    }

    /** Un bloc android ignoré — il peut changer les sorties (WARN). */
    public String importAndroidBlockIgnored(String name) {
        return this == FRENCH
                ? "bloc android « " + name + " » ignoré — il peut changer"
                        + " les sorties (les liaisons, ressources ou"
                        + " signatures qu'il déclare n'existeront pas)"
                : "android block '" + name + "' ignored — it can change the"
                        + " outputs (the bindings, resources or signatures"
                        + " it declares will not exist)";
    }

    /** Un bloc android hors périmètre documenté (INFO). */
    public String importAndroidBlockOutOfScope(String name) {
        return this == FRENCH
                ? "bloc android « " + name + " » hors périmètre"
                        + " (documenté), ignoré"
                : "android block '" + name + "' out of scope (documented),"
                        + " ignored";
    }

    /** Une condition jamais évaluée (WARN). */
    public String importConditionNotEvaluated(String name) {
        return this == FRENCH
                ? "condition jamais évaluée (import statique, D-24) : "
                        + name
                : "condition never evaluated (static import, D-24): "
                        + name;
    }

    /** Une construction non comprise dans android (WARN). */
    public String importAndroidConstructionUnrecognized(String rendered) {
        return this == FRENCH
                ? "construction non comprise dans android, ignorée : "
                        + rendered
                : "unrecognized construction in android, ignored: "
                        + rendered;
    }

    /** Une expression du langage ignorée (INFO). */
    public String importLanguageExpressionIgnored(String name) {
        return this == FRENCH
                ? "expression du langage ignorée : " + name
                : "language expression ignored: " + name;
    }

    /** Un resValue à valeurs non statiques (WARN). */
    public String importResValueStaticExpected(String rendered) {
        return this == FRENCH
                ? "resValue non reconnu (valeurs statiques attendues) : "
                        + rendered
                : "unrecognized resValue (static values expected): "
                        + rendered;
    }

    /** Un resValue non reconnu (WARN). */
    public String importResValueUnrecognized(String rendered) {
        return this == FRENCH
                ? "resValue non reconnu : " + rendered
                : "unrecognized resValue: " + rendered;
    }

    /** Une build feature non prise en charge (WARN) — la raison dit ce qui
     *  cassera. */
    public String importBuildFeatureNotSupported(String name, String reason) {
        return this == FRENCH
                ? "build feature " + name + " non prise en charge — "
                        + reason
                : "build feature " + name + " not supported — " + reason;
    }

    /** La raison dataBinding : les layouts <layout> échoueront. */
    public String importFeatureDataBinding() {
        return this == FRENCH
                ? "les layouts <layout> échoueront à aapt2 (pas de"
                        + " génération de liaisons)"
                : "<layout> layouts will fail at aapt2 (no binding"
                        + " generation)";
    }

    /** La raison aidl : les interfaces ne seront ni compilées ni générées. */
    public String importFeatureAidl() {
        return this == FRENCH
                ? "les interfaces .aidl ne seront ni compilées ni générées"
                : ".aidl interfaces will be neither compiled nor generated";
    }

    /** La raison renderScript : les scripts ne seront pas compilés. */
    public String importFeatureRenderScript() {
        return this == FRENCH
                ? "les scripts .rs ne seront pas compilés (déprécié par"
                        + " Android lui-même)"
                : ".rs scripts will not be compiled (deprecated by Android"
                        + " itself)";
    }

    /** La raison shaders : pas de compilation automatique. */
    public String importFeatureShaders() {
        return this == FRENCH
                ? "les shaders déclarés ne seront pas compilés"
                        + " automatiquement"
                : "declared shaders will not be compiled automatically";
    }

    /** La raison générique : les modules natifs préfabriqués. */
    public String importFeatureNative() {
        return this == FRENCH
                ? "les modules natifs préfabriqués ne seront pas consommés"
                : "prefab native modules will not be consumed";
    }

    /** Un buildConfigField non reconnu (WARN). */
    public String importBuildConfigFieldUnrecognized(String rendered) {
        return this == FRENCH
                ? "buildConfigField non reconnu : " + rendered
                : "unrecognized buildConfigField: " + rendered;
    }

    /** Une entrée manifestPlaceholders non reconnue (WARN). */
    public String importPlaceholderUnrecognized(String key) {
        return this == FRENCH
                ? "entrée manifestPlaceholders non reconnue : " + key
                : "unrecognized manifestPlaceholders entry: " + key;
    }

    /** Un manifestPlaceholders multi-lignes (WARN). */
    public String importPlaceholderMultiline() {
        return this == FRENCH
                ? "manifestPlaceholders multi-lignes non reconnu —"
                        + " déclarez-les dans forge.json"
                : "multi-line manifestPlaceholders unrecognized — declare"
                        + " them in forge.json";
    }

    /** Un bloc lu pour sourceCompatibility, le reste hors périmètre (INFO). */
    public String importCompileOptionsBlockRead(String name) {
        return this == FRENCH
                ? "bloc " + name + "{} lu pour sourceCompatibility, le"
                        + " reste hors périmètre"
                : "block " + name + "{} read for sourceCompatibility, the"
                        + " rest out of scope";
    }

    /** Ni namespace ni applicationId : l'import refuse (échec d'import). */
    public String importNamespaceMissing(String name) {
        return this == FRENCH
                ? "module " + name + " : ni namespace ni applicationId"
                        + " dans le bloc android — précisez-en un pour"
                        + " l'import (le modèle Forge l'exige)"
                : "module " + name + ": neither namespace nor"
                        + " applicationId in the android block — provide"
                        + " one for the import (the Forge model requires it)";
    }

    /** Une construction ignorée — elle peut changer les sorties (WARN). */
    public String importConstructionIgnored(String name) {
        return this == FRENCH
                ? "construction « " + name + " » ignorée — elle peut"
                        + " changer les sorties du build (tâches ou sources"
                        + " déclarées ici ne s'exécuteront pas)"
                : "construction '" + name + "' ignored — it can change the"
                        + " build outputs (tasks or sources declared here"
                        + " will not run)";
    }

    /** Une construction hors périmètre documentée (INFO). */
    public String importConstructionOutOfScope(String name) {
        return this == FRENCH
                ? "construction hors périmètre (documentée), ignorée : "
                        + name
                : "construction out of scope (documented), ignored: " + name;
    }

    /** Une condition ou boucle jamais évaluée (WARN). */
    public String importConditionOrLoopNotEvaluated(String name) {
        return this == FRENCH
                ? "condition ou boucle jamais évaluée (import statique,"
                        + " D-24) : " + name
                : "condition or loop never evaluated (static import,"
                        + " D-24): " + name;
    }

    /** Une valeur locale collectée si statique (INFO). */
    public String importLocalValueCollected(String key) {
        return this == FRENCH
                ? "valeur locale « " + key + " » collectée si statique"
                : "local value '" + key + "' collected if static";
    }

    /** Une construction non comprise (WARN). */
    public String importConstructionUnrecognized(String rendered) {
        return this == FRENCH
                ? "construction non comprise, ignorée : " + rendered
                : "unrecognized construction, ignored: " + rendered;
    }

    /** Un script illisible (échec d'import). */
    public String importScriptUnreadable(String script, String message) {
        return this == FRENCH
                ? "Lecture impossible de " + script + " : " + message
                : "Cannot read " + script + ": " + message;
    }

    // ------------------------------------------------------------------
    // Validation du modèle — ModelCodec et ProjectModelLoader (suite de
    // D-26) : les exceptions de lecture et de validation, localisées.
    // ------------------------------------------------------------------

    /** Aucun forge.json (échec de lecture). */
    public String codecNoModelFile(String root) {
        return this == FRENCH
                ? "Aucun forge.json dans " + root
                        + " : répertoire non projet ?"
                : "No forge.json in " + root + ": not a project directory?";
    }

    /** Un fichier illisible (échec de lecture). */
    public String codecUnreadable(String file, String message) {
        return this == FRENCH
                ? "Lecture impossible de " + file + " : " + message
                : "Cannot read " + file + ": " + message;
    }

    /** Un forge.json malformé (échec d'analyse). */
    public String codecMalformedJson(String message) {
        return this == FRENCH
                ? "forge.json malformé : " + message
                : "malformed forge.json: " + message;
    }

    /** Une version de modèle non supportée (échec d'analyse). */
    public String codecModelVersionUnsupported(String version,
            String expected) {
        return this == FRENCH
                ? "Version de modèle non supportée : " + version
                        + " (attendue : " + expected + ") — mettez à jour"
                        + " le moteur"
                : "Unsupported model version: " + version + " (expected: "
                        + expected + ") — update the engine";
    }

    /** Le champ $.modules manquant (échec de validation). */
    public String codecModulesMissing() {
        return this == FRENCH
                ? "Champ $.modules manquant (liste des modules)"
                : "$.modules field missing (module list)";
    }

    /** Le champ $.modules vide (échec de validation). */
    public String codecModulesEmpty() {
        return this == FRENCH
                ? "$.modules est vide : un projet déclare au moins un module"
                : "$.modules is empty: a project declares at least one"
                        + " module";
    }

    /** Un nom de module dupliqué (échec de validation). */
    public String codecDuplicateModuleName(String name) {
        return this == FRENCH
                ? "Nom de module dupliqué : " + name
                : "duplicate module name: " + name;
    }

    /** Une chaîne attendue (échec de validation). */
    public String codecStringExpected(String path) {
        return this == FRENCH
                ? path + " : chaîne attendue"
                : path + ": string expected";
    }

    /** Un identifiant de plugin inconnu (échec de validation). */
    public String codecPluginIdUnknown(String path, String id) {
        return this == FRENCH
                ? path + ".kotlinCompilerPlugins : identifiant Gradle"
                        + " inconnu « " + id + " » (attendu :"
                        + " org.jetbrains.kotlin.plugin.serialization ou"
                        + " org.jetbrains.kotlin.plugin.parcelize)"
                : path + ".kotlinCompilerPlugins: unknown Gradle identifier"
                        + " '" + id + "' (expected:"
                        + " org.jetbrains.kotlin.plugin.serialization or"
                        + " org.jetbrains.kotlin.plugin.parcelize)";
    }

    /** Une dépendance ni project ni maven (échec de validation). */
    public String codecDependencyKind(String coordinate) {
        return this == FRENCH
                ? coordinate + " : une dépendance est soit project, soit"
                        + " maven"
                : coordinate + ": a dependency is either project or maven";
    }

    /** Ni champ project ni champ maven (échec de validation). */
    public String codecDependencyField(String coordinate) {
        return this == FRENCH
                ? coordinate + " : champ project ou maven attendu"
                : coordinate + ": project or maven field expected";
    }

    /** Une coordonnée Maven mal formée (échec de validation). */
    public String codecCoordinateMalformed(String coordinate) {
        return this == FRENCH
                ? "Coordonnée Maven mal formée : \"" + coordinate
                        + "\" (attendu groupe:artefact:version)"
                : "malformed Maven coordinate: \"" + coordinate
                        + "\" (expected group:artifact:version)";
    }

    /** Un placeholder non chaîne (échec de validation). */
    public String codecPlaceholderNotString(String path, String key) {
        return this == FRENCH
                ? path + ".manifestPlaceholders." + key
                        + " : chaîne non vide attendue"
                : path + ".manifestPlaceholders." + key
                        + ": non-empty string expected";
    }

    /** Un module dépend de lui-même (échec de validation). */
    public String codecModuleSelfDependency(String name) {
        return this == FRENCH
                ? "Le module " + name + " dépend de lui-même"
                : "module " + name + " depends on itself";
    }

    /** Une dépendance de module inconnue (échec de validation). */
    public String codecModuleUnknownDependency(String name, String dep) {
        return this == FRENCH
                ? "Le module " + name + " dépend d'un module inconnu : "
                        + dep
                : "module " + name + " depends on an unknown module: "
                        + dep;
    }

    /** Un module dépend de lui-même, par un test (échec de validation). */
    public String codecModuleSelfDependencyTest(String name) {
        return this == FRENCH
                ? "Le module " + name + " dépend de lui-même (test)"
                : "module " + name + " depends on itself (test)";
    }

    /** Une dépendance de test inconnue (échec de validation). */
    public String codecModuleUnknownDependencyTest(String name, String dep) {
        return this == FRENCH
                ? "Le module " + name + " dépend d'un module inconnu"
                        + " (test) : " + dep
                : "module " + name + " depends on an unknown module (test): "
                        + dep;
    }

    /** Un chemin interdit — remontée hors du module (échec de validation). */
    public String codecForbiddenPath(String owner, String field, String path) {
        return this == FRENCH
                ? owner + " : chemin " + field + " interdit (doit être"
                        + " relatif au module, sans remontée) : " + path
                : owner + ": forbidden path " + field + " (must be"
                        + " module-relative, no traversal): " + path;
    }

    /** Une coordonnée invalide dans un champ (échec de validation). */
    public String codecCoordinateInvalid(String field, String coordinate) {
        return this == FRENCH
                ? field + " : coordonnée Maven invalide « " + coordinate
                        + " » (attendu : groupe:artefact:version)"
                : field + ": invalid Maven coordinate '" + coordinate
                        + "' (expected: group:artifact:version)";
    }

    /** Un objet attendu (échec d'analyse). */
    public String codecObjectExpected(String path, String found) {
        return this == FRENCH
                ? path + " : objet attendu, trouvé " + found
                : path + ": object expected, found " + found;
    }

    /** Une liste attendue (échec d'analyse). */
    public String codecListExpected(String path, String found) {
        return this == FRENCH
                ? path + " : liste attendue, trouvé " + found
                : path + ": list expected, found " + found;
    }

    /** Une chaîne non vide attendue (échec d'analyse). */
    public String codecNonEmptyStringExpected(String path, String found) {
        return this == FRENCH
                ? path + " : chaîne non vide attendue, trouvé " + found
                : path + ": non-empty string expected, found " + found;
    }

    /** Un entier hors bornes (échec d'analyse). */
    public String codecIntegerOutOfRange(String path, long value) {
        return this == FRENCH
                ? path + " : entier hors bornes : " + value
                : path + ": integer out of range: " + value;
    }

    /** Un entier attendu (échec d'analyse). */
    public String codecIntegerExpected(String path, String found) {
        return this == FRENCH
                ? path + " : entier attendu, trouvé " + found
                : path + ": integer expected, found " + found;
    }

    /** Une liste de chaînes attendue (échec d'analyse). */
    public String codecStringListExpected(String path, String found) {
        return this == FRENCH
                ? path + " : liste de chaînes attendue, trouvé " + found
                : path + ": string list expected, found " + found;
    }

    /** Une chaîne non vide attendue, dans une liste (échec d'analyse). */
    public String codecIndexedNonEmptyString(String path, int index) {
        return this == FRENCH
                ? path + "[" + index + "] : chaîne non vide attendue"
                : path + "[" + index + "]: non-empty string expected";
    }

    /** Un booléen attendu (échec d'analyse). */
    public String codecBooleanExpected(String path, String found) {
        return this == FRENCH
                ? path + " : booléen attendu, trouvé " + found
                : path + ": boolean expected, found " + found;
    }

    /** Le type JSON trouvé : rien (absent). */
    public String codecTypeAbsent() {
        return this == FRENCH ? "absent" : "missing";
    }

    /** Le type JSON trouvé : une chaîne. */
    public String codecTypeString(Object value) {
        return this == FRENCH ? "la chaîne \"" + value + "\""
                              : "the string \"" + value + "\"";
    }

    /** Le type JSON trouvé : un nombre. */
    public String codecTypeNumber(Object value) {
        return this == FRENCH ? "le nombre " + value
                              : "the number " + value;
    }

    /** Le type JSON trouvé : un booléen. */
    public String codecTypeBoolean(Object value) {
        return this == FRENCH ? "le booléen " + value
                              : "the boolean " + value;
    }

    /** Le type JSON trouvé : une liste. */
    public String codecTypeList() {
        return this == FRENCH ? "une liste" : "a list";
    }

    /** Le type JSON trouvé : un objet. */
    public String codecTypeObject() {
        return this == FRENCH ? "un objet" : "an object";
    }

    /** forge.json ignoré devant les scripts Gradle (WARN du chargeur). */
    public String loaderForgeJsonIgnored() {
        return this == FRENCH
                ? "forge.json ignoré : les scripts Gradle sont la source"
                        + " du modèle quand settings.gradle existe"
                : "forge.json ignored: Gradle scripts are the model source"
                        + " when settings.gradle exists";
    }

    /** Le mode strict refuse les avertissements d'import (échec). */
    public String loaderStrictRefused(int count, String first) {
        return this == FRENCH
                ? "forge.strict=true : " + count + " avertissement(s)"
                        + " d'import refusé(s) en mode strict — corrigez"
                        + " les scripts (le premier : " + first + ")"
                : "forge.strict=true: " + count + " import warning(s)"
                        + " refused in strict mode — fix the scripts"
                        + " (first: " + first + ")";
    }

    // ------------------------------------------------------------------
    // Tâches — compilation Java et Kotlin, tests, résolution, jar.
    // ------------------------------------------------------------------

    /** Aucune source Java à compiler. */
    public String noJavaSources() {
        return this == FRENCH ? "aucune source Java — rien à compiler"
                : "no Java sources — nothing to compile";
    }

    /** Le compte des sources Java à compiler. */
    public String javaSourcesCount(int count) {
        return this == FRENCH
                ? count + " fichiers à compiler"
                : count + " file" + s(count) + " to compile";
    }

    /** L'échec de compilation Java du module. */
    public String javaCompileFailed(String module, int errors) {
        return this == FRENCH
                ? "échec de compilation de " + module + " : "
                        + (errors > 0 ? errors + " erreur" + s(errors) + "" : "erreurs")
                        + " — voir les diagnostics"
                : module + " compilation failed: "
                        + (errors > 0 ? errors + " error" + s(errors) + "" : "errors")
                        + " — see the diagnostics";
    }

    /** Aucune source Kotlin à compiler. */
    public String noKotlinSources() {
        return this == FRENCH ? "aucune source Kotlin — rien à compiler"
                : "no Kotlin sources — nothing to compile";
    }

    /** Le compte des sources Kotlin, avec compilation jointe. */
    public String kotlinSourcesCount(int count, int javaJoint) {
        return this == FRENCH
                ? count + " fichiers Kotlin à compiler"
                        + (javaJoint == 0 ? "" : " + " + javaJoint
                                + " Java (compilation jointe)")
                : count + " Kotlin file" + s(count) + " to compile"
                        + (javaJoint == 0 ? "" : " + " + javaJoint
                                + " Java (joint compilation)");
    }

    /** L'échec de compilation Kotlin du module. */
    public String kotlinCompileFailed(String module, int errors) {
        return this == FRENCH
                ? "échec de compilation Kotlin de " + module + " : "
                        + (errors > 0 ? errors + " erreur" + s(errors) + "" : "erreurs")
                        + " — voir les diagnostics"
                : module + " Kotlin compilation failed: "
                        + (errors > 0 ? errors + " error" + s(errors) + "" : "errors")
                        + " — see the diagnostics";
    }

    /** L'échec de compilation Kotlin du module, message actionnable cité. */
    public String kotlinCompileFailedWith(String module, String message) {
        return this == FRENCH
                ? "échec de compilation Kotlin de " + module + " : " + message
                : module + " Kotlin compilation failed: " + message;
    }

    /** Le module Compose sans plugin compilateur (erreur actionnable). */
    public String composePluginMissing(boolean test) {
        return this == FRENCH
                ? (test ? "classpath de test Compose (runtime androidx.compose.runtime"
                        + " détecté) mais plugin compilateur Compose introuvable — sur"
                        + " l'appareil, réparez l'installation du moteur ; sur la JVM"
                        + " de développement, la configuration kotlinCompiler doit"
                        + " porter kotlin-compose-compiler-plugin-embeddable"
                        : "module Compose (runtime androidx.compose.runtime détecté"
                        + " au classpath) mais plugin compilateur Compose introuvable"
                        + " — sur l'appareil, réparez l'installation du moteur"
                        + " (bouton Réparer : composant kotlin-compiler,"
                        + " lib/compose-compiler.jar attendu) ; sur la JVM de"
                        + " développement, la configuration kotlinCompiler doit"
                        + " porter kotlin-compose-compiler-plugin-embeddable")
                : (test ? "Compose test classpath (androidx.compose.runtime detected)"
                        + " but Compose compiler plugin not found — on the device,"
                        + " repair the engine installation; on the development JVM,"
                        + " the kotlinCompiler configuration must carry"
                        + " kotlin-compose-compiler-plugin-embeddable"
                        : "Compose module (androidx.compose.runtime detected on the"
                        + " classpath) but Compose compiler plugin not found — on the"
                        + " device, repair the engine installation (Repair button:"
                        + " kotlin-compiler component, lib/compose-compiler.jar"
                        + " expected); on the development JVM, the kotlinCompiler"
                        + " configuration must carry"
                        + " kotlin-compose-compiler-plugin-embeddable");
    }

    /** Le module Compose détecté, plugin appliqué (INFO). */
    public String composePluginApplied(String plugin, String runtimeVersion) {
        String runtime = runtimeVersion == null ? "" : " — runtime Compose "
                + runtimeVersion + " détecté par sonde";
        return this == FRENCH
                ? "module Compose détecté — plugin compilateur appliqué ("
                        + plugin + ")" + runtime
                : "Compose module detected — compiler plugin applied ("
                        + plugin + ")" + runtime;
    }

    // ------------------------------------------------------------------
    // Processeurs d'annotations (v0.4.3) — mur kapt/KSP, exécution Java.
    // ------------------------------------------------------------------

    /**
     * Le mur honnête de KAPT : jamais exécuté (il exige le frontal javac et sa
     * génération de stubs, non livrable ici), la génération de code n'aura pas
     * lieu — la compilation du module échoue ICI, d'un message qui dit la cause
     * ET le remède (KSP s'exécute, lui — v0.4.4).
     */
    public String kaptProcessorsNotSupported(String module, String processors,
                                             String migration) {
        String suggestion = migration == null || migration.isBlank() ? "" : migration;
        return this == FRENCH
                ? "module " + module + " : kapt n'est pas exécuté par Forge"
                        + " (kapt : " + processors + ") — il exige le frontal"
                        + " javac et sa génération de stubs, non livrable ici ;"
                        + " la génération de code n'aura pas lieu et la"
                        + " compilation échouera — déclarez le processeur en"
                        + " ksp 'g:a:v' (le chemin KSP s'exécute à la tâche"
                        + " kspKotlin, lui) ou réécrivez la partie concernée en"
                        + " Java (annotationProcessor s'exécute aussi)"
                        + suggestion + " — voir docs/limites-et-suite.md"
                : "module " + module + ": kapt is not executed by Forge"
                        + " (kapt: " + processors + ") — it requires the javac"
                        + " frontend and its stub generation, not deliverable"
                        + " here; the code generation will not happen and"
                        + " compilation will fail — declare the processor as"
                        + " ksp 'g:a:v' (the KSP path is executed at task"
                        + " kspKotlin) or rewrite the concerned part in Java"
                        + suggestion
                        + " (annotationProcessor is executed too) — see"
                        + " docs/limites-et-suite.md";
    }

    // ------------------------------------------------------------------
    // KSP (v0.4.4) — la génération Kotlin s'exécute (tâche kspKotlin).
    // ------------------------------------------------------------------

    /** Le frontal KSP2 est absent du classpath du moteur (mur honnête, appareil). */
    public String kspRunnerMissing(String module) {
        return this == FRENCH
                ? "module " + module + " : le frontal KSP (symbol-processing,"
                        + " ~61 Mo) n'est pas sur le classpath du moteur — la"
                        + " génération KSP s'exécute sur la JVM de développement"
                        + " et dans les tests ; le composant appareil est le"
                        + " suivi documenté (docs/limites-et-suite.md)"
                : "module " + module + ": the KSP frontend (symbol-processing,"
                        + " ~61 MB) is not on the engine classpath — KSP"
                        + " generation runs on the development JVM and in tests;"
                        + " the on-device component is the documented follow-up"
                        + " (docs/limites-et-suite.md)";
    }

    /** Aucun fournisseur découvert sur le chemin de processeurs. */
    public String kspNoProviders(String module, int jars) {
        return this == FRENCH
                ? "module " + module + " : aucun SymbolProcessorProvider découvert"
                        + " sur le chemin de processeurs (" + jars + " jar" + s(jars) + ") —"
                        + " un des jars ne porte-t-il pas le processeur attendu ?"
                : "module " + module + ": no SymbolProcessorProvider found on the"
                        + " processor path (" + jars + " jar" + s(jars) + ") — does one of the"
                        + " jars not carry the expected processor?";
    }

    /** Un fournisseur n'a pas pu être instancié (meilleur effort, les autres suivent). */
    public String kspProviderFailed(String provider, String cause) {
        return this == FRENCH
                ? "ksp: fournisseur non instanciable " + provider + " : " + cause
                : "ksp: provider could not be instantiated " + provider + ": "
                        + cause;
    }

    /** La génération KSP DÉTAILLÉE (INFO) : processeurs, sources, classpath d'analyse. */
    public String kspRunDetail(int processors, String names, int sources,
                               int libraries) {
        return this == FRENCH
                ? "Génération KSP (" + processors + ") : " + names + " — "
                        + sources + " fichier" + s(sources) + " source"
                        + s(sources) + ", analyse " + libraries + " entrée"
                        + s(libraries)
                : "KSP code generation (" + processors + "): " + names + " — "
                        + sources + " source file" + s(sources) + ", analysis "
                        + libraries + " entries";
    }

    /** Les processeurs KSP résolus par Maven (INFO — ce que fait la tâche). */
    public String kspProcessorsResolved(int count, long downloaded) {
        return this == FRENCH
                ? "processeurs KSP résolus : " + count + " jar" + s(count) + ""
                        + (downloaded > 0 ? ", " + downloaded + " téléchargé" + s(downloaded) + "" : "")
                : "KSP processors resolved: " + count + " jar" + s(count) + ""
                        + (downloaded > 0 ? ", " + downloaded + " downloaded" : "");
    }

    /** L'échec de résolution des processeurs KSP (échec de tâche). */
    public String kspResolutionFailed(String module, String cause) {
        return this == FRENCH
                ? "module " + module + " : résolution des processeurs KSP"
                        + " échouée : " + cause
                : "module " + module + ": KSP processors resolution failed: "
                        + cause;
    }

    /** Le fichier de chemin de processeurs est absent alors que le module en déclare (échec). */
    public String kspProcessorsMissing(String module, String processors) {
        return this == FRENCH
                ? "module " + module + " : le chemin de processeurs KSP est absent"
                        + " (" + processors + ") — la résolution a-t-elle eu lieu ?"
                : "module " + module + ": the KSP processor path is missing"
                        + " (" + processors + ") — did the resolution run?";
    }

    /** La génération a produit des fichiers (INFO — ce que la tâche a fait). */
    public String kspGenerated(int kotlin, int java, int resources) {
        return this == FRENCH
                ? "généré par KSP : " + kotlin + " fichier" + s(kotlin) + " Kotlin, " + java
                        + " Java" + (resources > 0
                        ? ", " + resources + " ressource" + s(resources) + "" : "")
                : "generated by KSP: " + kotlin + " Kotlin file" + s(kotlin) + ", " + java
                        + " Java" + (resources > 0
                        ? ", " + resources + " resource" + s(resources) + "" : "");
    }

    /** La génération KSP échoue (erreurs des processeurs, échec de tâche). */
    public String kspFailed(String module, int errors) {
        return this == FRENCH
                ? "module " + module + " : génération KSP échouée (" + errors
                        + " erreur" + s(errors) + " rapportée" + s(errors) + ")"
                : "module " + module + ": KSP generation failed (" + errors + " error" + s(errors) + " reported)";
    }

    /** Le frontal KSP s'est écrasé (échec de tâche, cause réelle). */
    public String kspCrashed(String module, String cause) {
        return this == FRENCH
                ? "module " + module + " : le frontal KSP s'est écrasé : " + cause
                : "module " + module + ": the KSP frontend crashed: " + cause;
    }

    /**
     * Le frontal KSP n'a pas trouvé ses ressources ART : le composant installé
     * ({@code lib/ksp.jar}) est trop ancien pour porter les marqueurs de
     * ressources (rapport appareil du 2026-12-09 — le frontal mourait de
     * {@code Resource not found: /ksp/.../CompilerSystemProperties.class}).
     */
    public String kspResourceMarkersMissing(String module) {
        return this == FRENCH
                ? "module " + module + " : le frontal KSP ne trouve pas ses"
                        + " ressources ART — le composant ksp installé"
                        + " (lib/ksp.jar) ne porte pas les marqueurs de"
                        + " ressources ; réparez l'installation du moteur"
                        + " (écran Moteur > Réparer) : la génération KSP ne peut"
                        + " pas démarrer sur cet appareil"
                : "module " + module + ": the KSP frontend cannot find its ART"
                        + " resources — the installed ksp component"
                        + " (lib/ksp.jar) does not carry the resource markers;"
                        + " repair the engine installation (Engine > Repair):"
                        + " KSP generation cannot start on this device";
    }

    /**
     * Sur l'appareil, une classe de processeur KSP ne se charge pas MÊME DEXÉE
     * (mur honnête — fermeture incomplète ou type absent du dex).
     */
    public String kspProcessorsOnArt(String module) {
        return this == FRENCH
                ? "module " + module + " : sur l'appareil, la classe d'un"
                        + " processeur KSP ne se charge pas même dexée — la"
                        + " fermeture du processeur est incomplète (une"
                        + " dépendance manque) ou son dex a laissé un type"
                        + " absent ; la trace complète vit dans .forge/traces/"
                : "module " + module + ": on the device, a KSP processor class"
                        + " does not load even dexed — the processor closure is"
                        + " incomplete (a dependency is missing) or its dex"
                        + " left a type absent; the full trace lives in"
                        + " .forge/traces/";
    }

    /** Le dexage des processeurs KSP pour l'appareil a échoué (échec franc). */
    public String kspDexageImpossible(String module, String cause) {
        return this == FRENCH
                ? "module " + module + " : les processeurs KSP ne peuvent pas"
                        + " être dexés pour l'appareil (" + cause + ") — la"
                        + " génération ne peut pas avoir lieu"
                : "module " + module + ": KSP processors cannot be dexed for"
                        + " the device (" + cause + ") — generation cannot"
                        + " happen";
    }

    // ------------------------------------------------------------------
    // Hilt (v0.4.5) — la réécriture post-compilation (D-29).
    // ------------------------------------------------------------------

    /** La réécriture Hilt d'un module (INFO — ce que fait la tâche). */
    public String hiltRewriteDetail(String module, int classes) {
        return this == FRENCH
                ? "réécriture Hilt de " + classes + " classe" + s(classes) + " point d'entrée"
                        + " du module " + module + " : permutation des"
                        + " superclasses vers les bases Hilt_ générées"
                : "Hilt rewrite of " + classes + " entry-point class(es) of"
                        + " module " + module + ": superclasses swapped to the"
                        + " generated Hilt_ bases";
    }

    /** Une base Hilt_ générée est absente de la sortie compilée (échec honnête). */
    public String hiltBaseMissing(String module, String className, String base) {
        return this == FRENCH
                ? "module " + module + " : la classe " + className + " est"
                        + " @AndroidEntryPoint mais sa base générée " + base
                        + " est absente de la sortie compilée — le processeur"
                        + " hilt l'a-t-il générée (ksp 'com.google.dagger"
                        + ":hilt-compiler:…' sur le chemin) ?"
                : "module " + module + ": class " + className + " is"
                        + " @AndroidEntryPoint but its generated base " + base
                        + " is missing from the compiled output — did the hilt"
                        + " processor generate it (ksp 'com.google.dagger"
                        + ":hilt-compiler:…' on the path)?";
    }

    /** Des points d'entrée Hilt existent sans processeur hilt (avertissement). */
    public String hiltEntriesWithoutProcessor(int classes) {
        return this == FRENCH
                ? classes + " classe" + s(classes) + " @AndroidEntryPoint/HiltAndroidApp sans"
                        + " processeur hilt sur le chemin ksp — l'injection ne"
                        + " se fera JAMAIS, silencieusement : déclarez ksp"
                        + " 'com.google.dagger:hilt-compiler:…'"
                : classes + " @AndroidEntryPoint/HiltAndroidApp class(es)"
                        + " without a hilt processor on the ksp path —"
                        + " injection will NEVER happen, silently: declare"
                        + " ksp 'com.google.dagger:hilt-compiler:…'";
    }

    /** Les processeurs d'annotations exécutés au passage (INFO, ce que fait la tâche). */
    public String annotationProcessorsRun(int count, String names) {
        return this == FRENCH
                ? "processeurs d'annotations (" + count + ") : " + names
                : "annotation processors (" + count + "): " + names;
    }

    /** Les sources générées par les processeurs (INFO, ce que la tâche a produit). */
    public String annotationProcessorsGenerated(int count, String dir) {
        return this == FRENCH
                ? count + " source" + s(count) + " générée" + s(count)
                        + " par les processeurs — " + dir
                : count + " source file" + s(count) + " generated by the processors — " + dir;
    }

    /** La résolution des processeurs d'annotations (INFO). */
    public String processorsResolved(int entries, long downloaded) {
        return this == FRENCH
                ? "chemin de processeurs résolu : " + entries + " artefact" + s(entries) + ""
                        + (downloaded > 0 ? " (" + downloaded + " téléchargé" + s(downloaded) + ")" : "")
                : "processor path resolved: " + entries + " artifact" + s(entries) + ""
                        + (downloaded > 0 ? " (" + downloaded + " downloaded)" : "");
    }

    /** L'échec de résolution des processeurs d'annotations. */
    public String processorsResolutionFailed(String module, String cause) {
        return this == FRENCH
                ? "échec de résolution des processeurs d'annotations de " + module
                        + " : " + cause
                : "annotation processor resolution failed for " + module
                        + ": " + cause;
    }

    /** Le classpath de test Compose détecté, plugin appliqué (INFO). */
    public String composePluginAppliedTest(String plugin) {
        return this == FRENCH
                ? "classpath de test Compose détecté — plugin compilateur appliqué ("
                        + plugin + ")"
                : "Compose test classpath detected — compiler plugin applied ("
                        + plugin + ")";
    }

    /** Aucune source de test Java. */
    public String noTestJavaSources() {
        return this == FRENCH ? "aucune source de test Java — rien à compiler"
                : "no Java test sources — nothing to compile";
    }

    /** La compilation Java DÉTAILLÉE (INFO) : compilateur, sources, classpath. */
    public String javaCompileDetail(String version, int sources, int classpath) {
        // Constat §7 : la version absente ne s'affiche plus (« ECJ : 2 fichiers »,
        // jamais « ECJ inconnue » — le jar dexé n'a plus de manifeste, c'est
        // normal sur l'appareil, pas une information).
        String withVersion = version == null || version.isBlank()
                ? "" : " " + version;
        return this == FRENCH
                ? "Compilation Java avec ECJ" + withVersion + " : " + sources
                        + " fichier" + s(sources) + ", classpath " + classpath
                        + " entrée" + s(classpath)
                : "Compiling Java with ECJ" + withVersion + ": " + sources
                        + " file" + s(sources) + ", classpath " + classpath
                        + " entries";
    }

    /** La compilation Kotlin DÉTAILLÉE (INFO) : compilateur, sources, jointe. */
    public String kotlinCompileDetail(String version, int sources, int javaJoint) {
        return this == FRENCH
                ? "Compilation Kotlin avec kotlinc " + version + " : " + sources + " fichier" + s(sources) + " Kotlin" + (javaJoint == 0 ? ""
                        : " + " + javaJoint + " Java en résolution jointe")
                : "Compiling Kotlin with kotlinc " + version + ": " + sources + " Kotlin file" + s(sources) + "" + (javaJoint == 0 ? ""
                        : " + " + javaJoint + " Java (joint resolution)");
    }

    /**
     * L'avertissement de repli de la compilation Kotlin incrémentale (chantier
     * 2.B) : le chemin incrémental ne tient pas — caches vidés, compilation
     * complète servie, jamais un résultat faux.
     *
     * @param detail la cause lisible.
     */
    public String kotlinIcFallback(String detail) {
        return this == FRENCH
                ? "compilation Kotlin incrémentale indisponible — repli sur la"
                        + " compilation complète (" + detail + ")"
                : "incremental Kotlin compilation unavailable — falling back"
                        + " to full compilation (" + detail + ")";
    }

    /**
     * L'incrémental Kotlin STRUCTURELLEMENT impossible sur appareil (v0.4.9,
     * rapport appareil) : le runner officiel localise les ressources du
     * compilateur, qui y vit dexé — l'incrémental n'est jamais tenté, la
     * compilation complète sert, dite en INFO.
     */
    public String kotlinIncrementalOffDevice() {
        return this == FRENCH
                ? "compilation Kotlin complète — l'incrémental est impossible"
                        + " sur appareil : le compilateur y vit dexé, le"
                        + " runner officiel ne peut pas localiser ses"
                        + " ressources"
                : "full Kotlin compilation — incremental is impossible on"
                        + " device: the compiler lives dexed there, the"
                        + " official runner cannot locate its resources";
    }

    /**
     * Le plugin compilateur DÉCLARÉ appliqué (chantier 10, INFO) :
     * serialization, parcelize — le jar livré avec le moteur, activé par la
     * déclaration du module (le comportement du plugin Gradle).
     *
     * @param id  l'identifiant Gradle canonique du plugin.
     * @param jar le nom du jar livré appliqué.
     */
    public String kotlinPluginDeclaredApplied(String id, String jar) {
        return this == FRENCH
                ? "plugin compilateur " + id + " appliqué (" + jar
                        + ") — livré avec le moteur, activé par la"
                        + " déclaration du module"
                : "compiler plugin " + id + " applied (" + jar
                        + ") — shipped with the engine, activated by the"
                        + " module's declaration";
    }

    /**
     * Le plugin compilateur DÉCLARÉ introuvable (chantier 10) : le jar livré
     * avec le moteur est absent — échec franc, jamais un build qui ne peut
     * pas tenir (le code généré manque).
     *
     * @param id l'identifiant Gradle canonique du plugin (ou du runtime).
     */
    public String kotlinPluginDeclaredMissing(String id) {
        return this == FRENCH
                ? "le plugin compilateur " + id + " est déclaré mais son jar"
                        + " est introuvable — réinstallez les composants du"
                        + " moteur (un build sans le code généré ne peut pas"
                        + " tenir)"
                : "compiler plugin " + id + " is declared but its jar cannot"
                        + " be found — reinstall the engine components (a"
                        + " build without the generated code cannot hold)";
    }

    /**
     * Le runtime parcelize ajouté en compileOnly (chantier 10, INFO) : comme
     * le fait le plugin Gradle — l'annotation {@code @Parcelize} et les API
     * de parcelage personnalisé y vivent.
     *
     * @param jar le nom du jar du runtime.
     */
    public String parcelizeRuntimeAdded(String jar) {
        return this == FRENCH
                ? "le runtime parcelize (" + jar + ") est ajouté au classpath"
                        + " de compilation en compileOnly — comme le fait le"
                        + " plugin Gradle"
                : "the parcelize runtime (" + jar + ") is added to the"
                        + " compilation classpath as compileOnly — as the"
                        + " Gradle plugin does";
    }

    /**
     * Le message « No class roots are found in the JDK path » du compilateur
     * Kotlin, RÉTROGRADÉ en INFO sur appareil (v0.4.9) : le moteur y vit
     * dexé, aucun JDK n'y a de disposition de classes — la plate-forme
     * (android.jar) porte java.*, la compilation suit son cours. Le message
     * brut restait une ERREUR sans conséquence dans la console appareil.
     *
     * @param detail le chemin JDK du message original.
     */
    public String kotlincNoJdkRootsOnDevice(String detail) {
        return this == FRENCH
                ? "aucune racine de classes dans le chemin JDK (" + detail
                        + ") — attendu sur appareil : le moteur y vit dexé,"
                        + " la plate-forme (android.jar) porte java.*"
                : "no class roots in the JDK path (" + detail
                        + ") — expected on device: the engine lives dexed"
                        + " there, the platform (android.jar) carries java.*";
    }

    /**
     * Le message « Your JDK doesn't seem to support mapped buffer unmapping
     * » du compilateur Kotlin, RÉTROGRADÉ en INFO sur appareil (v0.4.9) : la
     * version ancienne (plus lente) du système de fichiers JAR y sert — sans
     * effet sur le résultat, le bruit de console en moins.
     */
    public String kotlincJarFsOnDevice() {
        return this == FRENCH
                ? "le JDK de l'appareil ne supporte pas l'unmapping des"
                        + " tampons projetés — la version ancienne (plus"
                        + " lente) du système de fichiers JAR sert, sans"
                        + " effet sur le résultat"
                : "the device JDK does not support mapped buffer unmapping"
                        + " — the older (slower) JAR file system is used,"
                        + " with no effect on the result";
    }

    /**
     * L'avertissement de repli de la génération KSP incrémentale (chantier
     * 2.C) : le chemin incrémental ne tient pas — caches vidés, génération
     * complète servie, jamais un résultat faux.
     *
     * @param detail la cause lisible.
     */
    public String kspIcFallback(String detail) {
        return this == FRENCH
                ? "génération KSP incrémentale indisponible — repli sur la"
                        + " génération complète (" + detail + ")"
                : "incremental KSP generation unavailable — falling back to"
                        + " full generation (" + detail + ")";
    }

    /**
     * L'INFO de la génération KSP COMPLÈTE décidée par l'incrémental
     * (chantier 2.C) : la raison se dit, jamais un retour silencieux au
     * complet.
     *
     * @param reason pourquoi la génération complète a été choisie.
     */
    public String kspFullBuild(String reason) {
        return this == FRENCH
                ? "génération KSP complète : " + reason
                : "full KSP generation: " + reason;
    }

    /**
     * L'INFO du PLAN incrémental de la génération KSP (chantier 2.C) : le
     * périmètre du diff que le moteur a calculé.
     *
     * @param modified le nombre de sources modifiées ou nouvelles.
     * @param removed  le nombre de sources supprimées.
     * @param total    le nombre de sources du module.
     */
    public String kspIncrementalPlan(int modified, int removed, int total) {
        return this == FRENCH
                ? "génération KSP incrémentale : " + modified + " source"
                        + (modified > 1 ? "s" : "") + " modifiée"
                        + (modified > 1 ? "s" : "") + ", " + removed
                        + " supprimée" + (removed > 1 ? "s" : "") + ", sur "
                        + total
                : "incremental KSP generation: " + modified + " modified, "
                        + removed + " removed, of " + total + " sources";
    }

    /** La taille lisible d'un artefact (Ko/Mo — le journal parle humain). */
    public String readableSize(long bytes) {
        if (bytes >= 1024 * 1024) {
            String mega = String.format(java.util.Locale.ROOT,
                    this == FRENCH ? "%.1f" : "%.1f", bytes / (1024.0 * 1024.0));
            return this == FRENCH ? mega.replace('.', ',') + " Mo" : mega + " MB";
        }
        String kilo = String.format(java.util.Locale.ROOT,
                "%.1f", Math.max(0.1, bytes / 1024.0));
        return this == FRENCH ? kilo.replace('.', ',') + " Ko" : kilo + " KB";
    }

    /** Le compte des sources de test Java. */
    public String testJavaSourcesCount(int count) {
        return this == FRENCH
                ? count + " fichiers de test à compiler"
                : count + " test file" + s(count) + " to compile";
    }

    /** L'échec de compilation des tests. */
    public String testCompileFailed(String module) {
        return this == FRENCH
                ? "échec de compilation des tests de " + module
                        + " : voir les diagnostics"
                : module + " test compilation failed: see the diagnostics";
    }

    /** Aucune source Kotlin de test. */
    public String noKotlinTestSources() {
        return this == FRENCH ? "aucune source Kotlin de test — rien à compiler"
                : "no Kotlin test sources — nothing to compile";
    }

    /** Le compte des sources Kotlin de test. */
    public String kotlinTestSourcesCount(int count, int javaJoint) {
        return this == FRENCH
                ? count + " fichiers Kotlin de test à compiler"
                        + (javaJoint == 0 ? "" : " + " + javaJoint
                                + " Java (compilation jointe)")
                : count + " Kotlin test file" + s(count) + " to compile"
                        + (javaJoint == 0 ? "" : " + " + javaJoint
                                + " Java (joint compilation)");
    }

    /** L'échec de compilation Kotlin des tests. */
    public String kotlinTestCompileFailed(String module, int errors) {
        return this == FRENCH
                ? "échec de compilation Kotlin des tests de " + module + " : "
                        + (errors > 0 ? errors + " erreur" + s(errors) + "" : "erreurs")
                        + " — voir les diagnostics"
                : module + " Kotlin test compilation failed: "
                        + (errors > 0 ? errors + " error" + s(errors) + "" : "errors")
                        + " — see the diagnostics";
    }

    /** L'échec de compilation Kotlin des tests, message actionnable cité. */
    public String kotlinTestCompileFailedWith(String module, String message) {
        return this == FRENCH
                ? "échec de compilation Kotlin des tests de " + module + " : " + message
                : module + " Kotlin test compilation failed: " + message;
    }

    /** Aucun test à exécuter. */
    public String noTests() {
        return this == FRENCH ? "aucun test — rien à exécuter"
                : "no tests — nothing to run";
    }

    /** Des classes de test, aucun framework détecté. */
    public String noTestClass() {
        return this == FRENCH
                ? "aucune classe de test (ni @Test JUnit 4 ni Jupiter) — rien à exécuter"
                : "no test class (neither JUnit 4 @Test nor Jupiter) — nothing to run";
    }

    /** Le compte des tests exécutés. */
    public String testsRun(int executed, int failures) {
        return this == FRENCH
                ? executed + " test" + s(executed) + " exécuté" + s(executed)
                        + ", " + failures + " échec" + s(failures)
                : executed + " test" + s(executed) + " run, " + failures + " failed";
    }

    /** L'échec de la tâche de tests. */
    public String testsFailed(int failures) {
        return this == FRENCH
                ? failures + " test" + s(failures) + " en échec — voir les diagnostics"
                : failures + " test" + s(failures) + " failed — see the diagnostics";
    }

    /** Tests compilés mais non exécutés sur ART (périmètre documenté). */
    public String testsNotRunOnArt(String cause) {
        return this == FRENCH
                ? "tests compilés mais NON exécutés sur l'appareil (ART : dexage du"
                        + " classpath de test à venir, feuille de route) — " + cause
                : "tests compiled but NOT run on the device (ART: test classpath"
                        + " dexing to come, roadmap) — " + cause;
    }

    /** Classes Jupiter sans lanceur sur le classpath de test. */
    public String jupiterLauncherMissing(int classes) {
        return this == FRENCH
                ? classes + " classe" + s(classes) + " Jupiter mais junit-platform-launcher"
                        + " absent du classpath de test — ajoutez-le (testRuntimeOnly)"
                : classes + " Jupiter class(es) but junit-platform-launcher"
                        + " missing from the test classpath — add it (testRuntimeOnly)";
    }

    /** Aucun framework de test sur le classpath. */
    public String noTestFramework() {
        return this == FRENCH
                ? "aucun framework de test sur le classpath (JUnit 4 ou Jupiter)"
                        + " — tests non exécutés"
                : "no test framework on the classpath (JUnit 4 or Jupiter)"
                        + " — tests not run";
    }

    /** Aucune dépendance Maven à résoudre. */
    public String noMavenDependencies() {
        return this == FRENCH ? "aucune dépendance Maven à résoudre"
                : "no Maven dependencies to resolve";
    }

    /** Dépendances relues du cache de résolution. */
    public String dependenciesFromCache(int count) {
        return this == FRENCH
                ? count + " dépendance" + s(count) + " relue" + s(count)
                        + " du cache de résolution — aucune requête réseau"
                : count + " dependency(ies) read back from the resolution cache —"
                        + " no network request";
    }

    /** Le décompte des dépendances résolues. */
    public String dependenciesResolved(int compile, int runtime, long aars,
                                       long downloaded) {
        return this == FRENCH
                ? compile + " dépendance" + s(compile) + " au classpath de compilation, "
                        + runtime + " à l'exécution"
                        + (aars > 0 ? " (dont " + aars + " AAR)" : "")
                        + (downloaded > 0 ? ", " + downloaded + " téléchargée" + s(downloaded) + ""
                                : ", cache complet")
                : compile + " dependency(ies) on the compile classpath, "
                        + runtime + " at runtime"
                        + (aars > 0 ? " (" + aars + " AAR)" : "")
                        + (downloaded > 0 ? ", " + downloaded + " downloaded"
                                : ", cache complete");
    }

    /** Le décompte des dépendances de test. */
    public String testDependencies(int count) {
        return this == FRENCH
                ? count + " dépendance" + s(count) + " de test au classpath de test"
                : count + " test dependency(ies) on the test classpath";
    }

    /** L'échec de résolution des dépendances de test. */
    public String testResolutionFailed(String module, String cause) {
        return this == FRENCH
                ? "échec de résolution des dépendances de test de " + module + " : " + cause
                : module + " test dependency resolution failed: " + cause;
    }

    /** Le jar assemblé, entrées comptées. */
    public String jarAssembled(int entries, String jar, String size) {
        return this == FRENCH
                ? entries + " entrées (" + size + ") -> " + jar
                : entries + " entries (" + size + ") -> " + jar;
    }

    /** Le conflit d'entrées dans le jar du module. */
    public String jarEntryConflict(String module, String entry) {
        return this == FRENCH
                ? "conflit d'entrées dans le jar de " + module + " : " + entry
                : "entry conflict in the jar of " + module + ": " + entry;
    }

    // ------------------------------------------------------------------
    // Tâches Android — dex, packaging, signature, ressources, génération.
    // ------------------------------------------------------------------

    /** La progression du dexage. */
    public String dexProgress(int index, int total, String program) {
        return this == FRENCH
                ? "dexage : " + index + "/" + total + " — " + program
                : "dexing: " + index + "/" + total + " — " + program;
    }

    /** La progression du dexage d'un LOT de bibliothèques (D-20) : une
     *  invocation d8 pour tout le groupe. */
    public String dexProgressLot(int index, int total, int libraries,
            String example) {
        return this == FRENCH
                ? "dexage : lot " + index + "/" + total + " — " + libraries
                        + " bibliothèque" + s(libraries) + " (" + example + "…)"
                : "dexing: batch " + index + "/" + total + " — " + libraries
                        + " librar" + (libraries > 1 ? "ies" : "y")
                        + " (" + example + "…)";
    }

    /** Le décompte des seaux de dex, avec les reprises du cache. */
    public String dexBuckets(int count, boolean wayFinal, int resumes) {
        if (this == FRENCH) {
            return count + (wayFinal ? " bibliothèque" + s(count) + " à assembler ("
                    : " bibliothèque" + s(count) + " à fusionner (")
                    + resumes + " reprise" + s(resumes) + " du cache de dex)";
        }
        return count + " librar" + (count > 1 ? "ies" : "y")
                + (wayFinal ? " to assemble (" : " to merge (")
                + resumes + " resume" + s(resumes) + " from the dex cache)";
    }

    /** Le dex produit. */
    public String dexProduced(String directory) {
        return this == FRENCH ? "dex produit : " + directory
                : "dex produced: " + directory;
    }

    /** Les classes emballées pour d8 (DEBUG). */
    public String classesPackagedForD8(String jar) {
        return this == FRENCH ? "classes emballées pour d8 : " + jar
                : "classes packaged for d8: " + jar;
    }

    /** L'échec de dex d'une bibliothèque. */
    public String libraryDexFailed(String jar) {
        return this == FRENCH
                ? "échec du dex de " + jar + " — voir les diagnostics"
                : "dexing " + jar + " failed — see the diagnostics";
    }

    /** L'échec du dex final d'une bibliothèque. */
    public String libraryDexFinalFailed(String jar) {
        return this == FRENCH
                ? "échec du dex final de " + jar + " — voir les diagnostics"
                : "final dexing of " + jar + " failed — see the diagnostics";
    }

    /** d8 a écarté des classes silencieusement. */
    public String d8DroppedClasses(String jar, int missing, String first) {
        return this == FRENCH
                ? "d8 a silencieusement écarté " + missing + " classe" + s(missing) + " de " + jar
                        + " — première : " + first
                : "d8 silently dropped " + missing + " class(es) from " + jar
                        + " — first: " + first;
    }

    /** L'assemblage multidex. */
    public String multiDexAssembly(int libraries, int dexes) {
        return this == FRENCH
                ? "assemblage multidex : " + libraries + " bibliothèque" + s(libraries) + ", "
                        + dexes + " dex"
                : "multidex assembly: " + libraries + " librar"
                        + (libraries > 1 ? "ies" : "y") + ", " + dexes + " dex";
    }

    /** L'assemblage multidex n'a rien produit. */
    public String multiDexEmpty() {
        return this == FRENCH
                ? "l'assemblage n'a produit aucun dex — programmes et seaux vides ?"
                : "the assembly produced no dex — empty programs and buckets?";
    }

    /** La progression du dexage par classe (chantier 4.A). */
    public String dexClassesProgress(int count, String program) {
        return this == FRENCH
                ? "dexage par classe : " + count + " classe" + s(count) + " — " + program
                : "per-class dexing: " + count + " class(es) — " + program;
    }

    /** La progression de la fusion d'un programme de classes. */
    public String dexMergeProgress(int count, String program) {
        return this == FRENCH
                ? "fusion des classes : " + count + " classe" + s(count) + " — " + program
                : "merging classes: " + count + " class(es) — " + program;
    }

    /** Le bilan du dexage incrémental des programmes-répertoires. */
    public String dexIncrementalSummary(int programs, int dexed, int cached) {
        return this == FRENCH
                ? "dexage incrémental : " + programs + " programme" + s(programs)
                        + " de classes — " + dexed + " classe" + s(dexed)
                        + " redexée" + s(dexed) + ", " + cached + " reprise" + s(cached)
                        + " du cache"
                : "incremental dexing: " + programs + " class program(s) — "
                        + dexed + " class(es) re-dexed, " + cached + " resumed from cache";
    }

    /** Le repli honnête du dexage par classe (synthétiques globaux). */
    public String dexIncrementalFallback(String program) {
        return this == FRENCH
                ? "synthétiques globaux au dexage de " + program
                        + " — voie complète par jar reprise"
                : "global synthetics while dexing " + program
                        + " — falling back to whole-jar dexing";
    }

    /** L'échec du dexage par classe d'un programme. */
    public String moduleDexFailed(String program) {
        return this == FRENCH
                ? "échec du dexage par classe de " + program + " — voir les diagnostics"
                : "per-class dexing of " + program + " failed — see the diagnostics";
    }

    /** L'échec de la fusion des classes d'un programme. */
    public String moduleMergeFailed(String program) {
        return this == FRENCH
                ? "échec de la fusion des classes de " + program
                        + " — voir les diagnostics"
                : "merging the classes of " + program + " failed — see the diagnostics";
    }

    /** aapt2 introuvable pour l'ABI. */
    public String aapt2Missing(String abi) {
        return this == FRENCH
                ? "aapt2 (" + abi + ") introuvable — installez le composant aapt2-"
                        + abi + " (assistant du moteur) ou définissez forge.aapt2"
                        + " / ANDROID_HOME"
                : "aapt2 (" + abi + ") not found — install the aapt2-" + abi
                        + " component (engine assistant) or set forge.aapt2"
                        + " / ANDROID_HOME";
    }

    /** android.jar introuvable pour un niveau d'API. */
    public String androidJarMissing(int api) {
        return this == FRENCH
                ? "android.jar (API " + api + ") introuvable — installez le composant"
                        + " platform-" + api + " ou définissez forge.androidJar"
                        + " / ANDROID_HOME"
                : "android.jar (API " + api + ") not found — install the platform-"
                        + api + " component or set forge.androidJar / ANDROID_HOME";
    }

    /** Une propriété d'outil pointe un fichier absent. */
    public String toolPropertyMissing(String property, String value) {
        return this == FRENCH
                ? "La propriété " + property + " pointe un fichier absent : " + value
                : "The " + property + " property points to a missing file: " + value;
    }

    /** L'APK non signé assemblé. */
    public String apkAssembled(String name, String size) {
        return this == FRENCH
                ? "APK non signé assemblé : " + name + " (" + size + ")"
                : "unsigned APK assembled: " + name + " (" + size + ")";
    }

    /** Le bundle AAB assemblé (chantier 7). */
    public String bundleAssembled(String name, String size) {
        return this == FRENCH
                ? "bundle AAB assemblé : " + name + " (" + size + ")"
                : "AAB bundle assembled: " + name + " (" + size + ")";
    }

    /** Le manifeste proto absent de la liaison bundle (chantier 7). */
    public String bundleManifestMissing(String module) {
        return this == FRENCH
                ? "manifeste proto absent de la liaison bundle de " + module
                        + " — la liaison --proto-format a-t-elle tourné ?"
                : "proto manifest missing from the bundle link of " + module
                        + " — did the --proto-format link run?";
    }

    /** L'échec de signature du bundle (chantier 7). */
    public String bundleSigningFailed(String module, String detail) {
        return this == FRENCH
                ? "échec de la signature du bundle de " + module + " : " + detail
                : "signing the bundle of " + module + " failed: " + detail;
    }

    /** La release signée avec la clé de DÉBOGAGE (chantier 7). */
    public String releaseSignedWithDebugKey(String module) {
        return this == FRENCH
                ? module + " : pas de signingConfig release — l'APK est signé"
                        + " avec la clé de DÉBOGAGE (le Play la refusera ;"
                        + " définissez buildTypes.release.signingConfig)"
                : module + ": no release signingConfig — the APK is signed with"
                        + " the DEBUG key (Play will reject it; define"
                        + " buildTypes.release.signingConfig)";
    }

    /** Le magasin de signature release introuvable (chantier 7). */
    public String releaseKeystoreMissing(String module, String store) {
        return this == FRENCH
                ? "magasin de signature de " + module + " introuvable : " + store
                : "signing keystore of " + module + " not found: " + store;
    }

    /** Le mot de passe de signature absent de l'environnement (chantier 7). */
    public String releasePasswordMissing(String variable) {
        return this == FRENCH
                ? "mot de passe de signature absent : posez la variable"
                        + " d'environnement " + variable + " (la coquille la"
                        + " demande — jamais écrite dans les journaux)"
                : "signing password missing: set the " + variable
                        + " environment variable (the shell asks for it —"
                        + " never written to logs)";
    }

    /** L'alias de clé introuvable dans le magasin (chantier 7). */
    public String releaseKeyAliasMissing(String module, String alias) {
        return this == FRENCH
                ? "alias de clé « " + alias + " » introuvable dans le magasin de "
                        + module
                : "key alias \"" + alias + "\" not found in the keystore of "
                        + module;
    }

    /** La règle ProGuard du projet introuvable (chantier 7). */
    public String releaseRuleMissing(String module, String file) {
        return this == FRENCH
                ? "règle ProGuard introuvable pour " + module + " : " + file
                        + " — minification sans cette règle"
                : "missing ProGuard rule for " + module + ": " + file
                        + " — minifying without it";
    }

    /** La progression de la minification R8 (chantier 7). */
    public String r8MinifyProgress(int programs, int rules) {
        return this == FRENCH
                ? "minification R8 : " + programs + " programmes, " + rules
                        + " fichiers de règles"
                : "R8 minification: " + programs + " programs, " + rules
                        + " rule files";
    }

    /** Le programme minifié (chantier 7). */
    public String r8Minified(String module, long usageBytes) {
        return this == FRENCH
                ? "minification R8 de " + module + " terminée (retraité : "
                        + usageBytes + " octets d'utilisation)"
                : "R8 minification of " + module + " done (usage: " + usageBytes
                        + " bytes)";
    }

    /** L'échec de la minification R8 (chantier 7). */
    public String r8MinifyFailed(String module) {
        return this == FRENCH
                ? "échec de la minification R8 de " + module
                        + " — voir les diagnostics"
                : "R8 minification of " + module + " failed — see the diagnostics";
    }

    /** Le paquet du cache distant rejeté (chantier 6) — calcul local. */
    public String remoteCacheRejected(String key, String reason) {
        return this == FRENCH
                ? "paquet du cache distant rejeté (" + key + ") : " + reason
                        + " — calcul local"
                : "remote cache package rejected (" + key + "): " + reason
                        + " — computing locally";
    }

    /** L'index d'APK absent — reconstruction complète (DEBUG, chantier 4.B). */
    public String apkIndexAbsent() {
        return this == FRENCH
                ? "aucun index d'APK précédent — reconstruction complète"
                : "no previous APK index — full rebuild";
    }

    /** L'index d'APK ne correspond pas à l'APK présent — reconstruction complète. */
    public String apkIndexStale() {
        return this == FRENCH
                ? "index d'APK périmé — reconstruction complète des entrées de base"
                : "stale APK index — rebuilding the base entries from scratch";
    }

    /** La mise à jour sur place de l'APK (chantier 4.B). */
    public String apkIncremental(int copied, int written) {
        return this == FRENCH
                ? "APK mis à jour sur place : " + copied + " entrée" + s(copied)
                        + " recopiée" + s(copied) + ", " + written + " réécrite"
                        + s(written)
                : "APK updated in place: " + copied + " entries copied, "
                        + written + " rewritten";
    }

    /**
     * Les ressources Java embarquées dans l'APK (constat C4) :
     * {@code META-INF/services}, propriétés… du module et des bibliothèques.
     *
     * @param count nombre d'entrées embarquées.
     * @return la ligne INFO.
     */
    public String javaResourcesPackaged(int count) {
        return this == FRENCH
                ? "Ressources Java embarquées : " + count + " entrées"
                : "Java resources packaged: " + count + " entries";
    }

    /**
     * Le refus dédié de bundleDebug (constat F9) : Forge construit l'APK,
     * jamais l'AAB — le message dit quoi demander.
     *
     * @param asked le nom demandé (bundleDebug, bundle).
     * @return le refus honnête.
     */
    public String taskBundleNotBuilt(String asked) {
        return this == FRENCH
                ? asked + " : le bundle de la variante debug n'existe pas —"
                + " demandez bundleRelease (le bundle .aab de publication,"
                + " chantier 7) ou assembleDebug"
                : asked + ": no debug-variant bundle — ask for bundleRelease"
                + " (the release .aab bundle) or assembleDebug";
    }

    /**
     * Le refus dédié de installDebug (constat F9) : l'installation est le
     * rôle de la coquille, pas du moteur.
     *
     * @param asked le nom demandé (installDebug, install).
     * @return le refus honnête.
     */
    public String taskInstallIsShell(String asked) {
        return this == FRENCH
                ? asked + " : l'installation sur l'appareil est le rôle de la"
                + " coquille (bouton Installer) — demandez assembleDebug puis"
                + " installez l'APK produit"
                : asked + ": installing on the device is the shell's job"
                + " (Install button) — ask for assembleDebug, then install the"
                + " produced APK";
    }

    /**
     * La synthèse de l'import au niveau LIFECYCLE (E.8, constat F2) : tout
     * écart entre ce que Gradle ferait et ce que Forge fait apparaît AU MOINS
     * comme un compte — les détails sont dans les avertissements.
     *
     * @param count nombre d'écarts signalés.
     * @return la ligne LIFECYCLE.
     */
    public String importDeviations(int count) {
        return this == FRENCH
                ? "Import : " + count + " écart" + s(count) + " avec Gradle — détails dans"
                + " les avertissements ci-dessus"
                : "Import: " + count + " deviation" + s(count) + " from Gradle — see the"
                + " warnings above";
    }

    /**
     * Les resValue générées (constat F4) : entrées values du R.
     *
     * @param count nombre de ressources générées.
     * @return la ligne INFO.
     */
    public String resValuesGenerated(int count) {
        return this == FRENCH
                ? "Ressources générées (resValue) : " + count
                : "Generated resources (resValue): " + count;
    }

    /** L'APK signé. */
    public String apkSigned(String name) {
        return this == FRENCH ? "APK signé (v1+v2) : " + name
                : "APK signed (v1+v2): " + name;
    }

    /** L'échec de signature de l'APK. */
    public String apkSigningFailed(String module, String cause) {
        return this == FRENCH
                ? "échec de la signature de " + module + " : " + cause
                : module + " signing failed: " + cause;
    }

    /** Le classes.dex manquant au packaging. */
    public String dexMissingAtPackaging(String directory) {
        return this == FRENCH
                ? "aucun classes.dex dans " + directory + " — la tâche de dex a-t-elle"
                        + " réussi ?"
                : "no classes.dex in " + directory + " — did the dex task succeed?";
    }

    /** Nom d'entrée interdit dans l'APK. */
    public String apkEntryForbidden(String name) {
        return this == FRENCH
                ? "nom d'entrée interdit dans l'APK de base : " + name
                : "forbidden entry name in the base APK: " + name;
    }

    /** Les ressources compilées (DEBUG). */
    public String resourcesCompiled(String directory) {
        return this == FRENCH ? "ressources compilées : " + directory
                : "resources compiled: " + directory;
    }

    /** Les entrées de manifeste ajoutées par les AAR. */
    public String manifestAdditions(int additions, int libraries) {
        return this == FRENCH
                ? additions + " entrée" + s(additions) + " de manifeste ajoutée"
                        + s(additions) + " par " + libraries + " bibliothèque"
                        + s(libraries) + " AAR"
                : additions + " manifest entr" + (additions > 1 ? "ies" : "y")
                        + " added by " + libraries + " AAR librar"
                        + (libraries > 1 ? "ies" : "y");
    }

    /** Les répertoires de ressources liés à l'APK de base. */
    public String resourcesLinked(int archives, String base, int packages) {
        return this == FRENCH
                ? archives + " répertoire" + s(archives) + " de ressources liés -> " + base
                        + (packages == 0 ? "" : " (+" + packages + " paquet" + s(packages) + " de bibliothèque)")
                : archives + " resource director" + (archives > 1 ? "ies" : "y")
                        + " linked -> " + base
                        + (packages == 0 ? "" : " (+" + packages + " librar"
                                + (packages > 1 ? "ies" : "y") + " package)");
    }

    /** Le BuildConfig généré. */
    public String buildConfigGenerated(String namespace, int fields) {
        return this == FRENCH
                ? "BuildConfig généré -> " + namespace + ".BuildConfig (" + fields + " champ" + s(fields) + ")"
                : "BuildConfig generated -> " + namespace + ".BuildConfig (" + fields + " field" + s(fields) + ")";
    }

    /** Aucun layout à lier. */
    public String noLayoutsToBind() {
        return this == FRENCH ? "aucun layout à lier — ViewBinding inactif"
                : "no layout to bind — ViewBinding inactive";
    }

    /** Les classes de liaison générées. */
    public String bindingsGenerated(int count, String namespace) {
        return this == FRENCH
                ? count + " classe" + s(count) + " de liaison générée" + s(count)
                        + " -> " + namespace
                : count + " binding class(es) generated -> " + namespace;
    }

    // ------------------------------------------------------------------
    // Graphe, cycle de vie, empreintes.
    // ------------------------------------------------------------------

    /** Tâche sans nom (graphe). */
    public String taskWithoutName() {
        return this == FRENCH ? "Tâche sans nom" : "Task without a name";
    }

    /** Nom de tâche dupliqué (graphe). */
    public String taskNameDuplicated(String name) {
        return this == FRENCH ? "Nom de tâche dupliqué : " + name
                : "Duplicated task name: " + name;
    }

    /** Dépendance inconnue d'une tâche (graphe). */
    public String taskDependencyUnknown(String task, String dependency) {
        return this == FRENCH
                ? "La tâche " + task + " dépend de l'inconnue " + dependency
                : "Task " + task + " depends on the unknown " + dependency;
    }

    /** Tâche inconnue (graphe). */
    public String taskUnknown(String name) {
        return this == FRENCH ? "Tâche inconnue : " + name : "Unknown task: " + name;
    }

    /** Cycle de dépendances (graphe). */
    public String dependencyCycle(String cycle) {
        return this == FRENCH ? "Cycle de dépendances : " + cycle
                : "Dependency cycle: " + cycle;
    }

    /** Module demandé inconnu (répertoire par sous-ensembles). */
    public String moduleUnknown(String module, List<String> known) {
        return this == FRENCH
                ? "Module demandé inconnu : " + module + " — modules disponibles : "
                        + known
                : "Unknown requested module: " + module + " — available modules: "
                        + known;
    }

    /** Tâche demandée inconnue (cible du build). */
    public String taskRequestedUnknown(String asked, List<String> known) {
        return this == FRENCH
                ? "Tâche demandée inconnue : " + asked + " — tâches disponibles : "
                        + known
                : "Unknown requested task: " + asked + " — available tasks: " + known;
    }

    // ------------------------------------------------------------------
    // Répertoire des tâches (descripteurs) et cycle de vie.
    // ------------------------------------------------------------------

    /** Le groupe d'affichage du cycle de vie (celui des agrégats : le groupe
     *  « Build » de Gradle — le mot de Gradle, non traduit, même en français :
     *  c'est ainsi que le répertoire de Gradle se lit). */
    public String lifecycleGroup() {
        return "build";
    }

    /** Le groupe d'affichage d'une tâche concrète — les GROUPES de Gradle
     *  (Build / Verification / Help), pas les mots de Forge : le répertoire
     *  se lit comme {@code gradlew tasks} (D-44). */
    public String groupOfTask(String suffix) {
        if (SUFFIXES_VERIFICATION.contains(suffix)) {
            return this == FRENCH ? "vérification" : "verification";
        }
        if (SUFFIXES_AIDE.contains(suffix)) {
            return this == FRENCH ? "aide" : "help";
        }
        // Tout ce qui produit une sortie : le groupe « Build » de Gradle —
        // les deux vocabulaires (JVM et AGP) s'y rangent côte à côte.
        return "build";
    }

    /** Les suffixes des tâches de VÉRIFICATION (le groupe « Verification
     *  tasks » de Gradle) — le point unique du vocabulaire de vérification. */
    private static final java.util.Set<String> SUFFIXES_VERIFICATION =
            java.util.Set.of("lint", "test", "check");

    /** Les suffixes des tâches D'AIDE (le groupe « Help tasks » de Gradle). */
    private static final java.util.Set<String> SUFFIXES_AIDE =
            java.util.Set.of("help", "tasks", "projects", "properties",
                    "dependencies", "dependencyInsight", "installDebug");

    /** La description humaine d'une tâche concrète — les DEUX vocabulaires
     *  (noms des plugins JVM, noms AGP de la variante debug, D-44). */
    public String descriptionOfTask(String suffix) {
        return this == FRENCH ? switch (suffix) {
            case "help" -> "Affiche l'aide du build";
            case "tasks" -> "Affiche les tâches exécutables de ce projet";
            case "projects" -> "Affiche les modules de ce projet";
            case "properties" -> "Affiche les propriétés de ce projet";
            case "dependencies" -> "Affiche les dépendances déclarées de ce projet";
            case "installDebug" -> "Construit l'APK puis en demande"
                    + " l'installation (déléguée à la coquille)";
            case "testClasses" -> "Assemble les classes de test du projet";
            case "resolveDependencies" -> "Résout et télécharge les dépendances Maven"
                    + " du module";
            case "processResources", "processDebugResources" ->
                    "Compile et fusionne les ressources du module (aapt2)";
            case "processReleaseResources" ->
                    "Lie les ressources de la variante RELEASE (règles de"
                    + " conservation du manifeste)";
            case "bundleReleaseResources" ->
                    "Lie les ressources au format PROTO du bundle AAB";
            case "generateBuildConfig", "generateDebugBuildConfig" ->
                    "Génère la classe BuildConfig du module";
            case "generateViewBinding", "generateDebugViewBinding" ->
                    "Génère les classes de liaison de vues du module";
            case "compileJava", "compileDebugJavaWithJavac" ->
                    "Compile les sources Java du module";
            case "compileKotlin", "compileDebugKotlin" ->
                    "Compile les sources Kotlin du module";
            case "kspKotlin", "kspDebugKotlin" ->
                    "Génère le code des processeurs KSP avant les compilations";
            case "hiltJavaCompileDebug", "rewriteHilt" ->
                    "Réécrit le bytecode des classes @AndroidEntryPoint vers"
                    + " leurs bases Hilt_ (le geste du plugin Hilt)";
            case "dex", "dexBuilderDebug" ->
                    "Convertit les classes et bibliothèques en dex";
            case "packageApk", "packageDebug" ->
                    "Assemble, aligne et SIGNE l'APK du module (comme AGP,"
                    + " la signature vit dans la tâche)";
            case "packageRelease" ->
                    "Assemble et signe l'APK RELEASE du module";
            case "signApk", "signRelease" ->
                    "(absorbée dans packageDebug/packageRelease — alias D-44)";
            case "jar" -> "Assemble le jar du module";
            case "bundleRelease" -> "Assemble le bundle AAB signé du module";
            case "minifyReleaseWithR8" ->
                    "Réduit et obfusque le programme RELEASE (R8)";
            case "lint" -> "Vérifie le code du module (lint)";
            case "test" -> "Exécute les tests du module";
            default -> "Tâche du pipeline Forge";
        } : switch (suffix) {
            case "help" -> "Displays the build help";
            case "tasks" -> "Displays the runnable tasks of this project";
            case "projects" -> "Displays the modules of this project";
            case "properties" -> "Displays the properties of this project";
            case "dependencies" -> "Displays the declared dependencies of this project";
            case "installDebug" -> "Builds the APK then requests its"
                    + " installation (delegated to the shell)";
            case "testClasses" -> "Assembles the project's test classes";
            case "resolveDependencies" -> "Resolves and downloads the module's"
                    + " Maven dependencies";
            case "processResources", "processDebugResources" ->
                    "Compiles and merges the module's resources (aapt2)";
            case "processReleaseResources" ->
                    "Links the RELEASE variant resources (manifest keep rules)";
            case "bundleReleaseResources" ->
                    "Links the resources in the AAB bundle PROTO format";
            case "generateBuildConfig", "generateDebugBuildConfig" ->
                    "Generates the module's BuildConfig class";
            case "generateViewBinding", "generateDebugViewBinding" ->
                    "Generates the module's view binding classes";
            case "compileJava", "compileDebugJavaWithJavac" ->
                    "Compiles the module's Java sources";
            case "compileKotlin", "compileDebugKotlin" ->
                    "Compiles the module's Kotlin sources";
            case "kspKotlin", "kspDebugKotlin" ->
                    "Runs the KSP processors' code generation before compilation";
            case "hiltJavaCompileDebug", "rewriteHilt" ->
                    "Rewrites @AndroidEntryPoint classes' bytecode to their"
                    + " Hilt_ bases (the Hilt plugin's gesture)";
            case "dex", "dexBuilderDebug" ->
                    "Converts classes and libraries to dex";
            case "packageApk", "packageDebug" ->
                    "Assembles, aligns and SIGNS the module's APK (as AGP,"
                    + " signing lives in the task)";
            case "packageRelease" ->
                    "Assembles and signs the module's RELEASE APK";
            case "signApk", "signRelease" ->
                    "(absorbed into packageDebug/packageRelease — D-44 alias)";
            case "jar" -> "Assembles the module's jar";
            case "bundleRelease" -> "Assembles the module's signed AAB bundle";
            case "minifyReleaseWithR8" ->
                    "Shrinks and obfuscates the RELEASE program (R8)";
            case "lint" -> "Lints the module's code";
            case "test" -> "Runs the module's tests";
            default -> "Forge pipeline task";
        };
    }

    /** La description de l'agrégat {@code assemble} global. */
    public String assembleDescription() {
        return this == FRENCH
                ? "Assemble les sorties de tous les modules du projet"
                : "Assembles the outputs of every module of the project";
    }

    /** La description de l'agrégat {@code classes}. */
    public String classesDescription(int count) {
        return this == FRENCH
                ? "Compile les classes du projet (" + count + " tâche" + s(count)
                        + ") — sans packaging (dex, APK, signature)"
                : "Compiles the classes of the project (" + count + " task"
                        + s(count) + ") — no packaging (dex, APK, signing)";
    }

    /** La description de l'agrégat {@code module:classes}. */
    public String moduleClassesDescription(String module, int count) {
        return this == FRENCH
                ? "Compile les classes de " + module + " (" + count + " tâche"
                        + s(count) + ") — sans packaging"
                : "Compiles the classes of " + module + " (" + count + " task"
                        + s(count) + ") — no packaging";
    }

    /** La description de l'agrégat {@code clean} global. */
    public String cleanDescription() {
        return this == FRENCH
                ? "Supprime les répertoires build/ du projet et de chaque module"
                        + " (les sorties, jamais les sources)"
                : "Deletes the build/ directories of the project and every module"
                        + " (outputs, never sources)";
    }

    /** La description de l'agrégat {@code module:assemble}. */
    public String moduleAssembleDescription(String module, List<String> terminals) {
        return this == FRENCH
                ? "Assemble les sorties du module " + module + " ("
                        + String.join(", ", terminals) + ")"
                : "Assembles the outputs of module " + module + " ("
                        + String.join(", ", terminals) + ")";
    }

    /** La description de l'agrégat {@code module:clean}. */
    public String moduleCleanDescription(String module) {
        return this == FRENCH
                ? "Supprime " + module + "/build/ (les sorties du module, jamais"
                        + " les sources)"
                : "Deletes " + module + "/build/ (the module's outputs, never"
                        + " sources)";
    }

    /** La description de {@code build}, sans tâche de vérification. */
    public String buildDescriptionAssembleOnly() {
        return this == FRENCH
                ? "Assemble les sorties du projet — aucune tâche de vérification"
                        + " n'existe aujourd'hui : assemble seul"
                : "Assembles the project's outputs — no verification task exists"
                        + " today: assemble alone";
    }

    /** La description de {@code build}, avec vérifications. */
    public String buildDescriptionWithChecks(int count) {
        return this == FRENCH
                ? "Assemble les sorties et exécute les " + count
                        + " tâche" + s(count) + " de vérification du projet"
                        + " (assemble + check)"
                : "Assembles the outputs and runs the project's " + count + " verification task" + s(count) + " (assemble + check)";
    }

    /** La description de l'agrégat {@code check}. */
    public String checkDescription(int count) {
        return this == FRENCH
                ? "Exécute toutes les tâches de vérification du projet (" + count + ")"
                : "Runs every verification task of the project (" + count + ")";
    }

    /** La description de l'agrégat {@code lint}. */
    public String lintDescription(int count) {
        return this == FRENCH
                ? "Exécute toutes les tâches de lint du projet (" + count + ")"
                : "Runs every lint task of the project (" + count + ")";
    }

    /** La description de l'agrégat {@code test}. */
    public String testDescription(int count) {
        return this == FRENCH
                ? "Exécute toutes les tâches de test du projet (" + count + ")"
                : "Runs every test task of the project (" + count + ")";
    }

    /** La progression d'une tâche d'agrégat. */
    public String aggregateProgress(String name, int count) {
        return this == FRENCH
                ? name + " : " + count + " tâche" + s(count) + " demandée"
                        + s(count)
                : name + ": " + count + " task" + s(count) + " requested";
    }

    /** La progression d'un clean sans rien à nettoyer. */
    public String nothingToClean(String directory) {
        return this == FRENCH
                ? "rien à nettoyer : " + directory + " est absent"
                : "nothing to clean: " + directory + " is absent";
    }

    /** La progression d'un clean effectué. */
    public String cleaned(String directory) {
        return this == FRENCH ? "supprimé : " + directory : "deleted: " + directory;
    }

    /** Entrée d'empreinte illisible. */
    public String fingerprintUnreadable(String task, String cause) {
        return this == FRENCH
                ? "Entrée illisible pour " + task + " : " + cause
                        + " — la tâche sera ré-exécutée"
                : "Unreadable entry for " + task + ": " + cause
                        + " — the task will run again";
    }

    /** Sorties d'une tâche absentes. */
    public String fingerprintOutputsMissing(String task) {
        return this == FRENCH
                ? "Sorties de " + task + " absentes — la tâche sera ré-exécutée"
                : "Outputs of " + task + " missing — the task will run again";
    }

    /** Empreinte impossible. */
    public String fingerprintImpossible(String task, String cause) {
        return this == FRENCH
                ? "Empreinte impossible pour " + task + " : " + cause
                : "Fingerprinting " + task + " impossible: " + cause;
    }

    /** Enregistrement d'état corrompu (magie invalide). */
    public String fingerprintCorrupted(String task) {
        return this == FRENCH
                ? "Enregistrement de " + task + " corrompu (magie invalide)"
                        + " — ré-exécution"
                : "State record of " + task + " corrupted (invalid magic)"
                        + " — running again";
    }

    /** Enregistrement corrompu (longueur invalide). */
    public String fingerprintCorruptedLength(String task) {
        return this == FRENCH
                ? "Enregistrement de " + task + " corrompu (longueur invalide)"
                        + " — ré-exécution"
                : "State record of " + task + " corrupted (invalid length)"
                        + " — running again";
    }

    /** Enregistrement corrompu (somme invalide). */
    public String fingerprintCorruptedDigest(String task) {
        return this == FRENCH
                ? "Enregistrement de " + task + " corrompu (somme invalide)"
                        + " — ré-exécution"
                : "State record of " + task + " corrupted (invalid digest)"
                        + " — running again";
    }

    /** Enregistrement illisible (exception citée). */
    public String fingerprintUnreadableRecord(String task, String type) {
        return this == FRENCH
                ? "Enregistrement de " + task + " illisible (" + type + ") — ré-exécution"
                : "State record of " + task + " unreadable (" + type + ") — running again";
    }

    /** Écriture de l'état impossible. */
    public String fingerprintUnwritable(String cause) {
        return this == FRENCH
                ? "Écriture de l'état de tâche impossible (" + cause
                        + ") — le prochain build ré-exécutera"
                : "Task state write impossible (" + cause + ") — the next build"
                        + " will run again";
    }

    /** Enregistrement d'état d'un format inconnu. */
    public String fingerprintUnknownFormat(String task) {
        return this == FRENCH
                ? "Enregistrement de " + task + " d'un format inconnu — ré-exécution"
                : "State record of " + task + " of an unknown format — running again";
    }

    /** Aucune dépendance Maven à synchroniser (sync). */
    public String noDependenciesToSync() {
        return this == FRENCH
                ? "Aucune dépendance Maven à synchroniser dans ce projet"
                : "No Maven dependencies to sync in this project";
    }

    // ------------------------------------------------------------------
    // Compilateur Java (ECJ) — lignes de console et échecs d'écriture.
    // ------------------------------------------------------------------

    /** Le préfixe d'une ligne d'erreur de compilation ECJ (console, DEBUG). */
    public String ecjError() {
        return this == FRENCH ? "erreur : " : "error: ";
    }

    /** L'absence de source, ligne de console ECJ. */
    public String ecjNoSources() {
        return this == FRENCH ? "aucune source à compiler" : "no sources to compile";
    }

    /** L'absence de bibliothèque de plate-forme sur ART (échec actionnable). */
    public String ecjNoPlatformLibrary() {
        return this == FRENCH
                ? "aucune bibliothèque de plate-forme pour la compilation — sur"
                        + " appareil, installez le composant platform (android.jar)"
                        + " du moteur ou définissez forge.androidJar"
                : "no platform library for compilation — on device, install the"
                        + " engine's platform component (android.jar) or set"
                        + " forge.androidJar";
    }

    /** L'échec d'écriture d'une classe compilée. */
    public String ecjWriteImpossible() {
        return this == FRENCH ? "écriture impossible : " : "write impossible: ";
    }

    /** Une bibliothèque du classpath illisible (diagnostic). */
    public String ecjUnreadableLibrary(String library, String cause) {
        return this == FRENCH
                ? "bibliothèque illisible, ignorée : " + library + " (" + cause + ")"
                : "unreadable library, ignored: " + library + " (" + cause + ")";
    }

    /**
     * Le processus enfant de compilation mort par manque de mémoire (v0.4.7) :
     * il avait un tas au moins aussi grand que le parent, le repli n'aurait
     * que le même échec pour le double du temps.
     */
    public String ecjForkCrashed(String detail) {
        return this == FRENCH
                ? "le processus de compilation est mort par manque de mémoire"
                        + " (" + detail + ") — fermez des applications et relancez"
                        + " le build, ou relancez l'appareil : la mémoire vive est"
                        + " épuisée au niveau du système"
                : "the compilation process died from lack of memory (" + detail
                        + ") — close apps and retry the build, or reboot the"
                        + " device: system memory is exhausted";
    }

    /**
     * Le repli en interne après un enfant impossible (v0.4.7) : la compilation
     * continue dans le processus du moteur, moins de place mais même résultat.
     */
    public String ecjForkFallback(String detail) {
        return this == FRENCH
                ? "compilation dans le processus du moteur (processus dédié"
                        + " refusé : " + detail + ")"
                : "compiling inside the engine process (dedicated process"
                        + " refused: " + detail + ")";
    }

    /**
     * Un tas écarté d'avance pour l'enfant de compilation (v0.4.8) : ART
     * réserve environ DEUX FOIS le {@code -Xmx} en espace d'adressage au
     * démarrage de la VM — un tas que la mémoire vive disponible ne peut pas
     * porter ne sera pas demandé.
     */
    public String ecjForkHeapSkipped(int mb, long availableMb) {
        return this == FRENCH
                ? "tas de " + mb + " Mo écarté pour le processus de compilation"
                        + " — la mémoire vive disponible (" + availableMb + " Mo)"
                        + " ne peut pas porter sa réservation ; un tas plus petit"
                        + " sera tenté"
                : mb + " MB heap skipped for the compilation process — available"
                        + " RAM (" + availableMb + " MB) cannot carry its"
                        + " reservation; a smaller heap will be tried";
    }

    /**
     * L'appareil a refusé de démarrer l'enfant avec CE tas (v0.4.8, sonde de
     * lancement) : la VM meurt avant toute compilation.
     */
    public String ecjForkHeapRefused(int mb) {
        return this == FRENCH
                ? "l'appareil a refusé un processus de compilation à tas de "
                        + mb + " Mo — un tas plus petit sera tenté"
                : "the device refused a compilation process with a " + mb
                        + " MB heap — a smaller heap will be tried";
    }

    /**
     * L'enfant a TOURNÉ puis planté par manque de mémoire à CE tas (v0.4.8) :
     * un tas plus petit demande moins de réservation au système, il repart.
     */
    public String ecjForkHeapSteppedDown(int mb) {
        return this == FRENCH
                ? "le processus de compilation est mort par manque de mémoire"
                        + " avec un tas de " + mb + " Mo — un tas plus petit"
                        + " sera tenté"
                : "the compilation process died from lack of memory with a "
                        + mb + " MB heap — a smaller heap will be tried";
    }

    /**
     * L'enfant a manqué de TAS à cette marche (rapport JoIDE du 2026-12-09) :
     * le tas demandé est trop petit pour le projet — un tas PLUS GRAND sera
     * tenté, si la mémoire disponible le porte.
     *
     * @param mb le tas de la reprise (Mo).
     */
    public String ecjForkHeapSteppedUp(int mb) {
        return this == FRENCH
                ? "le processus de compilation a épuisé son tas — un tas de "
                        + mb + " Mo sera tenté"
                : "the compilation process exhausted its heap — a " + mb
                        + " MB heap will be tried";
    }

    /**
     * Le tas du projet dépasse le plus grand tas enfant que l'appareil puisse
     * porter, et le tas du moteur n'est pas plus grand : la mémoire vive n'est
     * PAS en cause, le projet est trop gros pour ce tas (rapport JoIDE du
     * 2026-12-09 — l'ancien message parlait à tort d'une mémoire système
     * épuisée).
     */
    public String ecjForkHeapTooSmall(String detail) {
        return this == FRENCH
                ? "le projet ne tient pas dans le tas de compilation disponible"
                        + " (" + detail + ") — fermez des applications pour"
                        + " libérer de la mémoire vive, ou désactivez le mode"
                        + " basse mémoire de l'atelier : le build a besoin d'un"
                        + " tas plus grand que ce que l'appareil peut accorder"
                : "the project does not fit in the available compilation heap"
                        + " (" + detail + ") — close apps to free RAM, or"
                        + " disable the workshop's low-memory mode: the build"
                        + " needs a larger heap than this device can grant";
    }

    /**
     * Le repli en interne après l'épuisement de l'échelle des tas (v0.4.8) :
     * le tas du moteur est DÉJÀ réservé — recompiler dedans ne demande RIEN
     * de plus au système (il est plus grand que le dernier enfant mort, ou
     * l'enfant est mort d'une allocation native et non de son tas).
     */
    public String ecjForkInProcessFallback(int mbChild, int mbEngine) {
        return this == FRENCH
                ? "repli de la compilation dans le processus du moteur — aucun"
                        + " tas enfant n'a tenu, le tas du moteur (" + mbEngine
                        + " Mo, déjà réservés) ne demande rien de plus au"
                        + " système (dernier enfant : " + mbChild + " Mo)"
                : "falling back to compiling inside the engine process — no"
                        + " child heap held, the engine heap (" + mbEngine
                        + " MB, already reserved) asks nothing more from the"
                        + " system (last child: " + mbChild + " MB)";
    }

    /**
     * La ligne d'INFO du travailleur chaud (chantier 1), dite UNE fois par
     * moteur : le taux de cache et les temps mesurés.
     *
     * @param bibliotheques le nombre de jars gardés en cache.
     * @param waitMs     l'attente de la requête dans la voie unique (ms).
     * @param compileMs la durée de la compilation elle-même (ms).
     */
    public String warmWorkerStats(int libraries, long waitMs,
                              long compileMs) {
        return this == FRENCH
                ? "compilateur : travailleur chaud (cache : " + libraries
                        + " bibliothèques, attente " + waitMs + " ms,"
                        + " compilation " + compileMs + " ms)"
                : "compiler: warm worker (cache: " + libraries
                        + " libraries, " + waitMs + " ms wait, "
                        + compileMs + " ms compile)";
    }

    /**
     * L'avertissement de reprise après une mort du travailleur (chantier 1) :
     * la requête repart dans un travailleur neuf.
     *
     * @param detail la cause lisible (dernières lignes de stderr).
     */
    public String warmWorkerRestarted(String detail) {
        return this == FRENCH
                ? "le travailleur chaud est mort en pleine requête — reprise"
                        + " dans un travailleur neuf (" + detail + ")"
                : "the warm worker died mid-request — retrying in a fresh"
                        + " worker (" + detail + ")";
    }

    /**
     * L'avertissement de repli : le travailleur chaud ne servira pas la
     * compilation, le chemin historique suit (chantier 1).
     *
     * @param detail la cause lisible.
     */
    public String warmWorkerFallback(String detail) {
        return this == FRENCH
                ? "compilation sans le travailleur chaud (repli sur le chemin"
                        + " historique : " + detail + ")"
                : "compiling without the warm worker (falling back to the"
                        + " historical path: " + detail + ")";
    }

    /**
     * L'avertissement de marche descendante : le travailleur est mort de
     * mémoire, il redémarre avec un tas plus petit (chantier 1).
     *
     * @param mb le tas de la reprise (Mo).
     */
    public String warmWorkerHeapReduced(int mb) {
        return this == FRENCH
                ? "le travailleur chaud a manqué de mémoire — redémarrage à un"
                        + " tas de " + mb + " Mo"
                : "the warm worker ran out of memory — restarting with a "
                        + mb + " MB heap";
    }

    /**
     * L'avertissement de marche montante : le travailleur a épuisé SON TAS,
     * il redémarre avec un tas plus grand (le tas, pas la mémoire du système).
     *
     * @param mb le tas de la reprise (Mo).
     */
    public String warmWorkerHeapRaised(int mb) {
        return this == FRENCH
                ? "le travailleur chaud a épuisé son tas — redémarrage à un"
                        + " tas de " + mb + " Mo"
                : "the warm worker exhausted its heap — restarting with a "
                        + mb + " MB heap";
    }

    /**
     * Raison d'état absent : le premier build du module, un processeur non
     * isolant, ou un état invalidé (chantier 2).
     */
    public String incrementalReasonNoState() {
        return this == FRENCH
                ? "état incrémental absent — premier build du module,"
                        + " processeur d'annotations non isolant, ou état"
                        + " invalidé"
                : "no incremental state — first build of the module, a"
                        + " non-isolating annotation processor, or an"
                        + " invalidated state";
    }

    /**
     * Raison de la moitié : plus de la moitié des sources à recompiler, le
     * complet est plus simple et aussi rapide (chantier 2).
     *
     * @param recompilees le nombre de sources à recompiler.
     * @param total       le nombre de sources du module.
     */
    public String incrementalReasonHalfModule(int recompilees, int total) {
        return this == FRENCH
                ? recompilees + " sources sur " + total + " à recompiler"
                        + " (plus de la moitié) — la compilation complète est"
                        + " plus simple et aussi rapide"
                : recompilees + " of " + total + " sources to rebuild (more"
                        + " than half) — a full build is simpler and just as"
                        + " fast";
    }

    /**
     * Raison de fermeture : la fermeture transitive a dépassé la moitié du
     * module en cours de route (chantier 2).
     */
    public String incrementalReasonClosureTooLarge() {
        return this == FRENCH
                ? "la fermeture des dépendances a dépassé la moitié du module"
                : "the dependency closure exceeded half of the module";
    }

    /**
     * L'INFO de la compilation COMPLÈTE décidée par l'incrémental (chantier
     * 2) : la raison se dit, jamais un retour silencieux au complet.
     *
     * @param raison pourquoi la compilation complète a été choisie.
     */
    public String incrementalFullBuild(String reason) {
        return this == FRENCH
                ? "compilation complète : " + reason
                : "full compilation: " + reason;
    }

    /**
     * L'INFO de la compilation INCRÉMENTALE (chantier 2) : le périmètre réel
     * de la recompilation.
     *
     * @param recompiles le nombre de fichiers recompilés.
     * @param total      le nombre de fichiers du module.
     * @param passes     le nombre de passes de compilation.
     */
    public String incrementalPartialBuild(int recompiles, int total, int passes) {
        return this == FRENCH
                ? "compilation incrémentale : " + recompiles + " fichier"
                        + (recompiles > 1 ? "s" : "") + " recompilé"
                        + (recompiles > 1 ? "s" : "") + " sur " + total
                        + " (" + passes + " passe" + (passes > 1 ? "s" : "")
                        + ")"
                : "incremental compilation: " + recompiles + " of " + total
                        + " files rebuilt (" + passes + " pass"
                        + (passes > 1 ? "es" : "") + ")";
    }

    /**
     * L'INFO du « rien à faire » (chantier 2) : l'oracle a déclenché la tâche
     * (une entrée a changé) mais AUCUNE source ne demande de recompilation —
     * les classes du module restent celles de l'état.
     */
    public String incrementalNothingToRebuild() {
        return this == FRENCH
                ? "aucune source à recompiler — les classes du module sont"
                        + " conservées"
                : "no source to rebuild — module classes kept as they are";
    }

    /**
     * La compilation interne a épuisé la mémoire du moteur lui-même (garde
     * v0.4.8 sur le repli interne) : l'échec part proprement au lieu de tuer
     * le moteur.
     */
    public String ecjInProcessCrashed() {
        return this == FRENCH
                ? "la compilation a épuisé la mémoire du moteur — fermez des"
                        + " applications et relancez le build, ou relancez"
                        + " l'appareil"
                : "compilation exhausted the engine memory — close apps and"
                        + " retry the build, or reboot the device";
    }

    /**
     * La plate-forme de compilation substituée (v0.4.8) : le projet vise un
     * niveau d'API dont le composant n'est pas installé ; le moteur compile
     * contre la plus proche installée et le dit honnêtement.
     */
    public String platformSubstituted(int wanted, int used) {
        return this == FRENCH
                ? "platform-" + wanted + " n'est pas installé — compilation et"
                        + " liaison contre platform-" + used + " ; installez le"
                        + " composant platform-" + wanted + " (assistant"
                        + " d'installation du moteur) pour la plate-forme exacte"
                : "platform-" + wanted + " is not installed — compiling and"
                        + " linking against platform-" + used + "; install the"
                        + " platform-" + wanted + " component (engine"
                        + " installation assistant) for the exact platform";
    }

    // ------------------------------------------------------------------
    // Compilateur Kotlin (kotlinc embarqué) — maisons, plugins, gardes.
    // ------------------------------------------------------------------

    /** Le compilateur Kotlin absent du moteur (échec actionnable). */
    public String kotlinCompilerMissing() {
        return this == FRENCH
                ? "compilateur Kotlin absent du moteur — installez le composant"
                        + " kotlin-compiler (assistant du moteur) ; sur la JVM de"
                        + " développement, il vient du classpath de test"
                : "Kotlin compiler missing from the engine — install the"
                        + " kotlin-compiler component (engine assistant); on the"
                        + " development JVM, it comes from the test classpath";
    }

    /** Le composant kotlin-compiler introuvable dans le moteur installé (ART). */
    public String kotlinCompilerComponentMissing() {
        return this == FRENCH
                ? "composant kotlin-compiler introuvable dans le moteur installé"
                        + " (lib/kotlin-compiler.jar attendu) — sur ART le"
                        + " compilateur ne peut pas s'auto-localiser depuis un jar"
                        + " dexé ; réparez l'installation du moteur (bouton"
                        + " Réparer de l'assistant)"
                : "kotlin-compiler component not found in the installed engine"
                        + " (lib/kotlin-compiler.jar expected) — on ART the compiler"
                        + " cannot self-locate from a dexed jar; repair the engine"
                        + " installation (assistant's Repair button)";
    }

    /** L'ombre Forge d'Unsafe inactive (garde franche). */
    public String kotlinUnsafeShadowInactive() {
        return this == FRENCH
                ? "l'ombre Forge d'Unsafe (org.jetbrains.kotlin.com.intellij.util"
                        + ".containers.Unsafe, tolérante aux API cachées d'ART)"
                        + " n'est pas la classe chargée — engine.jar doit précéder"
                        + " lib/kotlin-compiler.jar sur le classpath moteur ;"
                        + " réparez l'installation du moteur (bouton Réparer de"
                        + " l'assistant)"
                : "the Forge Unsafe shadow (org.jetbrains.kotlin.com.intellij.util"
                        + ".containers.Unsafe, tolerant of ART hidden APIs) is not"
                        + " the loaded class — engine.jar must precede"
                        + " lib/kotlin-compiler.jar on the engine classpath; repair"
                        + " the engine installation (assistant's Repair button)";
    }

    /** L'ombre Forge d'Unsafe du FRONTAL KSP inactive (garde franche, v0.4.15). */
    public String kspUnsafeShadowInactive() {
        return this == FRENCH
                ? "l'ombre Forge d'Unsafe du frontal KSP (ksp.com.intellij.util"
                        + ".containers.Unsafe, le paquet RELOCALISÉ de l'embarquable"
                        + " — tolérante aux API cachées d'ART) n'est pas la classe"
                        + " chargée — engine.jar doit précéder lib/ksp.jar sur le"
                        + " classpath moteur ; réparez l'installation du moteur"
                        + " (bouton Réparer de l'assistant)"
                : "the Forge Unsafe shadow of the KSP frontend (ksp.com.intellij.util"
                        + ".containers.Unsafe, the RELOCATED package of the embeddable"
                        + " — tolerant of ART hidden APIs) is not the loaded class"
                        + " — engine.jar must precede lib/ksp.jar on the engine"
                        + " classpath; repair the engine installation (assistant's"
                        + " Repair button)";
    }

    /** La maison Kotlin et la configuration IntelliJ (console, DEBUG). */
    public String kotlinHome(String home, String jar) {
        return this == FRENCH
                ? "maison Kotlin : " + home + " ; configuration IntelliJ : " + jar
                : "Kotlin home: " + home + "; IntelliJ config: " + jar;
    }

    /** Un plugin compilateur actif (console, DEBUG). */
    public String kotlinCompilerPlugin(String plugin) {
        return this == FRENCH ? "plugin compilateur : " + plugin
                : "compiler plugin: " + plugin;
    }

    /** Le compte d'arguments et la sortie de kotlinc (console, DEBUG). */
    public String kotlincArguments(int count, String exit) {
        return this == FRENCH
                ? "kotlinc " + count + " argument" + s(count) + ", sortie : " + exit
                : "kotlinc " + count + " argument" + s(count) + ", exit: " + exit;
    }

    // ------------------------------------------------------------------
    // Erreurs graves (SevereErrorMessages) — famille réelle, conseil adapté.
    // ------------------------------------------------------------------

    /** L'en-tête d'une erreur grave (tâche, cause citée). */
    public String severeErrorPreamble(String task, String cause) {
        return this == FRENCH
                ? "Erreur grave dans " + task + " (" + cause + ")"
                : "Severe error in " + task + " (" + cause + ")";
    }

    /** L'en-tête d'une erreur grave du build entier (cause citée). */
    public String severeErrorBuildPreamble(String buildId, String cause) {
        return this == FRENCH
                ? "Erreur grave dans le build " + buildId + " (" + cause + ")"
                : "Severe error in build " + buildId + " (" + cause + ")";
    }

    /** Le conseil d'une erreur grave de mémoire. */
    public String severeErrorOutOfMemory() {
        return this == FRENCH
                ? " — mémoire insuffisante : fermez des applications et relancez,"
                        + " ou augmentez le tas du moteur (désactivez le mode"
                        + " basse mémoire — il ne réduit déjà plus qu'à une seule"
                        + " travailleuse)"
                : " — out of memory: close apps and retry, or give the engine a"
                        + " larger heap (disable low-memory mode — it already"
                        + " runs a single worker)";
    }

    /** Le conseil d'une erreur grave de liaison (classe ou membre manquant). */
    public String severeErrorLinkage() {
        return this == FRENCH
                ? " — classe ou membre manquant sur le classpath du moteur"
                        + " (ou initialiseur statique en échec) : composant"
                        + " probablement incomplet (réparation par l'assistant"
                        + " d'installation) ou API de bureau absente d'ART —"
                        + " signalez le problème avec le rapport de diagnostic"
                : " — missing class or member on the engine classpath (or a"
                        + " failed static initializer): probably an incomplete"
                        + " component (repair with the installation assistant)"
                        + " or a desktop API absent from ART — report the"
                        + " problem with the diagnostic report";
    }

    /** Le conseil d'une erreur grave de récursion. */
    public String severeErrorStackOverflow() {
        return this == FRENCH
                ? " — pile d'exécution épuisée (récursion), signalez le problème"
                        + " avec le rapport de diagnostic"
                : " — stack exhausted (recursion), report the problem with the"
                        + " diagnostic report";
    }

    /** Le préfixe de la cause racine dépliée. */
    public String severeErrorRootCausePrefix() {
        return this == FRENCH ? " — cause racine " : " — root cause ";
    }

    /** La trame de la cause racine. */
    public String severeErrorRaisedAt(String frame) {
        return this == FRENCH ? " — levée à " + frame : " — raised at " + frame;
    }

    /** Le manifeste debug armé de l'échange (chantier 9, étape 2). */
    public String swapManifestArmed() {
        return this == FRENCH
                ? "manifeste debug : débogable, fournisseur d'échange à chaud"
                        + " (jo.forge.swap) injecté"
                : "debug manifest: debuggable, hot-swap provider"
                        + " (jo.forge.swap) injected";
    }

    /** La bibliothèque d'échange injectée à l'empaquetage debug. */
    public String swapInjected(String dexName, int abis) {
        return this == FRENCH
                ? "échange à chaud armé : " + dexName + " + " + abis
                        + " bibliothèques natives (debug seul, sans"
                        + " réinstallation quand seuls les corps de méthodes"
                        + " changent)"
                : "hot swap armed: " + dexName + " + " + abis
                        + " native libraries (debug only, no reinstall when"
                        + " method bodies alone change)";
    }

    /** La bibliothèque d'échange absente du moteur (publication jvmOnly). */
    public String swapAbsent() {
        return this == FRENCH
                ? "échange à chaud absent de ce moteur (publication JVM"
                        + " seule) : debug sans injection, la réinstallation"
                        + " silencieuse reste"
                : "hot swap absent from this engine (JVM-only build): debug"
                        + " without injection, silent reinstall remains";
    }

    /** La bibliothèque d'échange écartée : minSdk trop bas. */
    public String swapMinSdkTooLow(int minSdk) {
        return this == FRENCH
                ? "échange à chaud écarté : minSdk " + minSdk
                        + " < 21 (le dex de la bibliothèque exige le multidex"
                        + " natif) — la réinstallation silencieuse reste"
                : "hot swap skipped: minSdk " + minSdk
                        + " < 21 (the library dex requires native multidex)"
                        + " — silent reinstall remains";
    }
}
