package jo.forge.engine.pipeline.java;

import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ModelCodec;
import jo.forge.engine.model.ModelException;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.state.FingerprintStore;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.testutil.Projects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du pipeline Java : câblage du modèle en tâches, build réel de bout en bout
 * (compilation + jar), incrémentalité par empreintes (modifier un fichier ne relance
 * que sa branche), déterminisme du jar, et refus explicites des modules hors périmètre
 * (Android, Maven).
 */
class JavaPipelineTest {

    @TempDir
    Path temporary;

    @Test
    void cableModelInTasks() throws IOException {
        Projects.projectTwoModules(temporary);
        ForgeModel model = ModelCodec.read(temporary);
        List<Task> tasks = JavaPipeline.tasksFor(model, temporary);

        assertEquals(10, tasks.size(), "2 modules × (resolve, compile, jar,"
                + " compileTestJava, test — le source set de test, lot L3)");
        Map<String, Task> perName = tasks.stream()
                .collect(Collectors.toMap(Task::name, t -> t));
        assertEquals(List.of("app:resolveDependencies", "core:compileJava"),
                perName.get("app:compileJava").dependencies().stream().sorted().toList(),
                "app:compileJava dépend de la compilation amont et de sa résolution");
        assertEquals(List.of("app:compileJava"),
                perName.get("app:jar").dependencies());
        assertTrue(perName.get("core:compileJava").dependencies()
                .contains("core:resolveDependencies"));
        // Source set de test (lot L3) : compilation puis exécution, câblées.
        assertTrue(tasks.stream().anyMatch(t -> t.name().equals("core:compileTestJava")));
        assertEquals(List.of("core:compileTestJava"),
                perName.get("core:test").dependencies(),
                "core:test exécute ce que compileTestJava a produit");
        assertTrue(perName.get("core:compileTestJava").dependencies()
                .contains("core:compileJava"));
    }

    /**
     * Correctif v0.2.7 : sur ART, une bibliothèque Java reçoit android.jar du
     * moteur installé comme bibliothèque de plate-forme (sans elle, ECJ ne
     * résout pas java.lang.Object — constat appareil). La plate-forme entre
     * dans l'empreinte PAR SON CONTENU.
     */
    @Test
    void libraryJavaReceivesPlatformOnArt() throws IOException {
        Projects.projectTwoModules(temporary);
        Path home = temporary.resolve("engines/0.2.7");
        Files.createDirectories(home.resolve("components/platform-34"));
        Files.write(home.resolve("components/platform-34/android.jar"),
                new byte[]{0x50, 0x4b, 0x03, 0x04});

        String oldJar = System.clearProperty("forge.androidJar");
        try {
            ForgeModel model = ModelCodec.read(temporary);
            List<Task> tasks = JavaPipeline.tasksFor(model, temporary, false,
                    "arm64-v8a", home, true);
            Task compilation = tasks.stream()
                    .filter(task -> task.name().equals("core:compileJava"))
                    .findFirst().orElseThrow();
            assertTrue(compilation.io().inputFiles().stream()
                            .anyMatch(entered -> entered.toString()
                                    .endsWith("components/platform-34/android.jar")),
                    "android.jar du moteur installé doit être entrée d'empreinte : "
                            + compilation.io().inputFiles());
        } finally {
            if (oldJar != null) {
                System.setProperty("forge.androidJar", oldJar);
            }
        }
    }

    /**
     * Sur une JVM de bureau, la plate-forme des bibliothèques Java reste vide :
     * ECJ emprunte les classes de l'hôte, sémantique JDK (comportement
     * historique inchangé — les tests existants en dépendent).
     */
    @Test
    void outsideArtPlatformResteEmpty() throws IOException {
        Projects.projectTwoModules(temporary);
        Path home = temporary.resolve("engines/0.2.7");
        Files.createDirectories(home.resolve("components/platform-34"));
        Files.write(home.resolve("components/platform-34/android.jar"),
                new byte[]{0x50, 0x4b, 0x03, 0x04});

        ForgeModel model = ModelCodec.read(temporary);
        List<Task> tasks = JavaPipeline.tasksFor(model, temporary, false,
                "arm64-v8a", home, false);
        Task compilation = tasks.stream()
                .filter(task -> task.name().equals("core:compileJava"))
                .findFirst().orElseThrow();
        assertTrue(compilation.io().inputFiles().stream()
                        .noneMatch(entered -> entered.toString().contains("components/")),
                "aucune entrée de plate-forme hors ART : "
                        + compilation.io().inputFiles());
    }

    /**
     * La plate-forme d'un projet MIXTE suit le targetSdk de ses modules
     * Android (cohérence de compilation au sein du projet), même si une
     * plate-forme plus récente est installée.
     */
    @Test
    void projectMixteFollowsTargetSdkOfProject() throws IOException {
        Projects.projectTwoModules(temporary);
        Projects.file(temporary, "forge.json", """
                { "modelVersion": 1,
                  "repositories": [],
                  "modules": [
                    { "name": "core", "type": "java-library" },
                    { "name": "app", "type": "application",
                      "android": { "manifest": "src/main/AndroidManifest.xml",
                                   "res": ["src/main/res"],
                                   "minSdk": 28, "targetSdk": 34,
                                   "namespace": "demo.app" } }
                  ] }
                """);
        Projects.file(temporary, "app/src/main/AndroidManifest.xml", """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest package="demo.app" />
                """);
        Path home = temporary.resolve("engines/0.2.7");
        for (int api : new int[]{34, 35}) {
            Files.createDirectories(home.resolve("components/platform-" + api));
            Files.write(home.resolve("components/platform-" + api + "/android.jar"),
                    new byte[]{0x50, 0x4b, 0x03, 0x04});
        }
        // aapt2 requis par le module application : composant factice.
        Files.createDirectories(home.resolve("components/aapt2-arm64-v8a"));
        Files.writeString(home.resolve("components/aapt2-arm64-v8a/aapt2"),
                "binaire factice");

        String oldJar = System.clearProperty("forge.androidJar");
        String oldAapt2 = System.clearProperty("forge.aapt2");
        try {
            ForgeModel model = ModelCodec.read(temporary);
            List<Task> tasks = JavaPipeline.tasksFor(model, temporary, false,
                    "arm64-v8a", home, true);
            Task compilation = tasks.stream()
                    .filter(task -> task.name().equals("core:compileJava"))
                    .findFirst().orElseThrow();
            assertTrue(compilation.io().inputFiles().stream()
                            .anyMatch(entered -> entered.toString()
                                    .endsWith("components/platform-34/android.jar")),
                    "la bibliothèque compile contre la plate-forme du targetSdk du "
                            + "projet (34), pas la plus haute installée (35)");
        } finally {
            if (oldJar != null) {
                System.setProperty("forge.androidJar", oldJar);
            }
            if (oldAapt2 != null) {
                System.setProperty("forge.aapt2", oldAapt2);
            }
        }
    }

    @Test
    void buildCompleteThenAllUpToDate() throws Exception {
        Projects.projectTwoModules(temporary);
        Recorder events = new Recorder();
        TaskExecutor.BuildResult first = execute(events);

        assertTrue(first.success(), "le premier build doit réussir : "
                + events.logError);
        assertTrue(Files.isRegularFile(temporary.resolve(
                "app/build/libs/app.jar")), "le jar de app doit exister");
        assertTrue(Files.isRegularFile(temporary.resolve(
                "core/build/libs/core.jar")), "le jar de core doit exister");

        events = new Recorder();
        TaskExecutor.BuildResult second = execute(events);
        assertTrue(second.success());
        assertEquals(10, events.tasksPerState(
                jo.forge.api.BuildEvent.TaskState.UP_TO_DATE).size(),
                "le second build sans changement doit tout trouver à jour (les tâches"
                        + " de test comprises, lot L3) : "
                        + events.tasksPerState(
                                jo.forge.api.BuildEvent.TaskState.STARTED));
    }

    @Test
    void modifierHighRelaunchDescendanceNecessary() throws Exception {
        Projects.projectTwoModules(temporary);
        assertTrue(execute(new Recorder()).success(),
                "le premier build doit réussir");

        // Modifier UNE source du module bas de la pile : core:compileJava, core:jar et
        // la compilation descendante se relancent (le classpath de app a changé par
        // CONTENU — sémantique v1 ; l'empreinte d'ABI qui éviterait cette cascade est
        // l'amélioration A-10, non livrée). Le jar de app, lui, reste à jour : ses
        // classes n'ont pas changé.
        Projects.file(temporary, "core/src/main/java/demo/core/Textes.java", """
                package demo.core;

                public final class Textes {
                    private Textes() { }

                    public static String joindre(String sep, String... mots) {
                        return String.join(sep, mots);
                    }

                    public static String crier(String s) { return s.toUpperCase(); }
                }
                """);

        Recorder events = new Recorder();
        TaskExecutor.BuildResult relaunch = execute(events);
        assertTrue(relaunch.success());
        assertEquals(List.of("app:compileJava", "app:compileTestJava", "core:compileJava",
                        "core:compileTestJava", "core:jar", "core:test"),
                sort(events.tasksPerState(
                        jo.forge.api.BuildEvent.TaskState.STARTED)),
                "relancées : la branche basse ET la compilation descendante (classpath"
                        + " changé), avec les tests (lot L3, leur classpath voit les"
                        + " classes) — à jour : " + events.tasksPerState(
                                jo.forge.api.BuildEvent.TaskState.UP_TO_DATE)
                        + " journal : " + events.logError);
    }

    @Test
    void modifierLowNeRelaunchStepHigh() throws Exception {
        Projects.projectTwoModules(temporary);
        assertTrue(execute(new Recorder()).success(),
                "le premier build doit réussir");

        Projects.file(temporary, "app/src/main/java/demo/app/App.java", """
                package demo.app;

                import demo.core.Textes;

                public final class App {
                    private App() { }

                    public static String bienvenue() {
                        return Textes.joindre(" ", "Rebonjour,", "l'exemple !");
                    }
                }
                """);

        Recorder events = new Recorder();
        assertTrue(execute(events).success());
        assertEquals(List.of("app:compileJava", "app:compileTestJava", "app:jar",
                        "app:test"),
                sort(events.tasksPerState(
                        jo.forge.api.BuildEvent.TaskState.STARTED)),
                "le module amont doit rester à jour — les tests du module changé"
                        + " se relancent (lot L3), pas ceux de l'amont");
    }

    @Test
    void jarDeterministicBetweenTwoExecutions() throws Exception {
        Projects.projectTwoModules(temporary);
        assertTrue(execute(new Recorder()).success(),
                "le premier build doit réussir");
        byte[] first = Files.readAllBytes(
                temporary.resolve("app/build/libs/app.jar"));

        // Détruire la sortie (pas l'état) : la tâche jar se relance et doit produire
        // des octets identiques (entrées triées, horodatage fixe, manifeste stable).
        Files.delete(temporary.resolve("app/build/libs/app.jar"));
        Recorder events = new Recorder();
        assertTrue(execute(events).success(), "le second build doit réussir");
        assertTrue(events.tasksPerState(
                jo.forge.api.BuildEvent.TaskState.STARTED).contains("app:jar"));
        byte[] second = Files.readAllBytes(
                temporary.resolve("app/build/libs/app.jar"));
        assertArrayEquals(first, second,
                "le jar doit être reproductible octet par octet");
        assertTrue(MessageDigest.getInstance("SHA-256").digest(first).length > 0);
    }

    @Test
    void errorOfCompilationFailureCleanWithDiagnostic() throws Exception {
        Projects.projectTwoModules(temporary);
        Projects.file(temporary, "app/src/main/java/demo/app/Fautif.java", """
                package demo.app;

                public class Fautif {
                    int calcul() { return inconnu; }
                }
                """);

        Recorder events = new Recorder();
        TaskExecutor.BuildResult failure = execute(events);
        assertTrue(!failure.success(), "le build doit échouer");
        assertEquals("app:compileJava", failure.failedTask());
        assertTrue(events.diagnostics.stream().anyMatch(of ->
                        of.severity() == jo.forge.api.BuildEvent.Severity.ERROR
                                && of.file().endsWith("Fautif.java")),
                "un diagnostic localisé sur Fautif.java doit être émis");
        assertTrue(events.logError.toString().contains("app:compileJava"),
                "le journal doit citer la tâche fautive");
    }

    /**
     * Exécute un build complet du projet temporaire avec empreintes persistantes.
     */
    private TaskExecutor.BuildResult execute(Recorder events) throws IOException {
        ForgeModel model = ModelCodec.read(temporary);
        List<Task> tasks = JavaPipeline.tasksFor(model, temporary);
        TaskGraph graph = TaskGraph.of(tasks);
        ProjectLayout layout = new ProjectLayout(temporary);
        FingerprintStore store = new FingerprintStore(layout.stateDir(),
                temporary, warning -> { });
        TaskExecutor executor = new TaskExecutor(graph, events,
                new jo.forge.engine.tasks.CancellationFlag(), store, 2, temporary);
        return executor.execute();
    }

    /** Trie une liste de chaînes (ordre stable des assertions). */
    private static List<String> sort(List<String> list) {
        return list.stream().sorted().toList();
    }

    /** Enregistreur d'événements pour les assertions — collections CONCURRENTES : le
     * puits est appelé depuis les threads du pool (une carte HashMap/ArrayList
     * partagée perd des événements sous charge — flocon constaté en CI). */
    private static final class Recorder implements TaskExecutor.BuildEvents {

        final Map<jo.forge.api.BuildEvent.TaskState, List<String>> states =
                new java.util.concurrent.ConcurrentHashMap<>();
        final List<jo.forge.engine.diag.Diagnostic> diagnostics =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final StringBuffer logError = new StringBuffer();
        private final java.util.concurrent.atomic.AtomicReference<String> firstFailure =
                new java.util.concurrent.atomic.AtomicReference<>();

        List<String> tasksPerState(jo.forge.api.BuildEvent.TaskState state) {
            return states.getOrDefault(state, List.of());
        }

        @Override
        public String buildId() {
            return "test";
        }

        @Override
        public void taskState(jo.forge.api.BuildEvent.TaskStateEvent event) {
            states.computeIfAbsent(event.state(),
                            k -> new java.util.concurrent.CopyOnWriteArrayList<>())
                    .add(event.taskName());
        }

        @Override
        public void log(jo.forge.api.BuildEvent.LogEvent.LogLevel level, String message) {
            if (level == jo.forge.api.BuildEvent.LogEvent.LogLevel.ERROR) {
                logError.append(message).append('\n');
            }
        }

        @Override
        public void progress(int total, int done) {
        }

        @Override
        public void diagnostic(jo.forge.engine.diag.Diagnostic diagnostic) {
            diagnostics.add(diagnostic);
        }

        @Override
        public void buildFinished(jo.forge.api.BuildEvent.BuildFinished finished) {
        }

        @Override
        public String lastFailure() {
            return firstFailure.get();
        }

        @Override
        public void taskFailed(String taskName) {
            firstFailure.compareAndSet(null, taskName);
        }
    }
}
