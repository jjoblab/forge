package jo.forge.engine.graph;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import jo.forge.engine.tasks.Task;
import jo.forge.engine.text.Texts;

/**
 * Graphe de tâches validé : noms uniques, dépendances résolues, absence de cycle,
 * niveaux topologiques calculés.
 *
 * <p>Contrairement au moteur de référence, les dépendances sont uniquement
 * <em>explicites</em> — pas d'inférence par préfixe de chemin (constat C-5 : une
 * source de sur-sérialisation et de blocages induits). Le tri par niveaux (Kahn)
 * sert aux diagnostics et à l'ordre déterministe ; l'exécution, elle, suit une file
 * de prêtes (une tâche démarre dès que ses dépendances sont terminées, sans attendre
 * tout son niveau — constat P-3).</p>
 */
public final class TaskGraph {

    private final Map<String, Task> tasksByName;
    private final List<List<Task>> levels;

    /** La langue du build (protocole 8) — sert les refus tardifs. */
    private Texts texts;

    private TaskGraph(Map<String, Task> tasksByName, List<List<Task>> levels) {
        this.tasksByName = tasksByName;
        this.levels = levels;
    }

    /**
     * Construit et valide le graphe depuis un ensemble de tâches.
     *
     * @param tasks les tâches (l'ordre d'entrée n'a pas d'importance).
     * @return le graphe validé.
     * @throws GraphException en cas de nom dupliqué, de dépendance inconnue ou de
     *                        cycle (le message cite le cycle).
     */
    public static TaskGraph of(Iterable<Task> tasks) {
        return of(tasks, Texts.FRENCH);
    }

    /**
     * Construit et valide le graphe dans la LANGUE du build (protocole 8 — les
     * refus citent les noms en cause dans la langue demandée).
     *
     * @param tasks les tâches (l'ordre d'entrée n'a pas d'importance).
     * @param texts le catalogue de la langue du build.
     * @return le graphe validé.
     * @throws GraphException en cas de nom dupliqué, de dépendance inconnue ou de
     *                        cycle (le message cite le cycle).
     */
    public static TaskGraph of(Iterable<Task> tasks, Texts texts) {
        Map<String, Task> perName = new LinkedHashMap<>();
        for (Task task : tasks) {
            String name = task.name();
            if (name == null || name.isBlank()) {
                throw new GraphException(texts.taskWithoutName());
            }
            if (perName.put(name, task) != null) {
                throw new GraphException(texts.taskNameDuplicated(name));
            }
        }
        for (Task task : perName.values()) {
            for (String dependency : task.dependencies()) {
                if (!perName.containsKey(dependency)) {
                    throw new GraphException(texts.taskDependencyUnknown(
                            task.name(), dependency));
                }
            }
        }
        TaskGraph graph = new TaskGraph(perName, computeLevels(perName, texts));
        graph.texts = texts;
        return graph;
    }

    /**
     * Tâche par nom.
     *
     * @param nom nom de la tâche.
     * @return la tâche correspondante.
     * @throws GraphException si aucune tâche ne porte ce nom.
     */
    public Task task(String name) {
        Task task = tasksByName.get(name);
        if (task == null) {
            throw new GraphException(texts.taskUnknown(name));
        }
        return task;
    }

    /**
     * Toutes les tâches, en ordre topologique (niveau par niveau, trié par nom au
     * sein d'un niveau pour un ordre déterministe).
     *
     * @return la liste ordonnée des tâches.
     */
    public List<Task> allTasks() {
        List<Task> all = new ArrayList<>();
        levels.forEach(all::addAll);
        return all;
    }

    /**
     * Niveaux topologiques (diagnostic, ordonnancement de repli).
     *
     * @return les niveaux, du plus profond au plus superficiel.
     */
    public List<List<Task>> levels() {
        return levels;
    }

    /**
     * Nombre de tâches du graphe.
     *
     * @return le nombre de tâches.
     */
    public int size() {
        return tasksByName.size();
    }

    /**
     * Calcule les niveaux par l'algorithme de Kahn ; en cas de cycle, extrait un
     * cycle réel pour le message d'erreur.
     */
    private static List<List<Task>> computeLevels(Map<String, Task> perName,
            Texts texts) {
        Map<String, Integer> dependenciesRemaining = new TreeMap<>();
        Map<String, Set<String>> dependents = new HashMap<>();
        for (Task task : perName.values()) {
            dependenciesRemaining.put(task.name(), task.dependencies().size());
            for (String dependency : task.dependencies()) {
                dependents.computeIfAbsent(dependency, k -> new LinkedHashSet<>())
                        .add(task.name());
            }
        }

        List<List<Task>> levels = new ArrayList<>();
        Deque<String> ready = new ArrayDeque<>(dependenciesRemaining.entrySet().stream()
                .filter(e -> e.getValue() == 0).map(Map.Entry::getKey).toList());

        int placed = 0;
        while (!ready.isEmpty()) {
            // Tri stable par nom dans le niveau : ordre déterministe.
            List<String> levelCurrent = new ArrayList<>(ready);
            levelCurrent.sort(String::compareTo);
            ready.clear();
            List<Task> tasksLevel = new ArrayList<>();
            for (String name : levelCurrent) {
                tasksLevel.add(perName.get(name));
                placed++;
                for (String dependent : dependents.getOrDefault(name, Set.of())) {
                    int remaining = dependenciesRemaining.merge(dependent, -1, Integer::sum);
                    if (remaining == 0) {
                        ready.add(dependent);
                    }
                }
            }
            levels.add(tasksLevel);
        }

        if (placed != perName.size()) {
            throw new GraphException(texts.dependencyCycle(findCycle(perName)));
        }
        return levels;
    }

    /**
     * Extrait un cycle réel (DFS coloré) pour un message d'erreur actionnable.
     */
    private static String findCycle(Map<String, Task> perName) {
        Map<String, Integer> colors = new HashMap<>();
        Deque<String> path = new ArrayDeque<>();
        for (String start : perName.keySet()) {
            String cycle = dfsCycle(start, perName, colors, path);
            if (cycle != null) {
                return cycle;
            }
        }
        return "cycle non détaillé";
    }

    private static String dfsCycle(String node, Map<String, Task> perName,
                                   Map<String, Integer> colors, Deque<String> path) {
        colors.put(node, 1);
        path.addLast(node);
        for (String dependency : perName.get(node).dependencies()) {
            if (colors.getOrDefault(dependency, 0) == 1) {
                // Cycle trouvé : du premier passage sur la dépendance jusqu'ici.
                List<String> cycle = new ArrayList<>();
                boolean inCycle = false;
                for (String step : path) {
                    if (step.equals(dependency)) {
                        inCycle = true;
                    }
                    if (inCycle) {
                        cycle.add(step);
                    }
                }
                cycle.add(dependency);
                return String.join(" → ", cycle);
            }
            if (colors.getOrDefault(dependency, 0) == 0) {
                String finds = dfsCycle(dependency, perName, colors, path);
                if (finds != null) {
                    return finds;
                }
            }
        }
        path.removeLast();
        colors.put(node, 2);
        return null;
    }
}
