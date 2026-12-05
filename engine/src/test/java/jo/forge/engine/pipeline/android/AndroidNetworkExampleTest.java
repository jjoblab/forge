package jo.forge.engine.pipeline.android;

import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ModelCodec;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.pipeline.java.JavaPipeline;
import jo.forge.engine.state.FingerprintStore;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.testutil.AndroidTestTools;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Construction de l'EXEMPLE {@code application-android} du dépôt avec les VRAIS
 * dépôts Maven (Google compris) — la validation de bureau de ce que l'appareil
 * va construire. Opt-in : {@code -Dforge.network.example=1} (la CI ne le lance
 * pas — la résolution réseau y serait lente et non déterministe ; les tests
 * harnais couvrent déjà la chaîne avec des dépôts locaux).
 *
 * <p>v0.2.18 : l'exemple active {@code buildFeatures} (BuildConfig +
 * ViewBinding) — ce test prouve que la génération tient sur un projet réel,
 * runtime ViewBinding auto-ajouté compris, jusqu'à l'APK signé.</p>
 */
class AndroidNetworkExampleTest {

    @TempDir
    Path temporary;

    private static Path aapt2;
    private static Path androidJar;

    @BeforeAll
    static void tools() throws IOException {
        Assumptions.assumeTrue("1".equals(System.getProperty("forge.network.example")),
                "test réseau opt-in : -Dforge.network.example=1");
        aapt2 = AndroidTestTools.extractAapt2();
        androidJar = AndroidTestTools.androidJar();
        Assumptions.assumeTrue(aapt2 != null && androidJar != null,
                "aapt2 ou android.jar indisponible — test ignoré");
        System.setProperty("forge.aapt2", aapt2.toString());
        System.setProperty("forge.androidJar", androidJar.toString());
    }

    @Test
    void exampleCompleteWithGenerationUpToTheApk() throws Exception {
        // Copie de l'exemple du dépôt vers le temporaire (le build n'y écrit
        // jamais dans le dépôt).
        Path root = temporary.resolve("projet");
        Path example = Path.of("..", "examples", "application-android");
        Assumptions.assumeTrue(Files.isDirectory(example),
                "exemple introuvable : " + example.toAbsolutePath());
        try (var walk = Files.walk(example)) {
            walk.filter(Files::isRegularFile).forEach(source -> {
                try {
                    Path target = root.resolve(example.relativize(source).toString());
                    Files.createDirectories(target.getParent());
                    Files.copy(source, target);
                } catch (IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            });
        }

        ForgeModel model = ModelCodec.read(root);
        List<Task> tasks = JavaPipeline.tasksFor(model, root, false, "x86_64");
        TaskGraph graph = TaskGraph.of(tasks);
        ProjectLayout layout = new ProjectLayout(root);
        FingerprintStore store = new FingerprintStore(layout.stateDir(),
                root, warning -> { });
        PipelineCodeGenerationTest.Recorder log =
                new PipelineCodeGenerationTest.Recorder();
        TaskExecutor.BuildResult result = new TaskExecutor(graph, log,
                new jo.forge.engine.tasks.CancellationFlag(), store, 2,
                root).execute();

        assertTrue(result.success(), "l'exemple application-android construit de "
                + "bout en bout avec génération : " + log.diagnostics
                + " journal=" + log.allLines
                + " échec=" + result.failedTask());
        assertTrue(Files.isRegularFile(root.resolve(
                "app/build/classes/java/main/demo/app/databinding/MainBinding.class")),
                "la liaison de l'exemple est générée ET compilée");
        assertTrue(Files.isRegularFile(root.resolve(
                "app/build/classes/java/main/demo/app/BuildConfig.class")),
                "le BuildConfig de l'exemple est généré ET compilé");
        assertTrue(Files.isRegularFile(root.resolve(
                "app/build/outputs/apk/debug/app-debug.apk")),
                "l'APK signé de l'exemple existe — tâches : " + log.states
                        + " journal : " + log.allLines);
    }

    /**
     * L'exemple {@code application-compose} du dépôt (v0.4.2) : Compose complet
     * avec les VRAIS dépôts Maven (Google compris) — le plugin compilateur
     * Compose s'active par la sonde de classpath et transforme les
     * {@code @Composable} jusqu'à l'APK signé. Opt-in (dépendances Compose
     * massives) : la CI ne le lance pas, la validation de bureau si.
     */
    @Test
    void exampleComposeBuildsUpToTheApk() throws Exception {
        Path root = temporary.resolve("projet-compose");
        Path example = Path.of("..", "examples", "application-compose");
        Assumptions.assumeTrue(Files.isDirectory(example),
                "exemple introuvable : " + example.toAbsolutePath());
        try (var walk = Files.walk(example)) {
            walk.filter(Files::isRegularFile).forEach(source -> {
                try {
                    Path target = root.resolve(example.relativize(source).toString());
                    Files.createDirectories(target.getParent());
                    Files.copy(source, target);
                } catch (IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            });
        }

        ForgeModel model = ModelCodec.read(root);
        List<Task> tasks = JavaPipeline.tasksFor(model, root, false, "x86_64");
        TaskGraph graph = TaskGraph.of(tasks);
        ProjectLayout layout = new ProjectLayout(root);
        FingerprintStore store = new FingerprintStore(layout.stateDir(),
                root, warning -> { });
        PipelineCodeGenerationTest.Recorder log =
                new PipelineCodeGenerationTest.Recorder();
        TaskExecutor.BuildResult result = new TaskExecutor(graph, log,
                new jo.forge.engine.tasks.CancellationFlag(), store, 2,
                root).execute();

        assertTrue(result.success(), "l'exemple application-compose construit de "
                + "bout en bout : " + log.diagnostics
                + " journal=" + log.allLines
                + " échec=" + result.failedTask());
        assertTrue(Files.isRegularFile(root.resolve(
                        "app/build/classes/kotlin/main/demo/app/MainActivity.class")),
                "le composable (Kotlin) de l'exemple est compilé — tâches : "
                        + log.states);
        assertTrue(Files.isRegularFile(root.resolve(
                "app/build/outputs/apk/debug/app-debug.apk")),
                "l'APK signé de l'exemple existe");
    }
}
