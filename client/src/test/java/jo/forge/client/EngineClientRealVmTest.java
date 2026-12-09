package jo.forge.client;

import jo.forge.api.BuildEvent;
import jo.forge.api.BuildOptions;
import jo.forge.api.BuildRequest;
import jo.forge.api.BuildStarted;
import jo.forge.api.Cancelled;
import jo.forge.api.EngineState;
import jo.forge.api.Status;
import jo.forge.api.TaskDescription;
import jo.forge.api.TasksResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test d'intégration de l'étape 2 : le moteur factice tourne dans un VRAI processus
 * séparé ({@code java}), lancé par le client exactement comme sur appareil
 * ({@code app_process}). Valide la poignée de main, le ping, l'état, les builds
 * scriptés, l'annulation et l'arrêt — de bout en bout à travers le canal stdio.
 */
class EngineClientRealVmTest {

    /** Classpath courant du test : contient les classes api, client et engine. */
    private static String classpath() {
        return System.getProperty("java.class.path");
    }

    private static VmSpec engineFake() {
        // --fake : moteur scripté de l'étape 2 (le défaut est le vrai moteur, étape 8).
        return new VmSpec(List.of(classpath()),
                "jo.forge.engine.bootstrap.EngineMain", 256, List.of("--fake"));
    }

    private static BuildRequest request(String buildId) {
        return new BuildRequest(buildId, "/projets/demo",
                new BuildOptions(2, false, false, false, 4096, "x86_64"));
    }

    @Test
    @Timeout(60)
    void handshakeOfMainPingState() throws Exception {
        EngineClient client = EngineClient.launch(new JavaVmLauncher(), engineFake(),
                "0.1.0-test", event -> { }, () -> { });

        assertEquals(jo.forge.engine.bootstrap.FakeEngineServer.ENGINE_VERSION,
                client.hello().engineVersion());

        long pong = client.ping().get(10, TimeUnit.SECONDS);
        assertTrue(pong > 0, "l'horodatage du pong doit être positif");

        Status state = client.status().get(10, TimeUnit.SECONDS);
        assertEquals(EngineState.IDLE, state.state());
        assertTrue(state.capabilities().contains("fake-build"));

        client.shutdown().get(10, TimeUnit.SECONDS);
        int exited = client.awaitExit();
        assertEquals(0, exited, "le moteur factice doit s'arrêter proprement (code 0)");
    }

    @Test
    @Timeout(60)
    void directoryOfTasksOfEndInEnd() throws Exception {
        // Protocole 5-6 (D-22/D-23) : TASKS_REQUEST part du client, la réponse
        // TASKS revient décodée — le moteur (factice, en VRAI processus séparé,
        // délégué au vrai compositeur) est la source de vérité du répertoire,
        // la coquille affiche.
        EngineClient client = EngineClient.launch(new JavaVmLauncher(), engineFake(),
                "0.1.0-test", event -> { }, () -> { });
        assertTrue(client.protocolVersion() >= 5,
                "le moteur factice doit négocier le protocole 5");

        TasksResponse directory = client.tasks("/projets/demo").get(10, TimeUnit.SECONDS);
        assertEquals("/projets/demo", directory.projectRoot());
        List<String> names = directory.tasks().stream()
                .map(TaskDescription::name).toList();
        // D-44 + les tâches d'aide (protocole 17) : le répertoire du moteur
        // compositeur liste AUSSI les rapports d'aide (help, tasks, projects,
        // properties, dependencies) — c'est lui la source de vérité.
        assertEquals(List.of("app:compileJava", "app:jar", "app:resolveDependencies",
                "assemble", "build", "classes", "help", "tasks", "projects",
                "properties", "dependencies", "clean"), names);
        TaskDescription assemble = directory.tasks().stream()
                .filter(t -> t.name().equals("assemble")).findFirst().orElseThrow();
        assertTrue(assemble.lifecycle(), "le cycle de vie est marqué honnêtement");
        assertEquals(List.of("app:jar"), assemble.dependencies());
        TaskDescription build = directory.tasks().stream()
                .filter(t -> t.name().equals("build")).findFirst().orElseThrow();
        assertEquals(assemble.dependencies(), build.dependencies(),
                "build, l'alias honnête : sans vérification il vaut assemble");

        // Protocole 6 (D-23) : le sous-ensemble de modules — la vue de app
        // (l'équivalent de gradlew :app:tasks) et ses agrégats propres.
        TasksResponse view = client.tasks("/projets/demo", List.of("app"))
                .get(10, TimeUnit.SECONDS);
        // D-44 : l'ordre du module suit le tri du répertoire du moteur
        // (compileJava avant jar, comme la sortie réelle du compositeur).
        assertEquals(List.of("app:compileJava", "app:jar", "app:resolveDependencies",
                "app:assemble", "app:classes", "app:clean"),
                view.tasks().stream().map(TaskDescription::name).toList(),
                "la vue sous-ensemble expose les agrégats du module (classes "
                        + "compris — rapport appareil v0.4.12)");

        client.shutdown().get(10, TimeUnit.SECONDS);
        assertEquals(0, client.awaitExit());
    }

    @Test
    @Timeout(60)
    void buildSucceededWithEvents() throws Exception {
        List<BuildEvent> events = new CopyOnWriteArrayList<>();
        CompletableFuture<BuildEvent.BuildFinished> end = new CompletableFuture<>();
        EngineClient client = EngineClient.launch(new JavaVmLauncher(), engineFake(),
                "0.1.0-test",
                event -> {
                    events.add(event);
                    if (event instanceof BuildEvent.BuildFinished buildEnd) {
                        end.complete(buildEnd);
                    }
                },
                () -> { });

        BuildStarted startup = client.startBuild(request("build-ok"))
                .get(10, TimeUnit.SECONDS);
        assertEquals("build-ok", startup.buildId());

        BuildEvent.BuildFinished endBuild = end.get(30, TimeUnit.SECONDS);
        assertTrue(endBuild.success(), "le build factice doit réussir");

        assertTrue(events.stream().anyMatch(e ->
                        e instanceof BuildEvent.LogEvent), "au moins un journal attendu");
        assertTrue(events.stream().anyMatch(e ->
                        e instanceof BuildEvent.TaskStateEvent t
                                && t.state() == jo.forge.api.BuildEvent.TaskState.SUCCEEDED),
                "au moins une tâche réussie attendue");
        assertEquals("build-ok", events.get(0).buildId());

        client.shutdown().get(10, TimeUnit.SECONDS);
        assertEquals(0, client.awaitExit());
    }

    @Test
    @Timeout(60)
    void buildFailsWithDiagnosticAndTaskFaulty() throws Exception {
        CompletableFuture<BuildEvent.BuildFinished> end = new CompletableFuture<>();
        EngineClient client = EngineClient.launch(new JavaVmLauncher(), engineFake(),
                "0.1.0-test",
                event -> {
                    if (event instanceof BuildEvent.BuildFinished buildEnd) {
                        end.complete(buildEnd);
                    }
                },
                () -> { });

        client.startBuild(request("fail-9")).get(10, TimeUnit.SECONDS);
        BuildEvent.BuildFinished endBuild = end.get(30, TimeUnit.SECONDS);

        assertTrue(!endBuild.success());
        assertEquals("demo:compile", endBuild.failedTask());

        client.shutdown().get(10, TimeUnit.SECONDS);
        assertEquals(0, client.awaitExit());
    }

    @Test
    @Timeout(60)
    void cancellationBuildLongThenStop() throws Exception {
        CountDownLatch taskDemarree = new CountDownLatch(1);
        CompletableFuture<Cancelled> acked = new CompletableFuture<>();
        EngineClient client = EngineClient.launch(new JavaVmLauncher(), engineFake(),
                "0.1.0-test",
                event -> {
                    if (event instanceof BuildEvent.TaskStateEvent) {
                        taskDemarree.countDown();
                    }
                },
                () -> { });

        client.startBuild(request("slow-1")).get(10, TimeUnit.SECONDS);
        assertTrue(taskDemarree.await(10, TimeUnit.SECONDS),
                "la tâche du build lent doit démarrer");

        client.cancel("slow-1").whenComplete((result, error) -> {
            if (error == null) {
                acked.complete(result);
            } else {
                acked.completeExceptionally(error);
            }
        });
        Cancelled cancellation = acked.get(30, TimeUnit.SECONDS);
        assertEquals("slow-1", cancellation.buildId());
        assertTrue(cancellation.wasRunning());

        client.shutdown().get(10, TimeUnit.SECONDS);
        assertEquals(0, client.awaitExit());
    }

    @Test
    @Timeout(60)
    void diedOfEngineReported() throws Exception {
        CompletableFuture<Boolean> died = new CompletableFuture<>();
        EngineClient client = EngineClient.launch(new JavaVmLauncher(), engineFake(),
                "0.1.0-test", event -> { }, () -> died.complete(true));

        client.kill();
        assertTrue(died.get(15, TimeUnit.SECONDS), "la mort du moteur doit être signalée");
    }

    @Test
    @Timeout(60)
    void mainNotFoundFailureClean() {
        VmSpec specInvalid = new VmSpec(List.of(classpath()),
                "jo.forge.engine.bootstrap.ClasseInexistante", 256, List.of());
        EngineConnection.EngineConnectionException error = assertThrows(
                EngineConnection.EngineConnectionException.class,
                () -> EngineClient.launch(new JavaVmLauncher(), specInvalid,
                        "0.1.0-test", event -> { }, () -> { }));
        assertTrue(error.getMessage() != null && !error.getMessage().isBlank(),
                "l'échec doit porter un message");
    }

    /**
     * Constat M-3 : une exception levée par le rappel d'événements de la coquille
     * était lue comme une COUPURE du canal — toutes les requêtes en attente
     * échouaient et un moteur sain était déclaré mort. Elle est désormais isolée :
     * journalisée dans le journal du moteur, le canal et le build continuent.
     */
    @Test
    @Timeout(60)
    void fauteOfReminderNEffondreStepChannel() throws Exception {
        List<BuildEvent> events = new CopyOnWriteArrayList<>();
        CompletableFuture<BuildEvent.BuildFinished> end = new CompletableFuture<>();
        CompletableFuture<Boolean> died = new CompletableFuture<>();
        EngineClient client = EngineClient.launch(new JavaVmLauncher(), engineFake(),
                "0.1.0-test",
                event -> {
                    // Capturé PUIS faute volontaire : la coquille plante en pleine
                    // réception, à chaque événement.
                    events.add(event);
                    if (event instanceof BuildEvent.BuildFinished buildEnd) {
                        end.complete(buildEnd);
                    }
                    throw new IllegalStateException("faute volontaire du rappel");
                },
                () -> died.complete(true));

        client.startBuild(request("build-ok")).get(10, TimeUnit.SECONDS);
        BuildEvent.BuildFinished endBuild = end.get(30, TimeUnit.SECONDS);
        assertTrue(endBuild.success(), "le build factice doit réussir malgré la coquille");

        // Le canal a survécu à toutes les fautes du rappel : la sonde passe.
        long pong = client.ping().get(10, TimeUnit.SECONDS);
        assertTrue(pong > 0, "le canal doit être intact après les fautes du rappel");
        assertFalse(died.isDone(), "un moteur sain ne doit pas être déclaré mort");

        assertTrue(client.logErrors().stream()
                        .anyMatch(l -> l.contains("Rappel d'événement en échec")),
                "la faute du rappel doit être journalisée : "
                        + client.logErrors());

        client.shutdown().get(10, TimeUnit.SECONDS);
        assertEquals(0, client.awaitExit(), "arrêt propre : le canal était intact");
    }

    /**
     * Constat M-3 : après la mort du moteur, une requête échoue IMMÉDIATEMENT avec
     * un message clair — elle ne s'inscrit plus pour une réponse qui ne viendra
     * jamais.
     */
    @Test
    @Timeout(60)
    void requestAfterDiedFailsImmediately() throws Exception {
        CompletableFuture<Boolean> died = new CompletableFuture<>();
        EngineClient client = EngineClient.launch(new JavaVmLauncher(), engineFake(),
                "0.1.0-test", event -> { }, () -> died.complete(true));

        client.kill();
        assertTrue(died.get(15, TimeUnit.SECONDS), "la mort du moteur doit être signalée");

        long start = System.currentTimeMillis();
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> client.ping().get(5, TimeUnit.SECONDS));
        long duration = System.currentTimeMillis() - start;
        assertTrue(duration < 5000,
                "l'échec doit être immédiat, pas attendu (durée : " + duration + " ms)");
        assertInstanceOf(EngineConnection.EngineConnectionException.class, failure.getCause());
        assertTrue(failure.getCause().getMessage().contains("déjà fermé"),
                "le message doit dire le canal fermé : " + failure.getCause().getMessage());
    }
}
