package jo.forge.engine.pipeline.android;

import com.android.apksig.ApkVerifier;
import com.android.tools.build.bundletool.commands.ValidateBundleCommand;
import jo.forge.api.BuildEvent;
import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ProjectModelLoader;
import jo.forge.engine.pipeline.LifecycleTasks;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.pipeline.java.JavaPipeline;
import jo.forge.engine.state.FingerprintStore;
import jo.forge.engine.tasks.CancellationFlag;
import jo.forge.engine.tasks.Task;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Tests de la CHAÎNE RELEASE (chantier 7, décision D-37) sur l'exemple de
 * référence {@code application-moderne} (Kotlin + Compose + Room + Hilt —
 * le critère d'acceptation de la feuille de route) : la minification R8
 * (mapping/seeds/usage, un APK PLUS PETIT que le debug), la signature
 * (l'APK passe {@code apksigner verify}), le bundle AAB (la disposition
 * du bundle et {@code bundletool validate}), et le NON-CHANGEMENT de la
 * variante debug (assemble ne construit PAS la release).
 *
 * <p>Un SEUL build exécuté (le complet : debug PUIS release PUIS bundle —
 * les trois cibles dans la même requête) : la chaîne est lourde
 * (résolution, KSP, R8), le banc d'intégration la paie une fois.</p>
 */
class ReleasePipelineTest {

    @TempDir
    Path temporary;

    /** Le puits d'événements de l'exécuteur (le motif d'ExamplesBuildTest —
     *  HONNÊTE : lastFailure/taskFailed implémentés, sinon BuildResult.success()
     *  MENT (le moteur se fie au journal — la leçon du chantier 2.A). */
    static final class Recorder implements TaskExecutor.BuildEvents {

        final List<BuildEvent.TaskStateEvent> states = new CopyOnWriteArrayList<>();
        final List<String> lines = new CopyOnWriteArrayList<>();
        final List<String> stacks = new CopyOnWriteArrayList<>();
        volatile BuildEvent.BuildFinished end;
        volatile String firstFailure;

        @Override
        public String buildId() {
            return "b-release";
        }

        @Override
        public void taskState(BuildEvent.TaskStateEvent event) {
            states.add(event);
        }

        @Override
        public void log(BuildEvent.LogEvent.LogLevel level, String message) {
            if (lines.size() < 2000) {
                lines.add(level + " " + message);
            }
        }

        @Override
        public void progress(int total, int done) {
        }

        @Override
        public void buildFinished(BuildEvent.BuildFinished finished) {
            this.end = finished;
        }

        @Override
        public String lastFailure() {
            return firstFailure;
        }

        @Override
        public void taskFailed(String taskName) {
            if (firstFailure == null) {
                firstFailure = taskName;
            }
        }

        @Override
        public void diagnostic(Diagnostic diagnostic) {
        }

        @Override
        public void failureStack(String taskName, List<String> stack) {
            stacks.addAll(stack);
        }

        boolean succeeded(String taskName) {
            return states.stream().anyMatch(event ->
                    event.taskName().equals(taskName)
                            && event.state() == BuildEvent.TaskState.SUCCEEDED);
        }

        /** Les dernières lignes de journal, pour les messages d'échec. */
        String lastLines() {
            int since = Math.max(0, lines.size() - 12);
            return String.join(" | ", lines.subList(since, lines.size()))
                    + (stacks.isEmpty() ? "" : " ; pile : " + String.join(" | ", stacks));
        }

        BuildEvent.BuildFinished end() {
            assertNotNull(end, "le build a fini");
            return end;
        }
    }

    /** Copie l'exemple vers le temporaire (le dépôt reste intact). */
    private Path copy(String example) throws IOException {
        Path source = Path.of("..", "examples", example).toAbsolutePath()
                .normalize();
        Assumptions.assumeTrue(Files.isDirectory(source),
                "exemple introuvable : " + source);
        Path root = temporary.resolve(example);
        try (var walk = Files.walk(source)) {
            walk.filter(Files::isRegularFile).forEach(file -> {
                try {
                    Path target = root.resolve(
                            source.relativize(file).toString());
                    Files.createDirectories(target.getParent());
                    // REPLACE_EXISTING : le parcours peut visiter DEUX FOIS un
                    // même fichier (readdir dupliqué du bac à sable, le motif
                    // d'ExamplesBuildTest) — recopier est idempotent.
                    Files.copy(file, target,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException failure) {
                    throw new RuntimeException(failure);
                }
            });
        }
        return root;
    }

    /** Construit l'exemple pour la cible demandée — le chemin du serveur. */
    private Recorder build(String example, List<String> requested)
            throws Exception {
        Path androidJar = jo.forge.engine.testutil.AndroidTestTools.androidJar();
        Assumptions.assumeTrue(androidJar != null,
                "android.jar requis (la CI l'installe)");
        Path root = copy(example);
        ForgeModel model = ProjectModelLoader.load(root).model();
        List<Task> tasks = JavaPipeline.tasksFor(model, root, false, "x86_64");
        tasks = LifecycleTasks.target(root, tasks, requested);
        TaskGraph graph = TaskGraph.of(tasks);
        FingerprintStore store = new FingerprintStore(
                new ProjectLayout(root).stateDir(), root, warning -> { });
        Recorder events = new Recorder();
        new TaskExecutor(graph, events, new CancellationFlag(), store, 2,
                root).execute();
        assertTrue(events.end().success(),
                "le build réussit : " + events.end().message() + " ; journal : "
                        + events.lastLines());
        return events;
    }

    /** L'APK signé de la variante demandée. */
    private Path apk(Path root, String module, String variant) {
        return new ProjectLayout(root).outputsDir(module).resolve("apk")
                .resolve(variant)
                .resolve(ProjectLayout.flatModuleName(module)
                        + "-" + variant + ".apk");
    }

    /** Le bundle AAB de l'exemple. */
    private Path bundle(Path root, String module) {
        return new ProjectLayout(root).outputsDir(module).resolve("bundle")
                .resolve(ProjectLayout.VARIANT_RELEASE)
                .resolve(ProjectLayout.flatModuleName(module)
                        + "-release.aab");
    }

    /**
     * LE CRITÈRE de la feuille de route : application-moderne en release —
     * APK MINIFIÉ (mapping/seeds/usage posés, APK plus petit que le debug)
     * qui passe {@code apksigner verify}, AAB qui suit la disposition du
     * bundle ET passe {@code bundletool validate} — le tout dans le MÊME
     * build que la chaîne debug (demandée avec lui : assemble).
     */
    @Test
    void applicationModerneReleasesMinifiedApkAndValidBundle() throws Exception {
        Recorder events = build("application-moderne",
                List.of("assemble", "assembleRelease", "bundleRelease"));

        // La chaîne DEBUG s'exécute (demandée) — et AUCUNE tâche release ne
        // l'a suivie dans « assemble » : les filtres du cycle de vie.
        assertTrue(events.succeeded("app:packageDebug"),
                "la chaîne debug s'exécute (assemble, packageDebug SIGNE —"
                        + " D-44) — états reçus : "
                        + events.states.stream().map(e -> e.taskName() + ":"
                                + e.state()).collect(java.util.stream.Collectors
                                .joining(", ")));

        // La chaîne RELEASE s'exécute (demandée).
        assertTrue(events.succeeded("app:processReleaseResources"),
                "la liaison release s'exécute (règles de manifeste)");
        assertTrue(events.succeeded("app:minifyReleaseWithR8"),
                "la minification R8 s'exécute (minifyEnabled true)");
        assertTrue(events.succeeded("app:packageRelease"),
                "l'APK release s'assemble et SE SIGNE (packageRelease, D-44)");
        assertTrue(events.succeeded("app:bundleReleaseResources"),
                "la liaison proto (bundle) s'exécute");
        assertTrue(events.succeeded("app:bundleRelease"),
                "le bundle s'assemble");

        Path root = temporary.resolve("application-moderne");
        // Le trio d'AGP sous outputs/mapping/release/.
        ProjectLayout layout = new ProjectLayout(root);
        Path mapping = layout.outputsDir("app").resolve("mapping")
                .resolve(ProjectLayout.VARIANT_RELEASE);
        assertTrue(Files.isRegularFile(mapping.resolve("mapping.txt")),
                "mapping.txt (le retracement) est posé");
        assertTrue(Files.isRegularFile(mapping.resolve("seeds.txt")),
                "seeds.txt (les règles qui gardent) est posé");
        assertTrue(Files.isRegularFile(mapping.resolve("usage.txt")),
                "usage.txt (le retraité) est posé");

        // L'APK minifié est PLUS PETIT que le debug (la réduction a eu lieu).
        Path release = apk(root, "app", ProjectLayout.VARIANT_RELEASE);
        Path debug = apk(root, "app", ProjectLayout.VARIANT_DEBUG);
        assertTrue(Files.isRegularFile(release), "l'APK release existe");
        assertTrue(Files.isRegularFile(debug), "l'APK debug existe");
        assertTrue(Files.size(release) < Files.size(debug),
                "l'APK minifié (" + Files.size(release) + " octets) est plus"
                        + " petit que le debug (" + Files.size(debug) + ")");

        // L'APK release passe apksigner verify (clé de débogage — AVERTI).
        ApkVerifier.Result result;
        try {
            result = new ApkVerifier.Builder(release.toFile())
                    .setMinCheckedPlatformVersion(24).build().verify();
        } catch (Exception format) {
            throw new IOException("APK release illisible : " + format, format);
        }
        assertTrue(result.isVerified(),
                "l'APK release passe apksigner verify (v1+v2)");

        // Le bundle AAB suit la DISPOSITION du bundle et passe validate.
        Path aab = bundle(root, "app");
        assertTrue(Files.isRegularFile(aab), "le bundle AAB existe");
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(aab.toFile())) {
            assertTrue(zip.getEntry("base/manifest/AndroidManifest.xml") != null,
                    "base/manifest/AndroidManifest.xml (proto)");
            assertTrue(zip.getEntry("base/resources.pb") != null,
                    "base/resources.pb (la table proto)");
            assertTrue(zip.getEntry("base/dex/classes.dex") != null,
                    "base/dex/classes.dex (le programme minifié)");
            assertTrue(zip.getEntry("BundleConfig.pb") != null,
                    "BundleConfig.pb");
        }
        assertDoesNotThrow(() -> ValidateBundleCommand.builder()
                        .setBundlePath(aab)
                        .build()
                        .execute(),
                "le bundle AAB passe bundletool validate");
    }

    /**
     * L'ISOLATION des variantes (RAPIDE — graphe seul, aucun build) :
     * la demande vide et {@code assemble} n'exécutent AUCUNE tâche release
     * (la cible les FILTRE), les alias release agrègent les terminales,
     * et bundle/bundleDebug gardent leur refus dédié qui cite la sortie.
     */
    @Test
    void releaseChainIsolatesFromTheEverydayVariant() throws Exception {
        Path androidJar = jo.forge.engine.testutil.AndroidTestTools.androidJar();
        Assumptions.assumeTrue(androidJar != null,
                "android.jar requis (la CI l'installe)");
        Path root = copy("application-moderne");
        ForgeModel model = ProjectModelLoader.load(root).model();
        List<Task> tasks = JavaPipeline.tasksFor(model, root, false, "x86_64");

        // La demande vide : le graphe DEBUG — aucune tâche release.
        List<String> names = LifecycleTasks.target(root, tasks, List.of())
                .stream().map(Task::name).toList();
        assertTrue(names.contains("app:packageDebug"),
                "le graphe par défaut porte la chaîne debug");
        for (String name : names) {
            assertTrue(!name.endsWith("Release") && !name.contains("Bundle"),
                    "aucune tâche release dans le graphe par défaut : " + name);
        }

        // assemble : la clôture des terminales DEBUG — les terminales release
        // en sont EXCLUES (SUFFIXES_RELEASE).
        List<String> assemble = LifecycleTasks.target(root, tasks,
                        List.of("assemble")).stream().map(Task::name).toList();
        assertTrue(assemble.contains("app:packageDebug"),
                "assemble assemble (et signe — D-44) le debug");
        assertTrue(!assemble.contains("app:packageRelease"),
                "assemble ne touche PAS la release");
        assertTrue(!assemble.contains("app:bundleRelease"),
                "assemble n'assemble PAS le bundle");

        // assembleRelease : l'agrégat des terminales release.
        List<String> release = LifecycleTasks.target(root, tasks,
                        List.of("assembleRelease")).stream()
                .map(Task::name).toList();
        assertTrue(release.contains("app:packageRelease"),
                "assembleRelease assemble (et signe — D-44) la release");
        assertTrue(release.contains("app:bundleRelease"),
                "assembleRelease assemble le bundle");
        assertTrue(!release.contains("app:packageDebug"),
                "assembleRelease ne touche PAS le debug");

        // module:assembleRelease : le même périmètre, par module.
        List<String> module = LifecycleTasks.target(root, tasks,
                        List.of("app:assembleRelease")).stream()
                .map(Task::name).toList();
        assertTrue(module.contains("app:packageRelease"),
                "app:assembleRelease construit la chaîne release du module");

        // Le refus dédié de bundle (debug) demeure : il cite la sortie.
        try {
            LifecycleTasks.target(root, tasks, List.of("bundleDebug"));
            fail("bundleDebug doit être refusé (le refus dédié)");
        } catch (jo.forge.engine.graph.GraphException expected) {
            assertTrue(expected.getMessage().contains("bundleRelease"),
                    "le refus cite la sortie : " + expected.getMessage());
        }
    }
}
