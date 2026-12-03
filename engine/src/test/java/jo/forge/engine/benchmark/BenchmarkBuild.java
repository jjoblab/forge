package jo.forge.engine.benchmark;

import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ModelCodec;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.pipeline.java.JavaPipeline;
import jo.forge.engine.state.FingerprintStore;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.testutil.Projects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Benchmark du pipeline Java : build complet contre build incrémental sur un projet
 * multi-modules généré (3 modules, 120 classes), mesures affichées dans le journal de
 * test et consignées dans {@code docs/limites-et-suite.md}.
 *
 * <p>Assertion robuste (pas de seuil temps, instable en CI) : le build incrémental
 * exécute strictement moins de tâches que le complet — la mesure de temps est
 * indicative.</p>
 */
class BenchmarkBuild {

    @TempDir
    Path temporary;

    @Test
    void buildCompleteAgainstBuildIncremental() throws Exception {
        generateProject(temporary, 3, 40);

        Measure complete = execute(temporary, "complet");
        assertTrue(complete.success, "le build complet doit réussir");

        // Un seul fichier modifié, au plus bas de la pile : la branche basse relance.
        Path Source = temporary.resolve("m0/src/main/java/gen/m0/C0.java");
        Projects.file(temporary, "m0/src/main/java/gen/m0/C0.java", """
                package gen.m0;

                public final class C0 {
                    public static int réponse() { return 42; }
                }
                """).toString();
        assertTrue(java.nio.file.Files.exists(Source));

        Measure increment = execute(temporary, "incrémental");
        assertTrue(increment.success, "le build incrémental doit réussir : "
                + logOfLastBuild);

        System.out.println("[benchmark] tâches exécutées : complet="
                + complete.tasksExecuted + "/" + complete.tasksTotal
                + ", incrémental=" + increment.tasksExecuted + "/" + increment.tasksTotal);
        System.out.println("[benchmark] durées : complet=" + complete.durationMs
                + " ms, incrémental=" + increment.durationMs + " ms");

        assertTrue(increment.tasksExecuted < complete.tasksExecuted,
                "le build incrémental doit exécuter moins de tâches ("
                        + increment.tasksExecuted + " < " + complete.tasksExecuted
                        + ")");
    }

    /**
     * Génère un projet en chaîne : m0 ← m1 ← m2, chaque module avec N classes.
     */
    private void generateProject(Path root, int modules, int classes) throws IOException {
        StringBuilder json = new StringBuilder("""
                { "modelVersion": 1,
                  "modules": [
                """);
        for (int m = 0; m < modules; m++) {
            if (m > 0) {
                json.append(",\n");
            }
            json.append("{ \"name\": \"m").append(m)
                    .append("\", \"type\": \"java-library\"");
            if (m > 0) {
                json.append(", \"dependencies\": [ { \"project\": \"m").append(m - 1)
                        .append("\", \"scope\": \"api\" } ]");
            }
            json.append(" }");
        }
        json.append("\n  ]\n}\n");
        Projects.file(root, "forge.json", json.toString());
        for (int m = 0; m < modules; m++) {
            for (int c = 0; c < classes; c++) {
                String name = "C" + c;
                Projects.file(root, "m" + m + "/src/main/java/gen/m" + m + "/"
                                + name + ".java", """
                        package gen.m%d;

                        public final class %s {
                            public static int valeur() { return %d; }
                        }
                        """.formatted(m, name, m * 1000 + c));
            }
        }
    }

    /**
     * Exécute un build et mesure : durée, tâches exécutées (STARTED), total.
     */
    private Measure execute(Path root, String name) throws IOException {
        ForgeModel model = ModelCodec.read(root);
        List<Task> tasks = JavaPipeline.tasksFor(model, root);
        TaskGraph graph = TaskGraph.of(tasks);
        ProjectLayout layout = new ProjectLayout(root);
        FingerprintStore store = new FingerprintStore(layout.stateDir(), root,
                warning -> { });

        AtomicInteger executed = new AtomicInteger();
        Counter counter = new Counter(executed);
        TaskExecutor.BuildResult result = new TaskExecutor(graph,
                counter, new jo.forge.engine.tasks.CancellationFlag(),
                store, 2, root).execute();

        logOfLastBuild = counter.logError + " fin: " + counter.messageEnd
                + " exécutées: " + counter.namesExecuted;
        Measure measure = new Measure();
        measure.success = result.success();
        measure.durationMs = result.durationMs();
        measure.tasksExecuted = executed.get();
        measure.tasksTotal = graph.size();
        System.out.println("[benchmark] " + name + " : " + measure.durationMs + " ms, "
                + measure.tasksExecuted + "/" + measure.tasksTotal
                + " tâches exécutées " + counter.namesExecuted);
        return measure;
    }

    /** Puits d'événements qui compte les tâches réellement exécutées. */
    private static final class Counter implements TaskExecutor.BuildEvents {

        final AtomicInteger executed;
        final List<String> namesExecuted = new java.util.concurrent.CopyOnWriteArrayList<>();
        final StringBuffer logError = new StringBuffer();

        Counter(AtomicInteger executed) {
            this.executed = executed;
        }

        @Override
        public String buildId() {
            return "benchmark";
        }

        @Override
        public void taskState(jo.forge.api.BuildEvent.TaskStateEvent event) {
            if (event.state() == jo.forge.api.BuildEvent.TaskState.STARTED) {
                executed.incrementAndGet();
                namesExecuted.add(event.taskName());
            }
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

        volatile String messageEnd;

        @Override
        public void buildFinished(jo.forge.api.BuildEvent.BuildFinished finished) {
            messageEnd = finished.message() + " [succès=" + finished.success()
                    + ", tâcheFautive=" + finished.failedTask() + "]";
        }

        @Override
        public String lastFailure() {
            return null;
        }

        @Override
        public void taskFailed(String taskName) {
        }
    }

    /** Résultat mesuré d'un build. */
    private static final class Measure {
        boolean success;
        long durationMs;
        int tasksExecuted;
        int tasksTotal;
    }

    /** Journal d'erreurs du dernier build (diagnostic des échecs). */
    private String logOfLastBuild = "";
}
