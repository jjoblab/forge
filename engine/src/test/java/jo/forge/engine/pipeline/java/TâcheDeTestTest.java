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
import jo.forge.engine.testutil.Projets;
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
class TâcheDeTestTest {

    @TempDir
    Path temporaire;

    /** Collecteur minimal d'événements. */
    private static final class Enregistreur implements TaskExecutor.BuildEvents {
        final List<BuildEvent.TaskStateEvent> états =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> journal = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile BuildEvent.BuildFinished fin;
        volatile String premierEchec;

        @Override
        public String buildId() {
            return "b-test";
        }

        @Override
        public void taskState(BuildEvent.TaskStateEvent event) {
            états.add(event);
        }

        @Override
        public void log(BuildEvent.LogEvent.LogLevel level, String message) {
            journal.add(level + " " + message);
        }

        @Override
        public void progress(int totalTasks, int doneTasks) {
        }

        @Override
        public void buildFinished(BuildEvent.BuildFinished finished) {
            this.fin = finished;
        }

        @Override
        public String dernierEchec() {
            return premierEchec;
        }

        @Override
        public void tacheEchouee(String taskName) {
            if (premierEchec == null) {
                premierEchec = taskName;
            }
        }

        boolean tâcheRéussie(String nom) {
            return états.stream().anyMatch(e -> e.taskName().equals(nom)
                    && e.state() == BuildEvent.TaskState.SUCCEEDED);
        }

        boolean tâcheÉchouée(String nom) {
            return états.stream().anyMatch(e -> e.taskName().equals(nom)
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
    void laTâcheTestExécuteUnVraiTestJUnit() throws Exception {
        projetAvecTest(true);
        Enregistreur événements = new Enregistreur();
        TaskExecutor.BuildResult résultat = exécuter(événements);

        assertTrue(résultat.success(), "le build réussit : " + événements.journal);
        assertTrue(événements.tâcheRéussie("core:compileTestJava"),
                "les tests sont compilés : " + événements.états);
        assertTrue(événements.tâcheRéussie("core:test"),
                "les tests sont exécutés : " + événements.états);
        assertTrue(événements.journal.stream().anyMatch(l -> l.contains("1 test(s) exécuté(s)")),
                "le journal dit combien de tests ont tourné : " + événements.journal);
    }

    /**
     * Un test qui ÉCHOUE : la tâche échoue, le build échoue, et le message
     * du test fautif part dans le journal et les diagnostics.
     */
    @Test
    @Timeout(120)
    void unTestQuiÉchoueFaitÉchouerLaTâche() throws Exception {
        projetAvecTest(false);
        Enregistreur événements = new Enregistreur();
        TaskExecutor.BuildResult résultat = exécuter(événements);

        assertFalse(résultat.success(), "le build échoue : le test a échoué — journal : "
                + événements.journal);
        assertTrue(événements.tâcheÉchouée("core:test"),
                "la tâche test échoue : " + événements.états);
        assertTrue(événements.journal.stream()
                        .anyMatch(l -> l.contains("Échec de core:test")),
                "le message d'échec cite la tâche : " + événements.journal);
        assertTrue(événements.journal.stream().anyMatch(l -> l.contains("échéance")),
                "le nom du test fautif apparaît : " + événements.journal);
    }

    /** Un projet d'un module java-library avec un test JUnit 4 (réseau requis). */
    private void projetAvecTest(boolean réussite) throws IOException {
        Projets.fichier(temporaire, "forge.json", """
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
        Projets.fichier(temporaire, "core/src/main/java/demo/core/Somme.java", """
                package demo.core;

                public final class Somme {
                    private Somme() { }

                    public static int de(int a, int b) {
                        return a + b;
                    }
                }
                """);
        Projets.fichier(temporaire, "core/src/test/java/demo/core/SommeTest.java",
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
                """.formatted(réussite ? 5 : 6));
    }

    private TaskExecutor.BuildResult exécuter(Enregistreur événements) throws IOException {
        ForgeModel modèle = ModelCodec.read(temporaire);
        List<Task> tâches = JavaPipeline.tasksFor(modèle, temporaire);
        TaskGraph graphe = TaskGraph.of(tâches);
        ProjectLayout disposition = new ProjectLayout(temporaire);
        FingerprintStore magasin = new FingerprintStore(disposition.stateDir(),
                temporaire, avertissement -> { });
        TaskExecutor exécuteur = new TaskExecutor(graphe, événements,
                new CancellationFlag(), magasin, 2, temporaire);
        return exécuteur.execute();
    }
}
