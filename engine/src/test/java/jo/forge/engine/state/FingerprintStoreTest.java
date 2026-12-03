package jo.forge.engine.state;

import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.exec.UpToDateOracle;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.tasks.CancellationFlag;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests des empreintes et du magasin persistant : incrémentalité (toucher un fichier
 * ne relance que les tâches concernées), corruption traitée comme périmée (jamais un
 * faux up-to-date), sorties supprimées, écritures concurrentes.
 */
class FingerprintStoreTest {

    @TempDir
    Path tempDir;

    /** Avertissements capturés. */
    private static final class Warnings implements FingerprintStore.WarningListener {

        final List<String> messages = new CopyOnWriteArrayList<>();

        @Override
        public void warn(String message) {
            messages.add(message);
        }
    }

    /** Tâche à entrée fichier unique et compteur d'exécutions. */
    private static class TaskFile implements Task {

        private final String name;
        private final Path entry;
        private final Path exited;
        private final List<String> dependencies;
        final AtomicIntegerLegacy executions = new AtomicIntegerLegacy();

        TaskFile(String name, Path entry, Path exited, List<String> dependencies) {
            this.name = name;
            this.entry = entry;
            this.exited = exited;
            this.dependencies = dependencies;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public List<String> dependencies() {
            return dependencies;
        }

        @Override
        public TaskIO io() {
            return new TaskIO(List.of(entry), List.of(), java.util.Map.of(),
                    List.of(exited), "v1");
        }

        @Override
        public void execute(jo.forge.engine.tasks.TaskContext context) throws Exception {
            executions.increment();
            Files.createDirectories(exited.getParent());
            Files.writeString(exited, "sortie de " + name);
        }
    }

    /** Compteur minimal (nom distinct de java.util.concurrent.AtomicInteger). */
    static final class AtomicIntegerLegacy {

        private int value;

        synchronized void increment() {
            value++;
        }

        synchronized int get() {
            return value;
        }
    }

    private Path file(String name, String contenu) throws Exception {
        Path path = tempDir.resolve(name);
        Files.createDirectories(path.getParent());
        Files.writeString(path, contenu);
        return path;
    }

    /**
     * Exécute un build et retourne le journal avec les états de tâches.
     */
    private Build execute(List<Task> tasks, Path stateDir, Warnings warnings) {
        List<jo.forge.api.BuildEvent.TaskStateEvent> states =
                new CopyOnWriteArrayList<>();
        List<String> failures = new CopyOnWriteArrayList<>();
        TaskExecutor.BuildEvents events = new TaskExecutor.BuildEvents() {
            @Override
            public String buildId() {
                return "test";
            }

            @Override
            public void taskState(jo.forge.api.BuildEvent.TaskStateEvent event) {
                states.add(event);
            }

            @Override
            public void log(jo.forge.api.BuildEvent.LogEvent.LogLevel level,
                            String message) {
            }

            @Override
            public void progress(int total, int done) {
            }

            @Override
            public void buildFinished(jo.forge.api.BuildEvent.BuildFinished end) {
            }

            @Override
            public String lastFailure() {
                return failures.isEmpty() ? null : failures.get(0);
            }

            @Override
            public void taskFailed(String taskName) {
                failures.add(taskName);
            }
        };
        FingerprintStore store = new FingerprintStore(stateDir, tempDir, warnings);
        TaskExecutor.BuildResult result = new TaskExecutor(TaskGraph.of(tasks),
                events, new CancellationFlag(), store, 2).execute();
        return new Build(result, states);
    }

    private record Build(TaskExecutor.BuildResult result,
                         List<jo.forge.api.BuildEvent.TaskStateEvent> states) {

        jo.forge.api.BuildEvent.TaskState stateFinal(String task) {
            return states.stream()
                    .filter(e -> e.taskName().equals(task))
                    .reduce((a, b) -> b).orElseThrow().state();
        }
    }

    @Test
    @Timeout(30)
    void touchFileNeRelaunchThatTasksConcernees() throws Exception {
        Path state = tempDir.resolve("etat");
        Path sourceA = file("src/A.txt", "contenu A");
        Path sourceB = file("src/B.txt", "contenu B");
        TaskFile taskA = new TaskFile("a", sourceA, tempDir.resolve("out/a"),
                List.of());
        TaskFile taskB = new TaskFile("b", sourceB, tempDir.resolve("out/b"),
                List.of());

        // Premier build : tout s'exécute.
        Build first = execute(List.of(taskA, taskB), state, new Warnings());
        assertTrue(first.result().success());
        assertEquals(1, taskA.executions.get());
        assertEquals(1, taskB.executions.get());

        // Second build sans changement : tout est à jour.
        execute(List.of(taskA, taskB), state, new Warnings());
        assertEquals(1, taskA.executions.get(), "a doit rester à jour");
        assertEquals(1, taskB.executions.get(), "b doit rester à jour");

        // Modification du seul fichier de b : seule b est relancée.
        Files.writeString(sourceB, "contenu B modifié");
        Build third = execute(List.of(taskA, taskB), state, new Warnings());
        assertEquals(1, taskA.executions.get(), "a ne doit PAS être relancée");
        assertEquals(2, taskB.executions.get(), "b doit être relancée");
        assertEquals(jo.forge.api.BuildEvent.TaskState.UP_TO_DATE,
                third.stateFinal("a"));
        assertEquals(jo.forge.api.BuildEvent.TaskState.SUCCEEDED,
                third.stateFinal("b"));
    }

    @Test
    @Timeout(30)
    void exitedRemovedInvalidState() throws Exception {
        Path state = tempDir.resolve("etat");
        Path source = file("src/S.txt", "contenu");
        TaskFile task = new TaskFile("s", source, tempDir.resolve("out/s"),
                List.of());
        execute(List.of(task), state, new Warnings());
        execute(List.of(task), state, new Warnings());
        assertEquals(1, task.executions.get());

        // Sortie supprimée : la tâche doit se ré-exécuter (sorties revérifiées).
        Files.delete(tempDir.resolve("out/s"));
        Warnings warnings = new Warnings();
        execute(List.of(task), state, warnings);
        assertEquals(2, task.executions.get(),
                "une sortie supprimée doit invalider l'état");
        assertTrue(warnings.messages.stream()
                        .anyMatch(m -> m.contains("absentes")),
                "un avertissement doit l'expliquer");
    }

    @Test
    @Timeout(30)
    void recordCorruptedProcessedAsExpired() throws Exception {
        Path state = tempDir.resolve("etat");
        Path source = file("src/C.txt", "contenu");
        TaskFile task = new TaskFile("c", source, tempDir.resolve("out/c"),
                List.of());
        execute(List.of(task), state, new Warnings());

        // Sabotage du magasin : octets aléatoires dans l'enregistrement de la tâche.
        Path rec = state.resolve("tasks")
                .resolve(hexName("c") + ".state");
        assertTrue(Files.exists(rec), "l'enregistrement doit exister");
        Files.write(rec, new byte[]{1, 2, 3, 4, 5});

        Warnings warnings = new Warnings();
        execute(List.of(task), state, warnings);
        assertEquals(2, task.executions.get(),
                "un enregistrement corrompu doit provoquer la ré-exécution");
        assertTrue(warnings.messages.stream().anyMatch(m -> m.contains("corrompu")
                        || m.contains("illisible")),
                "la corruption doit être signalée : " + warnings.messages);
    }

    @Test
    @Timeout(30)
    void versionOfTaskChangeeInvalidState() throws Exception {
        Path state = tempDir.resolve("etat");
        Path source = file("src/V.txt", "contenu");
        TaskFile taskV1 = new TaskFile("v", source,
                tempDir.resolve("out/v"), List.of());
        execute(List.of(taskV1), state, new Warnings());

        // Même tâche, version de code différente (implémentation changée).
        TaskFile taskV2 = new TaskFile("v", source,
                tempDir.resolve("out/v"), List.of()) {
            @Override
            public TaskIO io() {
                return new TaskIO(List.of(source), List.of(), java.util.Map.of(),
                        List.of(tempDir.resolve("out/v")), "v2");
            }
        };
        Build second = execute(List.of(taskV2), state, new Warnings());
        assertEquals(1, taskV2.executions.get(),
                "la tâche version 2 doit s'exécuter (instance neuve, un passage)");
        assertEquals(jo.forge.api.BuildEvent.TaskState.SUCCEEDED, second.stateFinal("v"),
                "l'état enregistré avec v1 ne vaut pas pour v2");
    }

    @Test
    @Timeout(60)
    void writingsConcurrentWithoutCorruption() throws Exception {
        Path state = tempDir.resolve("etat");
        List<Task> tasks = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Path source = file("src/cc" + i + ".txt", "contenu " + i);
            tasks.add(new TaskFile("cc" + i, source,
                    tempDir.resolve("out/cc" + i), List.of()));
        }
        Build build = execute(tasks, state, new Warnings());
        assertTrue(build.result().success());

        // Second passage : toutes à jour — les écritures concurrentes du premier
        // passage n'ont laissé aucun enregistrement corrompu.
        Build second = execute(tasks, state, new Warnings());
        for (int i = 0; i < 6; i++) {
            assertEquals(jo.forge.api.BuildEvent.TaskState.UP_TO_DATE,
                    second.stateFinal("cc" + i),
                    "l'enregistrement de cc" + i + " doit être sain");
        }
    }

    @Test
    @Timeout(30)
    void directoryDeclaredAsFileResteUpToDate() throws Exception {
        Path state = tempDir.resolve("etat");
        // Un répertoire d'entrée déclaré dans les FICHIERS (le piège exact du
        // rapport appareil v0.2.22 : « Entrée non régulière » sur le répertoire
        // de dex de packageApk) doit être haché RÉCURSIVEMENT, pas refusé.
        Path directory = tempDir.resolve("dex");
        Files.createDirectories(directory.resolve("paquet"));
        Files.write(directory.resolve("paquet/classes.dex"), new byte[]{1, 2, 3});
        TaskFile task = new TaskFile("d", directory,
                tempDir.resolve("out/d"), List.of());

        Warnings warnings = new Warnings();
        execute(List.of(task), state, warnings);
        assertTrue(warnings.messages.stream()
                        .noneMatch(m -> m.contains("non régulière")),
                "aucun refus d'entrée : " + warnings.messages);

        // Second passage sans changement : À JOUR (le statut n'est plus perdu).
        Build second = execute(List.of(task), state, new Warnings());
        assertEquals(1, task.executions.get(), "le répertoire haché vaut un fichier");
        assertEquals(jo.forge.api.BuildEvent.TaskState.UP_TO_DATE,
                second.stateFinal("d"));

        // Le CONTENU du répertoire change : l'empreinte change, la tâche rejoue.
        Files.write(directory.resolve("paquet/classes2.dex"), new byte[]{4, 5, 6});
        Build third = execute(List.of(task), state, new Warnings());
        assertEquals(2, task.executions.get(),
                "un contenu modifié dans le répertoire doit invalider l'état");
        assertEquals(jo.forge.api.BuildEvent.TaskState.SUCCEEDED,
                third.stateFinal("d"));
    }

    /** Encodage injectif du nom (même règle que le magasin). */
    private static String hexName(String name) {
        StringBuilder hex = new StringBuilder();
        for (byte octet : name.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            hex.append(String.format("%02x", octet));
        }
        return hex.toString();
    }
}
