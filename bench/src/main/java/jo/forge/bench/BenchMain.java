package jo.forge.bench;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Le lanceur du banc de performances (chantier 0 de la feuille de route).
 *
 * <p><b>Une seule commande</b>, en développement comme en CI :</p>
 * <pre>
 * ./gradlew :bench:run --args="--projects multi-modules-java --scenarios S2,S3"
 * </pre>
 *
 * <p>Mode CI (comparaison à la référence, alerte &gt; 20 %) :</p>
 * <pre>
 * ./gradlew :bench:run --args="--ci"
 * </pre>
 *
 * <p>Les rapports partent dans {@code bench/results/<date>-<appareil>.md}
 * (lisible) et {@code .json} (comparable). Sur appareil, le même banc se lance
 * dexé sous {@code app_process} : pur Java, lecture {@code /proc}, aucun JDK
 * requis au-delà des composants déjà installés (voir bench/README.md).</p>
 */
public final class BenchMain {

    /** Le tas par défaut de la VM moteur (celui de la coquille, D-02). */
    private static final int DEFAULT_ENGINE_HEAP_MB = 1024;

    /** Le délai maximal par défaut d'un build (S1 télécharge tout : large). */
    private static final long DEFAULT_MAX_DURATION_S = 1800;

    private BenchMain() {
    }

    /**
     * Point d'entrée.
     *
     * @param args les arguments (voir l'aide ci-dessous).
     */
    public static void main(String[] args) {
        int code = run(args);
        System.exit(code);
    }

    /**
     * Exécute le banc ; retourne le code de sortie : 0 = tout va bien,
     * 1 = régression au-delà de la tolérance (mode CI), 2 = échec d'un
     * scénario (le banc lui-même a échoué), 3 = mauvaise invocation.
     *
     * @param args les arguments de la ligne de commande.
     * @return le code de sortie.
     */
    static int run(String[] args) {
        BenchOptions options;
        try {
            options = analyze(args);
        } catch (IllegalArgumentException usage) {
            System.err.println(usage.getMessage());
            System.err.println();
            System.err.println(help());
            return 3;
        }
        try {
            Files.createDirectories(options.work());
            Files.createDirectories(options.forgeHome());
            Files.createDirectories(options.output());
        } catch (IOException preparation) {
            System.err.println("préparation impossible : " + preparation.getMessage());
            return 2;
        }
        MesureScenario.Report report;
        try {
            report = new Bench(options).run();
        } catch (IOException failure) {
            System.err.println("échec du banc : " + failure.getMessage());
            return 2;
        }
        int code = writeReports(options, report);
        if (options.ciMode()) {
            code = Math.max(code, compareReference(options, report));
        }
        if (options.updateReference()) {
            code = Math.max(code, updateReference(options, report));
        }
        return code;
    }

    /**
     * Écrit le rapport courant COMME référence CI — réservé au job
     * bench-baseline : une référence se mesure sur le matériel de la CI,
     * jamais sur la machine d'un développeur.
     */
    private static int updateReference(BenchOptions options,
                                           MesureScenario.Report report) {
        try {
            Results.writeJson(report, options.reference());
            System.out.println("référence actualisée : " + options.reference());
            return 0;
        } catch (IOException writing) {
            System.err.println("actualisation de la référence impossible : "
                    + writing.getMessage());
            return 2;
        }
    }

    /** Écrit les deux rapports (Markdown + JSON) ; 2 si un scénario a échoué. */
    private static int writeReports(BenchOptions options, MesureScenario.Report report) {
        try {
            Path markdown = freePath(options.output(),
                    LocalDate.now() + "-" + options.device(), ".md");
            Path json = markdown.resolveSibling(
                    markdown.getFileName().toString().replaceAll("\\.md$", ".json"));
            Results.writeJson(report, json);
            java.nio.file.Files.writeString(markdown, Results.markdown(report),
                    java.nio.charset.StandardCharsets.UTF_8);
            System.out.println("rapports : " + markdown + " et " + json);
        } catch (IOException writing) {
            System.err.println("écriture des rapports impossible : "
                    + writing.getMessage());
            return 2;
        }
        boolean failure = report.measurements().stream().anyMatch(m -> !m.success());
        if (failure) {
            System.err.println("au moins un scénario a ÉCHOUÉ — voir le rapport");
            return 2;
        }
        return 0;
    }

    /**
     * Le premier chemin libre : {@code base+extension}, sinon
     * {@code base-2+extension}, {@code base-3}… — deux exécutions du banc le
     * même jour sur le même appareil ne s'écrasent pas (la comparaison veut
     * des exécutions ARCHIVÉES, pas écrasées).
     */
    private static Path freePath(Path directory, String base, String extension) {
        Path candidate = directory.resolve(base + extension);
        int suffix = 2;
        while (Files.exists(candidate)) {
            candidate = directory.resolve(base + "-" + suffix++ + extension);
        }
        return candidate;
    }

    /** Compare à la référence en mode CI ; 1 si régression au-delà de la tolérance. */
    private static int compareReference(BenchOptions options, MesureScenario.Report report) {
        if (options.reference() == null || !Files.isRegularFile(options.reference())) {
            System.out.println("mode CI : référence absente ("
                    + options.reference() + ") — aucune comparaison, générez-la"
                    + " avec le job bench-baseline de la CI");
            return 0;
        }
        try {
            MesureScenario.Report reference = Results.readJson(options.reference());
            Comparison.Verdict verdict = Comparison.compare(reference,
                    report.measurements());
            System.out.println();
            System.out.println("## Comparaison à la référence ("
                    + Comparison.TOLERANCE_POURCENT + " % de tolérance) — "
                    + verdict.compared() + " comparée(s), " + verdict.ignored()
                    + " ignorée(s)");
            for (String line : verdict.lines()) {
                System.out.println(line);
            }
            if (verdict.failed()) {
                System.err.println();
                System.err.println("RÉGRESSION au-delà de "
                        + Comparison.TOLERANCE_POURCENT + " % :");
                for (String regression : verdict.regressions()) {
                    System.err.println("  - " + regression);
                }
                System.err.println("Si le changement est assumé, régénérez la"
                        + " référence (job bench-baseline) dans la même PR.");
                return 1;
            }
            System.out.println("aucune régression au-delà de "
                    + Comparison.TOLERANCE_POURCENT + " %");
            return 0;
        } catch (IOException reading) {
            System.err.println("référence illisible (" + options.reference()
                    + ") : " + reading.getMessage());
            return 0; // Une référence cassée n'est pas une régression : on le dit.
        }
    }

    /** Analyse la ligne de commande (les inconnues et valeurs fausses refusent). */
    static BenchOptions analyze(String[] args) {
        List<String> requestedProjects = new ArrayList<>();
        List<CodeScenario> requestedScenarios = null;
        Path work = null;
        Path forgeHome = null;
        Path output = null;
        Path examples = null;
        String device = null;
        int engineHeap = DEFAULT_ENGINE_HEAP_MB;
        long maxDuration = DEFAULT_MAX_DURATION_S;
        boolean ci = false;
        boolean updateReference = false;
        for (int i = 0; i < args.length; i++) {
            String argument = args[i];
            switch (argument) {
                case "--projects" -> {
                    requestedProjects.addAll(Arrays.asList(
                            value(++i, args, argument).split(",")));
                }
                case "--scenarios" -> {
                    requestedScenarios = new ArrayList<>();
                    for (String code : value(++i, args, argument).split(",")) {
                        CodeScenario scenario = CodeScenario.of(code);
                        if (scenario == null) {
                            throw new IllegalArgumentException("scénario inconnu : " + code);
                        }
                        requestedScenarios.add(scenario);
                    }
                }
                case "--work" -> work = path(++i, args, argument);
                case "--forge-home" -> forgeHome = path(++i, args, argument);
                case "--output" -> output = path(++i, args, argument);
                case "--examples" -> examples = path(++i, args, argument);
                case "--device" -> device = value(++i, args, argument);
                case "--engine-heap" -> engineHeap = integer(++i, args, argument);
                case "--max-duration-s" -> maxDuration = Long.parseLong(
                        value(++i, args, argument));
                case "--ci" -> ci = true;
                case "--update-reference" -> updateReference = true;
                case "--help", "-h" -> throw new IllegalArgumentException(help());
                default -> throw new IllegalArgumentException("argument inconnu : " + argument);
            }
        }
        Path root = repoRoot();
        if (examples == null) {
            examples = root.resolve("examples");
        }
        if (!Files.isDirectory(examples)) {
            throw new IllegalArgumentException("répertoire examples introuvable : "
                    + examples + " (passez --examples)");
        }
        if (ci) {
            if (requestedProjects.isEmpty()) {
                requestedProjects.addAll(List.of("multi-modules-java", "kotlin-hilt"));
            }
            if (requestedScenarios == null) {
                requestedScenarios = List.of(CodeScenario.S2, CodeScenario.S3,
                        CodeScenario.S4, CodeScenario.S5);
            }
            if (device == null) {
                device = "ci-jvm";
            }
        }
        List<BenchProject> projects = new ArrayList<>();
        if (requestedProjects.isEmpty()) {
            projects.addAll(BenchProject.catalog());
        } else {
            for (String name : requestedProjects) {
                BenchProject project = BenchProject.byName(name);
                if (project == null) {
                    throw new IllegalArgumentException("projet inconnu du banc : " + name
                            + " (connus : " + knownNames() + ")");
                }
                projects.add(project);
            }
        }
        if (work == null) {
            work = root.resolve("bench/build/bench");
        }
        if (forgeHome == null) {
            forgeHome = work.resolve("forge-home");
        }
        if (output == null) {
            output = root.resolve("bench/results");
        }
        if (device == null) {
            device = defaultDevice();
        }
        return new BenchOptions(examples, projects, requestedScenarios, work,
                forgeHome, output, device, engineHeap, maxDuration, ci,
                root.resolve("bench/results").resolve("reference-ci.json"),
                updateReference);
    }

    /**
     * La racine du dépôt : remonte depuis le répertoire courant jusqu'au
     * répertoire qui porte {@code examples/} et {@code settings.gradle} — le
     * banc lancé par Gradle vit dans {@code bench/build/bench}, il ne le devine pas.
     */
    static Path repoRoot() {
        Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (current != null) {
            if (Files.isDirectory(current.resolve("examples"))
                    && Files.isRegularFile(current.resolve("settings.gradle"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalArgumentException("racine du dépôt introuvable depuis "
                + System.getProperty("user.dir")
                + " — lancez le banc depuis le dépôt ou passez --examples/--output");
    }

    /** Le nom d'appareil par défaut : l'hôte, préfixé jvm (le banc JVM). */
    private static String defaultDevice() {
        try {
            return "jvm-" + InetAddress.getLocalHost().getHostName();
        } catch (Exception silent) {
            return "jvm-inconnu";
        }
    }

    private static String value(int index, String[] args, String name) {
        if (index >= args.length) {
            throw new IllegalArgumentException("valeur manquante pour " + name);
        }
        return args[index];
    }

    private static int integer(int index, String[] args, String name) {
        try {
            return Integer.parseInt(value(index, args, name));
        } catch (NumberFormatException notAnInteger) {
            throw new IllegalArgumentException(name + " attend un entier : "
                    + notAnInteger.getMessage());
        }
    }

    private static Path path(int index, String[] args, String name) {
        return Path.of(value(index, args, name));
    }

    private static String knownNames() {
        List<String> names = new ArrayList<>();
        for (BenchProject project : BenchProject.catalog()) {
            names.add(project.name());
        }
        return String.join(", ", names);
    }

    private static String help() {
        return """
                Banc de performances Forge (chantier 0)

                Usage : bench [--projects a,b] [--scenarios S1,S2,...] [options]

                --projects       projets à mesurer (défaut : tous du catalogue)
                --scenarios     scénarios à rejouer (défaut : tous applicables)
                --examples      répertoire examples/ du dépôt (défaut : autodétecté)
                --work       répertoire de travail (défaut : bench/build/bench)
                --forge-home    répertoire moteur du banc (défaut : travail/forge-home)
                --output        répertoire des rapports (défaut : bench/results)
                --device      nom de l'appareil dans le rapport (défaut : jvm-<hôte>)
                --engine-heap    tas de la VM moteur en Mo (défaut : 1024)
                --max-duration-s   délai maximal d'un build en secondes (défaut : 1800)
                --ci            mode CI : S2-S5 sur multi-modules-java et kotlin-hilt,
                                comparaison à bench/results/reference-ci.json
                                (sortie 1 si régression > 20 %, 2 si scénario en échec)

                Scénarios : S1 à froid, S2 sans modification, S3 corps Java,
                S4 corps Kotlin, S5 signature publique, S6 ressource, S7 dépendance.
                """;
    }
}
