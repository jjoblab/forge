package jo.forge.engine.pipeline.java;

import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ModelCodec;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.state.FingerprintStore;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.testutil.AndroidTestTools;
import jo.forge.engine.testutil.Projects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Simulation du scénario APPAREIL (correctif v0.2.7) : le moteur croit tourner
 * sur ART (nom de VM « Dalvik », comme sur l'appareil), le répertoire moteur
 * installé porte le composant platform-34 — et le projet
 * multi-modules-java, celui-là même qui échouait sur le moto g06 avec onze
 * « java.lang.Object cannot be resolved », doit compiler et s'empaqueter par
 * le chemin sans image.
 *
 * <p>C'est le test d'intégration du correctif : détection ART réelle (propriété
 * système), localisation réelle du composant, compilation réelle contre
 * android.jar réel (tranches lambda embarquées comprises), jusqu'aux jars.</p>
 *
 * <p>v0.2.11 — même simulation pour KOTLIN ; v0.2.12 : le composant
 * kotlin-compiler est posé à la convention RÉELLE d'installation
 * ({@code lib/kotlin-compiler.jar} — l'installateur extrait les composants
 * applicatifs à plat dans {@code lib/}). La simulation v0.2.11 fabriquait
 * {@code components/kotlin-compiler/lib/…}, un chemin que le packaging ne
 * produit pas : le test validait une convention inventée et laissait filer
 * le crash appareil ({@code -kotlin-home} jamais posé). Désormais le test
 * reflète l'installation réelle : c'est lui qui doit attraper toute
 * divergence future entre packaging et localisation.</p>
 */
class SimulationArtTest {

    @TempDir
    Path temporary;

    @Test
    void multiModulesJavaCompileOnArtAgainstAndroidJar() throws Exception {
        Path androidJar = AndroidTestTools.androidJar();
        assumeTrue(androidJar != null,
                "android.jar réel indisponible — test ignoré");

        // Le projet de l'appareil : core (Salutations, Textes) + app (App),
        // bibliothèques Java pures, dépendance api.
        Projects.file(temporary, "forge.json", """
                { "modelVersion": 1,
                  "repositories": [],
                  "modules": [
                    { "name": "core", "type": "java-library" },
                    { "name": "app", "type": "java-library",
                      "dependencies": [ { "project": "core", "scope": "api" } ] }
                  ] }
                """);
        Projects.file(temporary, "core/src/main/java/demo/core/Salutations.java", """
                package demo.core;

                public final class Salutations {
                    private Salutations() { }

                    public static String saluer(String nom) {
                        return "Salut, " + nom + " !";
                    }
                }
                """);
        Projects.file(temporary, "core/src/main/java/demo/core/Textes.java", """
                package demo.core;

                public final class Textes {
                    private Textes() { }

                    public static String joindre(String separateur, String... mots) {
                        return String.join(separateur, mots);
                    }
                }
                """);
        Projects.file(temporary, "app/src/main/java/demo/app/App.java", """
                package demo.app;

                import demo.core.Salutations;
                import demo.core.Textes;

                public final class App {
                    private App() { }

                    public static String accueil(String nom) {
                        return Salutations.saluer(nom) + " "
                                + Textes.joindre(" ", "Bienvenue", "sur", "Forge");
                    }
                }
                """);

        // Le moteur installé sur l'appareil : components/platform-34/android.jar.
        Path home = temporary.resolve("engines/0.2.7");
        Files.createDirectories(home.resolve("components/platform-34"));
        Files.copy(androidJar,
                home.resolve("components/platform-34/android.jar"));

        // Le moteur croit être sur ART : ART se présente toujours comme
        // « Dalvik » dans java.vm.name.
        String oldName = System.getProperty("java.vm.name");
        String oldJar = System.clearProperty("forge.androidJar");
        System.setProperty("java.vm.name", "Dalvik");
        try {
            ForgeModel model = ModelCodec.read(temporary);
            List<Task> tasks = JavaPipeline.tasksFor(model, temporary,
                    false, "arm64-v8a", home);
            TaskGraph graph = TaskGraph.of(tasks);
            ProjectLayout layout = new ProjectLayout(temporary);
            FingerprintStore store = new FingerprintStore(layout.stateDir(),
                    temporary, warning -> { });
            Enregisteur events = new Enregisteur();
            TaskExecutor executor = new TaskExecutor(graph, events,
                    new jo.forge.engine.tasks.CancellationFlag(), store, 2,
                    temporary);
            TaskExecutor.BuildResult result = executor.execute();

            assertTrue(result.success(), "le build multi-modules-java doit réussir "
                    + "sur (simulé) ART — journal : " + events.logError
                    + " diagnostics : " + events.diagnostics
                    + " états : " + events.states);
            assertTrue(Files.isRegularFile(temporary.resolve("core/build/libs/core.jar")),
                    "le jar de core doit exister — arbre : " + tree(temporary));
            assertTrue(Files.isRegularFile(temporary.resolve("app/build/libs/app.jar")),
                    "le jar de app doit exister — arbre : " + tree(temporary)
                            + " états : " + events.states);
        } finally {
            if (oldName != null) {
                System.setProperty("java.vm.name", oldName);
            } else {
                System.clearProperty("java.vm.name");
            }
            if (oldJar != null) {
                System.setProperty("forge.androidJar", oldJar);
            }
        }
    }

    @Test
    void kotlinCompileOnArtWithComponentInstalled() throws Exception {
        Path androidJar = AndroidTestTools.androidJar();
        assumeTrue(androidJar != null,
                "android.jar réel indisponible — test ignoré");
        assumeTrue(KotlinCompiler.available(),
                "kotlin-compiler-embeddable requis sur le classpath de test");

        // Le projet de l'appareil : kotlin-simple, module Kotlin mixte.
        Projects.file(temporary, "forge.json", """
                { "modelVersion": 1,
                  "repositories": [],
                  "modules": [
                    { "name": "kalc", "type": "java-library", "language": "kotlin" }
                  ] }
                """);
        Projects.file(temporary, "kalc/src/main/kotlin/demo/Calculs.kt", """
                package demo

                object Calculs {
                    fun doubler(x: Int): Int = x * 2

                    fun saluer(name: String): String = "Salut, $nom !"
                }
                """);
        Projects.file(temporary, "kalc/src/main/java/demo/Principal.java", """
                package demo;

                public final class Principal {
                    private Principal() { }

                    public static void main(String[] args) {
                        System.out.println(Calculs.INSTANCE.saluer("Forge"));
                        System.out.println("doubled=" + Calculs.INSTANCE.doubler(21));
                    }
                }
                """);

        // Le moteur installé sur l'appareil : platform-34 ET le composant
        // kotlin-compiler (jar réel — copie de l'embarqué du classpath de test,
        // posé à la convention d'installation réelle : lib/kotlin-compiler.jar,
        // comme l'installateur l'extrait à plat du zip publié — v0.2.12, le
        // rapport appareil v0.2.11 a montré le coût d'une convention simulée
        // différente du packaging).
        Path home = temporary.resolve("engines/0.2.11");
        Files.createDirectories(home.resolve("components/platform-34"));
        Files.copy(androidJar,
                home.resolve("components/platform-34/android.jar"));
        Path jarCompiler = KotlinCompiler.jarOfClazz(
                "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler");
        assertNotNull(jarCompiler,
                "le jar du compilateur doit être localisable sur le classpath de test");
        Files.createDirectories(home.resolve("lib"));
        Files.copy(jarCompiler,
                home.resolve("lib/kotlin-compiler.jar"));

        // Le moteur croit être sur ART : la chaîne compile contre android.jar
        // avec -no-jdk, la maison et la racine de configuration explicites.
        String oldName = System.getProperty("java.vm.name");
        System.setProperty("java.vm.name", "Dalvik");
        try {
            ForgeModel model = ModelCodec.read(temporary);
            List<Task> tasks = JavaPipeline.tasksFor(model, temporary,
                    false, "arm64-v8a", home);
            TaskGraph graph = TaskGraph.of(tasks);
            ProjectLayout layout = new ProjectLayout(temporary);
            FingerprintStore store = new FingerprintStore(layout.stateDir(),
                    temporary, warning -> { });
            Enregisteur events = new Enregisteur();
            TaskExecutor executor = new TaskExecutor(graph, events,
                    new jo.forge.engine.tasks.CancellationFlag(), store, 2,
                    temporary);
            TaskExecutor.BuildResult result = executor.execute();

            assertTrue(result.success(), "le build Kotlin doit réussir sur "
                    + "(simulé) ART — journal : " + events.logError
                    + " diagnostics : " + events.diagnostics
                    + " états : " + events.states);
            assertTrue(Files.isRegularFile(temporary.resolve(
                            "kalc/build/classes/kotlin/main/demo/Calculs.class")),
                    "la classe Kotlin est émise");
            assertTrue(Files.isRegularFile(temporary.resolve(
                            "kalc/build/classes/java/main/demo/Principal.class")),
                    "la classe Java suit (ECJ contre les classes Kotlin)");
            assertTrue(Files.isRegularFile(temporary.resolve("kalc/build/libs/kalc.jar")),
                    "le jar sort — arbre : " + tree(temporary));
        } finally {
            if (oldName != null) {
                System.setProperty("java.vm.name", oldName);
            } else {
                System.clearProperty("java.vm.name");
            }
        }
    }

    /** Arbre du projet pour les messages d'assertion (débogage honnête). */
    private static String tree(Path root) throws IOException {
        try (var walk = Files.walk(root.resolve("build"))) {
            return walk.filter(Files::isRegularFile)
                    .map(p -> root.relativize(p).toString())
                    .sorted().toList().toString();
        } catch (IOException withoutBuild) {
            return "(pas de build/)";
        }
    }

    /** Enregistreur complet (miroir de JavaPipelineTest) : états, journal,
     * diagnostics et tâche fautive — l'exécuteur lit la tâche fautive via
     * dernierEchec(). */
    private static final class Enregisteur implements TaskExecutor.BuildEvents {

        final StringBuffer logError = new StringBuffer();
        final List<String> states = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<jo.forge.engine.diag.Diagnostic> diagnostics =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        private final java.util.concurrent.atomic.AtomicReference<String> firstFailure =
                new java.util.concurrent.atomic.AtomicReference<>();

        @Override
        public String buildId() {
            return "simulation-art";
        }

        @Override
        public void taskState(jo.forge.api.BuildEvent.TaskStateEvent event) {
            states.add(event.state() + " " + event.taskName());
        }

        @Override
        public void log(jo.forge.api.BuildEvent.LogEvent.LogLevel level, String message) {
            if (level == jo.forge.api.BuildEvent.LogEvent.LogLevel.ERROR) {
                logError.append(message).append('\n');
            }
        }

        @Override
        public void progress(int total, int done) {
        }

        @Override
        public void diagnostic(jo.forge.engine.diag.Diagnostic diagnostic) {
            diagnostics.add(diagnostic);
        }

        @Override
        public void buildFinished(jo.forge.api.BuildEvent.BuildFinished finished) {
        }

        @Override
        public String lastFailure() {
            return firstFailure.get();
        }

        @Override
        public void taskFailed(String taskName) {
            firstFailure.compareAndSet(null, taskName);
        }
    }
}
