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
 */
public final class BuildTrace {

    /** Version du format de trace. */
    private static final long VERSION_FORMAT = 1;

    /**
     * Rétention des traces (R5, constat L-6) : les plus anciennes sortent,
     * les 20 plus récentes restent — un répertoire traces/ ne croît plus
     * sans borne (un build par fichier, jamais purgé avant).
     */
    public static final int RETENTION = 20;

    /** Caractères autorisés dans un identifiant de build (R5, L-6) : [A-Za-z0-9._-]. */
    private static final String IDENTIFIER_VALID = "[A-Za-z0-9._-]+";

    /** État final d'une tâche dans la trace (pile d'exception si échec, R2). */
    public record Task(String name, String state, long durationMs, List<String> stack) {

        /** Forme sans pile (tâche réussie, ou trace d'avant R2). */
        public Task(String name, String state, long durationMs) {
            this(name, state, durationMs, List.of());
        }

        /** Fige la pile (jamais nulle). */
        public Task {
            stack = stack == null ? List.of() : List.copyOf(stack);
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
     * @param projet         racine du projet construit.
     * @param versionMoteur  version du moteur.
     * @param tâches         états finaux des tâches.
     * @param diagnosticsParSévérité nombre de diagnostics par sévérité.
     * @param journal        journal borné du build (déjà rédigé des secrets).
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
     * @param répertoireTraces répertoire {@code .forge/traces} du projet.
     * @param duréeMs          durée totale du build.
     * @param succès           résultat global.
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
            Map<String, Object> carte = new LinkedHashMap<>();
            carte.put("nom", task.name());
            carte.put("état", task.state());
            carte.put("duréeMs", task.durationMs());
            if (!task.stack().isEmpty()) {
                carte.put("pile", task.stack());
            }
            tasksJson.add(carte);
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
     * Rétention (R5, constat L-6) : ne garde que les {@link #RÉTENTION} traces
     * les plus récentes — les plus anciennes sortent, SILENCIEUSEMENT pour le
     * build (un échec de purge ne doit jamais faire échouer un build réussi).
     */
    private static void purgeAnciennes(Path directoryTraces) {
        try (var files = Files.list(directoryTraces)) {
            List<Path> traces = files
                    .filter(f -> f.getFileName().toString().endsWith(".json"))
                    .sorted(java.util.Comparator.comparingLong(
                            f -> f.toFile().lastModified()))
                    .toList();
            for (int i = 0; i + RETENTION < traces.size(); i++) {
                Files.deleteIfExists(traces.get(i));
            }
        } catch (IOException purgeImpossible) {
            // La purge est un entretien, jamais une obligation du build.
        }
    }
}
