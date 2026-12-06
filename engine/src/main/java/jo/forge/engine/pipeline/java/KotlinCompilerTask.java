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
 * <p>Depuis v0.4.4, les sources GÉNÉRÉES par KSP ({@code kspKotlin}) vivent dans
 * la même compilation jointe : les {@code .kt} générés compilent comme des
 * sources du module, les {@code .java} générés rejoignent la résolution jointe
 * (et la compilation Java aval) — un {@code AppDatabase_Impl.kt} de Room est une
 * source du module à part entière.</p>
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
    private final List<Path> rootsKsp;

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
        this(module, layout, compileDependencies, classpathDirs, platform,
                classpathFile, rootsJavaAdditional, jarCompiler, jarComposedPlugin,
                List.of());
    }

    /**
     * Constructeur complet (v0.4.4) : ajoute la racine des sources générées KSP.
     *
     * @param racinesKsp racines des sources générées KSP (une au plus
     *                   aujourd'hui — {@code generated/sources/ksp}), vide si
     *                   le module n'a pas de processeur KSP.
     * @see #KotlinCompilerTask(ForgeModule, ProjectLayout, List, List, List, Path, List, Path, Path)
     */
    public KotlinCompilerTask(ForgeModule module, ProjectLayout layout,
                              List<String> compileDependencies, List<Path> classpathDirs,
                              List<Path> platform, Path classpathFile,
                              List<Path> rootsJavaAdditional,
                              Path jarCompiler, Path jarComposedPlugin,
                              List<Path> racinesKsp) {
        this.module = module;
        this.layout = layout;
        this.compileDependencies = List.copyOf(compileDependencies);
        this.classpathDirs = List.copyOf(classpathDirs);
        this.platform = List.copyOf(platform);
        this.classpathFile = classpathFile;
        this.rootsJavaAdditional = List.copyOf(rootsJavaAdditional);
        this.jarCompiler = jarCompiler;
        this.jarComposedPlugin = jarComposedPlugin;
        this.rootsKsp = List.copyOf(racinesKsp);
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
        // v0.4.4 : les sources générées KSP participent à l'empreinte PAR LEUR
        // CONTENU — un processeur qui régénère différemment recompile le module.
        entries.addAll(rootsKsp);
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
                List.of(layout.classesKotlinDir(module.name())), TASK_VERSION);
    }

    /**
     * La version du runtime Compose du classpath résolu (constat F5) : la
     * coordonnée {@code androidx.compose.runtime:runtime(-android):x.y.z} de la
     * fermeture — null si absente (la sonde a pourtant vu Composable.class :
     * un jar isolé, la version ne se devine pas).
     */
    private String versionRuntimeCompose() throws IOException {
        if (!Files.isRegularFile(classpathFile)) {
            return null;
        }
        for (ClasspathFile.Entered entered
                : ClasspathFile.readEntriesCompilation(classpathFile)) {
            String coordinate = entered.coordinate();
            if (coordinate.startsWith("androidx.compose.runtime:")) {
                String[] parts = coordinate.split(":");
                return parts.length >= 3 ? parts[parts.length - 1] : null;
            }
        }
        return null;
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
        AnnotationProcessing.checkKaptWall(module, context);
        List<Path> sources = collectionSources();
        if (sources.isEmpty()) {
            Files.createDirectories(layout.classesKotlinDir(module.name()));
            context.logger().info(context.texts().noKotlinSources());
            return;
        }
        List<Path> sourcesJava = collectionSourcesJava();
        // INFO — ce que fait la tâche, comme le moteur de référence en -i :
        // le compilateur, les sources Kotlin, la résolution jointe du Java.
        context.logger().info(context.texts().kotlinCompileDetail(
                KotlinCompiler.compilerVersion(), sources.size(),
                sourcesJava.size()));
        // Constat D9 : un frère Java pur n'a pas de classes/kotlin/main —
        // l'entrée absente quitte le classpath (kotlinc s'en plaint sinon).
        List<Path> classpath = new ArrayList<>();
        for (Path dir : classpathDirs) {
            if (Files.isDirectory(dir)) {
                classpath.add(dir);
            }
        }
        if (Files.isRegularFile(classpathFile)) {
            classpath.addAll(ClasspathFile.readJarsCompilation(classpathFile));
        }
        List<Path> plugins = List.of();
        if (KotlinCompiler.moduleComposed(classpath)) {
            // Sonde positive : le plugin compilateur Compose est requis.
            if (jarComposedPlugin == null || !Files.isRegularFile(jarComposedPlugin)) {
                String message = context.texts().composePluginMissing(false);
                context.diagnostics().report(
                        jo.forge.engine.diag.Diagnostic.error(KotlinCompiler.TOOL,
                                message));
                throw new IllegalStateException(context.texts()
                        .kotlinCompileFailedWith(module.name(), message));
            }
            plugins = List.of(jarComposedPlugin);
            // Constat F5 : la ligne dit la VERSION — le runtime détecté par la
            // sonde (androidx.compose.runtime du classpath résolu), pas juste
            // « plugin appliqué ».
            context.logger().info(context.texts().composePluginApplied(
                    jarComposedPlugin.getFileName().toString(),
                    versionRuntimeCompose()));
        }
        // Chantier 1 : kotlinc dans le TRAVAILLEUR CHAUD d'abord — compilateur
        // chargé une fois pour toutes, tas dédié, JIT traversant les builds ;
        // le repli (null) suit le chemin historique dans le processus du
        // moteur, DIT en avertissement. L'opération TOOL de la trace couvre
        // les DEUX chemins (worker=chaud|froid).
        long idOutil = OutilTrace.ouvrir(context, name(), "kotlinc");
        KotlinCompiler.CompileResult result;
        try {
            KotlinCompiler.CompileResult chaud = CompilerWorker.compilerKotlin(
                    sources, sourcesJava, classpath, platform, jarCompiler,
                    plugins, layout.classesKotlinDir(module.name()),
                    module.javaRelease(), context.diagnostics(), context.texts());
            result = chaud != null ? chaud : KotlinCompiler.compiler(sources,
                    sourcesJava, classpath, platform, jarCompiler, plugins,
                    layout.classesKotlinDir(module.name()),
                    module.javaRelease(), context.diagnostics(), context.texts());
        } catch (IOException echec) {
            OutilTrace.fermer(context, idOutil, "kotlinc", false, echec);
            throw echec;
        } catch (RuntimeException echec) {
            OutilTrace.fermer(context, idOutil, "kotlinc", false, echec);
            throw echec;
        }
        OutilTrace.fermer(context, idOutil, "kotlinc", result.success(), null);
        // Chantier 0 (banc de performances) : les .kt réellement compilés et
        // les .java passés en résolution jointe — mêmes clés que compileJava,
        // le banc agrège sans connaître le langage.
        context.counter("fichiersRecompiles", sources.size());
        context.counter("fichiersJavaJoints", sourcesJava.size());
        for (String line : result.consoleLines()) {
            context.logger().debug(line);
        }
        context.checkCancelled();
        if (!result.success()) {
            throw new IllegalStateException(context.texts()
                    .kotlinCompileFailed(module.name(), result.errorCount()));
        }
    }

    /**
     * Collecte les fichiers {@code .kt} des répertoires sources, triés (déterminisme
     * des diagnostics et de l'ordre de compilation).
     */
    private List<Path> collectionSources() throws IOException {
        List<Path> roots = new ArrayList<>(layout.existingSourceDirs(module));
        // v0.4.4 : les sources KOTLIN générées par KSP compilent comme des
        // sources du module.
        roots.addAll(rootsKsp);
        return collection(KotlinCompiler::isSourceKotlin, roots);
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
        // v0.4.4 : les sources JAVA générées par KSP rejoignent la résolution
        // jointe (le Kotlin du module peut les référencer) — ECJ les compile
        // ensuite comme sources du module.
        roots.addAll(rootsKsp);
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
