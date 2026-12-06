package jo.forge.fidelity;

import jo.forge.json.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Le lanceur du banc de fidélité (chantier 5) : une seule commande construit
 * le corpus avec Gradle et Forge, compare et publie le tableau de bord.
 *
 * <pre>
 * ./gradlew :fidelity:run --args="--projects markor"        # un projet
 * ./gradlew :fidelity:run                                   # tout le corpus
 * ./gradlew :fidelity:run --args="--compare a.apk f.apk"  # la comparaison seule
 * </pre>
 *
 * <p>Prérequis : {@code ANDROID_HOME} (aapt2 des build-tools, android.jar),
 * {@code git} et le réseau (clone + Gradle + résolution Maven des deux côtés).
 * Les résultats partent dans {@code fidelity/results/<date>.json} et le
 * tableau de bord régénéré dans {@code docs/fidelite.md}.</p>
 */
public final class FidelityMain {

    /** La cible de compatibilité publiée (annexe A de la feuille de route). */
    private static final int TARGET_PERCENT = 70;

    private FidelityMain() {
    }

    /**
     * Point d'entrée.
     *
     * @param args les arguments (voir l'aide).
     */
    public static void main(String[] args) throws IOException {
        System.exit(run(args));
    }

    /**
     * Exécute le banc ; 0 = terminé, 2 = erreur d'infrastructure (corpus
     * illisible, arguments faux — PAS un échec de projet, qui est un
     * RÉSULTAT), 3 = invocation invalide.
     */
    static int run(String[] args) throws IOException {
        String requestedProjects = null;
        Path corpusFile = null;
        Path work = null;
        Path output = null;
        String resultName = null;
        Path dashboard = null;
        Path aapt2 = null;
        Path apkReference = null;
        Path apkForge = null;
        long maxDurationS = 3600;
        boolean compareRelease = false;
        for (int i = 0; i < args.length; i++) {
            String argument = args[i];
            switch (argument) {
                case "--projects" -> requestedProjects = value(++i, args, argument);
                case "--corpus" -> corpusFile = Path.of(value(++i, args, argument));
                case "--work" -> work = Path.of(value(++i, args, argument));
                case "--output" -> output = Path.of(value(++i, args, argument));
                case "--result" -> resultName = value(++i, args, argument);
                case "--dashboard" -> dashboard = Path.of(value(++i, args, argument));
                case "--aapt2" -> aapt2 = Path.of(value(++i, args, argument));
                case "--max-duration-s" -> maxDurationS = Long.parseLong(
                        value(++i, args, argument));
                case "--release" -> compareRelease = true;
                case "--compare" -> {
                    apkReference = Path.of(value(++i, args, argument));
                    apkForge = Path.of(value(++i, args, argument));
                }
                case "--merge" -> {
                    return merge(args, i + 1);
                }
                case "--help", "-h" -> {
                    System.out.println(help());
                    return 0;
                }
                default -> {
                    System.err.println("argument inconnu : " + argument);
                    System.err.println(help());
                    return 3;
                }
            }
        }
        try {
            if (apkReference != null && apkForge != null) {
                return compareSingle(apkReference, apkForge, aapt2, output);
            }
            return runCorpus(requestedProjects, corpusFile, work, output,
                    resultName, dashboard, aapt2, maxDurationS, compareRelease);
        } catch (IOException | InterruptedException failure) {
            System.err.println("échec du banc de fidélité : " + failure.getMessage());
            return 2;
        }
    }

    /** Le mode comparaison seule : deux APK, les écarts, rien d'autre. */
    private static int compareSingle(Path apkReference, Path apkForge, Path aapt2,
                                    Path output) throws IOException, InterruptedException {
        ApkComparison.Result comparaison = ApkComparison.compare(apkReference, apkForge,
                locateAapt2(aapt2));
        System.out.println(comparaison.identical()
                ? "IDENTIQUE — aucun écart sur les cinq axes"
                : comparaison.deviations().size() + " écart(s) :");
        for (ApkComparison.Deviation deviation : comparaison.deviations()) {
            System.out.println("  [" + deviation.axis() + "] " + deviation.detail());
        }
        System.out.println("classes : " + comparaison.referenceClassCount()
                + " (référence) / " + comparaison.forgeClassCount() + " (Forge)");
        if (output != null) {
            Files.createDirectories(output.toAbsolutePath().getParent());
            Files.writeString(output, Json.write(Map.of(
                    "ecarts", comparaison.deviations().stream().map(e -> Map.of(
                            "axe", e.axis(), "detail", e.detail())).toList(),
                    "classesReference", comparaison.referenceClassCount(),
                    "classesForge", comparaison.forgeClassCount())),
                    StandardCharsets.UTF_8);
        }
        return 0;
    }

    /** Le mode corpus : cloner, construire, comparer, classer, publier. */
    private static int runCorpus(String requestedProjects, Path corpusFile,
                                      Path work, Path output, String resultName,
                                      Path dashboard, Path aapt2, long maxDurationS,
                                      boolean compareRelease)
            throws IOException, InterruptedException {
        Path root = repoRoot();
        if (corpusFile == null) {
            corpusFile = root.resolve("fidelity/corpus.yml");
        }
        if (work == null) {
            work = root.resolve("fidelity/build/fidelity");
        }
        if (output == null) {
            output = root.resolve("fidelity/results");
        }
        if (dashboard == null) {
            dashboard = root.resolve("docs/fidelite.md");
        }
        List<CorpusEntry> corpus = Corpus.read(corpusFile);
        List<CorpusEntry> selected = new ArrayList<>();
        if (requestedProjects == null || requestedProjects.isBlank()) {
            selected.addAll(corpus);
        } else {
            for (String name : requestedProjects.split(",")) {
                CorpusEntry found = corpus.stream()
                        .filter(e -> e.name().equals(name.trim())).findFirst().orElse(null);
                if (found == null) {
                    throw new IOException("projet absent du corpus : " + name);
                }
                selected.add(found);
            }
        }
        List<Verdicts.AcceptedDeviation> accepted = Verdicts.acceptedDeviations(
                root.resolve("fidelity/accepted-deviations.yml"));
        Files.createDirectories(work);
        Files.createDirectories(output);
        Path forgeHome = work.resolve("forge-home");
        Files.createDirectories(forgeHome.resolve("engines")
                .resolve(jo.forge.engine.EngineVersion.CURRENT));
        FidelityPipeline pipeline = new FidelityPipeline(work, forgeHome,
                locateAapt2(aapt2), accepted, maxDurationS, compareRelease);

        List<Dashboard.ProjectRow> lines = new ArrayList<>();
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("date", LocalDate.now().toString());
        report.put("moteur", jo.forge.engine.EngineVersion.CURRENT);
        List<Object> projectsJson = new ArrayList<>();
        for (CorpusEntry entry : selected) {
            System.out.println("=== " + entry.name() + " (" + entry.commit()
                    .substring(0, 8) + ") ===");
            FidelityPipeline.ProjectResult result = pipeline.run(entry);
            System.out.println("    " + result.verdict() + " — " + result.detail());
            if (result.release() != null) {
                System.out.println("    release : " + result.release().verdict()
                        + " — " + result.release().detail());
            }
            lines.add(new Dashboard.ProjectRow(entry.name(),
                    entry.categories(), result.verdict(), result.detail(),
                    result.deviations().size(), result.referenceClassCount(),
                    result.forgeClassCount(),
                    result.release() == null ? null : result.release().verdict(),
                    result.release() == null ? null : result.release().detail(),
                    result.release() == null ? 0 : result.release().referenceCount(),
                    result.release() == null ? 0 : result.release().forgeCount(),
                    result.release() == null ? 0 : result.release().commonCount()));
            Map<String, Object> projectJson = new LinkedHashMap<>(result.json());
            projectJson.put("nom", entry.name());
            projectJson.put("categories", entry.categories());
            projectJson.put("commit", entry.commit());
            projectsJson.add(projectJson);
        }
        report.put("projets", projectsJson);
        // Le nom du fichier de résultats : <date>-corpus.json par défaut ;
        // --result le RENOMME (la CI y passe lot<N>.json : les six lots
        // tournent sur des exécutants séparés, un nom commun s'écraserait au
        // téléchargement fusionné des artefacts — --output reste le
        // RÉPERTOIRE, l'option sémantique d'un fichier est ici).
        Path resultsFile = output.resolve(resultName != null
                ? resultName : LocalDate.now() + "-corpus.json");
        Files.writeString(resultsFile, Json.write(report), StandardCharsets.UTF_8);
        Files.writeString(dashboard, Dashboard.render(
                new Dashboard.Execution(LocalDate.now().toString(), lines),
                TARGET_PERCENT), StandardCharsets.UTF_8);
        System.out.println("résultats : " + resultsFile);
        System.out.println("tableau de bord : " + dashboard);
        return 0;
    }

    /**
     * Localise aapt2 : explicite, sinon ANDROID_HOME/build-tools (la version
     * la plus haute), sinon null (les axes manifeste/ressources sont omis —
     * dit dans le résultat, jamais silencieux).
     */
    private static Path locateAapt2(Path explicit) throws IOException {
        if (explicit != null) {
            return explicit;
        }
        String home = System.getenv("ANDROID_HOME");
        if (home == null) {
            home = System.getenv("ANDROID_SDK_ROOT");
        }
        if (home == null) {
            return null;
        }
        Path buildTools = Path.of(home, "build-tools");
        if (!Files.isDirectory(buildTools)) {
            return null;
        }
        try (var versions = Files.list(buildTools)) {
            return versions.filter(Files::isDirectory)
                    .sorted(java.util.Comparator.reverseOrder())
                    .map(v -> v.resolve("aapt2"))
                    .filter(Files::isExecutable)
                    .findFirst().orElse(null);
        }
    }

    /**
     * Le mode fusion : les résultats des LOTS de la CI (un JSON par lot)
     * deviennent UN tableau de bord — le reste des arguments après
     * {@code --merge} est la liste des fichiers JSON à fusionner
     * (répertoires acceptés : tous les *.json qu'ils contiennent).
     */
    private static int merge(String[] args, int since) throws IOException {
        Path root = repoRoot();
        // Un projet = UNE ligne : les lots mesurent des projets DISJOINTS,
        // mais un résultat ancien (fichier commis, artefact rejoué) ne doit
        // jamais doubler la ligne — le DERNIER fichier qui parle d'un projet
        // gagne (les fichiers d'un répertoire se lisent triés, l'ordre des
        // arguments départage le reste).
        Map<String, Dashboard.ProjectRow> rowsByProject =
                new LinkedHashMap<>();
        Map<String, Object> mergedProjects = new LinkedHashMap<>();
        String date = LocalDate.now().toString();
        for (int i = since; i < args.length; i++) {
            Path source = Path.of(args[i]);
            List<Path> files = new ArrayList<>();
            if (Files.isDirectory(source)) {
                // Parcours RÉCURSIF (constat du run CI du 2026-12-05 : les
                // artefacts téléchargés avec merge-multiple CONSERVENT leur
                // structure — le résultat du lot vit à lots/resultats/*.json,
                // les journaux à lots/build/…/journaux — un listage plat ne
                // voyait RIEN et le tableau restait inchangé).
                try (var list = Files.walk(source)) {
                    list.filter(p -> p.getFileName().toString().endsWith(".json"))
                            .sorted().forEach(files::add);
                }
            } else if (Files.isRegularFile(source)) {
                files.add(source);
            }
            for (Path file : files) {
                Object read = Json.parse(Files.readString(file,
                        StandardCharsets.UTF_8));
                if (!(read instanceof Map<?, ?> map) || !(map.get("projets")
                        instanceof List<?> projects)) {
                    System.err.println("résultat illisible (ignoré) : " + file);
                    continue;
                }
                if (map.get("date") != null) {
                    date = String.valueOf(map.get("date"));
                }
                for (Object project : projects) {
                    if (!(project instanceof Map<?, ?> p)) {
                        continue;
                    }
                    String name = String.valueOf(p.get("nom"));
                    // Le bloc release (chantier 7) voyage avec la ligne — le
                    // tableau de bord le montre dans sa colonne dédiée.
                    String releaseVerdict = null;
                    String releaseDetail = null;
                    int releaseReferenceCount = 0;
                    int releaseForgeCount = 0;
                    int releaseCommonCount = 0;
                    if (p.get("release") instanceof Map<?, ?> release) {
                        releaseVerdict = String.valueOf(release.get("classement"));
                        releaseDetail = String.valueOf(release.get("detail"));
                        releaseReferenceCount = release.get("classesRéférence")
                                instanceof Number n3 ? n3.intValue() : 0;
                        releaseForgeCount = release.get("classesForge")
                                instanceof Number n4 ? n4.intValue() : 0;
                        releaseCommonCount = release.get("classesCommunes")
                                instanceof Number n5 ? n5.intValue() : 0;
                    }
                    rowsByProject.put(name, new Dashboard.ProjectRow(
                            name,
                            p.get("categories") instanceof List<?> cats
                                    ? cats.stream().map(String::valueOf).toList()
                                    : List.of(),
                            String.valueOf(p.get("classement")),
                            String.valueOf(p.get("detail")),
                            p.get("écarts") instanceof List<?> deviations
                                    ? deviations.size() : 0,
                            p.get("classesRéférence") instanceof Number n1
                                    ? n1.intValue() : 0,
                            p.get("classesForge") instanceof Number n2
                                    ? n2.intValue() : 0,
                            releaseVerdict, releaseDetail,
                            releaseReferenceCount, releaseForgeCount,
                            releaseCommonCount));
                    mergedProjects.put(name, project);
                }
            }
        }
        List<Dashboard.ProjectRow> lines =
                new ArrayList<>(rowsByProject.values());
        Path dashboard = root.resolve("docs/fidelite.md");
        Files.writeString(dashboard, Dashboard.render(
                new Dashboard.Execution(date, lines), TARGET_PERCENT),
                StandardCharsets.UTF_8);
        Path merged = root.resolve("fidelity/results")
                .resolve(date + "-corpus-fusionne.json");
        Files.createDirectories(merged.getParent());
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("date", date);
        report.put("moteur", jo.forge.engine.EngineVersion.CURRENT);
        report.put("projets", new ArrayList<>(mergedProjects.values()));
        Files.writeString(merged, Json.write(report), StandardCharsets.UTF_8);
        System.out.println(lines.size() + " projet(s) fusionné(s) — tableau de bord : "
                + dashboard + " ; résultats : " + merged);
        return 0;
    }

    /** La racine du dépôt : remonte jusqu'au settings.gradle + fidelity/. */
    static Path repoRoot() {
        Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("settings.gradle"))
                    && Files.isDirectory(current.resolve("fidelity"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("racine du dépôt introuvable depuis "
                + System.getProperty("user.dir"));
    }

    private static String value(int index, String[] args, String name) {
        if (index >= args.length) {
            throw new IllegalArgumentException("valeur manquante pour " + name);
        }
        return args[index];
    }

    private static String help() {
        return """
                Banc de fidélité Forge face à Gradle (chantier 5)

                Usage : fidelite [options]

                --projects a,b      projets du corpus à exécuter (défaut : tous)
                --corpus fichier   corpus.yml (défaut : fidelity/corpus.yml du dépôt)
                --work dossier  répertoire de travail (défaut : fidelity/build/fidelity)
                --output dossier   répertoire des résultats (défaut : fidelity/results)
                --result fichier nom du fichier de résultats (défaut : <date>-corpus.json)
                --dashboard fichier  tableau de bord généré (défaut : docs/fidelite.md)
                --aapt2 chemin     binaire aapt2 (défaut : ANDROID_HOME/build-tools)
                --max-duration-s n    délai maximal par build (défaut : 3600)
                --release          comparer AUSSI la variante release (chantier 7 :
                                   assembleRelease des deux côtés, liste des classes
                                   conservées à la tolérance de 5 % — documentée)
                --compare a f     comparer deux APK et afficher les écarts

                Classement : IDENTIQUE, ÉQUIVALENT (écarts acceptés), ÉCART
                (non expliqué — bug bloquant), NON_PRIS_EN_CHARGE_SIGNALÉ,
                ÉCHEC, RÉFÉRENCE_EN_ÉCHEC (hors décompte).
                """;
    }
}
