package jo.forge.engine.pipeline;

import jo.forge.engine.graph.GraphException;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskLogger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Les habitudes de l'IDE (constat F9 du rapport d'analyse) : assembleDebug est
 * l'alias HONNÊTE d'assemble (Forge construit la variante debug, la seule) ;
 * bundleDebug et installDebug ont un refus DÉDIÉ qui dit quoi demander, pas le
 * mur des candidats.
 */
class TaskAliasesTest {

    @TempDir
    Path temporary;

    private static List<Task> graph() {
        return List.of(
                task("app:compileJava"),
                task("app:jar", "app:compileJava"));
    }

    private static Task task(String name, String... dependencies) {
        return new Task() {
            @Override public String name() { return name; }
            @Override public List<String> dependencies() { return List.of(dependencies); }
            @Override public void execute(TaskContext context) { }
        };
    }

    /** assembleDebug → assemble : la demande de l'IDE fonctionne telle quelle. */
    @Test
    void assembleDebugIsTheHonestAliasOfAssemble() {
        List<Task> target = LifecycleTasks.target(temporary, graph(),
                List.of("assembleDebug"));
        List<String> names = target.stream().map(Task::name).sorted().toList();
        assertEquals(List.of("app:compileJava", "app:jar", "assemble"), names,
                "assembleDebug construit la variante debug — la seule — comme assemble");
    }

    /** bundleDebug : refus DÉDIÉ qui dit quoi demander (pas le mur des candidats). */
    @Test
    void bundleDebugRefusesWithTheWayOut() {
        GraphException refusal = assertThrows(GraphException.class, () ->
                LifecycleTasks.target(temporary, graph(), List.of("bundleDebug")));
        assertTrue(refusal.getMessage().contains("assembleDebug"),
                "le refus dit quoi demander : " + refusal.getMessage());
        assertTrue(refusal.getMessage().contains(".aab"),
                "le refus dit pourquoi (pas d'AAB) : " + refusal.getMessage());
    }

    /** installDebug : l'installation est le rôle de la coquille, dit tel quel. */
    @Test
    void installDebugSaysTheShellInstalls() {
        GraphException refusal = assertThrows(GraphException.class, () ->
                LifecycleTasks.target(temporary, graph(), List.of("installDebug")));
        assertTrue(refusal.getMessage().contains("coquille"),
                "le refus dit le rôle de la coquille : " + refusal.getMessage());
    }

    /** Un nom réellement inconnu garde le refus honnête avec candidats. */
    @Test
    void unknownNameStillListsCandidates() {
        GraphException refusal = assertThrows(GraphException.class, () ->
                LifecycleTasks.target(temporary, graph(), List.of("zork")));
        assertTrue(refusal.getMessage().contains("zork"),
                "le nom fautif est cité : " + refusal.getMessage());
        assertTrue(refusal.getMessage().contains("app:jar"),
                "les candidats suivent : " + refusal.getMessage());
    }
}
