package jo.forge.engine.exec;

import jo.forge.api.BuildEvent;
import jo.forge.engine.deps.Coordinate;
import jo.forge.engine.deps.DependencyResolver;
import jo.forge.engine.deps.DownloadProgress;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ModelCodec;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.pipeline.java.JavaPipeline;
import jo.forge.engine.pipeline.java.ResolveDependenciesTask;
import jo.forge.engine.state.FingerprintStore;
import jo.forge.engine.tasks.CancellationFlag;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskLogger;
import jo.forge.engine.testutil.LocalRepository;
import jo.forge.engine.testutil.Projects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contrat de l'ARBRE D'OPÉRATIONS (protocole 12, §10 du rapport d'analyse —
 * constats B7, B8, B9, B11) : le moteur expose un arbre typé
 * {@code BUILD → TASK → RESOLVE → DOWNLOAD} où tout début a EXACTEMENT une
 * issue, la progression est cadencée dans le temps (250 ms, pas 30 s), les
 * redirections HTTPS sont suivies (jamais dégradées) et une coupure transitoire
 * se réessaie.
 */
class OperationTreeTest {

    @TempDir
    Path temporary;

    /** Collecteur qui enregistre les opérations ET les téléchargements dérivés. */
    private static final class Recorder implements TaskExecutor.BuildEvents {

        final List<BuildEvent.OperationEvent> operations =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<BuildEvent.DownloadEvent> downloads =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> log = new java.util.concurrent.CopyOnWriteArrayList<>();
        private volatile String firstFailure;

        @Override
        public String buildId() {
            return "b-arbre";
        }

        @Override
        public void taskState(BuildEvent.TaskStateEvent event) {
        }

        @Override
        public void log(BuildEvent.LogEvent.LogLevel level, String message) {
            log.add(level + " " + message);
        }

        @Override
        public void progress(int totalTasks, int doneTasks) {
        }

        @Override
        public void buildFinished(BuildEvent.BuildFinished finished) {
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
        public void download(BuildEvent.DownloadEvent event) {
            downloads.add(event);
        }

        @Override
        public void operation(BuildEvent.OperationEvent operation) {
            operations.add(operation);
        }

        List<BuildEvent.OperationStarted> started() {
            return operations.stream()
                    .filter(event -> event instanceof BuildEvent.OperationStarted)
                    .map(event -> (BuildEvent.OperationStarted) event)
                    .toList();
        }

        List<BuildEvent.OperationFinished> finished() {
            return operations.stream()
                    .filter(event -> event instanceof BuildEvent.OperationFinished)
                    .map(event -> (BuildEvent.OperationFinished) event)
                    .toList();
        }

        List<BuildEvent.OperationProgress> progressed() {
            return operations.stream()
                    .filter(event -> event instanceof BuildEvent.OperationProgress)
                    .map(event -> (BuildEvent.OperationProgress) event)
                    .toList();
        }
    }

    /**
     * Règles 1 et 3 du contrat, sur un VRAI build : la résolution d'une
     * dépendance construit l'arbre {@code TÂCHE → RÉSOLUTION → TÉLÉCHARGEMENT}
     * — chaque opération identifiée, rattache son parent, et TOUT début a
     * exactement UNE issue. Le {@code DownloadEvent} historique continue d'être
     * dérivé des mêmes opérations (compatibilité des coquilles anciennes).
     */
    @Test
    @Timeout(120)
    void resolutionBuildsTreeTaskResolveDownload() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate lib = new Coordinate("demo", "lib-a", "1.0");
            repository.publishPom(lib, pomOf("demo", "lib-a", "1.0"));
            repository.publishJar(lib, new byte[] {1, 2, 3});
            projectWithDependency(repository.url());

            Recorder events = new Recorder();
            TaskExecutor.BuildResult result = execute(events);

            assertTrue(result.success(), "le build réussit : " + events.log);
            // La TÂCHE a une opération...
            BuildEvent.OperationStarted task = events.started().stream()
                    .filter(start -> start.kind() == BuildEvent.OperationKind.TASK)
                    .findFirst().orElse(null);
            assertNotNull(task, "la tâche rejoint l'arbre : " + events.operations);
            assertEquals("core:resolveDependencies", task.label());
            // ...la RÉSOLUTION s'y rattache (B7 : la marche du graphe est visible)...
            BuildEvent.OperationStarted resolve = events.started().stream()
                    .filter(start -> start.kind() == BuildEvent.OperationKind.RESOLVE)
                    .findFirst().orElse(null);
            assertNotNull(resolve, "la résolution rejoint l'arbre : "
                    + events.operations);
            assertEquals(task.id(), resolve.parentId(),
                    "la résolution est ENFANT de la tâche");
            assertEquals("core:resolveDependencies", resolve.taskName());
            // ...et le TÉLÉCHARGEMENT se rattache à la résolution.
            BuildEvent.OperationStarted download = events.started().stream()
                    .filter(start -> start.kind() == BuildEvent.OperationKind.DOWNLOAD)
                    .findFirst().orElse(null);
            assertNotNull(download, "le téléchargement rejoint l'arbre : "
                    + events.operations);
            assertEquals(resolve.id(), download.parentId(),
                    "le téléchargement est ENFANT de la résolution");
            // Règle 1 : tout début a EXACTEMENT une issue.
            List<Long> opened = events.started().stream()
                    .map(BuildEvent.OperationStarted::id).toList();
            List<Long> closed = events.finished().stream()
                    .map(BuildEvent.OperationFinished::id).toList();
            assertEquals(opened.size(), closed.size(),
                    "tout début a une issue : ouverts=" + opened
                            + " clos=" + closed);
            assertEquals(new HashMap<>(events.finished().stream().collect(
                            java.util.stream.Collectors.toMap(
                                    BuildEvent.OperationFinished::id,
                                    finish -> finish))).size(),
                    closed.size(), "aucune issue en double");
            // Le téléchargement historique est TOUJOURS dérivé (compatibilité).
            assertFalse(events.downloads.isEmpty(),
                    "le DownloadEvent historique continue d'être servi : "
                            + events.operations);
            // La progression du téléchargement se compte en OCTETS.
            assertTrue(events.progressed().stream().anyMatch(progress ->
                            progress.unit() == BuildEvent.ProgressUnit.BYTES),
                    "la progression d'un téléchargement est en octets : "
                            + events.progressed());
        }
    }

    /**
     * Constat B8 : la progression d'une tâche part EN CONTINU (au plus toutes
     * les 250 ms) au lieu d'attendre la pulsation de 30 s — et la DERNIÈRE
     * valeur part toujours avant l'issue (règle 2).
     */
    @Test
    @Timeout(60)
    void taskProgressFlowsContinuousAndClosesWithFinalValue() throws Exception {
        Task counting = new Task() {
            @Override
            public String name() {
                return "alpha:counting";
            }

            @Override
            public List<String> dependencies() {
                return List.of();
            }

            @Override
            public void execute(TaskContext context) throws Exception {
                // Rafale : 20 messages en 400 ms — la cadence doit BORNER
                // (jamais 20 événements), pas étouffer (au moins 1).
                for (int step = 1; step <= 20; step++) {
                    context.progress("étape " + step);
                    Thread.sleep(20);
                }
                Thread.sleep(300);
                context.progress("étape finale");
            }
        };
        Recorder events = new Recorder();
        TaskExecutor executor = new TaskExecutor(TaskGraph.of(List.of(counting)),
                events, new CancellationFlag(),
                new FingerprintStore(temporary.resolve(".forge/state"), temporary,
                        warning -> { }),
                1, temporary);
        TaskExecutor.BuildResult result = executor.execute();

        assertTrue(result.success(), "le build réussit : " + events.log);
        List<BuildEvent.OperationProgress> progressed = events.progressed();
        // La cadence borne : 20 rafales + 300 ms + la finale ≈ 700 ms de tâche
        // → au moins 1, jamais la rafale entière.
        assertFalse(progressed.isEmpty(),
                "la progression part en continu (B8) : " + events.operations);
        assertTrue(progressed.size() < 20,
                "la cadence de 250 ms BORNE la rafale : " + progressed.size());
        // Règle 2 : la DERNIÈRE valeur précède l'issue — « étape finale » part
        // même si la rafale vient de passer.
        BuildEvent.OperationProgress last = progressed.get(progressed.size() - 1);
        assertEquals("étape finale", last.message(),
                "la dernière progression part avant l'issue : " + progressed);
        BuildEvent.OperationFinished closed = events.finished().stream()
                .filter(finish -> finish.outcome() == BuildEvent.OperationOutcome.SUCCESS)
                .findFirst().orElse(null);
        assertNotNull(closed, "l'issue de la tâche est un SUCCÈS typé : "
                + events.operations);
        assertEquals("alpha:counting",
                events.started().get(0).label());
    }

    /**
     * Constat B9 : une redirection de dépôt est SUIVIE — un dépôt qui bouge
     * ses artefacts (ou saisi par son URL canonique qui redirige, ex.
     * {@code maven.google.com}) cesse d'échouer sur « HTTP 302 ».
     */
    @Test
    @Timeout(120)
    void redirectIsFollowed() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate lib = new Coordinate("demo", "lib-a", "1.0");
            repository.publishPom(lib, pomOf("demo", "lib-a", "1.0"));
            repository.publishJar(lib, new byte[] {7, 7, 7});
            // Le jar VIT ailleurs : le chemin canonique redirige vers lui.
            String canonical = LocalRepository.path(lib, ".jar");
            String moved = "/moved" + canonical;
            repository.publishFile(moved, new byte[] {7, 7, 7});
            repository.publishFile(moved + ".sha1",
                    sumOf(new byte[] {7, 7, 7}).getBytes());
            repository.publishRedirect(canonical, moved, 301);

            projectWithDependency(repository.url());
            Recorder events = new Recorder();
            TaskExecutor.BuildResult result = execute(events);

            assertTrue(result.success(), "la redirection est suivie : " + events.log);
            assertTrue(repository.requestsFor(moved) >= 1,
                    "l'artefact déplacé a été servi");
            assertTrue(repository.requestsFor(canonical) >= 1,
                    "le chemin canonique a été demandé (puis redirigé)");
        }
    }

    /**
     * Constat B9 (l'envers) : une redirection qui DÉGRADE le transport
     * (HTTPS → HTTP hors boucle locale) est REFUSÉE avec un message qui la
     * nomme — jamais suivie en silence.
     */
    @Test
    @Timeout(120)
    void redirectDowngradingIsRefused() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate lib = new Coordinate("demo", "lib-a", "1.0");
            repository.publishPom(lib, pomOf("demo", "lib-a", "1.0"));
            repository.publishJar(lib, new byte[] {7, 7, 7});
            repository.publishRedirect(LocalRepository.path(lib, ".jar"),
                    "http://elsewhere.example/la-bas.jar", 302);

            projectWithDependency(repository.url());
            Recorder events = new Recorder();
            TaskExecutor.BuildResult result = execute(events);

            assertFalse(result.success(), "la dégradation échoue le build");
            assertTrue(messageRoots(result, events).contains("redirection refusée"),
                    "le refus NOMME la dégradation : " + messagesOf(events));
        }
    }

    /**
     * Constat B11 : une coupure TRANSITOIRE (503) se réessaie — un dépôt qui
     * refuse une fois puis sert ne fait plus échouer le build, et l'essai
     * s'est dit au journal.
     */
    @Test
    @Timeout(120)
    void transientFailureIsRetried() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate lib = new Coordinate("demo", "lib-a", "1.0");
            repository.publishPom(lib, pomOf("demo", "lib-a", "1.0"));
            repository.publishJar(lib, new byte[] {9, 9});
            repository.failFirst(LocalRepository.path(lib, ".jar"), 1, 503);

            projectWithDependency(repository.url());
            Recorder events = new Recorder();
            TaskExecutor.BuildResult result = execute(events);

            assertTrue(result.success(), "le 503 transitoire se réessaie : "
                    + messagesOf(events));
            assertTrue(repository.requestsFor(LocalRepository.path(lib, ".jar")) >= 2,
                    "l'artefact a été redemandé après le refus");
            assertTrue(events.log.stream().anyMatch(line ->
                            line.contains("nouvelle tentative")),
                    "la tentative s'est dite au journal : " + events.log);
        }
    }

    // ---- Montages -----------------------------------------------------------

    /** Un projet d'un module qui dépend d'une coordonnée du dépôt local. */
    private void projectWithDependency(String repository) throws IOException {
        Projects.file(temporary, "forge.json", """
                {
                  "modelVersion": 1,
                  "repositories": ["%s"],
                  "modules": [{
                    "name": "core",
                    "type": "java-library",
                    "dependencies": [
                      {"maven": "demo:lib-a:1.0"}
                    ]
                  }]
                }
                """.formatted(repository));
        Projects.file(temporary, "core/src/main/java/demo/core/Rien.java", """
                package demo.core;

                public final class Rien {
                    private Rien() { }
                }
                """);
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

    /** Les messages du journal + l'échec du résultat (recherche d'une cause). */
    private static String messagesOf(Recorder events) {
        return String.join(" | ", events.log);
    }

    /** Le texte complet des causes d'un échec (le refus y est nommé). */
    private static String messageRoots(TaskExecutor.BuildResult result,
                                       Recorder events) {
        return String.join(" | ", events.log) + " | " + result.failedTask();
    }

    private static String pomOf(String group, String artifact, String version) {
        return "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">"
                + "<modelVersion>4.0.0</modelVersion>"
                + "<groupId>" + group + "</groupId>"
                + "<artifactId>" + artifact + "</artifactId>"
                + "<version>" + version + "</version>"
                + "</project>";
    }

    /** SHA-1 hexadécimal d'un contenu (comme le dépôt le publie). */
    private static String sumOf(byte[] bytes) {
        try {
            byte[] sum = java.security.MessageDigest.getInstance("SHA-1").digest(bytes);
            StringBuilder hex = new StringBuilder(sum.length * 2);
            for (byte octet : sum) {
                hex.append(Character.forDigit((octet >> 4) & 0xF, 16));
                hex.append(Character.forDigit(octet & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
