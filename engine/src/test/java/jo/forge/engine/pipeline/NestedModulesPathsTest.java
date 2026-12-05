package jo.forge.engine.pipeline;

import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModuleType;
import jo.forge.engine.pipeline.java.ResolveDependenciesTask;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskLogger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Chemins d'un module IMBRIQUÉ ({@code feature:login}) — le constat D1-D3 du rapport
 * d'analyse : le « : » d'un nom-chemin Gradle ne doit JAMAIS se retrouver sur le
 * disque (interdit sous Windows/FAT, {@code clean} muet, APK inpartageable).
 *
 * <p>Toutes les sorties d'un module imbriqué vivent sous {@code build/feature/login/}
 * (traduction du nom-chemin), les artefacts portent le nom aplati
 * ({@code feature-login}) — jamais le nom brut.</p>
 */
class NestedModulesPathsTest {

    @TempDir
    Path temporary;

    /** Un module de bibliothèque nommé à la Gradle. */
    private static ForgeModule nestedModule() {
        return new ForgeModule("feature:login", ModuleType.JAVA_LIBRARY,
                ForgeModule.DEFAULT_JAVA_RELEASE, List.of("src/main/java"), List.of(),
                List.of(), Optional.empty());
    }

    /** Le graphe d'un module imbriqué (les noms de tâches GARDENT les « : »). */
    private static List<Task> graphNested() {
        return List.of(
                task("feature:login:resolveDependencies"),
                task("feature:login:compileJava", "feature:login:resolveDependencies"),
                task("feature:login:jar", "feature:login:compileJava"));
    }

    private static Task task(String name, String... dependencies) {
        return new Task() {
            @Override public String name() { return name; }
            @Override public List<String> dependencies() { return List.of(dependencies); }
            @Override public void execute(TaskContext context) { }
        };
    }

    private static TaskContext contextMute(Path root) {
        return new TaskContext() {
            @Override public Path projectRoot() { return root; }
            @Override public jo.forge.engine.tasks.CancellationFlag cancellation() {
                return new jo.forge.engine.tasks.CancellationFlag();
            }
            @Override public TaskLogger logger() {
                return new TaskLogger() {
                    @Override public void debug(String message) { }
                    @Override public void info(String message) { }
                    @Override public void warn(String message) { }
                    @Override public void error(String message) { }
                };
            }
        };
    }

    /** D1 : les fichiers de classpath résolus vivent sous build/feature/login/. */
    @Test
    void classpathFilesLiveInTranslatedDirectory() {
        ProjectLayout layout = new ProjectLayout(temporary);
        ResolveDependenciesTask resolve = new ResolveDependenciesTask(
                nestedModule(), layout, List.of(), List.of(), List.of(), false);
        Path expected = temporary.resolve("feature").resolve("login")
                .resolve("build").resolve("intermediates").resolve("resolved");
        assertEquals(expected.resolve("classpath.json"), resolve.pathClasspath(),
                "classpath.json sous feature/login/build/intermediates/resolved — pas de « : » sur le disque");
        assertEquals(expected.resolve("classpath-test.json"), resolve.pathClasspathTest(),
                "le classpath de test suit la même disposition");
        assertEquals(expected.resolve("classpath-processors.json"),
                resolve.pathClasspathProcessors(),
                "le classpath des processeurs suit la même disposition");
        assertEquals(expected.resolve("classpath-ksp.json"), resolve.pathClasspathKsp(),
                "le classpath KSP suit la même disposition");
    }

    /** D3 : {@code feature:login:clean} supprime VRAIMENT build/feature/login. */
    @Test
    void cleanOfNestedModuleRemovesItsOutputs() throws Exception {
        Path nested = temporary.resolve("feature").resolve("login").resolve("build");
        Files.createDirectories(nested.resolve("classes").resolve("java").resolve("main"));
        Files.writeString(nested.resolve("classes").resolve("java").resolve("main")
                .resolve("Login.class"), "binaire");
        Files.createDirectories(nested.resolve("intermediates").resolve("resolved"));
        Files.writeString(nested.resolve("intermediates").resolve("resolved")
                .resolve("classpath.json"), "[]");
        Path sibling = temporary.resolve("app").resolve("build").resolve("classes").resolve("java").resolve("main");
        Files.createDirectories(sibling);
        Files.writeString(sibling.resolve("App.class"), "binaire");

        for (Task task : LifecycleTasks.target(temporary, graphNested(),
                List.of("feature:login:clean"))) {
            task.execute(contextMute(temporary));
        }

        assertFalse(Files.exists(nested),
                "feature/login/build disparaît — le clean d'un module imbriqué "
                        + "ne peut plus réussir sans rien supprimer");
        assertTrue(Files.exists(sibling),
                "les sorties du module voisin restent — le périmètre est tenu");
    }

    /** Le nom aplati d'un module imbriqué : {@code feature:login} → feature-login. */
    @Test
    void flatNameOfNestedModule() {
        assertEquals("feature-login", ProjectLayout.flatModuleName("feature:login"));
        assertEquals("feature/login", ProjectLayout.toModuleDirectory("feature:login"));
        assertEquals("app", ProjectLayout.flatModuleName("app"),
                "un nom simple reste lui-même");
    }
}
