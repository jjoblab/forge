package jo.forge.engine.pipeline.java;

import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskIO;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Tâche {@code <module>:compileTestKotlin} (v0.4.2) : compile les sources
 * KOTLIN du source set de TEST du module ({@code src/test/kotlin}) avec le
 * compilateur embarqué, en compilation JOINTE avec les sources de test Java
 * ({@code src/test/java} — parsées pour la résolution de symboles, jamais
 * émises), contre les classes du module, celles de ses dépendances de projet
 * et le classpath de test résolu (dépendances {@code testImplementation} et
 * sœurs).
 *
 * <p>Avant v0.4.2, les sources {@code .kt} du source set de test étaient
 * déclarées dans le modèle (convention d'un module Kotlin :
 * {@code src/test/kotlin} PUIS {@code src/test/java}) mais JAMAIS compilées —
 * la tâche {@code compileTestJava} les signalait comme « à venir » et la tâche
 * {@code test} n'exécutait rien. Un VRAI projet de test (l'exemple
 * {@code kotlin-dsl} : un test Jupiter écrit en Kotlin) a exposé l'écart.</p>
 *
 * <p>La sortie rejoint le MÊME répertoire que {@code compileTestJava}
 * ({@code <module>/build/classes/kotlin/test}) : les deux tâches écrivent des fichiers
 * disjoints, comme {@code compileKotlin}/{@code compileJava} du principal —
 * la tâche {@code <module>:test} n'y voit qu'un source set.</p>
 *
 * <p>Une dépendance Compose du classpath de test active la même sonde de
 * plugin que la compilation principale (le bytecode non transformé d'un
 * composable de test ne s'exécute pas non plus).</p>
 */
public final class KotlinTestCompilerTask implements Task {

    /** Version du code de cette tâche. */
    static final String TASK_VERSION = "2";

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final List<String> compileDependencies;
    private final List<Path> classpathDirs;
    private final List<Path> classesOwn;
    private final List<Path> abiBrothers;
    private final List<Path> platform;
    private final Path classpathFileTest;
    private final Path jarCompiler;
    private final Path jarComposedPlugin;

    /**
     * Crée la tâche.
     *
     * @param module            module Kotlin à tester.
     * @param layout            disposition du projet.
     * @param compileDependencies noms des tâches de compilation des dépendances
     *                            de projet visibles à la compilation.
     * @param classpathDirs     classes du module (principal) + répertoires de
     *                          classes des dépendances de projet.
     * @param platform          bibliothèque de plate-forme ({@code android.jar}
     *                          sur ART), vide sur JVM de bureau.
     * @param classpathFileTest fichier de classpath de TEST résolu.
     * @param jarCompiler       jar du composant kotlin-compiler, ou null sur
     *                          la JVM de développement.
     * @param jarComposedPlugin jar du plugin compilateur Compose, ou null.
     */
    public KotlinTestCompilerTask(ForgeModule module, ProjectLayout layout,
                                  List<String> compileDependencies,
                                  List<Path> classpathDirs, List<Path> platform,
                                  Path classpathFileTest, Path jarCompiler,
                                  Path jarComposedPlugin) {
        this(module, layout, compileDependencies, classpathDirs, List.of(),
                List.of(), platform, classpathFileTest, jarCompiler,
                jarComposedPlugin);
    }

    /**
     * Crée la tâche avec le pacte d'ABI du chantier 3.
     *
     * @param classesOwn    classes MAIN du module au classpath de test —
     *                      hashées par leur CONTENU.
     * @param abiBrothers   fichiers d'ABI des frères — hashés À LA PLACE des
     *                      répertoires des frères.
     */
    public KotlinTestCompilerTask(ForgeModule module, ProjectLayout layout,
                                  List<String> compileDependencies,
                                  List<Path> classpathDirs, List<Path> classesOwn,
                                  List<Path> abiBrothers, List<Path> platform,
                                  Path classpathFileTest, Path jarCompiler,
                                  Path jarComposedPlugin) {
        this.module = module;
        this.layout = layout;
        this.compileDependencies = List.copyOf(compileDependencies);
        this.classpathDirs = List.copyOf(classpathDirs);
        this.classesOwn = List.copyOf(classesOwn);
        this.abiBrothers = List.copyOf(abiBrothers);
        this.platform = List.copyOf(platform);
        this.classpathFileTest = classpathFileTest;
        this.jarCompiler = jarCompiler;
        this.jarComposedPlugin = jarComposedPlugin;
    }

    @Override
    public String name() {
        return module.kotlinCompileTestTaskName();
    }

    @Override
    public List<String> dependencies() {
        List<String> dependencies = new ArrayList<>(compileDependencies);
        dependencies.add(module.kotlinCompileTaskName());
        dependencies.add(module.name() + ":resolveDependencies");
        return dependencies;
    }

    @Override
    public TaskIO io() {
        List<Path> entries = new ArrayList<>(directoriesTest());
        // Chantier 3 : les FRÈRES par leur FICHIER D'ABI, les classes MAIN
        // du module par leur CONTENU (les vieux montages sans fichiers d'ABI
        // gardent les répertoires honnêtes).
        entries.addAll(abiBrothers.isEmpty() ? classpathDirs : classesOwn);
        List<Path> files = new ArrayList<>(List.of(classpathFileTest));
        files.addAll(platform);
        files.addAll(abiBrothers);
        Map<String, String> properties = new java.util.TreeMap<>(
                Map.of("jvmTarget", Integer.toString(module.javaRelease()),
                        "compilateur", "kotlinc:" + KotlinCompiler.compilerVersion()));
        if (jarCompiler != null) {
            files.add(jarCompiler);
        }
        if (jarComposedPlugin != null && Files.isRegularFile(jarComposedPlugin)) {
            files.add(jarComposedPlugin);
        }
        try {
            properties.put("compose", Boolean.toString(classpathComposed()));
        } catch (IOException unreadable) {
            properties.put("compose", "illisible");
        }
        return new TaskIO(files, entries, properties,
                List.of(directoryExited()), TASK_VERSION);
    }

    /** La sonde Compose du classpath de TEST (frères + jars de test résolus). */
    private boolean classpathComposed() throws IOException {
        List<Path> classpath = classpathComplet();
        if (Files.isRegularFile(classpathFileTest)) {
            classpath.addAll(ClasspathFile.readJarsCompilation(classpathFileTest));
        }
        return KotlinCompiler.moduleComposed(classpath);
    }

    /** Le classpath de COMPILATION de test : les frères, puis les classes
     * MAIN du module (l'ordre du montage historique). */
    private List<Path> classpathComplet() {
        List<Path> classpath = new ArrayList<>(classpathDirs);
        classpath.addAll(classesOwn);
        return classpath;
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        AnnotationProcessing.checkKaptWall(module, context);
        List<Path> sources = collection(KotlinCompiler::isSourceKotlin);
        if (sources.isEmpty()) {
            Files.createDirectories(directoryExited());
            context.logger().info(context.texts().noKotlinTestSources());
            return;
        }
        List<Path> sourcesJava = collection(KotlinCompiler::isSourceJava);
        context.logger().debug(context.texts().kotlinTestSourcesCount(sources.size(),
                sourcesJava.size()));
        List<Path> classpath = classpathComplet();
        if (Files.isRegularFile(classpathFileTest)) {
            classpath.addAll(ClasspathFile.readJarsCompilation(classpathFileTest));
        }
        List<Path> plugins = List.of();
        if (KotlinCompiler.moduleComposed(classpath)) {
            if (jarComposedPlugin == null || !Files.isRegularFile(jarComposedPlugin)) {
                String message = context.texts().composePluginMissing(true);
                context.diagnostics().report(
                        jo.forge.engine.diag.Diagnostic.error(KotlinCompiler.TOOL,
                                message));
                throw new IllegalStateException(context.texts()
                        .kotlinTestCompileFailedWith(module.name(), message));
            }
            plugins = List.of(jarComposedPlugin);
            context.logger().info(context.texts().composePluginAppliedTest(
                    jarComposedPlugin.getFileName().toString()));
        }
        // Chantier 1 : kotlinc (tests) dans le travailleur chaud d'abord, le
        // repli local suit — l'opération TOOL couvre les deux chemins. La
        // compilation des TESTS reste COMPLÈTE (chantier 2.B vise les sources
        // principales ; les tests se rejouent peu d'un build à l'autre).
        long toolId = ToolTrace.open(context, name(), "kotlinc");
        KotlinCompiler.CompileResult result;
        try {
            KotlinIncremental.Result warm = CompilerWorker.compilerKotlin(
                    sources, sourcesJava, classpath, platform, jarCompiler,
                    plugins, directoryExited(), module.javaRelease(), null,
                    List.of(), List.of(), null, null, null,
                    context.diagnostics(), context.texts());
            result = warm != null ? warm.result() : KotlinCompiler.compiler(
                    sources, sourcesJava, classpath, platform, jarCompiler,
                    plugins, directoryExited(), module.javaRelease(),
                    module.name(), context.diagnostics(), context.texts());
        } catch (IOException failure) {
            ToolTrace.close(context, toolId, "kotlinc", false, failure);
            throw failure;
        } catch (RuntimeException failure) {
            ToolTrace.close(context, toolId, "kotlinc", false, failure);
            throw failure;
        }
        ToolTrace.close(context, toolId, "kotlinc", result.success(), null);
        for (String line : result.consoleLines()) {
            context.logger().debug(line);
        }
        context.checkCancelled();
        if (!result.success()) {
            throw new IllegalStateException(context.texts()
                    .kotlinTestCompileFailed(module.name(), result.errorCount()));
        }
    }

    /** Répertoires de sources de TEST existants du module. */
    private List<Path> directoriesTest() {
        List<Path> directories = new ArrayList<>();
        for (String path : module.testSources()) {
            Path dir = layout.moduleDir(module.name()).resolve(path);
            if (Files.isDirectory(dir)) {
                directories.add(dir);
            }
        }
        return directories;
    }

    /** Répertoire de sortie : {@code <module>/build/classes/kotlin/test}. */
    private Path directoryExited() {
        return layout.testClassesKotlinDir(module.name());
    }

    /** Collecte triée et déterministe des fichiers d'un filtre sur les tests. */
    private List<Path> collection(java.util.function.Predicate<Path> filter)
            throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path dir : directoriesTest()) {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.filter(Files::isRegularFile)
                        .filter(filter)
                        .forEach(files::add);
            }
        }
        files.sort(Path::compareTo);
        return files;
    }
}
