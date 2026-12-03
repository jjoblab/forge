package jo.forge.engine.graph;

import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du graphe de tâches : niveaux, ordre déterministe, détection de cycle avec
 * message actionnable, noms dupliqués, dépendances inconnues.
 */
class TaskGraphTest {

    /** Tâche factice minimale. */
    private static Task task(String name, String... dependencies) {
        return new Task() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public List<String> dependencies() {
                return List.of(dependencies);
            }

            @Override
            public void execute(TaskContext context) {
                // Rien : le graphe n'exécute pas.
            }
        };
    }

    @Test
    void levelsTopologiquesCorrects() {
        TaskGraph graph = TaskGraph.of(List.of(
                task("c", "a", "b"),
                task("a"),
                task("b")));
        assertEquals(3, graph.size());
        assertEquals(2, graph.levels().size());
        // Niveau 0 : a et b (indépendantes), triées par nom.
        assertEquals(List.of("a", "b"),
                graph.levels().get(0).stream().map(Task::name).toList());
        // Niveau 1 : c seule.
        assertEquals(List.of("c"),
                graph.levels().get(1).stream().map(Task::name).toList());
    }

    @Test
    void orderTotalDeterministic() {
        TaskGraph graph = TaskGraph.of(List.of(
                task("z"),
                task("m", "z"),
                task("a", "z"),
                task("b", "m", "a")));
        assertEquals(List.of("z", "a", "m", "b"),
                graph.allTasks().stream().map(Task::name).toList());
    }

    @Test
    void cycleDetectedWithPath() {
        GraphException error = assertThrows(GraphException.class, () -> TaskGraph.of(
                List.of(task("a", "c"), task("b", "a"), task("c", "b"))));
        assertTrue(error.getMessage().contains("→"),
                "le message doit citer le cycle : " + error.getMessage());
        assertTrue(error.getMessage().contains("a") && error.getMessage().contains("b")
                && error.getMessage().contains("c"));
    }

    @Test
    void autoDependencyDetected() {
        GraphException error = assertThrows(GraphException.class, () ->
                TaskGraph.of(List.of(task("a", "a"))));
        assertTrue(error.getMessage().contains("Cycle"));
    }

    @Test
    void dependencyUnknownReported() {
        GraphException error = assertThrows(GraphException.class, () ->
                TaskGraph.of(List.of(task("a", "fantome"))));
        assertTrue(error.getMessage().contains("fantome"));
        assertTrue(error.getMessage().contains("a"));
    }

    @Test
    void nameDuplicatesRefused() {
        GraphException error = assertThrows(GraphException.class, () ->
                TaskGraph.of(List.of(task("a"), task("a"))));
        assertTrue(error.getMessage().contains("dupliqué"));
    }

    @Test
    void accessPerName() {
        TaskGraph graph = TaskGraph.of(List.of(task("a"), task("b", "a")));
        assertEquals("b", graph.task("b").name());
        assertThrows(GraphException.class, () -> graph.task("inconnue"));
    }
}
