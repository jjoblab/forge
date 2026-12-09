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

    // ---- Le renommage D-44 : les ANCIENS noms restent acceptés ---------------

    /** Le graphe d'un module Android (les noms AGP, D-44). */
    private static List<Task> graphAndroid() {
        return List.of(
                task("app:compileDebugKotlin"),
                task("app:compileDebugJavaWithJavac", "app:compileDebugKotlin"),
                task("app:dexBuilderDebug", "app:compileDebugJavaWithJavac"),
                task("app:packageDebug", "app:dexBuilderDebug"));
    }

    /** Les anciens noms Forge se résolvent vers les noms AGP du graphe. */
    @Test
    void oldForgeNamesResolveToTheRenamedTasks() {
        List<Task> target = LifecycleTasks.target(temporary, graphAndroid(),
                List.of("app:compileKotlin", "app:dex"));
        List<String> names = target.stream().map(Task::name).sorted().toList();
        assertEquals(List.of("app:compileDebugJavaWithJavac",
                "app:compileDebugKotlin", "app:dexBuilderDebug"), names,
                "les anciens noms (coquille 0.4.12, JoIDE) continuent de "
                        + "fonctionner — clôture comprise — D-44");
    }

    /** Le chemin Gradle (:app:x) est accepté comme le nom préfixé. */
    @Test
    void gradlePathIsAccepted() {
        List<Task> target = LifecycleTasks.target(temporary, graphAndroid(),
                List.of(":app:dexBuilderDebug"));
        List<String> names = target.stream().map(Task::name).sorted().toList();
        assertEquals(List.of("app:compileDebugJavaWithJavac",
                "app:compileDebugKotlin", "app:dexBuilderDebug"), names,
                "le deux-points initial de Gradle se retire (D-44) — la "
                        + "clôture suit");
    }

    /** signApk, absorbée dans packageDebug, s'y résout. */
    @Test
    void signApkAbsorbedIntoPackageDebug() {
        List<Task> target = LifecycleTasks.target(temporary, graphAndroid(),
                List.of("app:signApk"));
        List<String> names = target.stream().map(Task::name).sorted().toList();
        assertEquals(List.of("app:compileDebugJavaWithJavac",
                "app:compileDebugKotlin", "app:dexBuilderDebug",
                "app:packageDebug"), names,
                "la signature vit dans packageDebug depuis D-44 — l'ancien "
                        + "nom s'y résout, clôture comprise");
    }

    /** installDebug S'INJECTE (D-44, protocole 17) : elle CONSTRUIT
     *  (packageDebug) puis DÉLÈGUE l'installation à la coquille — le
     *  « non-écart » d'alors reposait sur la mauvaise référence (la tâche
     *  EXISTE chez AGP, vérifié sur sortie réelle). */
    @Test
    void installDebugBuildsThenDelegates() {
        List<Task> target = LifecycleTasks.target(temporary, graphAndroid(),
                List.of("installDebug"));
        List<String> names = target.stream().map(Task::name).sorted().toList();
        assertEquals(List.of("app:compileDebugJavaWithJavac",
                "app:compileDebugKotlin", "app:dexBuilderDebug",
                "app:packageDebug", "installDebug"), names,
                "installDebug dépend du packageDebug signé, clôture comprise —"
                        + " la tâche vit à la RACINE, comme Gradle");
    }

    /** Sans module application (graphe JVM), installDebug reste inconnu :
     *  le refus honnête cite les candidats. */
    @Test
    void installDebugWithoutApplicationStillRefused() {
        GraphException refusal = assertThrows(GraphException.class, () ->
                LifecycleTasks.target(temporary, graph(),
                        List.of("installDebug")));
        assertTrue(refusal.getMessage().contains("installDebug"),
                "le nom fautif est cité : " + refusal.getMessage());
        assertTrue(refusal.getMessage().contains("app:jar"),
                "les candidats suivent : " + refusal.getMessage());
    }

    /** testClasses (D-44) : l'agrégat des compilations de test — jamais
     *  leur exécution. */
    @Test
    void testClassesAggregatesTheTestCompilations() {
        List<Task> graphJvm = List.of(
                task("app:compileJava"),
                task("app:compileTestJava", "app:compileJava"),
                task("app:test", "app:compileTestJava"));
        List<Task> target = LifecycleTasks.target(temporary, graphJvm,
                List.of("testClasses"));
        List<String> names = target.stream().map(Task::name).sorted().toList();
        assertEquals(List.of("app:compileJava", "app:compileTestJava",
                "testClasses"), names,
                "testClasses assemble les classes de test, le test ne court pas");
    }

    /** -x <tâche> (protocole 17, D-44) : la tâche exclue quitte la clôture,
     *  ses DÉPENDANTES transitives avec elle. */
    @Test
    void exclusionsRemoveTheTaskAndItsDependents() {
        List<Task> target = LifecycleTasks.target(temporary, graphAndroid(),
                List.of("assemble"), jo.forge.engine.text.Texts.FRENCH,
                List.of("app:dexBuilderDebug"));
        List<String> names = target.stream().map(Task::name).sorted().toList();
        assertEquals(List.of("app:compileDebugJavaWithJavac",
                "app:compileDebugKotlin"), names,
                "dexBuilderDebug exclue : ses DÉPENDANTES transitives partent"
                        + " avec elle (packageDebug, puis assemble qui en"
                        + " dépend) — le geste de Gradle");
    }

    /** Un ancien nom SANS équivalent dans le graphe reste inconnu : le refus
     *  honnête cite les candidats, jamais un alias prometteur. */
    @Test
    void oldNameWithoutEquivalentStillRefused() {
        // app:dex sur un graphe SANS dexBuilderDebug (le graphe JVM ci-dessus
        // n'a pas de tâche de dex) : le nom reste inconnu.
        GraphException refusal = assertThrows(GraphException.class, () ->
                LifecycleTasks.target(temporary, graph(),
                        List.of("app:dex")));
        assertTrue(refusal.getMessage().contains("app:dex"),
                "le nom fautif est cité : " + refusal.getMessage());
        assertTrue(refusal.getMessage().contains("app:jar"),
                "les candidats suivent : " + refusal.getMessage());
    }
}
