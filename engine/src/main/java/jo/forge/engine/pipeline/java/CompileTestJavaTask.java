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
 * Tâche {@code <module>:compileTestJava} (lot L3, constat F-6) : compile les
 * sources de TEST du module contre les classes du module, son classpath de
 * compilation et les dépendances de test résolues — jamais contre le
 * classpath de la compilation principale seule.
 *
 * <p>Les dépendances de test ({@code testImplementation} et sœurs) vivent dans
 * leur fichier de classpath propre ({@code <module>/build/intermediates/resolved/
 * classpath-test.json}) : la compilation PRINCIPALE ne les voit jamais, comme
 * Gradle.</p>
 *
 * <p>Périmètre : les sources Java de test ({@code .java}). Depuis v0.4.2,
 * les sources KOTLIN de test ({@code .kt}) compilent par la tâche sœur
 * {@link KotlinTestCompilerTask} ({@code <module>:compileTestKotlin}) — ce
 * module Kotlin en dépend, ses classes rejoignent le MÊME répertoire de
 * sortie ({@code testClasses}) et son classpath.</p>
 */
public final class CompileTestJavaTask implements Task {

    /** Version du code de cette tâche. */
    static final String TASK_VERSION = "2";

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final List<String> dependencies;
    private final List<Path> classpathDirs;
    private final List<Path> abiBrothers;
    private final List<Path> platform;
    private final Path classpathFileTest;

    /**
     * Crée la tâche.
     *
     * @param module           module concerné.
     * @param layout           disposition du projet.
     * @param dependencies     tâches de compilation des dépendances de projet.
     * @param classpathDirs    répertoires de classes des dépendances.
     * @param platform         bibliothèque de plate-forme (android.jar sur ART).
     * @param classpathFileTest fichier de classpath de TEST résolu.
     */
    public CompileTestJavaTask(ForgeModule module, ProjectLayout layout,
                               List<String> dependencies, List<Path> classpathDirs,
                               List<Path> platform, Path classpathFileTest) {
        this(module, layout, dependencies, classpathDirs, List.of(), platform,
                classpathFileTest);
    }

    /**
     * Crée la tâche avec le pacte d'ABI du chantier 3.
     *
     * @param abiBrothers fichiers d'ABI des frères — hashés À LA PLACE des
     *                    répertoires des frères dans l'oracle.
     */
    public CompileTestJavaTask(ForgeModule module, ProjectLayout layout,
                               List<String> dependencies, List<Path> classpathDirs,
                               List<Path> abiBrothers, List<Path> platform,
                               Path classpathFileTest) {
        this.module = module;
        this.layout = layout;
        this.dependencies = List.copyOf(dependencies);
        this.classpathDirs = List.copyOf(classpathDirs);
        this.abiBrothers = List.copyOf(abiBrothers);
        this.platform = List.copyOf(platform);
        this.classpathFileTest = classpathFileTest;
    }

    @Override
    public String name() {
        return module.compileTestTaskName();
    }

    @Override
    public List<String> dependencies() {
        List<String> deps = new ArrayList<>(dependencies);
        deps.add(module.compileTaskName());
        // v0.4.2 : les tests KOTLIN du module compilent AVANT les tests Java —
        // le Java de test voit les classes Kotlin de test (même répertoire de
        // sortie, fichiers disjoints, comme compileKotlin/compileJava du
        // principal).
        if (module.isKotlin()) {
            deps.add(module.kotlinCompileTestTaskName());
        }
        deps.add(module.name() + ":resolveDependencies");
        return deps;
    }

    @Override
    public TaskIO io() {
        List<Path> entries = new ArrayList<>(directoriesTest());
        // Constat D9 : les classes MAIN des deux langages — Java et Kotlin
        // vivent dans des répertoires distincts, le classpath de test les voit
        // TOUS LES DEUX.
        entries.addAll(layout.classesMainDirs(module.name()));
        if (module.isKotlin()) {
            // Oracle : la sortie du compilateur Kotlin de test précède (dépendance)
            // — ses classes changent celles d'ICI.
            entries.add(layout.testClassesKotlinDir(module.name()));
        }
        // Chantier 3 : les FRÈRES par leur FICHIER D'ABI (les vieux montages
        // sans fichiers d'ABI gardent les répertoires honnêtes).
        if (abiBrothers.isEmpty()) {
            entries.addAll(classpathDirs);
        }
        List<Path> files = new ArrayList<>(List.of(classpathFileTest));
        files.addAll(abiBrothers);
        files.addAll(platform);
        return new TaskIO(files, entries,
                Map.of("release", Integer.toString(module.javaRelease()),
                        "compilateur", "ecj:" + EcjCompiler.compilerVersion()),
                List.of(directoryExited()), TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        AnnotationProcessing.checkKaptWall(module, context);
        List<Path> sources = new ArrayList<>();
        for (Path dir : directoriesTest()) {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".java"))
                        .forEach(sources::add);
            }
        }
        sources.sort(Path::compareTo);
        if (sources.isEmpty()) {
            Files.createDirectories(directoryExited());
            context.markNoSource();
            context.logger().info(context.texts().noTestJavaSources());
            return;
        }
        context.logger().debug(context.texts().testJavaSourcesCount(sources.size()));
        List<Path> classpath = new ArrayList<>();
        // Constat D9 : les répertoires de classes inexistants quittent le
        // classpath À L'EXÉCUTION (ECJ dit « incorrect classpath » pour une
        // entrée absente).
        for (Path dir : classpathDirs) {
            if (Files.isDirectory(dir)) {
                classpath.add(dir);
            }
        }
        // Constat D9 : le classpath de test voit les classes MAIN des deux
        // langages (répertoires distincts depuis l'alignement Gradle).
        classpath.addAll(layout.classesMainDirs(module.name()));
        // v0.4.2 : le Java de test voit les classes Kotlin de test (même
        // répertoire de sortie — fichiers disjoints).
        if (module.isKotlin()) {
            classpath.add(layout.testClassesKotlinDir(module.name()));
        }
        if (Files.isRegularFile(classpathFileTest)) {
            classpath.addAll(ClasspathFile.readJarsCompilation(classpathFileTest));
        }
        EcjCompiler.CompileResult result = EcjCompiler.compile(sources, classpath,
                platform, directoryExited(), module.javaRelease(),
                context.diagnostics(), context.texts());
        for (String line : result.consoleLines()) {
            context.logger().debug(line);
        }
        context.checkCancelled();
        if (!result.success()) {
            throw new IllegalStateException(context.texts()
                    .testCompileFailed(module.name()));
        }
    }

    /** Répertoires de sources de test existants du module. */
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

    /**
     * Répertoire de sortie (constat D9 : {@code classes/java/test}, comme
     * Gradle — les classes de test vivent près des classes principales,
     * séparées par langage).
     */
    private Path directoryExited() {
        return layout.testClassesJavaDir(module.name());
    }
}
