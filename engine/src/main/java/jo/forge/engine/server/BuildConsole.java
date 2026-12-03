package jo.forge.engine.server;

import jo.forge.api.BuildEvent;

import java.util.Locale;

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

    /**
     * Crée la console au niveau demandé.
     *
     * @param niveauConsole sévérité minimale des entrées émises sur le canal
     *                      ({@code null} → {@link #NIVEAU_PAR_DÉFAUT}).
     */
    public BuildConsole(BuildEvent.LogEvent.LogLevel levelConsole) {
        this.levelConsole = levelConsole == null ? DEFAULT_LEVEL : levelConsole;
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
     * @param niveau niveau de l'entrée candidate.
     * @return {@code true} si la sévérité atteint celle demandée.
     */
    public boolean visible(BuildEvent.LogEvent.LogLevel level) {
        return level.severity() >= levelConsole.severity();
    }

    /**
     * Compose la ligne d'une tâche à son issue (rien au démarrage : comme les
     * consoles classiques, l'absence de badge signifie « travail fait »).
     *
     * @param tâche l'événement d'état de la tâche.
     * @return la ligne, ou {@code null} si l'état n'a pas de ligne (démarrage).
     */
    public String lineTask(BuildEvent.TaskStateEvent task) {
        if (task.state() == BuildEvent.TaskState.STARTED) {
            return null;
        }
        String badge = badgeState(task.state());
        return badge == null
                ? "> Tâche " + task.taskName()
                : "> Tâche " + task.taskName() + badge;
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
     * @param tâche l'événement d'état de la tâche (démarrage).
     * @return la ligne de démarrage.
     */
    public String lineStartupTask(BuildEvent.TaskStateEvent task) {
        return "> Tâche " + task.taskName();
    }

    /**
     * Compose le bloc d'échec à la Gradle (R4, écart §7.2) : CE QUI S'EST PASSÉ,
     * puis ESSAYEZ — l'équivalent du « What went wrong / Try » de la console
     * de référence, composé par le moteur comme le reste de la console. Le
     * verdict clôt le bloc.
     *
     * @param fin l'événement de fin (échec, jamais une réussite ni une annulation).
     * @param diagnosticsParSévérité nombre de diagnostics par sévérité du build.
     * @return les lignes du bloc, dans l'ordre d'affichage.
     */
    public java.util.List<String> blockFailure(BuildEvent.BuildFinished end,
                                             java.util.Map<String, Long> diagnosticsPerSeverity) {
        java.util.List<String> lines = new java.util.ArrayList<>();
        long errors = diagnosticsPerSeverity.getOrDefault("ERROR", 0L);
        long warnings = diagnosticsPerSeverity.getOrDefault("WARNING", 0L);
        if (end.failedTask() != null) {
            lines.add("ÉCHEC : le build a échoué à la tâche " + end.failedTask() + ".");
            StringBuilder past = new StringBuilder("* Ce qui s'est passé : tâche "
                    + end.failedTask());
            if (errors > 0 || warnings > 0) {
                past.append(" — ").append(errors).append(errors > 1 ? " erreurs" : " erreur")
                        .append(", ").append(warnings)
                        .append(warnings > 1 ? " avertissements" : " avertissement");
            }
            lines.add(past.toString());
        } else {
            lines.add("ÉCHEC : le build a échoué avant toute tâche.");
            lines.add("* Ce qui s'est passé : " + end.message());
        }
        lines.add("* Essayez : relancer en mode détaillé (INFO) ou complet (DEBUG) "
                + "pour la pile — la trace complète reste dans .forge/traces/");
        return lines;
    }

    /**
     * Compose le verdict final du build (R3, constat L-4) : la nature de la fin
     * vient des champs TYPÉS — jamais d'une recherche de « annulé » dans le
     * message — et le message ne répète plus le verdict qu'il accompagne.
     * Le bloc d'échec (R4) le précède ; ce verdict reste la DERNIÈRE ligne.
     *
     * @param fin l'événement de fin (toujours le dernier du build).
     * @return la ligne de verdict.
     */
    public String verdict(BuildEvent.BuildFinished end) {
        String duration = durationReadable(end.durationMs());
        if (end.success()) {
            return "BUILD RÉUSSI en " + duration + " — " + end.message();
        }
        if (end.cancelled()) {
            return "BUILD ANNULÉ en " + duration + " — " + end.message();
        }
        if (end.failedTask() != null) {
            return "BUILD ÉCHOUÉ à la tâche " + end.failedTask() + " en " + duration
                    + " — " + end.message();
        }
        return "BUILD ÉCHOUÉ en " + duration + " — " + end.message();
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
     * @param sévérité la sévérité du diagnostic.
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
     * @param téléchargement l'événement de fin de téléchargement.
     * @return la ligne de console.
     */
    public String lineDownload(BuildEvent.DownloadEvent download) {
        return "↓ " + download.resource() + " ("
                + sizeReadable(download.bytesDownloaded()) + ")";
    }

    /**
     * Badge d'issue d'une tâche (null pour les états sans badge : démarrage et
     * exécution réussie — comme les consoles classiques, l'absence de badge est
     * l'information).
     */
    private static String badgeState(BuildEvent.TaskState state) {
        return switch (state) {
            case STARTED, SUCCEEDED -> null;
            case FAILED -> " — ÉCHOUÉE";
            case SKIPPED -> " — SAUTÉE";
            case UP_TO_DATE -> " — À JOUR";
            case FROM_CACHE -> " — DU CACHE";
        };
    }

    /**
     * Durée lisible (R3) : millisecondes sous la seconde, secondes sous la
     * minute, sinon minutes et secondes — plus de plancher à 1 s (un build de
     * 300 ms affichait « 1 s »).
     *
     * @param duréeMs durée en millisecondes.
     * @return la forme lisible (ex. {@code 740 ms}, {@code 12 s},
     *         {@code 1 min 05 s}).
     */
    private static String durationReadable(long durationMs) {
        if (durationMs < 1000) {
            return durationMs + " ms";
        }
        long seconds = durationMs / 1000;
        if (seconds < 60) {
            return seconds + " s";
        }
        return seconds / 60 + " min " + String.format(Locale.ROOT, "%02d", seconds % 60)
                + " s";
    }

    /**
     * Taille lisible : octets, kio, Mio (une décimale à partir du Mio).
     *
     * @param octets la taille en octets.
     * @return la forme lisible (ex. {@code 512 o}, {@code 64 Kio}, {@code 4,2 Mio}).
     */
    private static String sizeReadable(long bytes) {
        if (bytes < 1024) {
            return bytes + " o";
        }
        if (bytes < 1024L * 1024) {
            return bytes / 1024 + " Kio";
        }
        return String.format(Locale.ROOT, "%.1f", bytes / (1024.0 * 1024.0))
                .replace('.', ',') + " Mio";
    }
}
