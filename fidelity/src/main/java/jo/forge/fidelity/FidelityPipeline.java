package jo.forge.fidelity;

import jo.forge.api.BuildEvent;
import jo.forge.api.BuildOptions;
import jo.forge.api.BuildRequest;
import jo.forge.client.EngineClient;
import jo.forge.client.JavaVmLauncher;
import jo.forge.client.VmSpec;
import jo.forge.json.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.zip.ZipFile;

/**
 * Le pipeline d'UN projet du corpus (chantier 5) : cloner au commit figé,
 * construire avec GRADLE (assembleDebug — la référence), construire avec
 * FORGE (le moteur lancé en VM séparée, comme la coquille), comparer les
 * deux APK, classer. Chaque étape consigne son issue — un projet qui échoue
 * à une étape est un RÉSULTAT, jamais une interruption du banc.
 *
 * <p>Honnêteté des clones : superficiels ({@code git fetch --depth 1} du
 * commit figé), avec épargne du sous-répertoire ({@code sparse-checkout})
 * pour les dépôts multi-projets — le corpus n'a pas besoin de l'historique,
 * le commit figé le remplace.</p>
 *
 * <p>Chantier 7 : le banc compare AUSSI la variante RELEASE
 * ({@code --release}) — le critère d'acceptation de la feuille de route.
 * La comparaison debug reste LA ligne du projet (les verdicts historiques
 * restent comparables d'une semaine à l'autre) ; la release est un bloc
 * supplémentaire du résultat, avec sa tolérance documentée (voir
 * {@link ReleaseComparison}).</p>
 */
final class FidelityPipeline {

    private final Path work;
    private final Path forgeHome;
    private final Path aapt2;
    private final List<Verdicts.AcceptedDeviation> accepted;
    private final long maxDurationS;
    /** Chantier 7 : comparer aussi la variante release (tolérance documentée). */
    private final boolean compareRelease;

    FidelityPipeline(Path work, Path forgeHome, Path aapt2,
                     List<Verdicts.AcceptedDeviation> accepted, long maxDurationS) {
        this(work, forgeHome, aapt2, accepted, maxDurationS, false);
    }

    FidelityPipeline(Path work, Path forgeHome, Path aapt2,
                     List<Verdicts.AcceptedDeviation> accepted, long maxDurationS,
                     boolean compareRelease) {
        this.work = work;
        this.forgeHome = forgeHome;
        this.aapt2 = aapt2;
        this.accepted = accepted;
        this.maxDurationS = maxDurationS;
        this.compareRelease = compareRelease;
    }

    /** Le résultat d'un projet : le classement et le détail. */
    record ProjectResult(String verdict, List<ApkComparison.Deviation> deviations,
                          String detail, int referenceClassCount, int forgeClassCount,
                          ReleaseComparison.Result release) {

        /** La vue JSON du résultat (rapport comparable). */
        Map<String, Object> json() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("classement", verdict);
            map.put("detail", detail);
            map.put("classesRéférence", referenceClassCount);
            map.put("classesForge", forgeClassCount);
            List<Object> deviationsJson = new ArrayList<>();
            for (ApkComparison.Deviation deviation : deviations) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("axe", deviation.axis());
                e.put("détail", deviation.detail());
                deviationsJson.add(e);
            }
            map.put("écarts", deviationsJson);
            if (release != null) {
                map.put("release", release.json());
            }
            return map;
        }
    }

    /**
     * Exécute le pipeline pour une entrée du corpus.
     *
     * @param entree l'entrée.
     * @return le résultat (jamais d'exception pour un échec de projet —
     *         l'échec EST le résultat).
     */
    ProjectResult run(CorpusEntry entry) {
        Path projectRoot;
        try {
            projectRoot = clone(entry);
        } catch (Exception cloneFailure) {
            return new ProjectResult("RÉFÉRENCE_EN_ÉCHEC", List.of(),
                    "clone impossible : " + message(cloneFailure), 0, 0, null);
        }
        // L'échec franc d'une ENTRÉE FAUSSE (constat du 2026-12-05, trois
        // itérations de recherche : compose-rally pointait Rally/, répertoire
        // RETIRÉ du dépôt avant le commit épinglé — le « pas de wrapper » qui
        // en découlait racontait tout sauf la cause) : le répertoire annoncé
        // par le corpus doit EXISTER au commit figé, et son absence se dit
        // avec le contenu réel du dépôt.
        if (!Files.isDirectory(projectRoot)) {
            return new ProjectResult("RÉFÉRENCE_EN_ÉCHEC", List.of(),
                    "répertoire " + entry.directory() + " introuvable dans le"
                            + " dépôt au commit "
                            + entry.commit().substring(0, 8)
                            + " (contenu : "
                            + listDirectory(projectRoot.getParent()) + ")",
                    0, 0, null);
        }
        // --- La référence Gradle ---
        Path apkReference;
        try {
            apkReference = buildWithGradle(entry, projectRoot);
        } catch (Exception gradleFailure) {
            return new ProjectResult("RÉFÉRENCE_EN_ÉCHEC", List.of(),
                    "build Gradle en échec : " + message(gradleFailure), 0, 0,
                    null);
        }
        // --- Forge ---
        try {
            return buildWithForge(entry, projectRoot, apkReference);
        } catch (Exception forgeFailure) {
            return new ProjectResult("ÉCHEC", List.of(),
                    "build Forge en échec : " + message(forgeFailure), 0, 0,
                    null);
        }
    }

    /**
     * Clone le projet au commit figé (superficiel — un seul commit, le
     * working tree est complet). Le clone est MIS EN CACHE par dépôt (les
     * six entrées compose-samples ne clonent pas six fois le même dépôt).
     */
    private Path clone(CorpusEntry entry) throws IOException, InterruptedException {
        Path repo = work.resolve("clones").resolve(entry.repoName());
        if (!Files.isDirectory(repo.resolve(".git"))) {
            Files.createDirectories(repo.getParent());
            run(work, new String[]{
                    "git", "init", repo.toString()}, 120);
            run(work, new String[]{
                    "git", "-C", repo.toString(),
                    "remote", "add", "origin", entry.url()}, 60);
        }
        // PLUS D'ÉPARGNE DE SOUS-RÉPERTOIRE (constats CI du 2026-12-05, trois
        // itérations) : le sparse-checkout privait les entrées SOUS-RÉPERTOIRE
        // du wrapper de la racine (compose-samples), et la re-matérialisation
        // d'un clone restauré du cache s'est révélée dépendante de la version
        // de git — le clone est SUPERFICIEL (un commit : le coût réseau est
        // déjà payé), le working tree complet ne coûte que du disque. Un clone
        // en cache d'avant ce correctif peut être en mode épargne : le
        // désactiver, AU MIEUX, rend le checkout suivant complet.
        runBestEffort(work, new String[]{
                "git", "-C", repo.toString(),
                "sparse-checkout", "disable"}, 60);
        // Toujours se replacer au commit figé (le clone peut être en cache
        // d'une exécution précédente) : fetch superficiel + checkout forcé.
        run(work, new String[]{
                "git", "-C", repo.toString(), "fetch", "--depth", "1",
                "origin", entry.commit()}, 1800);
        run(work, new String[]{
                "git", "-C", repo.toString(), "checkout", "--force",
                "FETCH_HEAD"}, 120);
        run(work, new String[]{
                "git", "-C", repo.toString(), "clean", "-fd"}, 120);
        return repo.resolve(entry.directory());
    }

    /**
     * La référence : {@code ./gradlew assembleDebug} du projet (son PROPRE
     * wrapper — chaque projet amène sa version de Gradle). Chantier 7 :
     * {@code --variant release} construit {@code assembleRelease} — les
     * projets au signingConfig cassé (fichier d'environnement absent) sont
     * un RÉSULTAT release, pas une panne du banc.
     */
    private Path buildWithGradle(CorpusEntry entry, Path projectRoot)
            throws IOException, InterruptedException {
        return buildWithGradle(entry, projectRoot, "debug");
    }

    /**
     * La référence d'une VARIANTE : {@code ./gradlew assembleDebug} ou
     * {@code assembleRelease} (chantier 7).
     */
    private Path buildWithGradle(CorpusEntry entry, Path projectRoot, String variant)
            throws IOException, InterruptedException {
        // Le wrapper du PROJET d'abord ; sinon celui de la RACINE du dépôt
        // (compose-samples : une entrée par sous-répertoire, le wrapper vit
        // à la racine — le script résout son jar relativement à LUI-MÊME,
        // Gradle construit le répertoire COURANT, le sous-répertoire).
        Path gradlew = projectRoot.resolve("gradlew");
        String command = "./gradlew";
        if (!Files.isRegularFile(gradlew)) {
            Path repoRoot = projectRoot.getParent();
            if (repoRoot == null
                    || !Files.isRegularFile(repoRoot.resolve("gradlew"))) {
                throw new IOException("pas de wrapper Gradle (gradlew) — projet non"
                        + " constructible en référence ; contenu de la racine du"
                        + " dépôt : " + listDirectory(projectRoot.getParent()));
            }
            gradlew = repoRoot.resolve("gradlew");
            command = "../gradlew";
        }
        run(projectRoot, new String[]{"chmod", "+x",
                gradlew.toAbsolutePath().toString()}, 30);
        // Sobriété mémoire du Gradle de RÉFÉRENCE : tas plafonné, UN travailleur,
        // kotlinc EN PROCESSUS (sinon son démon prend un JVM à part) — le banc
        // de fidélité tourne sur des machines contraintes (le tueur mémoire du
        // noyau a abattu le démon sur un projet Kotlin du corpus, mesuré) ; sur
        // les exécutants CI généreux, ces drapeaux ne font que borner.
        run(projectRoot, new String[]{command, "--no-daemon",
                "-Dorg.gradle.jvmargs=-Xmx1536m", "--max-workers=1",
                "-Pkotlin.compiler.execution.strategy=in-process",
                "assemble" + (variant.equals("release") ? "Release" : "Debug"),
                "-x", "lint"}, 3600);
        // Sorties : outputs/APK — le chercheur descend vers debug/ ou
        // <flavor>/debug/ (markor, mesuré : trois flavors), release/ pour la
        // variante de publication.
        Path outputs = projectRoot.resolve(entry.module()).resolve(
                "build/outputs/apk");
        return findApk(outputs, variant, "l'APK Gradle");
    }

    /**
     * Forge : le moteur en VM séparée, comme la coquille — la construction se
     * fait sur une COPIE du projet (Forge écrit dans build/ et .forge/ ; la
     * sortie de Gradle doit rester la référence intacte).
     */
    private ProjectResult buildWithForge(CorpusEntry entry, Path projectRoot,
                                               Path apkReference)
            throws Exception {
        Path copy = work.resolve("forge").resolve(entry.name());
        if (Files.isDirectory(copy)) {
            delete(copy);
        }
        copy(projectRoot, copy);
        // Les sorties de Gradle ne rejoignent pas la copie (source seule) :
        // elles seraient prises pour des sources générées.
        delete(copy.resolve("build"));
        try (var walk = Files.walk(copy)) {
            walk.filter(p -> p.getFileName().toString().equals("build")
                            && p.getParent() != null
                            && Files.isDirectory(p))
                    .forEach(FidelityPipeline::deleteSilently);
        }

        BuildRun debug = runForge(entry, copy, List.of("assemble"));
        // Le refus franc d'import se lit dans les journaux : le mur des
        // plugins générateurs de code (safeargs, google-services, kapt…).
        boolean refuse = !debug.succeeded() && refusalDetected(debug.logs());
        if (!debug.succeeded() && !refuse) {
            return new ProjectResult("ÉCHEC", List.of(),
                    debug.message() + " ; dernières lignes : "
                            + lastLines(debug.logs()),
                    0, 0, null);
        }
        if (refuse) {
            return new ProjectResult("NON_PRIS_EN_CHARGE_SIGNALÉ", List.of(),
                    "Forge a refusé : " + debug.message(), 0, 0, null);
        }
        Path outputs = copy.resolve(entry.module()).resolve(
                "build/outputs/apk");
        Path apkForge;
        try {
            apkForge = findApk(outputs, "debug", "l'APK Forge");
        } catch (IOException absent) {
            return new ProjectResult("ÉCHEC", List.of(),
                    "Forge dit réussite mais l'APK est introuvable : " + absent,
                    0, 0, null);
        }
        ApkComparison.Result comparaison = ApkComparison.compare(apkReference, apkForge,
                aapt2);
        String verdict = Verdicts.classify(true, false, true,
                comparaison.deviations(), accepted);
        // Chantier 7 : la comparaison RELEASE vient APRÈS le verdict debug —
        // elle ne le fait pas tomber (les verdicts historiques restent
        // comparables), elle s'y AJOUTE comme bloc du résultat.
        ReleaseComparison.Result release = compareRelease
                ? compareReleaseVariant(entry, projectRoot, copy)
                : null;
        return new ProjectResult(verdict, comparaison.deviations(),
                comparaison.identical() ? "aucun écart"
                        : comparaison.deviations().size() + " écart(s)",
                comparaison.referenceClassCount(), comparaison.forgeClassCount(),
                release);
    }

    /** Un passage du moteur : l'issue et les journaux. */
    private record BuildRun(boolean succeeded, String message, List<String> logs) {
    }

    /**
     * Lance le moteur sur la COPIE du projet pour les tâches demandées —
     * le geste de la coquille, une VM par build.
     */
    private BuildRun runForge(CorpusEntry entry, Path copy, List<String> tasks)
            throws Exception {
        CompletableFuture<BuildEvent.BuildFinished> end = new CompletableFuture<>();
        List<String> logs = new ArrayList<>();
        Path engineDir = forgeHome.resolve("engines")
                .resolve(jo.forge.engine.EngineVersion.CURRENT);
        VmSpec spec = new VmSpec(List.of(System.getProperty("java.class.path")),
                "jo.forge.engine.bootstrap.EngineMain", 1024, List.of("--lang=fr"),
                Map.of("FORGE_ENGINE_DIR", engineDir.toString()));
        EngineClient client = EngineClient.launch(new JavaVmLauncher(), spec,
                "fidelite", event -> {
                    if (event instanceof BuildEvent.BuildFinished finished) {
                        end.complete(finished);
                    } else if (event instanceof BuildEvent.LogEvent line) {
                        synchronized (logs) {
                            if (logs.size() < 2000) {
                                logs.add(line.message());
                            }
                        }
                    }
                }, () -> { }, null);
        boolean succeeded;
        String message;
        try {
            client.startBuild(new BuildRequest("fidelite-" + entry.name(),
                    copy.toString(),
                    new BuildOptions(2, false, false, false, 4096, "x86_64",
                            BuildEvent.LogEvent.LogLevel.LIFECYCLE,
                            tasks, "fr"))).get(120, TimeUnit.SECONDS);
            BuildEvent.BuildFinished finished = end.get(maxDurationS, TimeUnit.SECONDS);
            succeeded = finished.success();
            message = finished.message();
        } catch (TimeoutException timeout) {
            client.cancel("fidelite-" + entry.name());
            succeeded = false;
            message = "délai dépassé (" + maxDurationS + " s)";
        } finally {
            try {
                client.shutdown().get(15, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Moteur muet : destruction immédiate.
            }
            client.kill();
        }
        return new BuildRun(succeeded, message, logs);
    }

    /**
     * Chantier 7 — la comparaison de la VARIANTE RELEASE (le critère
     * d'acceptation de la feuille de route) : la référence Gradle
     * {@code assembleRelease} (les projets au signingConfig cassé sont un
     * RÉSULTAT, pas une panne), Forge {@code assembleRelease} sur la COPIE
     * (la chaîne debug déjà chaude : seules les tâches release s'exécutent),
     * puis la liste des classes conservées comparée à la TOLÉRANCE
     * DOCUMENTÉE de {@link ReleaseComparison} (l'effectif est le détecteur :
     * une règle manquante retire des classes ENTIÈRES).
     */
    private ReleaseComparison.Result compareReleaseVariant(CorpusEntry entry,
                                                            Path projectRoot,
                                                            Path copy)
            throws Exception {
        // --- La référence Gradle release ---
        Path apkReference;
        try {
            apkReference = buildWithGradle(entry, projectRoot, "release");
        } catch (Exception gradleFailure) {
            return new ReleaseComparison.Result("RÉFÉRENCE_RELEASE_EN_ÉCHEC",
                    0, 0, 0, List.of(),
                    "build Gradle release en échec : " + message(gradleFailure));
        }
        // --- Forge release : la copie, la chaîne debug déjà chaude ---
        BuildRun release = runForge(entry, copy, List.of("assembleRelease"));
        if (!release.succeeded()) {
            return new ReleaseComparison.Result("RELEASE_EN_ÉCHEC",
                    0, 0, 0, List.of(),
                    "build Forge release en échec : " + release.message()
                            + " ; dernières lignes : " + lastLines(release.logs()));
        }
        Path outputs = copy.resolve(entry.module()).resolve("build/outputs/apk");
        Path apkForge;
        try {
            apkForge = findApk(outputs, "release", "l'APK release Forge");
        } catch (IOException absent) {
            return new ReleaseComparison.Result("RELEASE_ABSENTE",
                    0, 0, 0, List.of(),
                    "Forge dit réussite mais l'APK release est introuvable : "
                            + absent);
        }
        // --- La liste des classes conservées, à la tolérance près ---
        return ReleaseComparison.compare(
                DexAnalysis.classesOf(apkReference).keySet(),
                DexAnalysis.classesOf(apkForge).keySet());
    }

    /** Le refus franc d'import : le vocabulaire des murs du moteur. */
    private static boolean refusalDetected(List<String> logs) {
        synchronized (logs) {
            for (String line : logs) {
                if (line.contains("plugin refusé")
                        || line.contains("non pris en charge")
                        || line.contains("génère du code")
                        || line.contains("kapt n'est pas exécuté")
                        || line.contains("ÉCHEC : l'import")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String lastLines(List<String> logs) {
        synchronized (logs) {
            int since = Math.max(0, logs.size() - 8);
            return String.join(" | ", logs.subList(since, logs.size()));
        }
    }

    /**
     * L'unique APK d'une VARIANTE dans un répertoire de sorties — les projets
     * À FLAVORS le posent sous {@code apk/<flavor>/debug/} (markor, mesuré),
     * les autres sous {@code apk/debug/} (ou {@code apk/release/}). Choix
     * déterministe : le répertoire de la VARIANTE d'abord (debug OU release),
     * sans flavor d'abord, un flavor « default » ensuite, sinon le premier
     * par ordre alphabétique — le MÊME choix des deux côtés (Gradle et Forge
     * comparent le même APK).
     */
    private static Path findApk(Path outputs, String variant, String wanted)
            throws IOException {
        if (!Files.isDirectory(outputs)) {
            throw new IOException(wanted + " : répertoire de sorties absent ("
                    + outputs + ")");
        }
        List<Path> apks = new ArrayList<>();
        try (var walk = Files.walk(outputs)) {
            walk.filter(p -> p.getFileName().toString().endsWith(".apk"))
                    .forEach(apks::add);
        }
        apks.sort(Path::compareTo);
        if (apks.isEmpty()) {
            throw new IOException(wanted + " : aucun APK sous " + outputs);
        }
        // La VARIANTE demandée d'abord : le parent (ou grand-parent À FLAVOR)
        // s'appelle « debug » ou « release ».
        List<Path> ofVariant = new ArrayList<>();
        for (Path apk : apks) {
            for (Path step = apk.getParent(); step != null
                    && !step.equals(outputs); step = step.getParent()) {
                if (step.getFileName().toString().equals(variant)) {
                    ofVariant.add(apk);
                    break;
                }
            }
        }
        if (!ofVariant.isEmpty()) {
            apks = ofVariant;
        }
        // Sans flavor : apk/<variante>/x.apk (le parent du parent s'appelle "apk").
        for (Path apk : apks) {
            if (apk.getParent() != null && apk.getParent().getParent() != null
                    && apk.getParent().getParent().getFileName().toString()
                    .equals("apk")) {
                return apk;
            }
        }
        // Un flavor « default » (flavorDefault, default…) : le variant nu.
        for (Path apk : apks) {
            String path = apk.toString();
            if (path.contains("default") || path.contains("Default")) {
                return apk;
            }
        }
        return apks.get(0);
    }

    /**
     * Le contenu lisible d'un répertoire pour un message d'échec (premiers
     * noms, plafonnés) — l'évidence dans le diagnostic, pas dans le journal
     * d'un exécutant éphémère. Plafond 20 : assez pour voir les répertoires
     * d'un dépôt multi-projets réel (le plafond de 12 masquait précisément
     * la réponse à « où est Rally ? »).
     */
    private static String listDirectory(Path directory) {
        if (directory == null || !Files.isDirectory(directory)) {
            return "(répertoire introuvable : " + directory + ")";
        }
        try (var list = Files.list(directory)) {
            StringBuilder text = new StringBuilder("[");
            list.map(p -> p.getFileName().toString())
                    .sorted()
                    .limit(20)
                    .forEach(n -> {
                        if (text.length() > 1) {
                            text.append(", ");
                        }
                        text.append(n);
                    });
            return text.append("]").toString();
        } catch (IOException unreadable) {
            return "(illisible)";
        }
    }

    /** Le nom de journal d'une commande : le NOM DE BASE nettoyé — "./gradlew"
     * donnait "._gradlew…", un fichier CACHÉ que personne ne retrouve. */
    private static String logName(String binary) {
        String base = binary.substring(binary.lastIndexOf('/') + 1);
        return base.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /** Exécute une commande, son journal va dans travail/logs/. */
    private void run(Path directory, String[] command, long durationSeconds)
            throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(directory.toFile());
        builder.environment().put("ANDROID_HOME",
                System.getenv().getOrDefault("ANDROID_HOME", ""));
        Files.createDirectories(work.resolve("logs"));
        String name = logName(command[0]) + "-" + System.nanoTime() + ".log";
        Path log = work.resolve("logs").resolve(name);
        builder.redirectOutput(log.toFile());
        builder.redirectErrorStream(true);
        Process process = builder.start();
        if (!process.waitFor(durationSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("délai dépassé (" + durationSeconds + " s) : "
                    + String.join(" ", command));
        }
        if (process.exitValue() != 0) {
            String queue = "";
            try {
                List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
                queue = String.join(" | ", lines.subList(
                        Math.max(0, lines.size() - 6), lines.size()));
            } catch (IOException ignored) {
                // Journal illisible : le code de sortie suffit.
            }
            throw new IOException("code " + process.exitValue() + " : "
                    + String.join(" ", command) + " — " + queue);
        }
    }

    /**
     * Exécute une commande AU MIEUX : un échec (code non nul, chemin absent
     * du commit) n'est PAS une panne du pipeline — l'appelant sait ce que le
     * succès lui apporte et ce que l'absence dira plus loin (le message
     * franc du moment venu vaut mieux qu'un échec générique ici).
     */
    private void runBestEffort(Path directory, String[] command,
                                 long durationSeconds) {
        try {
            run(directory, command, durationSeconds);
        } catch (Exception ignored) {
            // Au mieux, justement.
        }
    }

    private static void deleteSilently(Path rep) {
        try {
            delete(rep);
        } catch (IOException ignored) {
            // Une sortie Gradle récalcitrante ne bloque pas le banc : la
            // construction la recouvrira.
        }
    }

    private static void delete(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException ignored) {
                            // Déjà parti.
                        }
                    });
        }
    }

    private static void copy(Path source, Path target) throws IOException {
        try (var walk = Files.walk(source)) {
            for (Path file : walk.toList()) {
                Path fileTarget = target.resolve(source.relativize(file).toString());
                if (Files.isDirectory(file)) {
                    Files.createDirectories(fileTarget);
                } else {
                    Files.createDirectories(fileTarget.getParent());
                    Files.copy(file, fileTarget);
                }
            }
        }
    }

    private static String message(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause.getMessage() == null
                ? cause.getClass().getSimpleName() : cause.getMessage();
    }
}
