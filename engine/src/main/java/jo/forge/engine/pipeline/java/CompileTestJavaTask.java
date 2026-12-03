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
 * leur fichier de classpath propre ({@code build/<module>/resolved/
 * classpath-test.json}) : la compilation PRINCIPALE ne les voit jamais, comme
 * Gradle.</p>
 *
 * <p>Périmètre : les sources Java de test ({@code .java}). Les sources
 * Kotlin de test d'un module Kotlin sont déclarées dans le modèle mais leur
 * compilation reste à venir (feuille de route) — signalée par la tâche
 * {@code test}.</p>
 */
public final class CompileTestJavaTask implements Task {

    /** Version du code de cette tâche. */
    static final String TASK_VERSION = "1";

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final List<String> dependencies;
    private final List<Path> classpathDirs;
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
        this.module = module;
        this.layout = layout;
        this.dependencies = List.copyOf(dependencies);
        this.classpathDirs = List.copyOf(classpathDirs);
        this.platform = List.copyOf(platform);
        this.classpathFileTest = classpathFileTest;
    }

    @Override
    public String name() {
        return module.compileTestTaskName();
    }

    @Override
    public List<String> dependencies() {
        List<String> dépendances = new ArrayList<>(dependencies);
        dépendances.add(module.compileTaskName());
        dépendances.add(module.name() + ":resolveDependencies");
        return dépendances;
    }

    @Override
    public TaskIO io() {
        List<Path> entrées = new ArrayList<>(répertoiresTest());
        entrées.add(layout.classesDir(module.name()));
        entrées.addAll(classpathDirs);
        List<Path> fichiers = new ArrayList<>(List.of(classpathFileTest));
        fichiers.addAll(platform);
        return new TaskIO(fichiers, entrées,
                Map.of("release", Integer.toString(module.javaRelease()),
                        "compilateur", "ecj:" + EcjCompiler.compilerVersion()),
                List.of(répertoireSortie()), TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        List<Path> sources = new ArrayList<>();
        for (Path dir : répertoiresTest()) {
            try (Stream<Path> parcours = Files.walk(dir)) {
                parcours.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".java"))
                        .forEach(sources::add);
            }
        }
        sources.sort(Path::compareTo);
        if (sources.isEmpty()) {
            Files.createDirectories(répertoireSortie());
            context.logger().info("aucune source de test Java — rien à compiler");
            return;
        }
        List<Path> kotlin = new ArrayList<>();
        for (Path dir : répertoiresTest()) {
            try (Stream<Path> parcours = Files.walk(dir)) {
                parcours.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".kt"))
                        .forEach(kotlin::add);
            }
        }
        if (!kotlin.isEmpty()) {
            context.logger().warn(kotlin.size() + " source(s) de test Kotlin déclarée(s)"
                    + " — la compilation des tests Kotlin reste à venir (feuille de route)");
        }
        context.logger().debug(sources.size() + " fichiers de test à compiler");
        List<Path> classpath = new ArrayList<>(classpathDirs);
        classpath.add(layout.classesDir(module.name()));
        if (Files.isRegularFile(classpathFileTest)) {
            classpath.addAll(ClasspathFile.lireJarsCompilation(classpathFileTest));
        }
        EcjCompiler.CompileResult resultat = EcjCompiler.compile(sources, classpath,
                platform, répertoireSortie(), module.javaRelease(), context.diagnostics());
        for (String ligne : resultat.consoleLines()) {
            context.logger().debug(ligne);
        }
        context.checkCancelled();
        if (!resultat.success()) {
            throw new IllegalStateException("échec de compilation des tests de "
                    + module.name() + " : voir les diagnostics");
        }
    }

    /** Répertoires de sources de test existants du module. */
    private List<Path> répertoiresTest() {
        List<Path> répertoires = new ArrayList<>();
        for (String chemin : module.testSources()) {
            Path dir = layout.moduleDir(module.name()).resolve(chemin);
            if (Files.isDirectory(dir)) {
                répertoires.add(dir);
            }
        }
        return répertoires;
    }

    /** Répertoire de sortie : {@code build/<module>/testClasses}. */
    private Path répertoireSortie() {
        return layout.buildDir(module.name()).resolve("testClasses");
    }
}
