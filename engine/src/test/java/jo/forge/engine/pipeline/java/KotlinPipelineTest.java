package jo.forge.engine.pipeline.java;

import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ModelCodec;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.state.FingerprintStore;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.testutil.Projects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tests de la chaîne Kotlin (feuille de route langages, v0.2.9) : câblage du
 * module Kotlin en tâches (compileKotlin AVANT compileJava, jar au bout), build
 * complet MIXTE — le Java du module compile CONTRE les classes Kotlin — avec
 * exécution réelle du résultat, et diagnostic structuré d'une erreur de
 * compilation Kotlin.
 *
 * <p>v0.2.11 : compilation JOINTE (le Kotlin voit le Java du même module),
 * maison Kotlin + racine de configuration IntelliJ explicites (correctif ART),
 * et message actionnable quand la stdlib manque au classpath.</p>
 *
 * <p>Le compilateur Kotlin vient du classpath de TEST (kotlin-compiler-embeddable) ;
 * sur l'appareil il vient du composant {@code kotlin-compiler} installé. Sans lui,
 * les tests de compilation sont IGNORÉS (assumeTrue), pas échoués.</p>
 */
class KotlinPipelineTest {

    @TempDir
    Path temporary;

    @Test
    void wiringOfModuleKotlin() throws IOException {
        projectKotlin();
        ForgeModel model = ModelCodec.read(temporary);
        List<Task> tasks = JavaPipeline.tasksFor(model, temporary);

        // 7 tâches : resolve, compileKotlin, compileJava, jar, compileTestKotlin,
        // compileTestJava, test (le source set de test, lot L3 — depuis v0.4.2,
        // les tests KOTLIN compilent aussi, avant les tests Java).
        assertEquals(7, tasks.size(), "resolve + compileKotlin + compileJava + jar"
                + " + compileTestKotlin + compileTestJava + test : "
                + tasks.stream().map(Task::name).toList());
        Map<String, Task> perName = tasks.stream()
                .collect(Collectors.toMap(Task::name, t -> t));
        assertEquals(List.of("kalc:resolveDependencies"),
                perName.get("kalc:compileKotlin").dependencies(),
                "compileKotlin suit sa résolution");
        assertTrue(perName.get("kalc:compileJava").dependencies()
                        .contains("kalc:compileKotlin"),
                "le Java compile APRÈS le Kotlin du même module");
        assertEquals(List.of("kalc:compileJava"),
                perName.get("kalc:jar").dependencies());
        assertTrue(perName.get("kalc:compileTestKotlin").dependencies()
                        .contains("kalc:compileKotlin"),
                "les tests Kotlin compilent APRÈS le Kotlin principal");
        assertTrue(perName.get("kalc:compileTestJava").dependencies()
                        .contains("kalc:compileTestKotlin"),
                "les tests Java compilent APRÈS les tests Kotlin");
    }

    @Test
    void buildCompleteKotlinWithJavaAgainstClasses() throws Exception {
        assumeTrue(KotlinCompiler.available(),
                "kotlin-compiler-embeddable requis sur le classpath de test");
        projectKotlin();

        Recorder events = new Recorder();
        TaskExecutor.BuildResult result = execute(events);
        assertTrue(result.success(),
                "le build mixte Kotlin+Java doit réussir : " + result
                        + " — diagnostics : " + events.diagnostics.stream()
                        .map(jo.forge.engine.diag.Diagnostic::toLogLine).toList());

        // Le jar contient les classes DES DEUX langages (même répertoire de
        // sortie, un seul module pour l'aval).
        Path jar = temporary.resolve("kalc/build/libs/kalc.jar");
        try (ZipFile archive = new ZipFile(jar.toFile())) {
            assertTrue(archive.getEntry("demo/Calculs.class") != null,
                    "la classe Kotlin est dans le jar");
            assertTrue(archive.getEntry("demo/Principal.class") != null,
                    "la classe Java est dans le jar");
        }

        // Exécution RÉELLE du résultat : le Java appelle l'objet Kotlin, la
        // bibliothèque standard Kotlin du classpath sert l'exécution. C'est la
        // preuve de bout en bout (compilation, classpath, bytecode).
        String exited = executeJava(
                temporary.resolve("kalc/build/classes/java/main")
                        + java.io.File.pathSeparator
                        + temporary.resolve("kalc/build/classes/kotlin/main"),
                "demo.Principal");
        assertTrue(exited.contains("doubled=42"),
                "le Java exécute le Kotlin : " + exited);
    }

    @Test
    void errorOfCompilationKotlinGivesDiagnosticStructured() throws Exception {
        assumeTrue(KotlinCompiler.available(),
                "kotlin-compiler-embeddable requis sur le classpath de test");
        projectKotlin();
        // Faute de syntaxe : « fun » mal formé.
        Projects.file(temporary, "kalc/src/main/kotlin/demo/Calculs.kt", """
                package demo

                object Calculs {
                    fu double(x: Int): Int = x * 2
                }
                """);

        Recorder events = new Recorder();
        TaskExecutor.BuildResult result = execute(events);
        assertTrue(!result.success(), "la compilation doit échouer");

        // Un diagnostic structuré, localisé au fichier fautif, outil kotlinc.
        assertTrue(events.diagnostics.stream().anyMatch(diagnostic ->
                        diagnostic.tool().equals(KotlinCompiler.TOOL)
                                && diagnostic.file().endsWith("Calculs.kt")
                                && diagnostic.line() > 0),
                "diagnostic localisé attendu, reçus : "
                        + events.diagnostics.stream()
                        .map(diagnostic -> diagnostic.toLogLine()).toList());
    }

    @Test
    void moduleWithoutSourceKotlinPassesWithoutFailure() throws Exception {
        // Un module déclaré kotlin mais Java pur : compileKotlin ne fait rien,
        // compileJava compile, le jar sort — la déclaration n'est jamais un piège.
        assumeTrue(KotlinCompiler.available(),
                "kotlin-compiler-embeddable requis sur le classpath de test");
        projectKotlin();
        Files.delete(temporary.resolve("kalc/src/main/kotlin/demo/Calculs.kt"));
        Projects.file(temporary, "kalc/src/main/java/demo/Principal.java", """
                package demo;

                public final class Principal {
                    public static void main(String[] args) {
                        System.out.println("java seul");
                    }
                }
                """);

        TaskExecutor.BuildResult result = execute(new Recorder());
        assertTrue(result.success(), "build sans .kt : " + result);
    }

    @Test
    void compilationJoinedKotlinVoitJavaOfModule() throws Exception {
        assumeTrue(KotlinCompiler.available(),
                "kotlin-compiler-embeddable requis sur le classpath de test");
        // Le Kotlin référencE le Java du MÊME module (l'inverse du test précédent)
        // — impossible avant v0.2.11 : kotlinc ne voyait que les .kt.
        Projects.file(temporary, "forge.json", """
                { "modelVersion": 1,
                  "repositories": [],
                  "modules": [
                    { "name": "kalc", "type": "java-library", "language": "kotlin" }
                  ] }
                """);
        Projects.file(temporary, "kalc/src/main/java/demo/Devise.java", """
                package demo;

                public enum Devise {
                    EURO("\u20ac"),
                    DOLLAR("$");

                    private final String symbole;

                    Devise(String symbole) {
                        this.symbole = symbole;
                    }

                    public String symbole() {
                        return symbole;
                    }
                }
                """);
        Projects.file(temporary, "kalc/src/main/kotlin/demo/Calculs.kt", """
                package demo

                object Calculs {
                    fun prixLibellé(montant: Int, devise: Devise): String =
                            "$montant${devise.symbole()}"
                }
                """);
        Projects.file(temporary, "kalc/src/main/java/demo/Principal.java", """
                package demo;

                public final class Principal {
                    private Principal() { }

                    public static void main(String[] args) {
                        System.out.println(Calculs.INSTANCE.prixLibellé(42, Devise.EURO));
                    }
                }
                """);

        Recorder events = new Recorder();
        TaskExecutor.BuildResult result = execute(events);
        assertTrue(result.success(), "la compilation jointe doit réussir : " + result
                + " — diagnostics : " + events.diagnostics.stream()
                .map(jo.forge.engine.diag.Diagnostic::toLogLine).toList());

        // Le Java n'est JAMAIS émis par kotlinc : Devise.class et Principal.class
        // viennent d'ECJ, après. D9 : les langages vivent dans des répertoires
        // DISTINCTS.
        Path classesKotlin = temporary.resolve("kalc/build/classes/kotlin/main");
        Path classesJava = temporary.resolve("kalc/build/classes/java/main");
        assertTrue(Files.isRegularFile(classesKotlin.resolve("demo/Calculs.class"))
                        && Files.isRegularFile(classesJava.resolve("demo/Principal.class"))
                        && Files.isRegularFile(classesJava.resolve("demo/Devise.class")),
                "les trois classes existent (Kotlin émise par kotlinc, Java par ECJ) : "
                        + classesKotlin + " / " + classesJava);

        String exited = executeJava(classesJava + java.io.File.pathSeparator
                + classesKotlin, "demo.Principal");
        assertTrue(exited.contains("42\u20ac"),
                "le Kotlin a bien résolu le Java du même module : " + exited);
    }

    @Test
    void homeKotlinExpliciteOfComponentNeCaseStepCompilation() throws Exception {
        assumeTrue(KotlinCompiler.available(),
                "kotlin-compiler-embeddable requis sur le classpath de test");
        projectKotlin();
        // Le composant kotlin-compiler tel que l'installateur le pose sur
        // l'appareil : lib/kotlin-compiler.jar, à plat (convention réelle,
        // v0.2.12 — les composants applicatifs vont dans lib/, seuls les
        // outils par ABI vont dans components/ ; ici la copie du jar embarqué
        // du classpath de test, les arguments -kotlin-home et
        // -Xintellij-plugin-root sont les mêmes).
        Path jarEmbedded = KotlinCompiler.jarOfClazz(
                "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler");
        assertNotNull(jarEmbedded,
                "le jar du compilateur doit être localisable sur le classpath de test");
        Path home = temporary.resolve("engines/0.2.11");
        Files.createDirectories(home.resolve("lib"));
        Files.copy(jarEmbedded,
                home.resolve("lib/kotlin-compiler.jar"));
        // Le jar posé doit être celui que le pipeline localise (sinon le test
        // ne teste rien : jarComposant retournerait null silencieusement).
        assertEquals(home.resolve("lib/kotlin-compiler.jar"),
                KotlinCompiler.jarComponent(home),
                "le pipeline doit localiser le jar à la convention d'installation");

        ForgeModel model = ModelCodec.read(temporary);
        List<Task> tasks = JavaPipeline.tasksFor(model, temporary,
                false, "arm64-v8a", home);
        TaskGraph graph = TaskGraph.of(tasks);
        ProjectLayout layout = new ProjectLayout(temporary);
        FingerprintStore store = new FingerprintStore(layout.stateDir(),
                temporary, warning -> { });
        TaskExecutor executor = new TaskExecutor(graph, new Recorder(),
                new jo.forge.engine.tasks.CancellationFlag(), store, 2, temporary);
        assertTrue(executor.execute().success(),
                "le build doit réussir avec la maison et la racine explicites");
        assertTrue(Files.isRegularFile(temporary.resolve("kalc/build/libs/kalc.jar")),
                "le jar sort malgré les arguments supplémentaires");
    }

    @Test
    void stdlibAbsentIsStatedClearly() {
        // Le jar du moteur la porte → tout va bien.
        assertNull(KotlinCompiler.problemStdlib(Path.of("kotlin-compiler.jar"),
                List.of()));
        // Dépendance Maven du module au classpath → tout va bien (chemin appareil).
        assertNull(KotlinCompiler.problemStdlib(null,
                List.of(Path.of("cache/kotlin-stdlib-2.0.21.jar"))));
        // Nulle part (appareil, module sans dépendance) → message actionnable.
        String message = KotlinCompiler.problemStdlib(null,
                List.of(Path.of("components/platform-34/android.jar")));
        assertNotNull(message, "l'absence de stdlib doit être dite");
        assertTrue(message.contains("kotlin-stdlib"),
                "le message cite la dépendance à déclarer : " + message);
    }

    @Test
    void probeComposedInJarsAndDirectories() throws Exception {
        // Un jar fixture portant l'annotation Composable : la sonde doit la voir
        // SANS ouvrir une vraie compilation.
        Path jarRuntime = temporary.resolve("runtime-stub.jar");
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(jarRuntime))) {
            zip.putNextEntry(new java.util.zip.ZipEntry(
                    "androidx/compose/runtime/Composable.class"));
            zip.write(new byte[] {1, 2, 3});
            zip.closeEntry();
        }
        Path classesDirectory = temporary.resolve("classes");
        Files.createDirectories(
                classesDirectory.resolve("androidx/compose/runtime"));
        Files.write(classesDirectory
                .resolve("androidx/compose/runtime/Composable.class"), new byte[] {1});

        assertTrue(KotlinCompiler.moduleComposed(List.of(jarRuntime)),
                "un jar qui porte le runtime Compose active le plugin");
        assertTrue(KotlinCompiler.moduleComposed(List.of(classesDirectory)),
                "…comme un répertoire de classes");
        assertTrue(!KotlinCompiler.moduleComposed(List.of()),
                "sans runtime Compose, pas de plugin");

        Path jarInnocent = temporary.resolve("innocent.jar");
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(jarInnocent))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("demo/Autre.class"));
            zip.write(new byte[] {1});
            zip.closeEntry();
        }
        assertTrue(!KotlinCompiler.moduleComposed(List.of(jarInnocent)),
                "un jar sans runtime Compose n'active rien");
    }

    @Test
    void pluginComposedAppliedSignalsCallsInterdits() throws Exception {
        // Le plugin vient du classpath de TEST (kotlin-compose-compiler-plugin-
        // embeddable, version du compilateur embarqué) — comme le compilateur.
        assumeTrue(KotlinCompiler.available(),
                "kotlin-compiler-embeddable requis sur le classpath de test");
        assumeTrue(KotlinCompiler.jarComposedPlugin(null) != null,
                "kotlin-compose-compiler-plugin-embeddable requis sur le classpath "
                        + "de test");

        // 1. Runtime Compose STUB : la seule annotation @Composable suffit au
        //    frontal du plugin pour refuser un appel hors contexte composable —
        //    le motif du test d'erreur de plugin du moteur de référence.
        Path stubClasses = temporary.resolve("stub-classes");
        Path stubSource = temporary.resolve("Composable.kt");
        Files.writeString(stubSource, """
                package androidx.compose.runtime

                annotation class Composable
                """);
        jo.forge.engine.diag.DiagnosticSink sinkStub =
                diagnostic -> { };
        assertTrue(KotlinCompiler.compiler(List.of(stubSource), List.of(), List.of(),
                        List.of(), null, List.of(), stubClasses, 17, sinkStub).success(),
                "le stub d'annotation compile sans le plugin");
        Path jarStub = temporary.resolve("runtime-stub.jar");
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(jarStub));
             var walk = Files.walk(stubClasses)) {
            for (Path clazz : walk.filter(Files::isRegularFile).toList()) {
                zip.putNextEntry(new java.util.zip.ZipEntry(
                        stubClasses.relativize(clazz).toString()));
                zip.write(Files.readAllBytes(clazz));
                zip.closeEntry();
            }
        }

        // 2. Publication du stub sur un dépôt local : la résolution Maven le met
        //    au classpath de compilation, la sonde voit le runtime.
        try (jo.forge.engine.testutil.LocalRepository repository =
                     jo.forge.engine.testutil.LocalRepository.start()) {
            jo.forge.engine.deps.Coordinate stub =
                    new jo.forge.engine.deps.Coordinate(
                            "androidx.compose.runtime", "runtime-stub", "1.0");
            repository.publishPom(stub, """
                    <project><groupId>androidx.compose.runtime</groupId>
                    <artifactId>runtime-stub</artifactId><version>1.0</version>
                    </project>
                    """);
            repository.publishJar(stub, Files.readAllBytes(jarStub));

            Projects.file(temporary, "forge.json", """
                    { "modelVersion": 1,
                      "repositories": [ "%s" ],
                      "modules": [
                        { "name": "kalc", "type": "java-library", "language": "kotlin",
                          "dependencies": [
                            { "maven": "androidx.compose.runtime:runtime-stub:1.0" } ] }
                      ] }
                    """.formatted(repository.url()));
            Projects.file(temporary, "kalc/src/main/kotlin/demo/Appel.kt", """
                    package demo

                    import androidx.compose.runtime.Composable

                    @Composable
                    fun Titre() { }

                    fun appelInterdit() {
                        Titre()
                    }
                    """);

            Recorder events = new Recorder();
            TaskExecutor.BuildResult result = execute(events);
            assertTrue(!result.success(),
                    "un appel de composable hors contexte composable est un échec "
                            + "de build : " + result);
            assertTrue(events.diagnostics.stream().anyMatch(diagnostic ->
                            diagnostic.tool().equals(KotlinCompiler.TOOL)
                                    && diagnostic.message() != null
                                    && diagnostic.message().contains("omposable")),
                    "le diagnostic vient du PLUGIN Compose (il nomme Composable), "
                            + "reçus : " + events.diagnostics.stream()
                            .map(jo.forge.engine.diag.Diagnostic::toLogLine).toList());
        }
    }

    // ---- Harnais -----------------------------------------------------------

    /** Projet d'un module Kotlin, sources Kotlin ET Java (le Java appelle le Kotlin). */
    private void projectKotlin() throws IOException {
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
                }
                """);
        Projects.file(temporary, "kalc/src/main/java/demo/Principal.java", """
                package demo;

                public final class Principal {
                    public static void main(String[] args) {
                        System.out.println("doubled=" + Calculs.INSTANCE.doubler(21));
                    }
                }
                """);
    }

    /** Exécute un build complet avec empreintes persistantes (harnais du pipeline Java). */
    private TaskExecutor.BuildResult execute(Recorder events) throws IOException {
        ForgeModel model = ModelCodec.read(temporary);
        List<Task> tasks = JavaPipeline.tasksFor(model, temporary);
        TaskGraph graph = TaskGraph.of(tasks);
        ProjectLayout layout = new ProjectLayout(temporary);
        FingerprintStore store = new FingerprintStore(layout.stateDir(),
                temporary, warning -> { });
        TaskExecutor executor = new TaskExecutor(graph, events,
                new jo.forge.engine.tasks.CancellationFlag(), store, 2, temporary);
        return executor.execute();
    }

    /**
     * Lance la machine virtuelle de test sur les classes compilées : le classpath
     * ajoute le jar du compilateur embarqué et la bibliothèque standard Kotlin,
     * trouvés sur le classpath de test (l'exécution Kotlin exige la stdlib —
     * à l'usage réel, elle vient du résolveur Maven du module).
     */
    private static String executeJava(String classes, String clazzMain)
            throws IOException, InterruptedException {
        String executable = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        StringBuilder classpath = new StringBuilder(classes);
        for (String entered : System.getProperty("java.class.path")
                .split(java.io.File.pathSeparator)) {
            String name = Path.of(entered).getFileName().toString();
            if (name.startsWith("kotlin-compiler-embeddable-")
                    || name.startsWith("kotlin-stdlib-")) {
                classpath.append(java.io.File.pathSeparator).append(entered);
            }
        }
        Process process = new ProcessBuilder(executable, "-cp", classpath.toString(),
                clazzMain).redirectErrorStream(true).start();
        String exited = new String(process.getInputStream().readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8);
        if (!process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("l'exécution de " + clazzMain + " a dépassé le délai");
        }
        return exited;
    }

    /** Enregistreur d'événements (harnais du pipeline Java) — mémorise l'échec,
     * sans quoi l'exécuteur croit le build réussi (les tâches bloquées comptent
     * comme terminées et SONT des terminaisons légitimes). */
    private static final class Recorder implements TaskExecutor.BuildEvents {

        final Map<jo.forge.api.BuildEvent.TaskState, List<String>> states =
                new java.util.concurrent.ConcurrentHashMap<>();
        final List<jo.forge.engine.diag.Diagnostic> diagnostics =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        private final java.util.concurrent.atomic.AtomicReference<String> firstFailure =
                new java.util.concurrent.atomic.AtomicReference<>();

        @Override
        public String buildId() {
            return "test";
        }

        @Override
        public void taskState(jo.forge.api.BuildEvent.TaskStateEvent event) {
            states.computeIfAbsent(event.state(),
                            k -> new java.util.concurrent.CopyOnWriteArrayList<>())
                    .add(event.taskName());
        }

        @Override
        public void log(jo.forge.api.BuildEvent.LogEvent.LogLevel level, String message) {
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
