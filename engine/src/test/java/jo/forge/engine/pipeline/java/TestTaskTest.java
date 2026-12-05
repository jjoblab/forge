package jo.forge.engine.pipeline.java;

import jo.forge.api.BuildEvent;
import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ModelCodec;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.state.FingerprintStore;
import jo.forge.engine.tasks.CancellationFlag;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.testutil.Projects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du source set de TEST (lot L3, constat F-6) : la tâche concrète
 * {@code <module>:test} compile puis EXÉCUTE réellement les tests — JUnit 4
 * sur le classpath de test résolu depuis Maven Central. Les agrégats
 * {@code test} et {@code build} existent désormais : une vraie tâche les
 * porte.
 */
class TestTaskTest {

    @TempDir
    Path temporary;

    /** Collecteur minimal d'événements. */
    private static final class Recorder implements TaskExecutor.BuildEvents {
        final List<BuildEvent.TaskStateEvent> states =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> log = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> diagnostics = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile BuildEvent.BuildFinished end;
        volatile String firstFailure;

        @Override
        public String buildId() {
            return "b-test";
        }

        @Override
        public void taskState(BuildEvent.TaskStateEvent event) {
            states.add(event);
        }

        @Override
        public void log(BuildEvent.LogEvent.LogLevel level, String message) {
            log.add(level + " " + message);
        }

        @Override
        public void diagnostic(jo.forge.engine.diag.Diagnostic diagnostic) {
            diagnostics.add(diagnostic.message());
        }

        @Override
        public void progress(int totalTasks, int doneTasks) {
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

        boolean taskSucceeded(String name) {
            return states.stream().anyMatch(e -> e.taskName().equals(name)
                    && e.state() == BuildEvent.TaskState.SUCCEEDED);
        }

        boolean didTaskFail(String name) {
            return states.stream().anyMatch(e -> e.taskName().equals(name)
                    && e.state() == BuildEvent.TaskState.FAILED);
        }
    }

    /**
     * Un module avec un test JUnit 4 qui réussit : la tâche {@code test} le
     * compile, l'exécute et réussit — l'agrégat existe, le constat F-6 est
     * fermé.
     */
    @Test
    @Timeout(120)
    void TaskTestExecutesTrueTestJUnit() throws Exception {
        projectWithTest(true);
        Recorder events = new Recorder();
        TaskExecutor.BuildResult result = execute(events);

        assertTrue(result.success(), "le build réussit : " + events.log);
        assertTrue(events.taskSucceeded("core:compileTestJava"),
                "les tests sont compilés : " + events.states);
        assertTrue(events.taskSucceeded("core:test"),
                "les tests sont exécutés : " + events.states);
        assertTrue(events.log.stream().anyMatch(l -> l.contains("1 test(s) exécuté(s)")),
                "le journal dit combien de tests ont tourné : " + events.log);
        // Constat D8 : les résultats partent AUSSI en JUnit XML — un fichier
        // par classe de test, lisible par l'IDE et la CI, à côté du résumé JSON.
        Path xml = temporary.resolve("core/build/test-results/test")
                .resolve("TEST-demo.core.SommeTest.xml");
        assertTrue(java.nio.file.Files.isRegularFile(xml),
                "le JUnit XML de la classe de test existe : " + xml);
        String content = java.nio.file.Files.readString(xml);
        assertTrue(content.contains("<testsuite name=\"demo.core.SommeTest\"")
                        && content.contains("tests=\"1\"") && content.contains("failures=\"0\""),
                "le JUnit XML porte la classe et le décompte : " + content);
        assertTrue(java.nio.file.Files.isRegularFile(temporary
                        .resolve("core/build/test-results/test/results.json")),
                "le résumé JSON reste écrit (entrée d'oracle) : " + events.log);
    }

    /**
     * Un test qui ÉCHOUE : la tâche échoue, le build échoue, et le message
     * du test fautif part par la VOIE UNIQUE du diagnostic structuré (constat
     * §4 : le doublon logger().error() est supprimé — la console rend le
     * diagnostic, l'éditeur saute à l'échec, la trace garde tout).
     */
    @Test
    @Timeout(120)
    void aFailingTestFailsTheTask() throws Exception {
        projectWithTest(false);
        Recorder events = new Recorder();
        TaskExecutor.BuildResult result = execute(events);

        assertFalse(result.success(), "le build échoue : le test a échoué — journal : "
                + events.log);
        assertTrue(events.didTaskFail("core:test"),
                "la tâche test échoue : " + events.states);
        assertTrue(events.log.stream()
                        .anyMatch(l -> l.contains("Échec de core:test")),
                "le message d'échec cite la tâche : " + events.log);
        assertTrue(events.diagnostics.stream().anyMatch(d -> d.contains("échéance")),
                "le nom du test fautif apparaît dans les diagnostics : "
                        + events.diagnostics);
        assertTrue(events.log.stream().noneMatch(l -> l.contains("échéance")),
                "plus de doublon : le test fautif ne revient pas dans le journal : "
                        + events.log);
    }

    /** Un projet d'un module java-library avec un test JUnit 4 (réseau requis). */
    private void projectWithTest(boolean success) throws IOException {
        Projects.file(temporary, "forge.json", """
                {
                  "modelVersion": 1,
                  "repositories": ["https://repo.maven.apache.org/maven2"],
                  "modules": [{
                    "name": "core",
                    "type": "java-library",
                    "dependencies": [],
                    "testDependencies": [
                      {"maven": "junit:junit:4.13.2"}
                    ]
                  }]
                }
                """);
        Projects.file(temporary, "core/src/main/java/demo/core/Somme.java", """
                package demo.core;

                public final class Somme {
                    private Somme() { }

                    public static int de(int a, int b) {
                        return a + b;
                    }
                }
                """);
        Projects.file(temporary, "core/src/test/java/demo/core/SommeTest.java",
                """
                package demo.core;

                import org.junit.Test;
                import static org.junit.Assert.assertEquals;

                public final class SommeTest {
                    @Test
                    public void léchéance() {
                        assertEquals(%d, Somme.de(2, 3));
                    }
                }
                """.formatted(success ? 5 : 6));
    }

    private TaskExecutor.BuildResult execute(Recorder events) throws IOException {
        ForgeModel model = ModelCodec.read(temporary);
        List<Task> tasks = JavaPipeline.tasksFor(model, temporary);
        TaskGraph graph = TaskGraph.of(tasks);
        ProjectLayout layout = new ProjectLayout(temporary);
        FingerprintStore store = new FingerprintStore(layout.stateDir(),
                temporary, warning -> { });
        TaskExecutor executor = new TaskExecutor(graph, events,
                new CancellationFlag(), store, 2, temporary);
        return executor.execute();
    }
}
