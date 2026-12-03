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
    public static final int RÉTENTION = 20;

    /** Caractères autorisés dans un identifiant de build (R5, L-6) : [A-Za-z0-9._-]. */
    private static final String IDENTIFIANT_VALIDE = "[A-Za-z0-9._-]+";

    /** État final d'une tâche dans la trace (pile d'exception si échec, R2). */
    public record Tâche(String nom, String état, long duréeMs, List<String> pile) {

        /** Forme sans pile (tâche réussie, ou trace d'avant R2). */
        public Tâche(String nom, String état, long duréeMs) {
            this(nom, état, duréeMs, List.of());
        }

        /** Fige la pile (jamais nulle). */
        public Tâche {
            pile = pile == null ? List.of() : List.copyOf(pile);
        }
    }

    private final String buildId;
    private final String projet;
    private final String versionMoteur;
    private final List<Tâche> tâches = new ArrayList<>();
    private final Map<String, Long> diagnosticsParSévérité = new LinkedHashMap<>();
    private final List<String> journal;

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
    public BuildTrace(String buildId, String projet, String versionMoteur,
                      List<Tâche> tâches, Map<String, Long> diagnosticsParSévérité,
                      List<String> journal) {
        if (buildId == null || !buildId.matches(IDENTIFIANT_VALIDE)) {
            // R5 (constat L-6) : l'identifiant venait de la coquille sans
            // autre validation que « non vide » — un « ../ » sortait du
            // répertoire des traces. La liste blanche ferme la porte.
            throw new IllegalArgumentException("identifiant de build invalide : "
                    + buildId + " (autorisé : [A-Za-z0-9._-])");
        }
        this.buildId = buildId;
        this.projet = projet;
        this.versionMoteur = versionMoteur;
        this.tâches.addAll(tâches);
        this.diagnosticsParSévérité.putAll(diagnosticsParSévérité);
        this.journal = List.copyOf(journal);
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
    public Path écrire(Path répertoireTraces, long duréeMs, boolean succès)
            throws IOException {
        Map<String, Object> racine = new LinkedHashMap<>();
        racine.put("version", VERSION_FORMAT);
        racine.put("buildId", buildId);
        racine.put("projet", projet);
        racine.put("moteur", versionMoteur);
        racine.put("succès", succès);
        racine.put("duréeMs", duréeMs);
        List<Object> tâchesJson = new ArrayList<>();
        for (Tâche tâche : tâches) {
            Map<String, Object> carte = new LinkedHashMap<>();
            carte.put("nom", tâche.nom());
            carte.put("état", tâche.état());
            carte.put("duréeMs", tâche.duréeMs());
            if (!tâche.pile().isEmpty()) {
                carte.put("pile", tâche.pile());
            }
            tâchesJson.add(carte);
        }
        racine.put("tâches", tâchesJson);
        racine.put("diagnostics", diagnosticsParSévérité);
        racine.put("journal", journal);

        Files.createDirectories(répertoireTraces);
        Path cible = répertoireTraces.resolve(buildId + ".json");
        Path temporaire = cible.resolveSibling(cible.getFileName() + ".part");
        Files.writeString(temporaire, Json.write(racine));
        try {
            Files.move(temporaire, cible, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException pasAtomique) {
            Files.move(temporaire, cible, StandardCopyOption.REPLACE_EXISTING);
        }
        purgerAnciennes(répertoireTraces);
        return cible;
    }

    /**
     * Rétention (R5, constat L-6) : ne garde que les {@link #RÉTENTION} traces
     * les plus récentes — les plus anciennes sortent, SILENCIEUSEMENT pour le
     * build (un échec de purge ne doit jamais faire échouer un build réussi).
     */
    private static void purgerAnciennes(Path répertoireTraces) {
        try (var fichiers = Files.list(répertoireTraces)) {
            List<Path> traces = fichiers
                    .filter(f -> f.getFileName().toString().endsWith(".json"))
                    .sorted(java.util.Comparator.comparingLong(
                            f -> f.toFile().lastModified()))
                    .toList();
            for (int i = 0; i + RÉTENTION < traces.size(); i++) {
                Files.deleteIfExists(traces.get(i));
            }
        } catch (IOException purgeImpossible) {
            // La purge est un entretien, jamais une obligation du build.
        }
    }
}
