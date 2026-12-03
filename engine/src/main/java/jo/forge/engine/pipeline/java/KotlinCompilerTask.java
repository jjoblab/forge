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
 * Tâche {@code <module>:compileKotlin} : compile les sources Kotlin du module avec
 * le compilateur embarqué (feuille de route langages, v0.2.9), classpath des
 * modules frères en entrée.
 *
 * <p>Ordre d'un module Kotlin : {@code compileKotlin} PUIS {@code compileJava} —
 * le Java du module compile contre les classes Kotlin fraîches. Depuis v0.2.11,
 * la compilation est JOINTE : les sources {@code .java} du module sont aussi
 * livrées à kotlinc (parsées pour la résolution de symboles — le Kotlin peut
 * référencer le Java du même module, le {@code R.java} d'une application
 * Android compris), sans jamais y être émises ; ECJ les compile ensuite contre
 * les classes Kotlin. La sortie rejoint le MÊME répertoire de classes que la
 * compilation Java : le jar et les modules aval n'y voient qu'un seul module.</p>
 *
 * <p>Entrées de l'oracle d'up-to-date : répertoires sources du module (contenu
 * haché — {@code .kt} ET {@code .java}, la compilation jointe dépend des deux),
 * répertoires de classes des dépendances, bibliothèque de plate-forme,
 * classpath Maven résolu, jar du composant kotlin-compiler (le jar dexé n'a
 * plus de manifeste — c'est le fichier qui invalide quand le composant
 * change), jar du plugin compilateur Compose (même raison), cible JVM, version
 * du compilateur, activation Compose (la sonde). Sortie : le répertoire de classes
 * (partagé avec {@code compileJava} — les deux tâches écrivent des fichiers
 * disjoints, {@code .class} de sources distinctes).</p>
 *
 * <p><b>Sonde Compose</b> (v0.2.15) : si le classpath de compilation porte le
 * runtime Compose ({@code androidx/compose/runtime/Composable.class}), le jar
 * du plugin compilateur rejoint l'appel (motif du moteur de référence —
 * activation par classpath, sans configuration) ; son absence à ce moment est
 * un diagnostic d'erreur actionnable (le bytecode non transformé d'un
 * composable ne s'exécute pas — mieux vaut échouer au build).</p>
 */
public final class KotlinCompilerTask implements Task {

    /** Version du code de cette tâche. */
    static final String TASK_VERSION = "2";

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final List<String> compileDependencies;
    private final List<Path> classpathDirs;
    private final List<Path> platform;
    private final Path classpathFile;
    private final List<Path> rootsJavaAdditional;
    private final Path jarCompiler;
    private final Path jarComposedPlugin;

    /**
     * Crée la tâche.
     *
     * @param module            module à compiler.
     * @param layout            disposition du projet.
     * @param compileDependencies noms des tâches de compilation des dépendances de
     *                            projet visibles à la compilation ({@code compileJava}
     *                            ou {@code compileKotlin} selon leur langage, et
     *                            {@code processResources} pour une application
     *                            Android — le {@code R.java} participe à la
     *                            compilation jointe).
     * @param classpathDirs     répertoires de classes des dépendances de projet.
     * @param plateforme        bibliothèque de plate-forme ({@code android.jar}),
     *                          vide sur JVM de bureau sans plateforme.
     * @param classpathFile     fichier de classpath Maven résolu.
     * @param racinesJavaAdditionnelles répertoires de sources Java hors module
     *                            (ex. {@code R.java} généré d'une application
     *                            Android) à parser en compilation jointe.
     * @param jarCompilateur    jar du composant kotlin-compiler (maison Kotlin et
     *                            racine de configuration IntelliJ sur l'appareil),
     *                            ou null sur la JVM de développement.
     * @param jarComposePlugin  jar du plugin compilateur Compose (composant
     *                            installé sur l'appareil, classpath de test en
     *                            développement), ou null si non localisé.
     */
    public KotlinCompilerTask(ForgeModule module, ProjectLayout layout,
                              List<String> compileDependencies, List<Path> classpathDirs,
                              List<Path> platform, Path classpathFile,
                              List<Path> rootsJavaAdditional,
                              Path jarCompiler, Path jarComposedPlugin) {
        this.module = module;
        this.layout = layout;
        this.compileDependencies = List.copyOf(compileDependencies);
        this.classpathDirs = List.copyOf(classpathDirs);
        this.platform = List.copyOf(platform);
        this.classpathFile = classpathFile;
        this.rootsJavaAdditional = List.copyOf(rootsJavaAdditional);
        this.jarCompiler = jarCompiler;
        this.jarComposedPlugin = jarComposedPlugin;
    }

    @Override
    public String name() {
        return module.kotlinCompileTaskName();
    }

    @Override
    public List<String> dependencies() {
        List<String> dependencies = new ArrayList<>(compileDependencies);
        dependencies.add(module.name() + ":resolveDependencies");
        return dependencies;
    }

    @Override
    public TaskIO io() {
        List<Path> entries = new ArrayList<>(layout.existingSourceDirs(module));
        entries.addAll(classpathDirs);
        entries.addAll(rootsJavaAdditional);
        List<Path> files = new ArrayList<>(List.of(classpathFile));
        files.addAll(platform);
        Map<String, String> properties = new java.util.TreeMap<>(
                Map.of("jvmTarget", Integer.toString(module.javaRelease()),
                        "compilateur", "kotlinc:" + KotlinCompiler.compilerVersion()));
        if (jarCompiler != null) {
            // Le jar dexé n'a plus de manifeste : compilerVersion() vaut
            // « inconnue » sur l'appareil — c'est le fichier qui invalide
            // l'up-to-date quand le composant change.
            files.add(jarCompiler);
        }
        if (jarComposedPlugin != null && Files.isRegularFile(jarComposedPlugin)) {
            // Le plugin rejoint l'oracle : un composant mis à jour doit
            // recompiler les composables qui en dépendent.
            files.add(jarComposedPlugin);
        }
        try {
            properties.put("compose", Boolean.toString(moduleComposed()));
        } catch (IOException unreadable) {
            properties.put("compose", "illisible");
        }
        return new TaskIO(files, entries, properties,
                List.of(layout.classesDir(module.name())), TASK_VERSION);
    }

    /**
     * La sonde Compose du module : classpath de compilation (dossiers frères +
 *     jars Maven résolus) parcouru à la recherche du runtime.
     */
    private boolean moduleComposed() throws IOException {
        List<Path> classpath = new ArrayList<>(classpathDirs);
        if (Files.isRegularFile(classpathFile)) {
            classpath.addAll(ClasspathFile.readJarsCompilation(classpathFile));
        }
        return KotlinCompiler.moduleComposed(classpath);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        List<Path> sources = collectionSources();
        if (sources.isEmpty()) {
            Files.createDirectories(layout.classesDir(module.name()));
            context.logger().info("aucune source Kotlin — rien à compiler");
            return;
        }
        List<Path> sourcesJava = collectionSourcesJava();
        context.logger().debug(sources.size() + " fichiers Kotlin à compiler"
                + (sourcesJava.isEmpty() ? ""
                        : " + " + sourcesJava.size() + " Java (compilation jointe)"));
        List<Path> classpath = new ArrayList<>(classpathDirs);
        if (Files.isRegularFile(classpathFile)) {
            classpath.addAll(ClasspathFile.readJarsCompilation(classpathFile));
        }
        List<Path> plugins = List.of();
        if (KotlinCompiler.moduleComposed(classpath)) {
            // Sonde positive : le plugin compilateur Compose est requis.
            if (jarComposedPlugin == null || !Files.isRegularFile(jarComposedPlugin)) {
                String message = "module Compose (runtime androidx.compose.runtime "
                        + "détecté au classpath) mais plugin compilateur Compose "
                        + "introuvable — sur l'appareil, réparez l'installation du "
                        + "moteur (bouton Réparer : composant kotlin-compiler, "
                        + "lib/compose-compiler.jar attendu) ; sur la JVM de "
                        + "développement, la configuration kotlinCompiler doit "
                        + "porter kotlin-compose-compiler-plugin-embeddable";
                context.diagnostics().report(
                        jo.forge.engine.diag.Diagnostic.error(KotlinCompiler.TOOL,
                                message));
                throw new IllegalStateException("échec de compilation Kotlin de "
                        + module.name() + " : " + message);
            }
            plugins = List.of(jarComposedPlugin);
            context.logger().info("module Compose détecté — plugin compilateur "
                    + "appliqué (" + jarComposedPlugin.getFileName() + ")");
        }
        KotlinCompiler.CompileResult result = KotlinCompiler.compiler(sources,
                sourcesJava, classpath, platform, jarCompiler, plugins,
                layout.classesDir(module.name()),
                module.javaRelease(), context.diagnostics());
        for (String line : result.consoleLines()) {
            context.logger().debug(line);
        }
        context.checkCancelled();
        if (!result.success()) {
            throw new IllegalStateException("échec de compilation Kotlin de "
                    + module.name() + " : "
                    + (result.errorCount() > 0 ? result.errorCount() + " erreur(s)"
                    : "erreurs") + " — voir les diagnostics");
        }
    }

    /**
     * Collecte les fichiers {@code .kt} des répertoires sources, triés (déterminisme
     * des diagnostics et de l'ordre de compilation).
     */
    private List<Path> collectionSources() throws IOException {
        return collection(KotlinCompiler::isSourceKotlin, layout.existingSourceDirs(module));
    }

    /**
     * Collecte les fichiers {@code .java} du module ET des racines
     * additionnelles (compilation jointe : parsés par kotlinc pour la
     * résolution de symboles — le {@code R.java} d'une application Android
     * compris — jamais émis).
     */
    private List<Path> collectionSourcesJava() throws IOException {
        List<Path> roots = new ArrayList<>(layout.existingSourceDirs(module));
        roots.addAll(rootsJavaAdditional);
        return collection(KotlinCompiler::isSourceJava, roots);
    }

    /** Collecte triée et déterministe des fichiers d'un filtre sur des racines. */
    private static List<Path> collection(java.util.function.Predicate<Path> filter,
                                       List<Path> roots) throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path dir : roots) {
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
