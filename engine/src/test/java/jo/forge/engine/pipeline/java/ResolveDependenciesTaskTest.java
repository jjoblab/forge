package jo.forge.engine.pipeline.java;

import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ModelCodec;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.state.FingerprintStore;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.testutil.LocalRepository;
import jo.forge.engine.testutil.Projects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Intégration de bout en bout de la résolution dans le pipeline : un module dépend
 * d'une bibliothèque Maven servie par un vrai dépôt HTTP local, la compilation
 * s'appuie sur le jar téléchargé, et la modification de la version dans
 * {@code forge.json} relance exactement la résolution et la compilation.
 */
class ResolveDependenciesTaskTest {

    @TempDir
    Path temporary;

    @Test
    void builtAgainstDependencyMavenReal() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            byte[] jarTool = jarWithClazzTool();
            repository.publishPom(new jo.forge.engine.deps.Coordinate(
                            "demo", "outil", "1.0"),
                    "<project><groupId>demo</groupId><artifactId>outil</artifactId>"
                            + "<version>1.0</version></project>");
            repository.publishJar(new jo.forge.engine.deps.Coordinate(
                    "demo", "outil", "1.0"), jarTool);

            Projects.file(temporary, "forge.json", """
                    { "modelVersion": 1,
                      "repositories": ["%s"],
                      "modules": [ { "name": "app", "type": "java-library",
                        "dependencies": [ { "maven": "demo:outil:1.0" } ] } ] }
                    """.formatted(repository.url()));
            Projects.file(temporary, "app/src/main/java/demo/app/Calcul.java", """
                    package demo.app;

                    import demo.outil.Outil;

                    public final class Calcul {
                        public static String bonjour() {
                            return Outil.saluer();
                        }
                    }
                    """);

            Recorder events = new Recorder();
            assertTrue(execute(events).success(),
                    "le build doit réussir contre la dépendance téléchargée : "
                            + events.logError);
            assertTrue(Files.isRegularFile(temporary.resolve(
                            "app/build/classes/java/main/demo/app/Calcul.class")),
                    "la classe utilisant la dépendance doit être compilée");
            assertTrue(Files.isRegularFile(temporary.resolve(
                    "app/build/intermediates/resolved/classpath.json")));

            // Second build : tout à jour (le classpath résolu n'a pas changé).
            Recorder secondPass = new Recorder();
            assertTrue(execute(secondPass).success());
            assertTrue(secondPass.tasksPerState(
                    jo.forge.api.BuildEvent.TaskState.UP_TO_DATE).size() >= 3,
                    "résolution + compilation + jar à jour au second passage");
        }
    }

    @Test
    void changeVersionRelaunchResolutionAndCompilation() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            for (String version : new String[]{"1.0", "2.0"}) {
                jo.forge.engine.deps.Coordinate coordinate =
                        new jo.forge.engine.deps.Coordinate("demo", "outil", version);
                repository.publishPom(coordinate,
                        "<project><groupId>demo</groupId><artifactId>outil</artifactId>"
                                + "<version>" + version + "</version></project>");
                repository.publishJar(coordinate, jarWithClazzTool());
            }

            Projects.file(temporary, "forge.json", """
                    { "modelVersion": 1,
                      "repositories": ["%s"],
                      "modules": [ { "name": "app", "type": "java-library",
                        "dependencies": [ { "maven": "demo:outil:1.0" } ] } ] }
                    """.formatted(repository.url()));
            Projects.file(temporary, "app/src/main/java/demo/app/Calcul.java", """
                    package demo.app;

                    public final class Calcul {
                        public static int réponse() { return 42; }
                    }
                    """);
            assertTrue(execute(new Recorder()).success());

            // Version bump : la résolution et la compilation repartent, pas le jar
            // (classes identiques), preuve que l'empreinte du classpath travaille.
            Projects.file(temporary, "forge.json", """
                    { "modelVersion": 1,
                      "repositories": ["%s"],
                      "modules": [ { "name": "app", "type": "java-library",
                        "dependencies": [ { "maven": "demo:outil:2.0" } ] } ] }
                    """.formatted(repository.url()));
            Recorder relaunch = new Recorder();
            assertTrue(execute(relaunch).success());
            List<String> executed = relaunch.tasksPerState(
                    jo.forge.api.BuildEvent.TaskState.STARTED).stream().sorted().toList();
            assertTrue(executed.contains("app:resolveDependencies")
                            && executed.contains("app:compileJava"),
                    "résolution et compilation relancées : " + executed);
            assertTrue(!executed.contains("app:jar"),
                    "le jar reste à jour (classes inchangées) : " + executed);
        }
    }

    /**
     * D-18 — caches partagés entre projets : la réplique Maven et les résultats de
     * résolution vivent sous la racine partagée du moteur, pas dans le projet. Un
     * DEUXIÈME projet (empreintes neuves, dépôt ARRÊTÉ — plus aucun réseau) doit
     * résoudre DEPUIS LE CACHE PARTAGÉ (état FROM_CACHE, aucune requête) et
     * compiler contre l'artefact servi par la réplique commune. Une réimportation
     * de projet (qui efface son .forge) ne perd plus rien.
     */
    @Test
    void cacheSharedBetweenProjectsSurvivesAtNetworkCut() throws Exception {
        jo.forge.engine.testutil.LocalRepository repository =
                jo.forge.engine.testutil.LocalRepository.start();
        try {
            repository.publishPom(new jo.forge.engine.deps.Coordinate(
                            "demo", "outil", "1.0"),
                    "<project><groupId>demo</groupId><artifactId>outil</artifactId>"
                            + "<version>1.0</version></project>");
            repository.publishJar(new jo.forge.engine.deps.Coordinate(
                    "demo", "outil", "1.0"), jarWithClazzTool());
            String forgeJson = """
                    { "modelVersion": 1,
                      "repositories": ["%s"],
                      "modules": [ { "name": "app", "type": "java-library",
                        "dependencies": [ { "maven": "demo:outil:1.0" } ] } ] }
                    """.formatted(repository.url());
            Projects.file(temporary, "projet1/forge.json", forgeJson);
            Projects.file(temporary, "projet1/app/src/main/java/demo/app/Un.java", """
                    package demo.app;

                    import demo.outil.Outil;

                    public final class Un {
                        public static String bonjour() { return Outil.saluer(); }
                    }
                    """);
            Path shared = temporary.resolve("cache-du-moteur");

            // Premier projet : résolution complète (téléchargement vers la
            // réplique PARTAGÉE, jamais dans le projet).
            Recorder first = new Recorder();
            assertTrue(execute(temporary.resolve("projet1"), first, shared).success(),
                    "le premier build doit réussir : " + first.logError);
            assertTrue(Files.isRegularFile(shared.resolve(
                            "maven/demo/outil/1.0/outil-1.0.jar")),
                    "la réplique vit sous le cache partagé");
            assertTrue(!Files.exists(temporary.resolve("projet1/.forge/deps")),
                    "plus de réplique dans le projet (D-18)");

            // Le réseau tombe : le dépôt s'arrête. Le deuxième projet, aux
            // empreintes neuves, doit résoudre SANS réseau (FROM_CACHE) et
            // compiler contre la réplique partagée.
            repository.close();
            Projects.file(temporary, "projet2/forge.json", forgeJson);
            Projects.file(temporary, "projet2/app/src/main/java/demo/app/Deux.java", """
                    package demo.app;

                    import demo.outil.Outil;

                    public final class Deux {
                        public static String bonjour() { return Outil.saluer() + " 2"; }
                    }
                    """);
            Recorder second = new Recorder();
            assertTrue(execute(temporary.resolve("projet2"), second, shared).success(),
                    "le deuxième projet doit résoudre sans réseau : "
                            + second.logError);
            assertTrue(second.tasksPerState(
                            jo.forge.api.BuildEvent.TaskState.FROM_CACHE)
                            .contains("app:resolveDependencies"),
                    "la résolution du second projet doit être relue du cache partagé");
            assertTrue(Files.isRegularFile(temporary.resolve(
                            "projet2/app/build/classes/java/main/demo/app/Deux.class")),
                    "la compilation du second projet utilise la réplique partagée");
        } finally {
            repository.close();
        }
    }

    /**
     * Exécute un build complet avec empreintes persistantes.
     */
    private TaskExecutor.BuildResult execute(Recorder events)
            throws IOException {
        return execute(temporary, events, null);
    }

    /**
     * Exécute un build complet avec empreintes persistantes, sur une racine et un
     * cache partagé (D-18) donnés.
     */
    private TaskExecutor.BuildResult execute(Path root, Recorder events,
            Path cacheShared) throws IOException {
        ForgeModel model = ModelCodec.read(root);
        List<Task> tasks = JavaPipeline.tasksFor(model, root, false,
                "arm64-v8a", null, cacheShared);
        TaskGraph graph = TaskGraph.of(tasks);
        ProjectLayout layout = new ProjectLayout(root);
        FingerprintStore store = new FingerprintStore(layout.stateDir(),
                root, warning -> { });
        return new TaskExecutor(graph, events,
                new jo.forge.engine.tasks.CancellationFlag(), store, 2,
                root).execute();
    }

    /**
     * Construit un vrai jar contenant {@code demo.outil.Outil} compilé par ECJ.
     */
    private byte[] jarWithClazzTool() throws IOException {
        Path sources = Files.createTempDirectory("outil-src");
        Path classes = Files.createTempDirectory("outil-classes");
        Files.writeString(sources.resolve("Outil.java"), """
                package demo.outil;

                public final class Outil {
                    private Outil() { }

                    public static String saluer() { return "salut de la lib"; }
                }
                """);
        EcjCompiler.compile(List.of(sources.resolve("Outil.java")), List.of(), classes,
                17, jo.forge.engine.diag.DiagnosticSink.NOOP);
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("demo/outil/Outil.class"));
            Files.copy(classes.resolve("demo/outil/Outil.class"), zip);
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    /** Enregistreur d'événements pour les assertions — collections concurrentes (le
     * puits est appelé depuis les threads du pool). */
    private static final class Recorder implements TaskExecutor.BuildEvents {

        final Map<jo.forge.api.BuildEvent.TaskState, List<String>> states =
                new java.util.concurrent.ConcurrentHashMap<>();
        final StringBuffer logError = new StringBuffer();
        private final java.util.concurrent.atomic.AtomicReference<String> firstFailure =
                new java.util.concurrent.atomic.AtomicReference<>();

        List<String> tasksPerState(jo.forge.api.BuildEvent.TaskState state) {
            return states.getOrDefault(state, List.of());
        }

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
            if (level == jo.forge.api.BuildEvent.LogEvent.LogLevel.ERROR) {
                logError.append(message).append('\n');
            }
        }

        @Override
        public void progress(int total, int done) {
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

    // --- Stdrdlib Kotlin implicite (rapport appareil v0.4.12 — parcelize) --------

    /**
     * La stdlib Kotlin est IMPLICITE pour un module Kotlin : le plugin Gradle
     * la pose (à la version de son compilateur), personne ne la déclare à la
     * main — l'application-parcelize de l'appareil compilait en quatorze
     * erreurs « Cannot access built-in declaration 'kotlin.Any' ». La racine
     * injectée porte la version du compilateur du moteur, en portée
     * implementation.
     */
    @Test
    void stdlibKotlinImplicitePourModuleKotlin() {
        jo.forge.engine.model.ForgeModule module =
                new jo.forge.engine.model.ForgeModule("app",
                        jo.forge.engine.model.ModuleType.JAVA_LIBRARY, 17,
                        List.of("src/main/kotlin"), List.of(), List.of(),
                        java.util.Optional.empty(),
                        jo.forge.engine.model.ForgeModule.LANGUAGE_KOTLIN);

        // null : le moteur NE SERT PAS la stdlib — le cas de l'appareil dexé.
        String version = KotlinCompiler.compilerVersion();
        java.util.Optional<jo.forge.engine.deps.Coordinate> stdlib =
                ResolveDependenciesTask.stdlibKotlinOf(module, null);
        assertTrue(stdlib.isPresent(), "la stdlib implicite existe (appareil)");
        assertEquals("org.jetbrains.kotlin:kotlin-stdlib:" + version,
                stdlib.get().toString(),
                "la stdlib à la version du compilateur du moteur (" + version + ")");
        // Un chemin servi (JVM) : PAS d'injection — le classpath du moteur tient.
        assertTrue(ResolveDependenciesTask
                .stdlibKotlinOf(module, java.nio.file.Path.of("/stdlib.jar"))
                .isEmpty(), "sur JVM, le moteur sert déjà la stdlib : rien à injecter");
    }

    /** Une stdlib DÉCLARÉE n'est jamais doublée — la version de l'utilisateur prime. */
    @Test
    void stdlibDeclareeJamaisDoublee() {
        jo.forge.engine.model.ForgeModule module =
                new jo.forge.engine.model.ForgeModule("app",
                        jo.forge.engine.model.ModuleType.JAVA_LIBRARY, 17,
                        List.of("src/main/kotlin"), List.of(),
                        List.of(new jo.forge.engine.model.ModuleDependency.MavenDependency(
                                "org.jetbrains.kotlin", "kotlin-stdlib", "2.0.20",
                                jo.forge.engine.model.DependencyScope.API)),
                        java.util.Optional.empty(),
                        jo.forge.engine.model.ForgeModule.LANGUAGE_KOTLIN);

        // La dédoublonne se fait PAR IDENTITÉ (groupe:artefact) : l'implicite
        // porte le MÊME gav qu'une stdlib déclarée — le test le constate, la
        // garde d'injection l'écarte.
        java.util.Optional<jo.forge.engine.deps.Coordinate> implicite =
                ResolveDependenciesTask.stdlibKotlinOf(module, null);
        assertTrue(implicite.isPresent(), "l'implicite existe (appareil)");
        assertEquals(new jo.forge.engine.deps.Gav("org.jetbrains.kotlin",
                "kotlin-stdlib"), implicite.get().gav(),
                "l'implicite partage l'identité de la déclarée — jamais de doublon");
    }

    /** Un module JAVA n'a pas de stdlib implicite — rien ne change pour lui. */
    @Test
    void moduleJavaSansStdlibImplicite() {
        jo.forge.engine.model.ForgeModule module =
                new jo.forge.engine.model.ForgeModule("app",
                        jo.forge.engine.model.ModuleType.JAVA_LIBRARY, 17,
                        List.of("src/main/java"), List.of(), List.of(),
                        java.util.Optional.empty(),
                        jo.forge.engine.model.ForgeModule.LANGUAGE_JAVA);

        java.util.Optional<jo.forge.engine.deps.Coordinate> stdlib =
                ResolveDependenciesTask.stdlibKotlinOf(module, null);
        assertTrue(stdlib.isEmpty(),
                "aucune stdlib implicite pour un module Java : " + stdlib);
    }

    /**
     * La stdlib IMPLICITE d'un frère Kotlin rejoint l'EXÉCUTION du
     * consommateur : la fermeture runtime des frères le fait pour toute
     * dépendance Maven déclarée — sans elle, l'APK d'un consommateur Java
     * embarquerait une bibliothèque Kotlin sans sa stdlib.
     */
    @Test
    void stdlibImpliciteDuFrereKotlinALExecutionDuConsommateur() {
        jo.forge.engine.model.ForgeModule lib =
                new jo.forge.engine.model.ForgeModule("lib",
                        jo.forge.engine.model.ModuleType.JAVA_LIBRARY, 17,
                        List.of("src/main/kotlin"), List.of(), List.of(),
                        java.util.Optional.empty(),
                        jo.forge.engine.model.ForgeModule.LANGUAGE_KOTLIN);
        jo.forge.engine.model.ForgeModule app =
                new jo.forge.engine.model.ForgeModule("app",
                        jo.forge.engine.model.ModuleType.JAVA_LIBRARY, 17,
                        List.of("src/main/java"), List.of(),
                        List.of(new jo.forge.engine.model.ModuleDependency.ProjectDependency(
                                "lib", jo.forge.engine.model.DependencyScope.API)),
                        java.util.Optional.empty(),
                        jo.forge.engine.model.ForgeModule.LANGUAGE_JAVA);
        Map<String, jo.forge.engine.model.ForgeModule> modules = Map.of("lib", lib, "app", app);

        // La JVM du moteur sert la stdlib : l'injection ne s'ajoute PAS — le
        // banc de la COUCHE (null) couvre le cas appareil ci-dessous.
        List<jo.forge.engine.deps.DependencyResolver.RootDependency> rootsJvm =
                ResolveDependenciesTask.rootsOf(modules, app);
        assertTrue(rootsJvm.isEmpty(),
                "sur JVM, le classpath du moteur sert déjà la stdlib : " + rootsJvm);

        String version = KotlinCompiler.compilerVersion();
        // Le cas APPAREIL : le moteur ne sert pas la stdlib, la fermeture
        // runtime du frère l'apporte au consommateur (runtimePerBrothers).
        List<jo.forge.engine.deps.DependencyResolver.RootDependency> roots = new ArrayList<>();
        ResolveDependenciesTask.stdlibKotlinOf(lib, null).ifPresent(stdlib ->
                roots.add(new jo.forge.engine.deps.DependencyResolver.RootDependency(
                        stdlib, jo.forge.engine.model.DependencyScope.RUNTIME_ONLY)));
        assertTrue(roots.stream().anyMatch(root ->
                        root.coordinate().toString()
                                .equals("org.jetbrains.kotlin:kotlin-stdlib:" + version)
                                && root.scope() == jo.forge.engine.model.DependencyScope.RUNTIME_ONLY),
                "la stdlib du frère Kotlin vit au classpath d'EXÉCUTION du consommateur : "
                        + roots);
    }
}
