package jo.forge.bench;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L'orchestrateur du banc (chantier 0) : pour chaque projet sélectionné,
 * préparer une copie de travail PISTÉE de l'exemple, lancer un moteur, puis
 * rejouer les scénarios dans l'ordre — S1 (caches vidés, moteur frais) ou un
 * échauffement non mesuré, puis S2..S7 sur le MÊME moteur chaud (c'est la
 * boucle de l'utilisateur : je modifie, l'application tourne).
 *
 * <p>Honnêteté des mesures :</p>
 * <ul>
 *   <li>S1 vide les caches (état du projet, seaux dex, cache Maven partagé) et
 *       lance un moteur fraîchement démarré ;</li>
 *   <li>S2 se mesure sur un état DÉJÀ CHAUD (l'échauffement ou S1 l'a bâti) ;</li>
 *   <li>chaque édition de scénario reste en place pour la suite — comme un
 *       développeur qui n'annule pas ses changements ;</li>
 *   <li>un scénario qui échoue ARRÊTE le projet : les suivants mesureraient un
 *       état cassé — ils sont consignés « abandonnés », sans fausse mesure.</li>
 * </ul>
 */
final class Bench {

    private final BenchOptions options;

    Bench(BenchOptions options) {
        this.options = options;
    }

    /**
     * Exécute le banc complet.
     *
     * @return le rapport des mesures.
     * @throws IOException si la préparation d'un projet échoue.
     */
    MesureScenario.Report run() throws IOException {
        List<MesureScenario> measurements = new ArrayList<>();
        for (BenchProject project : options.projects()) {
            measurements.addAll(runProject(project));
        }
        return new MesureScenario.Report(options.device(), LocalDate.now().toString(),
                jo.forge.engine.EngineVersion.CURRENT, measurements);
    }

    private List<MesureScenario> runProject(BenchProject project) throws IOException {
        System.out.println("=== " + project.name() + " ===");
        List<MesureScenario> measurements = new ArrayList<>();
        List<CodeScenario> scenarios = project.effectiveScenarios(options.scenarios());
        if (scenarios.isEmpty()) {
            System.out.println("  aucun scénario applicable — projet ignoré");
            return measurements;
        }
        Path copy = options.work().resolve(project.name());
        boolean cold = scenarios.contains(CodeScenario.S1);
        prepareCopy(project, copy, cold);
        List<CodeScenario> remaining = new ArrayList<>(scenarios);
        remaining.remove(CodeScenario.S1);
        try (BenchEngine engine = BenchEngine.launch(options.forgeHome(), options.engineHeapMb())) {
            if (cold) {
                MesureScenario s1 = measure(engine, copy, project, CodeScenario.S1);
                measurements.add(s1);
                if (!s1.success()) {
                    return withAbandoned(measurements, project, remaining,
                            "abandon après l'échec de S1");
                }
            } else {
                // Échauffement NON MESURÉ : S2 (« sans modification ») n'a de
                // sens que sur un état déjà bâti.
                System.out.println("  échauffement (non mesuré)…");
                Memory quiet = Memory.start(engine.pid());
                BenchEngine.BuildResult warmup = engine.build(
                        buildIdOf(project, "echauffement"), copy, quiet,
                        options.maxDurationS());
                quiet.stop();
                if (!warmup.success()) {
                    return withAbandoned(measurements, project, remaining,
                            "échauffement échoué : " + warmup.failureDetail());
                }
            }
            for (int i = 0; i < remaining.size(); i++) {
                CodeScenario scenario = remaining.get(i);
                for (EditionScenario edition : project.editions(scenario)) {
                    edition.apply(copy);
                }
                MesureScenario measurement = measure(engine, copy, project, scenario);
                measurements.add(measurement);
                if (!measurement.success()) {
                    return withAbandoned(measurements, project,
                            remaining.subList(i + 1, remaining.size()),
                            "abandon après l'échec de " + scenario.name());
                }
            }
        } catch (IOException launch) {
            return withAbandoned(measurements, project, remaining,
                    "lancement du moteur impossible : " + launch.getMessage());
        }
        return measurements;
    }

    /** Mesure UN scénario : build, mémoire, trace — jamais d'exception métier. */
    private MesureScenario measure(BenchEngine engine, Path copy, BenchProject project,
                                   CodeScenario scenario) {
        String buildId = buildIdOf(project, scenario.name());
        System.out.println("  " + scenario.name() + " — " + scenario.meaning() + "…");
        Memory memory = Memory.start(engine.pid());
        BenchEngine.BuildResult result;
        Memory.Pic peak;
        try {
            result = engine.build(buildId, copy, memory, options.maxDurationS());
        } finally {
            // Toujours clore la surveillance : le pic mesure CE build, pas la suite.
            peak = memory.stop();
        }
        System.out.println("    " + (result.success() ? "réussi" : "ÉCHEC")
                + " en " + result.durationMs() + " ms"
                + (result.downloadedBytes() > 0
                        ? " (" + result.downloadedBytes() + " octets téléchargés)"
                        : ""));
        Map<String, MesureScenario.MeasuredTask> tasks = new LinkedHashMap<>();
        for (Map.Entry<String, BenchEngine.TaskView> task : result.tasks().entrySet()) {
            tasks.put(task.getKey(), new MesureScenario.MeasuredTask(
                    task.getValue().state(), task.getValue().durationMs(),
                    task.getValue().counters()));
        }
        String detail = result.failureDetail();
        if (!result.success()) {
            // Le diagnostic de mort : code de sortie du moteur (0 propre, négatif
            // signal — le tueur mémoire du noyau donne -9 — positif échec
            // interne) et les dernières lignes de son stderr.
            Integer exitCode = engine.engineExitCode();
            List<String> log = engine.engineLog();
            StringBuilder with = new StringBuilder(detail)
                    .append(" ; sortie moteur : ")
                    .append(exitCode == null ? "vivant" : exitCode);
            if (!log.isEmpty()) {
                with.append(" ; stderr moteur : ");
                int since = Math.max(0, log.size() - 12);
                for (int i = since; i < log.size(); i++) {
                    with.append(log.get(i).strip()).append(" | ");
                }
            }
            detail = with.toString();
            System.err.println("  ÉCHEC — " + detail);
        }
        return new MesureScenario(project.name(), scenario, result.success(),
                result.durationMs(), tasks, result.downloadedBytes(),
                peak.enginePeakMb(), peak.childPeaksSumMb(), detail);
    }

    /** Les scénarios restants, consignés abandonnés — jamais de fausse mesure. */
    private static List<MesureScenario> withAbandoned(List<MesureScenario> measurements,
                                                        BenchProject project,
                                                        List<CodeScenario> remaining,
                                                        String reason) {
        System.out.println("  " + reason);
        List<MesureScenario> completed = new ArrayList<>(measurements);
        for (CodeScenario scenario : remaining) {
            completed.add(new MesureScenario(project.name(), scenario, false, 0,
                    Map.of(), 0, -1, -1, reason));
        }
        return completed;
    }

    /** L'identifiant de build du banc (unique par projet et scénario). */
    private static String buildIdOf(BenchProject project, String scenario) {
        return "banc-" + project.name().replaceAll("[^A-Za-z0-9._-]", "-")
                + "-" + scenario;
    }

    /**
     * Prépare la copie de travail d'un projet : copie intégrale depuis
     * {@code examples/} (l'exemple reste INTACT — le banc ne construit jamais
     * dans les sources), puis vidage des caches pour S1.
     */
    private void prepareCopy(BenchProject project, Path copy, boolean cold)
            throws IOException {
        Path example = options.examples().resolve(project.name());
        if (!Files.isDirectory(example)) {
            throw new IOException("exemple introuvable : " + example);
        }
        delete(copy);
        Files.createDirectories(copy.getParent());
        copy(example, copy);
        if (cold) {
            // Caches vidés (S1) : le cache Maven PARTAGÉ du répertoire moteur
            // disparaît aussi — le premier build télécharge vraiment tout.
            Path sharedCache = options.forgeHome().resolve("cache");
            if (Files.isDirectory(sharedCache)) {
                delete(sharedCache);
            }
            System.out.println("  caches vidés (S1 : build à froid)");
        }
    }

    /** Copie récursive d'un répertoire (les exemples sont petits). */
    private static void copy(Path source, Path target) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                    throws IOException {
                Files.createDirectories(target.resolve(source.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws IOException {
                Files.copy(file, target.resolve(source.relativize(file).toString()),
                        StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** Suppression récursive, tolérante à l'absence. */
    static void delete(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException error)
                    throws IOException {
                Files.deleteIfExists(dir);
                if (error != null) {
                    throw error;
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
