package jo.forge.engine.server;

import jo.forge.api.BuildEvent;
import jo.forge.engine.text.Texts;

/**
 * La console de build du moteur (protocole 4, décision D-21) : LE point unique où
 * se compose le format des lignes de sortie d'un build.
 *
 * <p>Parité assumée avec Gradle : c'est le moteur qui dicte la forme de ses sorties
 * (lignes de tâches à l'issue, verdict décompté, lignes de diagnostics et de
 * téléchargements) et la coquille n'a plus qu'à AFFICHER ce qu'elle reçoit — à le
 * représenter et, si elle le veut, à filtrer encore pour son affichage. Avant, chaque
 * coquille recomposait ces lignes elle-même : deux coquilles = deux consoles qui
 * divergent ; désormais le format vit dans le moteur, comme la sémantique des tâches
 * et l'ordre du canal.</p>
 *
 * <p>Depuis le protocole 8 (v0.4.2), le TEXTE des lignes suit la LANGUE du build :
 * le catalogue vit dans {@link Texts}, la coquille choisit
 * ({@code BuildOptions.language}, {@code "fr"}/{@code "en"}), le moteur compose —
 * le français par défaut reste STRICTEMENT le texte d'avant (aucune coquille
 * installée ne voit ses sorties changer sans demander {@code "en"}).</p>
 *
 * <p>Cette classe est aussi l'arbitre du tri par argument ({@code BuildOptions.consoleLevel},
 * l'équivalent des {@code -q}/{@code -i}/{@code -d} de Gradle) : {@link #visible}
 * borne la sévérité minimale des entrées qui partent sur le canal. Le journal borné
 * de la trace, lui, reçoit TOUT (post-mortem complet même sur une console silencieuse
 * — le modèle du scan Gradle).</p>
 *
 * <p>Formats (stables, testés — R3, constats L-3 et L-4) :</p>
 * <ul>
 *   <li>tâche : {@code > Tâche app:compileJava} — sans badge si elle a travaille,
 *       {@code — À JOUR}, {@code — DU CACHE}, {@code — SAUTÉE}, {@code — ÉCHOUÉE}
 *       sinon (rien au démarrage, comme les consoles classiques) ;</li>
 *   <li>verdict : {@code BUILD RÉUSSI en 12 s — 4 tâches : 3 exécutées, 1 à jour} ou
 *       {@code BUILD ÉCHOUÉ à la tâche fautive en 740 ms — …} ou
 *       {@code BUILD ANNULÉ en 240 ms — …} — la nature de la fin vient des champs
 *       TYPÉS ({@code success}, {@code failedTask}, {@code cancelled}), pas du
 *       texte du message, et le message n'est jamais la répétition du verdict ;</li>
 *   <li>téléchargement fini (INFO) : {@code ↓ ui-android-1.7.1.aar (4,2 Mio)} ;</li>
 *   <li>diagnostic : {@code error: src/Main.java:7:12 — symbole introuvable} —
 *       sévérité ({@code error:}/{@code warning:}/{@code info:}), position avec
 *       colonne quand elle existe, message ; sans fichier, la sévérité précède
 *       le message seul ({@code error: — } n'existe plus).</li>
 * </ul>
 */
public final class BuildConsole {

    /** Niveau de console par défaut : la console de build classique. */
    public static final BuildEvent.LogEvent.LogLevel DEFAULT_LEVEL =
            BuildEvent.LogEvent.LogLevel.LIFECYCLE;

    /** Niveau de console demandé par la requête (jamais nul). */
    private final BuildEvent.LogEvent.LogLevel levelConsole;

    /** Le catalogue des messages de la langue du build (protocole 8). */
    private final Texts texts;

    /**
     * Crée la console au niveau demandé, dans la langue historique (français —
     * compatibilité des appelants d'avant le protocole 8).
     *
     * @param levelConsole sévérité minimale des entrées émises sur le canal
     *                      ({@code null} → {@link #DEFAULT_LEVEL}).
     */
    public BuildConsole(BuildEvent.LogEvent.LogLevel levelConsole) {
        this(levelConsole, Texts.FRENCH);
    }

    /**
     * Crée la console au niveau demandé, dans la langue du build (protocole 8).
     *
     * @param levelConsole sévérité minimale des entrées émises sur le canal
     *                      ({@code null} → {@link #DEFAULT_LEVEL}).
     * @param texts        le catalogue des messages de la langue du build.
     */
    public BuildConsole(BuildEvent.LogEvent.LogLevel levelConsole, Texts texts) {
        this.levelConsole = levelConsole == null ? DEFAULT_LEVEL : levelConsole;
        this.texts = java.util.Objects.requireNonNull(texts, "texts");
    }

    /**
     * Le niveau de console demandé.
     *
     * @return le niveau (jamais nul).
     */
    public BuildEvent.LogEvent.LogLevel level() {
        return levelConsole;
    }

    /**
     * Une entrée de ce niveau part-elle sur le canal ? (Le journal de trace, lui,
     * reçoit tout : le tri ne prive que la console, jamais le post-mortem.)
     *
     * @param level niveau de l'entrée candidate.
     * @return {@code true} si la sévérité atteint celle demandée.
     */
    public boolean visible(BuildEvent.LogEvent.LogLevel level) {
        return level.severity() >= levelConsole.severity();
    }

    /**
     * Compose la ligne d'une tâche à son issue (rien au démarrage : comme les
     * consoles classiques, l'absence de badge signifie « travail fait »).
     *
     * @param task l'événement d'état de la tâche.
     * @return la ligne, ou {@code null} si l'état n'a pas de ligne (démarrage).
     */
    public String lineTask(BuildEvent.TaskStateEvent task) {
        if (task.state() == BuildEvent.TaskState.STARTED) {
            return null;
        }
        // Constat §5 : une tâche interrompue par l'ANNULATION du build porte
        // le badge ANNULÉE — jamais le mensonge « ÉCHOUÉE » : une annulation
        // n'est pas un échec, l'utilisateur l'a demandée.
        if (task.cancelled()) {
            return texts.taskLine(task.taskName()) + texts.taskBadgeCancelled();
        }
        String badge = badgeState(task.state());
        return badge == null
                ? texts.taskLine(task.taskName())
                : texts.taskLine(task.taskName()) + badge;
    }

    /**
     * Compose la ligne de DÉMARRAGE d'une tâche (R4, écart §7.2) :
     * {@code > Tâche app:compileJava}.
     *
     * <p>Niveau INFO : au niveau par défaut, seule l'issue s'affiche (comme les
     * consoles classiques — la sortie visible ne change pas) ; le journal de
     * trace, lui, reçoit le démarrage — un build exporté dit CE QUI TOURNAIT au
     * moment d'un échec ou d'un blocage, pas seulement ce qui est passé (une
     * tâche longue ou plantée restait invisible du journal : sa ligne ne
     * venait qu'à l'issue, jamais atteinte).</p>
     *
     * @param task l'événement d'état de la tâche (démarrage).
     * @return la ligne de démarrage.
     */
    public String lineStartupTask(BuildEvent.TaskStateEvent task) {
        return texts.taskLine(task.taskName());
    }

    /**
     * Compose le bloc d'échec à la Gradle (R4, écart §7.2 ; réforme console
     * D-44 — la forme EXACTE constatée sur les builds réels) :
     *
     * <pre>
     * FAILURE: Build failed with an exception.
     *
     * * What went wrong:
     * Execution failed for task ':core:compileJava'.
     * &gt; inconnu cannot be resolved to a variable (1 erreur)
     *
     * * Try: …
     * </pre>
     *
     * @param end l'événement de fin (échec, jamais une réussite ni une annulation).
     * @param diagnosticsPerSeverity nombre de diagnostics par sévérité du build.
     * @return les lignes du bloc, dans l'ordre d'affichage.
     */
    public java.util.List<String> blockFailure(BuildEvent.BuildFinished end,
                                               java.util.Map<String, Long> diagnosticsPerSeverity,
                                               String firstError) {
        java.util.List<String> lines = new java.util.ArrayList<>();
        long errors = diagnosticsPerSeverity.getOrDefault("ERROR", 0L);
        long warnings = diagnosticsPerSeverity.getOrDefault("WARNING", 0L);
        if (end.failedTask() != null) {
            lines.add(texts.failureAtTask(end.failedTask()));
            lines.add("");
            lines.add(texts.whatHappenedTitle());
            lines.add(texts.executionFailedForTask(end.failedTask()));
            lines.add(texts.whatHappenedCause(firstError, errors, warnings));
        } else {
            lines.add(texts.failureBeforeTasks());
            lines.add("");
            lines.add(texts.whatHappenedTitle());
            // Comme Gradle : le message d'échec AVANT les tâches se dit sur
            // sa propre ligne « > ».
            lines.add(texts.whatHappenedCause(end.message(), errors, warnings));
        }
        lines.add("");
        lines.add(texts.tryRerunVerbose());
        return lines;
    }

    /**
     * Compose le verdict final du build (R3, constat L-4 ; réforme D-44) :
     * la nature de la fin vient des champs TYPÉS — et comme Gradle, le
     * verdict ne cite NI la tâche fautive (le bloc d'échec la nomme) NI le
     * décompte (une LIGNE SÉPARÉE le porte, quand tout n'a pas été exécuté).
     *
     * @param end l'événement de fin (toujours le dernier du build).
     * @return la ligne de verdict.
     */
    public String verdict(BuildEvent.BuildFinished end) {
        String duration = texts.durationReadable(end.durationMs());
        if (end.success()) {
            return texts.buildSuccess(duration);
        }
        if (end.cancelled()) {
            return texts.buildCancelled(duration);
        }
        return texts.buildFailed(duration);
    }

    /**
     * Le décompte final se montre-t-il comme une LIGNE SÉPARÉE du verdict ?
     * Oui — la mission le demande telle quelle (« puis BUILD SUCCESSFUL in
     * 10s et N actionable tasks : X executed, Y up-to-date, Z from cache »)
     * et toutes les captures réelles le montrent (des builds 39 exécutées /
     * 1 à jour comme 40 à jour).
     *
     * @param summary le décompte (le message de l'événement de fin).
     * @return vrai si la ligne se montre après le verdict.
     */
    public boolean showsSummary(String summary) {
        return summary != null && !summary.isBlank();
    }

    /**
     * Compose la ligne humaine d'un diagnostic (R3, constat L-3) : sévérité en
     * préfixe ({@code error:}/{@code warning:}/{@code info:}), position avec
     * colonne quand elle existe — l'événement structuré reste le canal de
     * l'éditeur (saut à l'erreur, filtrage par fichier).
     *
     * @param diagnostic l'événement de diagnostic.
     * @return la ligne de console.
     */
    public String lineDiagnostic(BuildEvent.DiagnosticEvent diagnostic) {
        String orbits = switch (diagnostic.severity()) {
            case ERROR -> "error:";
            case WARNING -> "warning:";
            case INFO -> "info:";
        };
        boolean localized = diagnostic.file() != null && !diagnostic.file().isEmpty();
        if (!localized) {
            return orbits + " " + diagnostic.message();
        }
        StringBuilder position = new StringBuilder(orbits)
                .append(" ").append(diagnostic.file());
        if (diagnostic.line() > 0) {
            position.append(":").append(diagnostic.line());
            if (diagnostic.column() > 0) {
                position.append(":").append(diagnostic.column());
            }
        }
        return position.append(" — ").append(diagnostic.message()).toString();
    }

    /**
     * Niveau de journal d'un diagnostic : la sévérité structurée devient un niveau
     * de console (INFO reste INFO, WARNING devient WARN, ERROR reste ERROR).
     *
     * @param severity la sévérité du diagnostic.
     * @return le niveau de journal correspondant.
     */
    public static BuildEvent.LogEvent.LogLevel levelDiagnostic(BuildEvent.Severity severity) {
        return switch (severity) {
            case INFO -> BuildEvent.LogEvent.LogLevel.INFO;
            case WARNING -> BuildEvent.LogEvent.LogLevel.WARN;
            case ERROR -> BuildEvent.LogEvent.LogLevel.ERROR;
        };
    }

    /**
     * Compose la ligne d'un téléchargement terminé (INFO, comme le moteur de
     * référence qui annonce chaque fichier, jamais plus finement en console).
     *
     * @param download l'événement de fin de téléchargement.
     * @return la ligne de console.
     */
    public String lineDownload(BuildEvent.DownloadEvent download) {
        return texts.downloadLine(download.resource(),
                texts.sizeReadable(download.bytesDownloaded()));
    }

    /**
     * Badge d'issue d'une tâche (null pour les états sans badge : démarrage et
     * exécution réussie — comme les consoles classiques, l'absence de badge est
     * l'information).
     */
    private String badgeState(BuildEvent.TaskState state) {
        return switch (state) {
            case STARTED, SUCCEEDED -> null;
            case FAILED -> texts.badgeFailed();
            case SKIPPED -> texts.badgeSkipped();
            case UP_TO_DATE -> texts.badgeUpToDate();
            case FROM_CACHE -> texts.badgeFromCache();
            case NO_SOURCE -> texts.badgeNoSource();
        };
    }
}
