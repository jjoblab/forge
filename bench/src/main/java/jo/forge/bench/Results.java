package jo.forge.bench;

import jo.forge.json.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Écriture et relecture des rapports du banc — JSON (comparable) et Markdown
 * (lisible). Les deux vivent dans {@code bench/results/}.
 */
public final class Results {

    private Results() {
    }

    /**
     * Écrit le rapport JSON d'une exécution.
     *
     * @param rapport   le rapport.
     * @param targetJson le fichier JSON de sortie.
     * @throws IOException si l'écriture échoue.
     */
    public static void writeJson(MesureScenario.Report report, Path targetJson)
            throws IOException {
        Files.createDirectories(targetJson.toAbsolutePath().getParent());
        Files.writeString(targetJson, Json.write(jsonOf(report)), StandardCharsets.UTF_8);
    }

    /**
     * Relit un rapport JSON (la référence CI notamment) — la symétrie exacte de
     * {@link #writeJson} : ce qui s'écrit se relit.
     *
     * @param source le fichier JSON.
     * @return le rapport relu.
     * @throws IOException si la lecture échoue.
     */
    public static MesureScenario.Report readJson(Path source) throws IOException {
        Object root = Json.parse(Files.readString(source, StandardCharsets.UTF_8));
        if (!(root instanceof Map<?, ?> map)) {
            throw new IOException("rapport illisible : la racine n'est pas un objet");
        }
        List<MesureScenario> measurements = new ArrayList<>();
        if (map.get("mesures") instanceof List<?> list) {
            for (Object entry : list) {
                if (!(entry instanceof Map<?, ?> measurement)) {
                    continue;
                }
                CodeScenario scenario = CodeScenario.of(
                        String.valueOf(measurement.get("scenario")));
                if (scenario == null) {
                    continue;
                }
                Map<String, MesureScenario.MeasuredTask> tasks = new LinkedHashMap<>();
                if (measurement.get("taches") instanceof Map<?, ?> taskMap) {
                    for (Map.Entry<?, ?> task : taskMap.entrySet()) {
                        if (task.getValue() instanceof Map<?, ?> view) {
                            Map<String, Long> counters = new LinkedHashMap<>();
                            if (view.get("compteurs") instanceof Map<?, ?> countersMap) {
                                for (Map.Entry<?, ?> counter : countersMap.entrySet()) {
                                    if (counter.getValue() instanceof Number count) {
                                        counters.put(String.valueOf(counter.getKey()),
                                                count.longValue());
                                    }
                                }
                            }
                            tasks.put(String.valueOf(task.getKey()),
                                    new MesureScenario.MeasuredTask(
                                            text(view, "etat"),
                                            view.get("dureeMs") instanceof Number count
                                                    ? count.longValue() : 0L,
                                            counters));
                        }
                    }
                }
                measurements.add(new MesureScenario(
                        text(measurement, "projet"),
                        scenario,
                        Boolean.TRUE.equals(measurement.get("succes")),
                        measurement.get("dureeMs") instanceof Number count
                                ? count.longValue() : 0L,
                        tasks,
                        measurement.get("octetsTelecharges") instanceof Number count
                                ? count.longValue() : 0L,
                        measurement.get("picMoteurMo") instanceof Number count
                                ? count.longValue() : -1L,
                        measurement.get("sommePicsEnfantsMo") instanceof Number count
                                ? count.longValue() : -1L,
                        text(measurement, "detailEchec")));
            }
        }
        return new MesureScenario.Report(
                text(map, "appareil"),
                text(map, "date"),
                text(map, "moteur"),
                measurements);
    }

    /** La valeur TEXTE d'une carte JSON (vide si absente ou nulle). */
    private static String text(Map<?, ?> map, String key) {
        Object value = map.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    /** La structure JSON d'un rapport (documentée : la référence CI la rela). */
    static Map<String, Object> jsonOf(MesureScenario.Report report) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("appareil", report.device());
        root.put("date", report.dateIso());
        root.put("moteur", report.engineVersion());
        List<Object> measurements = new ArrayList<>();
        for (MesureScenario measurement : report.measurements()) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("projet", measurement.project());
            map.put("scenario", measurement.scenario().name());
            map.put("succes", measurement.success());
            map.put("dureeMs", measurement.durationMs());
            map.put("octetsTelecharges", measurement.downloadedBytes());
            map.put("picMoteurMo", measurement.enginePeakMb());
            map.put("sommePicsEnfantsMo", measurement.childPeaksSumMb());
            Map<String, Object> tasks = new LinkedHashMap<>();
            for (Map.Entry<String, MesureScenario.MeasuredTask> task
                    : measurement.tasks().entrySet()) {
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("etat", task.getValue().state());
                view.put("dureeMs", task.getValue().durationMs());
                if (!task.getValue().counters().isEmpty()) {
                    view.put("compteurs", new LinkedHashMap<>(task.getValue().counters()));
                }
                tasks.put(task.getKey(), view);
            }
            map.put("taches", tasks);
            map.put("detailEchec", measurement.failureDetail());
            measurements.add(map);
        }
        root.put("mesures", measurements);
        return root;
    }

    /**
     * Rend le rapport Markdown : un en-tête (appareil, date, moteur,
     * sémantique des mesures), puis un tableau par projet — durées, compteurs
     * clés, octets, pics mémoire.
     *
     * @param rapport le rapport.
     * @return le texte Markdown.
     */
    public static String markdown(MesureScenario.Report report) {
        StringBuilder text = new StringBuilder();
        text.append("# Banc de performances — ").append(report.device()).append("\n\n");
        text.append("- **Date** : ").append(report.dateIso()).append('\n');
        text.append("- **Moteur** : ").append(report.engineVersion()).append('\n');
        text.append("- **Sémantique mémoire** : `picMoteurMo` = maximum échantillonné")
                .append(" du RSS du moteur PENDANT le scénario ; `sommePicsEnfantsMo` =")
                .append(" somme des pics propres des enfants vus (aapt2, compilation)")
                .append(" — borne haute, deux enfants successifs s'additionnent.")
                .append(" Valeurs `-1` : `/proc` illisible.\n");
        text.append("- **Compteurs** : `recompiledFiles` (compileJava/compileKotlin),")
                .append(" `classesRedexees`, `moduleClassesCached`,")
                .append(" `seauxReconstruits`/`seauxRepris` (dex),")
                .append(" `apkEntriesCopied`/`apkEntriesWritten` (empaquetage D-35),")
                .append(" `signDurationMs` (signature).\n\n");
        String currentProject = null;
        for (MesureScenario measurement : report.measurements()) {
            if (!measurement.project().equals(currentProject)) {
                currentProject = measurement.project();
                text.append("## ").append(currentProject).append("\n\n");
                text.append("| Scénario | Durée | Fichiers recompilés | Classes redexées |")
                        .append(" Octets téléchargés | Pic moteur | Pics enfants | Issue |\n");
                text.append("|---|---|---|---|---|---|---|---|\n");
            }
            text.append("| ").append(measurement.scenario().name()).append(" (")
                    .append(measurement.scenario().meaning()).append(") | ")
                    .append(measurement.durationMs()).append(" ms | ")
                    .append(sumCounter(measurement, "recompiledFiles")).append(" | ")
                    .append(sumCounter(measurement, "classesRedexees")).append(" | ")
                    .append(measurement.downloadedBytes()).append(" octets | ")
                    .append(measurement.enginePeakMb()).append(" Mo | ")
                    .append(measurement.childPeaksSumMb()).append(" Mo | ")
                    .append(measurement.success() ? "réussi" : "ÉCHEC").append(" |\n");
        }
        if (!report.measurements().isEmpty()) {
            text.append("\n## Détail par tâche (durées et compteurs)\n\n");
            for (MesureScenario measurement : report.measurements()) {
                if (!measurement.success() && measurement.failureDetail() != null
                        && !measurement.failureDetail().isBlank()) {
                    text.append("- **").append(measurement.project()).append(' ')
                            .append(measurement.scenario().name()).append(" — ÉCHEC** : ")
                            .append(measurement.failureDetail()).append('\n');
                }
                for (Map.Entry<String, MesureScenario.MeasuredTask> task
                        : measurement.tasks().entrySet()) {
                    MesureScenario.MeasuredTask view = task.getValue();
                    if (view.durationMs() <= 0 && view.counters().isEmpty()) {
                        continue; // Les À JOUR sans compteurs ne disent rien.
                    }
                    text.append("- ").append(measurement.project()).append(' ')
                            .append(measurement.scenario().name()).append(" · ")
                            .append(task.getKey()).append(" : ").append(view.state())
                            .append(", ").append(view.durationMs()).append(" ms");
                    if (!view.counters().isEmpty()) {
                        text.append(" (");
                        boolean first = true;
                        for (Map.Entry<String, Long> counter : view.counters().entrySet()) {
                            if (!first) {
                                text.append(", ");
                            }
                            first = false;
                            text.append(counter.getKey()).append('=')
                                    .append(counter.getValue());
                        }
                        text.append(')');
                    }
                    text.append('\n');
                }
            }
        } else {
            text.append("_(aucune mesure)_\n");
        }
        return text.toString();
    }

    /** La somme d'un compteur sur toutes les tâches de la mesure. */
    static long sumCounter(MesureScenario measurement, String counter) {
        long sum = 0;
        for (MesureScenario.MeasuredTask task : measurement.tasks().values()) {
            Long value = task.counters().get(counter);
            if (value != null) {
                sum += value;
            }
        }
        return sum;
    }
}
