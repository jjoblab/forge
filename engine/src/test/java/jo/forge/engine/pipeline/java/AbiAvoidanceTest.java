package jo.forge.engine.pipeline.java;

import jo.forge.api.BuildEvent;
import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ModelCodec;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.state.FingerprintStore;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.testutil.Projects;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Les CRITÈRES D'ACCEPTATION du chantier 3 (l'évitement de compilation entre
 * modules), exécutés par le VRAI moteur (oracle, graphe, tâches) :
 *
 * <ul>
 *   <li><b>S3</b> (corps de méthode chez le frère) : les tâches de
 *       compilation du CONSOMMATEUR sont À JOUR — seul le frère recompile,
 *       puis le dex et l'empaquetage (la feuille de route le demande
 *       exactement ainsi) ;</li>
 *   <li><b>S5</b> (signature publique, valeur de constante) : le
 *       consommateur EST recompilé — le pacte ne pardonne pas un changement
 *       d'ABI ;</li>
 *   <li><b>Kotlin inline</b> : le corps d'une fonction {@code inline}
 *       publique du frère RECOMPILE le consommateur (le corps se recopie
 *       chez l'appelant — le critère explicite du chantier 3).</li>
 * </ul>
 */
class AbiAvoidanceTest {

    @TempDir
    Path temporary;

    /**
     * S3 : un corps de méthode touché dans {@code core} — les compilations
     * de {@code app} restent À JOUR.
     */
    @Test
    void bodyChangeSparesTheConsumer() throws Exception {
        Path project = projectJava();
        writeCore("public int valeur() { return 1; }");
        writeApp("public int plafond() { return new Autil().valeur() * 2; }");
        Map<String, BuildEvent.TaskState> first = run(project);
        assertEquals(BuildEvent.TaskState.SUCCEEDED, first.get("core:compileJava"),
                "le premier build compile core : " + first);
        assertEquals(BuildEvent.TaskState.SUCCEEDED, first.get("app:compileJava"),
                "le premier build compile app : " + first);
        assertTrue(Files.isRegularFile(new ProjectLayout(project)
                        .moduleAbiFile("core")),
                "l'empreinte d'ABI de core existe (le pacte est posé)");

        // S3 : le CORPS de la méthode change — l'ABI non.
        writeCore("public int valeur() { return 2; }");
        Map<String, BuildEvent.TaskState> second = run(project);
        assertEquals(BuildEvent.TaskState.SUCCEEDED, second.get("core:compileJava"),
                "le frère recompile (son corps a changé) : " + second);
        assertEquals(BuildEvent.TaskState.UP_TO_DATE, second.get("app:compileJava"),
                "le consommateur reste À JOUR — l'ABI du frère n'a pas changé : "
                        + second);
    }

    /**
     * S5 : une signature publique changée dans {@code core} — le
     * consommateur est recompilé.
     */
    @Test
    void signatureChangeWakesTheConsumer() throws Exception {
        Path project = projectJava();
        writeCore("public int valeur() { return 1; }");
        writeApp("public int plafond() { return new Autil().valeur() * 2; }");
        run(project);

        // S5 : la SIGNATURE change (un paramètre) — le consommateur adapte sa
        // source (le geste du développeur réel) et EST recompilé.
        writeCore("public int valeur(int base) { return base + 1; }");
        writeApp("public int plafond() { return new Autil().valeur(3) * 2; }");
        Map<String, BuildEvent.TaskState> second = run(project);
        assertEquals(BuildEvent.TaskState.SUCCEEDED, second.get("core:compileJava"),
                "le frère recompile : " + second);
        assertEquals(BuildEvent.TaskState.SUCCEEDED, second.get("app:compileJava"),
                "le consommateur est RECOMPILÉ — l'ABI du frère a changé : "
                        + second);
    }

    /**
     * Le piège du chantier 2.A, VU DU CONSOMMATEUR : la VALEUR d'une
     * constante de compilation changée recompile le consommateur (ECJ inline
     * la valeur chez lui).
     */
    @Test
    void constantValueChangeWakesTheConsumer() throws Exception {
        Path project = projectJava();
        writeCore("public static final int MAX = 10;\n"
                + "    public int dansMax(int x) { return x % MAX; }");
        writeApp("public int plafond() { return Autil.MAX * 2; }");
        run(project);

        writeCore("public static final int MAX = 11;\n"
                + "    public int dansMax(int x) { return x % MAX; }");
        Map<String, BuildEvent.TaskState> second = run(project);
        assertEquals(BuildEvent.TaskState.SUCCEEDED, second.get("core:compileJava"),
                "le frère recompile (sa constante a changé) : " + second);
        assertEquals(BuildEvent.TaskState.SUCCEEDED, second.get("app:compileJava"),
                "le consommateur est RECOMPILÉ — la constante inline a changé : "
                        + second);
    }

    /**
     * Le critère Kotlin EXPLICITE : le corps d'une fonction {@code inline}
     * publique du frère recompile le consommateur (le corps se recopie chez
     * l'appelant).
     */
    @Test
    void inlineBodyChangeWakesTheKotlinConsumer() throws Exception {
        Assumptions.assumeTrue(KotlinCompiler.available(),
                "kotlinc absent du classpath");
        Path project = projectKotlin();
        writeCoreKt("inline fun salut(): String = \"corps\"");
        writeAppKt("fun accueil(): String = salut()");
        Map<String, BuildEvent.TaskState> first = run(project);
        assertEquals(BuildEvent.TaskState.SUCCEEDED,
                first.get("corekt:compileKotlin"),
                "le premier build compile le frère Kotlin : " + first);
        assertEquals(BuildEvent.TaskState.SUCCEEDED,
                first.get("appkt:compileKotlin"),
                "le premier build compile le consommateur : " + first);

        // Le CORPS de l'inline change — l'ABI du frère Kotlin change avec.
        writeCoreKt("inline fun salut(): String = \"corps autre\"");
        Map<String, BuildEvent.TaskState> second = run(project);
        assertEquals(BuildEvent.TaskState.SUCCEEDED,
                second.get("appkt:compileKotlin"),
                "le consommateur Kotlin est RECOMPILÉ — le corps de l'inline "
                        + "du frère a changé (recopié chez l'appelant) : " + second);
    }

    // ---- Harnais ---------------------------------------------------------------

    /** Le projet Java du S3/S5 : core et son consommateur app. */
    private Path projectJava() throws IOException {
        Path project = temporary.resolve("java");
        Projects.file(project, "forge.json", """
                { "modelVersion": 1,
                  "repositories": [],
                  "modules": [
                    { "name": "core", "type": "java-library" },
                    { "name": "app", "type": "java-library",
                      "dependencies": [ { "project": "core", "scope": "api" } ] }
                  ] }
                """);
        return project;
    }

    /** Le projet Kotlin du critère inline : corekt et son consommateur appkt. */
    private Path projectKotlin() throws IOException {
        Path project = temporary.resolve("kotlin");
        Projects.file(project, "forge.json", """
                { "modelVersion": 1,
                  "repositories": [],
                  "modules": [
                    { "name": "corekt", "type": "java-library",
                      "language": "kotlin" },
                    { "name": "appkt", "type": "java-library",
                      "language": "kotlin",
                      "dependencies": [ { "project": "corekt", "scope": "api" } ] }
                  ] }
                """);
        return project;
    }

    private void writeCore(String body) throws IOException {
        Projects.file(temporary.resolve("java"),
                "core/src/main/java/demo/Autil.java",
                "package demo;\n\npublic class Autil {\n    " + body
                        + "\n}\n");
    }

    private void writeApp(String body) throws IOException {
        Projects.file(temporary.resolve("java"),
                "app/src/main/java/demo/App.java",
                "package demo;\n\npublic class App {\n    " + body
                        + "\n}\n");
    }

    private void writeCoreKt(String body) throws IOException {
        Projects.file(temporary.resolve("kotlin"),
                "corekt/src/main/kotlin/demo/Salut.kt",
                "package demo\n\n" + body + "\n");
    }

    private void writeAppKt(String body) throws IOException {
        Projects.file(temporary.resolve("kotlin"),
                "appkt/src/main/kotlin/demo/Accueil.kt",
                "package demo\n\n" + body + "\n");
    }

    /** Exécute le build du projet (le vrai moteur) et rend l'état FINAL de
     * chaque tâche (SUCCEEDED, UP_TO_DATE, FAILED…). */
    private Map<String, BuildEvent.TaskState> run(Path project)
            throws IOException {
        ForgeModel model = ModelCodec.read(project);
        List<Task> tasks = JavaPipeline.tasksFor(model, project);
        TaskGraph graph = TaskGraph.of(tasks);
        ProjectLayout layout = new ProjectLayout(project);
        FingerprintStore store = new FingerprintStore(layout.stateDir(),
                project, warning -> { });
        Recorder recorder = new Recorder();
        TaskExecutor executor = new TaskExecutor(graph, recorder,
                new jo.forge.engine.tasks.CancellationFlag(), store, 2, project);
        TaskExecutor.BuildResult result = executor.execute();
        assertTrue(result.success(), "le build réussit : " + recorder.error);
        return recorder.states;
    }

    /** Le journal d'un build : l'état final de chaque tâche, les erreurs. */
    private static final class Recorder implements TaskExecutor.BuildEvents {

        private final String buildId = "b-" + java.util.UUID.randomUUID();
        private final Map<String, BuildEvent.TaskState> states =
                new ConcurrentHashMap<>();
        private final StringBuffer error = new StringBuffer();

        @Override
        public String buildId() {
            return buildId;
        }

        @Override
        public void taskState(BuildEvent.TaskStateEvent event) {
            states.put(event.taskName(), event.state());
            if (event.state() == BuildEvent.TaskState.FAILED) {
                error.append("tâche échouée : ").append(event.taskName())
                        .append('\n');
            }
        }

        @Override
        public void log(BuildEvent.LogEvent.LogLevel level, String message) {
            if (message != null && (level == BuildEvent.LogEvent.LogLevel.ERROR
                    || level == BuildEvent.LogEvent.LogLevel.WARN)) {
                error.append(message).append('\n');
            }
        }

        @Override
        public void progress(int total, int done) {
        }

        @Override
        public void buildFinished(BuildEvent.BuildFinished end) {
            if (!end.success()) {
                error.append("build échoué");
            }
        }

        @Override
        public String lastFailure() {
            return null;
        }

        @Override
        public void taskFailed(String taskName) {
        }

        @Override
        public void diagnostic(jo.forge.engine.diag.Diagnostic diagnostic) {
        }

        @Override
        public void taskCounters(String taskName, Map<String, Long> counters) {
        }
    }
}
