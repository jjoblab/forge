package jo.forge.engine.server;

import jo.forge.json.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Trace de build exportable (amélioration A-13) : un fichier JSON par build, sous
 * {@code .forge/traces/<identifiant>.json} — tâches avec états, durées et piles
 * d'exception des tâches échouées (R2), diagnostics par sévérité, versions du
 * moteur, journal borné (tête et queue).
 *
 * <p>Écriture atomique (temporaire + renommage) : une trace ne peut jamais être à
 * moitié écrite, même sur un arrêt brutal.</p>
 *
 * <p>Version 2 du format (chantier 0) : chaque tâche porte ses COMPTEURS de
 * mesure ({@code compteurs} — fichiers recompilés, classes redexées…), posés
 * par la tâche via {@code TaskContext.counter} et collectés par l'exécuteur.
 * Le champ est absent des tâches sans compteur : les lecteurs de la version 1
 * l'ignorent simplement (ajout rétrocompatible).</p>
 */
public final class BuildTrace {

    /** Version du format de trace. */
    private static final long VERSION_FORMAT = 2;

    /**
     * Rétention des traces (R5, constat L-6) : les plus anciennes sortent,
     * les 20 plus récentes restent — un répertoire traces/ ne croît plus
     * sans borne (un build par fichier, jamais purgé avant).
     */
    public static final int RETENTION = 20;

    /** Caractères autorisés dans un identifiant de build (R5, L-6) : [A-Za-z0-9._-]. */
    private static final String IDENTIFIER_VALID = "[A-Za-z0-9._-]+";

    /**
     * État final d'une tâche dans la trace (pile d'exception si échec, R2 ;
     * compteurs de mesure depuis la version 2 du format, chantier 0).
     *
     * @param name      nom de la tâche.
     * @param state     état terminal.
     * @param durationMs durée d'exécution.
     * @param stack     pile d'exception (vide si réussie).
     * @param compteurs mesures posées par la tâche (vide si aucune).
     */
    public record Task(String name, String state, long durationMs, List<String> stack,
                       Map<String, Long> counters) {

        /** Forme sans pile ni compteurs (tâche réussie, ou trace d'avant R2). */
        public Task(String name, String state, long durationMs) {
            this(name, state, durationMs, List.of(), Map.of());
        }

        /** Forme sans compteurs (pile seule). */
        public Task(String name, String state, long durationMs, List<String> stack) {
            this(name, state, durationMs, stack, Map.of());
        }

        /** Fige la pile et les compteurs (jamais nuls). */
        public Task {
            stack = stack == null ? List.of() : List.copyOf(stack);
            counters = counters == null ? Map.of() : Map.copyOf(counters);
        }
    }

    private final String buildId;
    private final String project;
    private final String versionEngine;
    private final List<Task> tasks = new ArrayList<>();
    private final Map<String, Long> diagnosticsPerSeverity = new LinkedHashMap<>();
    private final List<String> log;

    /**
     * Crée la trace d'un build terminé.
     *
     * @param buildId        identifiant du build.
     * @param project        racine du projet construit.
     * @param versionEngine  version du moteur.
     * @param tasks          états finaux des tâches.
     * @param diagnosticsPerSeverity nombre de diagnostics par sévérité.
     * @param log            journal borné du build (déjà rédigé des secrets).
     */
    public BuildTrace(String buildId, String project, String versionEngine,
                      List<Task> tasks, Map<String, Long> diagnosticsPerSeverity,
                      List<String> log) {
        if (buildId == null || !buildId.matches(IDENTIFIER_VALID)) {
            // R5 (constat L-6) : l'identifiant venait de la coquille sans
            // autre validation que « non vide » — un « ../ » sortait du
            // répertoire des traces. La liste blanche ferme la porte.
            throw new IllegalArgumentException("identifiant de build invalide : "
                    + buildId + " (autorisé : [A-Za-z0-9._-])");
        }
        this.buildId = buildId;
        this.project = project;
        this.versionEngine = versionEngine;
        this.tasks.addAll(tasks);
        this.diagnosticsPerSeverity.putAll(diagnosticsPerSeverity);
        this.log = List.copyOf(log);
    }

    /**
     * Écrit la trace de façon atomique.
     *
     * @param directoryTraces répertoire {@code .forge/traces} du projet.
     * @param durationMs      durée totale du build.
     * @param success         résultat global.
     * @return le chemin du fichier écrit.
     * @throws IOException si l'écriture échoue.
     */
    public Path write(Path directoryTraces, long durationMs, boolean success)
            throws IOException {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", VERSION_FORMAT);
        root.put("buildId", buildId);
        root.put("projet", project);
        root.put("moteur", versionEngine);
        root.put("succès", success);
        root.put("duréeMs", durationMs);
        List<Object> tasksJson = new ArrayList<>();
        for (Task task : tasks) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("nom", task.name());
            map.put("état", task.state());
            map.put("duréeMs", task.durationMs());
            if (!task.stack().isEmpty()) {
                map.put("pile", task.stack());
            }
            if (!task.counters().isEmpty()) {
                // Version 2 (chantier 0) : les mesures de la tâche — le banc de
                // performances les lit ici, l'utilisateur les lit en post-mortem.
                map.put("compteurs", new LinkedHashMap<>(task.counters()));
            }
            tasksJson.add(map);
        }
        root.put("tâches", tasksJson);
        root.put("diagnostics", diagnosticsPerSeverity);
        root.put("journal", log);

        Files.createDirectories(directoryTraces);
        Path target = directoryTraces.resolve(buildId + ".json");
        Path temporary = target.resolveSibling(target.getFileName() + ".part");
        Files.writeString(temporary, Json.write(root));
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException stepAtomic) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
        purgeAnciennes(directoryTraces);
        return target;
    }

    /**
     * Rétention (R5, constat L-6) : ne garde que les {@link #RETENTION} traces
     * les plus récentes — les plus anciennes sortent, SILENCIEUSEMENT pour le
     * build (un échec de purge ne doit jamais faire échouer un build réussi).
     *
     * <p>Le tri est par date de modification, puis par NOM en départage : sur
     * un système de fichiers à granularité coarse (la seconde), des traces
     * écrites dans la même fenêtre portent la MÊME date — sans départage, la
     * purge y choisirait arbitrairement (et pourrait y retenir la plus
     * récente). Le nom rend le choix déterministe.</p>
     */
    private static void purgeAnciennes(Path directoryTraces) {
        try (var files = Files.list(directoryTraces)) {
            List<Path> traces = files
                    .filter(f -> f.getFileName().toString().endsWith(".json"))
                    .sorted(java.util.Comparator
                            .comparingLong((Path f) -> f.toFile().lastModified())
                            .thenComparing(f -> f.getFileName().toString()))
                    .toList();
            for (int i = 0; i + RETENTION < traces.size(); i++) {
                Files.deleteIfExists(traces.get(i));
            }
        } catch (IOException purgeImpossible) {
            // La purge est un entretien, jamais une obligation du build.
        }
    }
}
