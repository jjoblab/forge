package jo.forge.client;

import jo.forge.api.WorkspaceAnalyzeKotlin;
import jo.forge.api.WorkspaceClasspathRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * La bibliothèque cliente de l'espace de travail (chantier 8.2) : le pont
 * le consommateur d'espace de travail (pont :forge-bridge, code-lsp historique) consomme {@link EngineClient} — ce test
 * le vérifie de bout en bout contre un moteur factice qui parle le protocole
 * 15 (les cinq demandes, les notifications, le refus franc d'un moteur trop
 * ancien).
 */
class WorkspaceClientTest {

    /** Binaire java courant (le même qui exécute ces tests). */
    private static String java() {
        return ProcessHandle.current().info().command().orElse("java");
    }

    @Test
    @Timeout(60)
    void workspaceRequestsAndNotificationsThroughTheChannel() throws Exception {
        EngineClient client = launchFake("15");
        try {
            assertTrue(client.workspaceAvailable(),
                    "le moteur factice connaît le protocole 15");

            // Le modèle vu par l'éditeur.
            jo.forge.api.WorkspaceModel model = client.workspaceOpen("/projets/demo")
                    .get(10, TimeUnit.SECONDS);
            assertEquals("/projets/demo", model.projectRoot());
            assertEquals(1, model.modules().size());
            assertEquals("app", model.modules().get(0).name());
            assertTrue(model.modules().get(0).android());

            // Le classpath ordonné.
            jo.forge.api.WorkspaceClasspaths classpath = client.workspaceClasspath(
                            "/projets/demo", "app",
                            WorkspaceClasspathRequest.SCOPE_COMPILE)
                    .get(10, TimeUnit.SECONDS);
            assertTrue(classpath.resolved());
            assertEquals(1, classpath.entries().size());
            assertEquals("g:a:1", classpath.entries().get(0).coordinate());

            // Les données Android champ pour champ.
            jo.forge.api.WorkspaceAndroidData android = client.workspaceAndroid(
                            "/projets/demo", "app").get(10, TimeUnit.SECONDS);
            assertEquals("demo.app", android.namespace());
            assertEquals(34, android.compileSdk());
            assertTrue(android.nonTransitiveRClass());

            // La préparation (racines générées).
            jo.forge.api.WorkspacePrepared prepared = client.workspacePrepare(
                            "/projets/demo", null).get(10, TimeUnit.SECONDS);
            assertTrue(prepared.success());
            assertEquals("/build/ksp", prepared.prepared().get(0).ksp());

            // L'analyse Kotlin (la version du document revient).
            jo.forge.api.WorkspaceKotlinAnalysis analysis =
                    client.workspaceAnalyzeKotlin(new WorkspaceAnalyzeKotlin(
                            "/projets/demo", "app", 9L, List.of(), List.of(),
                            List.of())).get(10, TimeUnit.SECONDS);
            assertEquals(9L, analysis.documentVersion());
            assertTrue(analysis.available());
            assertTrue(analysis.warm());

            // Les notifications spontanées du factice sont parties JUSTE APRÈS
            // la négociation, AVANT les abonnements — leur DISTRIBUTION est
            // testée DÉDIÉMENT ci-dessous (abonnement avant la première
            // requête). Ici : au moins la MÉCANIQUE des cinq demandes.
            client.ping().get(10, TimeUnit.SECONDS);
        } finally {
            client.shutdown();
        }
    }

    @Test
    @Timeout(60)
    void workspaceNotificationsReachTheSubscribers() throws Exception {
        EngineClient client = launchFake("15");
        try {
            // L'abonnement AVANT la première requête : les notifications
            // partie juste après la négociation atteignent l'écoute.
            CountDownLatch changedSeen = new CountDownLatch(1);
            CountDownLatch diagnosticsSeen = new CountDownLatch(1);
            AtomicReference<jo.forge.api.WorkspaceChanged> changed =
                    new AtomicReference<>();
            AtomicReference<jo.forge.api.WorkspaceDiagnosticsBuild> build =
                    new AtomicReference<>();
            client.onWorkspaceChanged(notification -> {
                changed.set(notification);
                changedSeen.countDown();
            });
            client.onWorkspaceDiagnostics(notification -> {
                build.set(notification);
                diagnosticsSeen.countDown();
            });
            // N'IMPORTE quelle requête fait vivre le fil lecteur — les
            // notifications sont déjà dans le tuyau.
            client.ping().get(10, TimeUnit.SECONDS);
            assertTrue(changedSeen.await(10, TimeUnit.SECONDS),
                    "la notification de changement arrive à l'écoute");
            assertEquals("app", changed.get().module());
            assertEquals(jo.forge.api.WorkspaceChanged.WHAT_CLASSPATH,
                    changed.get().what());
            assertTrue(diagnosticsSeen.await(10, TimeUnit.SECONDS),
                    "les diagnostics groupés arrivent à l'écoute");
            assertEquals("/projets/demo/app/A.kt", build.get().file());
            assertEquals(1, build.get().diagnostics().size());
        } finally {
            client.shutdown();
        }
    }

    @Test
    @Timeout(60)
    void workspaceRefusedFranklyOnAnOldEngine() throws Exception {
        EngineClient client = launchFake("14");
        try {
            assertFalse(client.workspaceAvailable(),
                    "un moteur de protocole 14 n'a pas l'espace de travail");
            try {
                client.workspaceOpen("/projets/demo").get(10, TimeUnit.SECONDS);
                fail("la demande est refusée AVANT toute trame");
            } catch (java.util.concurrent.ExecutionException expected) {
                assertTrue(expected.getCause() instanceof
                                EngineConnection.EngineConnectionException,
                        "le refus est franc : " + expected.getCause());
                assertTrue(expected.getCause().getMessage().contains("15"),
                        "le message cite le protocole exigé : "
                                + expected.getCause().getMessage());
            }
            try {
                client.workspacePrepare("/projets/demo", null)
                        .get(10, TimeUnit.SECONDS);
                fail("la préparation est refusée aussi");
            } catch (java.util.concurrent.ExecutionException expected) {
                assertTrue(expected.getCause() instanceof
                        EngineConnection.EngineConnectionException);
            }
        } finally {
            client.shutdown();
        }
    }

    /** Lance le moteur factice à la version max annoncée, négociation faite. */
    private EngineClient launchFake(String maxProtocol) throws Exception {
        Process process = new ProcessBuilder(java(), "-cp",
                System.getProperty("java.class.path"),
                "jo.forge.client.fixtures.FakeWorkspaceEngine", maxProtocol)
                .start();
        VmLauncher launcher = new VmLauncher() {
            @Override
            public Process start(VmSpec spec) {
                return process;
            }

            @Override
            public java.util.Map<String, String> environmentFor(VmSpec spec) {
                return java.util.Map.of();
            }

            @Override
            public String describeCommand(VmSpec spec) {
                return "fake-workspace-engine " + maxProtocol;
            }
        };
        return EngineClient.launch(launcher,
                new VmSpec(List.of(), "factice", 256, List.of()),
                "0.1.0-test", event -> { }, () -> { });
    }
}
