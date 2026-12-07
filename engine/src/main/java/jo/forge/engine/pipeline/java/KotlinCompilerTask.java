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
    static final String TASK_VERSION = "3";

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final List<String> compileDependencies;
    private final List<Path> classpathDirs;
    private final List<Path> abiBrothers;
    private final List<Path> platform;
    private final Path classpathFile;
    private final List<Path> rootsJavaAdditional;
    private final Path jarCompiler;
    private final Path jarComposedPlugin;
    private final List<Path> rootsKsp;
    private final Path engineHome;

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
        this(module, layout, compileDependencies, classpathDirs, List.of(),
                platform, classpathFile, rootsJavaAdditional, jarCompiler,
                jarComposedPlugin, racinesKsp, null);
    }

    /**
     * Constructeur complet (chantier 3) : les frères participent à l'oracle
     * par leur FICHIER D'ABI, pas par le contenu de leurs répertoires de
     * classes — un corps de méthode touché chez le frère ne réveille pas ce
     * module.
     *
     * @param abiBrothers fichiers d'ABI des frères (le pacte du chantier 3).
     * @param engineHome  racine du moteur installé (chantier 10 : localisation
     *                   des jars des plugins compilateur DÉCLARÉS —
     *                   serialization, parcelize — et du runtime parcelize),
     *                   null sur la JVM de développement (classpath de test).
     */
    public KotlinCompilerTask(ForgeModule module, ProjectLayout layout,
                              List<String> compileDependencies,
                              List<Path> classpathDirs, List<Path> abiBrothers,
                              List<Path> platform, Path classpathFile,
                              List<Path> rootsJavaAdditional,
                              Path jarCompiler, Path jarComposedPlugin,
                              List<Path> racinesKsp, Path engineHome) {
        this.module = module;
        this.layout = layout;
        this.compileDependencies = List.copyOf(compileDependencies);
        this.classpathDirs = List.copyOf(classpathDirs);
        this.abiBrothers = List.copyOf(abiBrothers);
        this.platform = List.copyOf(platform);
        this.classpathFile = classpathFile;
        this.rootsJavaAdditional = List.copyOf(rootsJavaAdditional);
        this.jarCompiler = jarCompiler;
        this.jarComposedPlugin = jarComposedPlugin;
        this.rootsKsp = List.copyOf(racinesKsp);
        this.engineHome = engineHome;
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
        // Chantier 3 : les FRÈRES participent par leur FICHIER D'ABI (un
        // corps de méthode touché chez le frère ne réveille pas ce module) ;
        // sans fichiers d'ABI (les vieux montages), les répertoires de
        // classes restent l'entrée honnête.
        if (abiBrothers.isEmpty()) {
            entries.addAll(classpathDirs);
        }
        entries.addAll(rootsJavaAdditional);
        // v0.4.4 : les sources générées KSP participent à l'empreinte PAR LEUR
        // CONTENU — un processeur qui régénère différemment recompile le module.
        entries.addAll(rootsKsp);
        List<Path> files = new ArrayList<>(List.of(classpathFile));
        files.addAll(platform);
        files.addAll(abiBrothers);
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
        for (Path jar : jarsDeclaredPlugins()) {
            // Chantier 10 : les jars des plugins DÉCLARÉS rejoignent l'oracle
            // — un composant mis à jour doit recompiler les classes
            // @Serializable / @Parcelize qui en dépendent.
            files.add(jar);
        }
        if (jarParcelizeRuntime() != null) {
            files.add(jarParcelizeRuntime());
        }
        if (!module.kotlinCompilerPlugins().isEmpty()) {
            // La DÉCLARATION participe à l'empreinte : ajouter ou retirer le
            // plugin recompile le module (le bytecode généré change).
            properties.put("pluginsDeclares",
                    String.join(",", module.kotlinCompilerPlugins()));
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
        // Chantier 10 : les plugins compilateur DÉCLARÉS (serialization,
        // parcelize) — activation par DÉCLARATION dans plugins { … }, le
        // comportement du plugin Gradle ; les jars sont LIVRÉS avec le moteur
        // (registre KotlinCompilerPlugins). Un jar introuvable est un échec
        // FRANC : le build ne peut pas tenir sans le code généré.
        List<Path> pluginsDeclared = new ArrayList<>(plugins);
        for (String id : module.kotlinCompilerPlugins()) {
            KotlinCompilerPlugins plugin = KotlinCompilerPlugins.ofDeclared(id);
            if (plugin == null) {
                continue;
            }
            Path jar = plugin.jar(engineHome);
            if (jar == null || !Files.isRegularFile(jar)) {
                String message = context.texts().kotlinPluginDeclaredMissing(
                        plugin.idGradle());
                context.diagnostics().report(
                        jo.forge.engine.diag.Diagnostic.error(KotlinCompiler.TOOL,
                                message));
                throw new IllegalStateException(context.texts()
                        .kotlinCompileFailedWith(module.name(), message));
            }
            pluginsDeclared.add(jar);
            context.logger().info(context.texts().kotlinPluginDeclaredApplied(
                    plugin.idGradle(), jar.getFileName().toString()));
        }
        plugins = List.copyOf(pluginsDeclared);
        // Le RUNTIME parcelize rejoint le classpath de compilation en
        // COMPILE ONLY (comme le fait le plugin Gradle) : l'annotation
        // @Parcelize y vit — jamais le dex (le bytecode généré n'y référence
        // rien pour un @Parcelize simple).
        boolean parcelize = module.kotlinCompilerPlugins().stream().anyMatch(
                id -> KotlinCompilerPlugins.ofDeclared(id)
                        == KotlinCompilerPlugins.PARCELIZE);
        if (parcelize) {
            Path runtime = KotlinCompilerPlugins.jarParcelizeRuntime(engineHome);
            if (runtime == null || !Files.isRegularFile(runtime)) {
                String message = context.texts().kotlinPluginDeclaredMissing(
                        "kotlin-parcelize-runtime");
                context.diagnostics().report(
                        jo.forge.engine.diag.Diagnostic.error(KotlinCompiler.TOOL,
                                message));
                throw new IllegalStateException(context.texts()
                        .kotlinCompileFailedWith(module.name(), message));
            }
            classpath.add(runtime);
            context.logger().info(context.texts().parcelizeRuntimeAdded(
                    runtime.getFileName().toString()));
        }
        // Chantier 2.B : le PLAN incrémental d'abord — l'état (empreinte de
        // chaque source, .kt ET .java de la résolution jointe) et le CONTEXTE
        // (classpath par contenu des frères, plate-forme, compilateur,
        // plugins) décident du diff ; le runner officiel du compilateur
        // exécute, ses caches de symboles calculant la fermeture transitive
        // (qui recompiler parce qu'une dépendance a changé) — le motif du
        // plugin Gradle. La compilation passe par le TRAVAILLEUR CHAUD
        // d'abord (le runner y vit, tas dédié, caches traversant les builds),
        // le repli complet est DIT en avertissement (règle 0.3 : jamais un
        // résultat faux, jamais un échec silencieux).
        Path stateFile = layout.stateDir().resolve(module.name())
                .resolve("kotlin-incr.bin");
        Path cachesDir = layout.intermediatesDir(module.name())
                .resolve("kotlin-ic");
        Path outputDir = layout.classesKotlinDir(module.name());
        String contextFingerprint = KotlinIncremental.contextFingerprint(
                module.javaRelease(), module.javaRelease(), classpathFile,
                abiBrothers.isEmpty() ? classpathDirs : List.of(),
                abiBrothers, platform, plugins,
                KotlinCompiler.compilerVersion());
        // v0.4.9 (rapport appareil) : sur ART le compilateur vit DEXÉ — le
        // runner incrémental officiel ne peut pas localiser ses ressources
        // (PathUtil.getResourcePathForClass échoue à CHAQUE exécution) :
        // l'incrémental n'y est jamais tenté, la compilation complète sert,
        // dite en INFO. L'état n'est ni lu ni écrit (le diff ne servirait
        // jamais à rien sur cette voie).
        boolean incremental = KotlinCompiler.incrementalAvailable();
        KotlinIncremental.State state = incremental
                ? KotlinIncremental.load(stateFile) : null;
        List<Path> modified;
        List<Path> removed = List.of();
        if (!incremental) {
            KotlinIncremental.wipe(cachesDir);
            deleteContent(outputDir);
            modified = sources;
            context.logger().info(context.texts().kotlinIncrementalOffDevice());
        } else if (state == null
                || !state.contextFingerprint().equals(contextFingerprint)) {
            // Premier build du module ou contexte changé : caches VIDÉS (un
            // état que le contexte ne couvre plus est un état qui ment),
            // sortie NETTOYÉE (les orphelines d'une suppression ne survivent
            // pas au complet — même règle que le Java du chantier 2.A), tout
            // passe pour modifié — le runner initialise ses caches.
            if (state != null) {
                KotlinIncremental.wipe(cachesDir);
            }
            deleteContent(outputDir);
            modified = sources;
            context.logger().info(context.texts().incrementalFullBuild(
                    context.texts().incrementalReasonNoState()));
        } else {
            KotlinIncremental.Changes changes = KotlinIncremental.diff(
                    state, sources, sourcesJava, layout.root());
            modified = changes.modified();
            removed = changes.removed();
            if (changes.nothing() && !hasClasses(outputDir)) {
                // L'oracle rejoue la tâche mais AUCUNE source n'a bougé et
                // les sorties sont là : rien à faire. Si les sorties ont
                // DISPARU (répertoire supprimé), tout recompiler — le runner
                // ne déduit pas des sorties absentes.
                modified = sources;
            }
        }
        long toolId = ToolTrace.open(context, name(), "kotlinc");
        KotlinIncremental.Result compiled;
        try {
            KotlinIncremental.Result warm = CompilerWorker.compilerKotlin(
                    sources, sourcesJava, classpath, platform, jarCompiler,
                    plugins, outputDir, module.javaRelease(),
                    incremental ? cachesDir : null,
                    modified, removed, layout.root(),
                    layout.buildDir(module.name()), module.name(),
                    context.diagnostics(), context.texts());
            if (warm != null) {
                compiled = warm;
            } else if (!incremental) {
                // ART sans travailleur : le compilateur complet historique,
                // directement — le runner incrémental n'y peut rien (la garde
                // en tête de tâche dit l'histoire).
                compiled = new KotlinIncremental.Result(
                        KotlinCompiler.compiler(sources, sourcesJava,
                                classpath, platform, jarCompiler, plugins,
                                outputDir, module.javaRelease(), module.name(),
                                context.diagnostics(), context.texts()),
                        sources.size());
            } else {
                try {
                    compiled = KotlinCompiler.compileIncremental(sources,
                            sourcesJava, classpath, platform, jarCompiler,
                            plugins, outputDir, module.javaRelease(),
                            cachesDir, modified, removed, layout.root(),
                            layout.buildDir(module.name()), module.name(),
                            context.diagnostics(), context.texts());
                } catch (ReflectiveOperationException unavailable) {
                    // Le chemin incrémental ne tient pas (composant plus
                    // ancien, API changée) : repli franc DIT — caches vidés,
                    // sortie nettoyée, compilation complète historique.
                    KotlinIncremental.wipe(cachesDir);
                    deleteContent(outputDir);
                    String detail = unavailable.getMessage() == null
                            ? unavailable.getClass().getSimpleName()
                            : unavailable.getMessage();
                    context.logger().warn(context.texts()
                            .kotlinIcFallback(detail));
                    compiled = new KotlinIncremental.Result(
                            KotlinCompiler.compiler(sources, sourcesJava,
                                    classpath, platform, jarCompiler, plugins,
                                    outputDir, module.javaRelease(),
                                    module.name(), context.diagnostics(),
                                    context.texts()),
                            sources.size());
                }
            }
        } catch (IOException failure) {
            ToolTrace.close(context, toolId, "kotlinc", false, failure);
            throw failure;
        } catch (RuntimeException failure) {
            ToolTrace.close(context, toolId, "kotlinc", false, failure);
            throw failure;
        }
        KotlinCompiler.CompileResult result = compiled.result();
        ToolTrace.close(context, toolId, "kotlinc", result.success(), null);
        int recompiled = compiled.recompiledFiles();
        if (recompiled < 0) {
            // Le travailleur a replié à l'intérieur (ligne K à -1) : le DIRE
            // — sa pile est partie sur stderr, la console du build mérite
            // l'avertissement.
            context.logger().warn(context.texts().kotlinIcFallback(
                    "travailleur"));
            recompiled = sources.size();
        }
        if (modified.size() < sources.size() || recompiled < sources.size()) {
            context.logger().info(context.texts().incrementalPartialBuild(
                    recompiled, sources.size(), 1));
        }
        // Chantier 0 (banc de performances) : les .kt réellement compilés et
        // les .java passés en résolution jointe — mêmes clés que compileJava,
        // le banc agrège sans connaître le langage.
        context.counter("recompiledFiles", recompiled);
        context.counter("jointJavaFiles", sourcesJava.size());
        for (String line : result.consoleLines()) {
            context.logger().debug(line);
        }
        context.checkCancelled();
        if (!result.success()) {
            throw new IllegalStateException(context.texts()
                    .kotlinCompileFailed(module.name(), result.errorCount()));
        }
        // L'état du build suivant : écrit après le succès SEULEMENT — un
        // build échoué repart complet (honnête, jamais un état qui ment).
        // Sur ART la voie incrémentale n'existe pas : pas d'état à écrire.
        if (incremental) {
            KotlinIncremental.write(stateFile, contextFingerprint, sources,
                    sourcesJava, layout.root());
        }
        // Chantier 3 : l'empreinte d'ABI du module — le pacte des
        // consommateurs (les répertoires java ET kotlin du module), écrite
        // SI ELLE CHANGE seulement (la date du fichier est l'entrée de leurs
        // oracles) ; compileJava la réécrira sur l'état complet du module.
        ModuleAbi.writeIfChanged(layout.moduleAbiFile(module.name()),
                layout.classesMainDirs(module.name()));
    }

    /**
     * Vide un répertoire de sortie (la compilation complète ne laisse aucune
     * classe orpheline derrière elle — le correctif du chantier 2.A appliqué
     * au Kotlin).
     */
    private static void deleteContent(Path directory) {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (var walk = Files.walk(directory)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                    .filter(path -> !path.equals(directory))
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException ignored) {
                            // Déjà mort : le vidage continue au mieux.
                        }
                    });
        } catch (IOException unreadable) {
            // Répertoire illisible : la compilation suivante le dira.
        }
    }

    /** Vrai si le répertoire de sortie porte au moins une classe. */
    private static boolean hasClasses(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return false;
        }
        try (var walk = Files.walk(directory)) {
            return walk.anyMatch(path -> path.getFileName() != null
                    && path.getFileName().toString().endsWith(".class"));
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

    // ---- Vue pour l'analyse Kotlin (chantier 8.4) ---------------------------
    // L'analyse « faisant autorité » réutilise le CÂBLAGE EXACT de la
    // compilation : mêmes racines, même classpath, même plate-forme, mêmes
    // plugins — un diagnostic différent du build serait un mensonge. La tâche
    // n'est PAS exécutée : elle sert de PORTEUSE de câblage (le graphe est
    // assemblé pour ses noms, le motif du répertoire de tâches).

    /** Les dépendances de projet (répertoires de classes des frères). */
    public List<Path> viewClasspathDirs() {
        return classpathDirs;
    }

    /** La bibliothèque de plate-forme (android.jar, vide sur JVM bureau). */
    public List<Path> viewPlatform() {
        return platform;
    }

    /** Le fichier de classpath Maven résolu du module. */
    public Path viewClasspathFile() {
        return classpathFile;
    }

    /** Le jar du composant kotlin-compiler (null sur la JVM de développement). */
    public Path viewJarCompiler() {
        return jarCompiler;
    }

    /** Le jar du plugin compilateur Compose (null si non localisé). */
    public Path viewJarComposedPlugin() {
        return jarComposedPlugin;
    }

    /**
     * Les jars des plugins compilateur DÉCLARÉS par le module (chantier 10 :
     * serialization, parcelize), localisés par le registre — l'ordre suit la
     * déclaration, les introuvables sont OMIS (la compilation les dira).
     */
    public List<Path> viewJarsDeclaredPlugins() {
        return jarsDeclaredPlugins();
    }

    /**
     * Le jar du runtime parcelize (null si non localisé ou non déclaré).
     */
    public Path viewJarParcelizeRuntime() {
        return jarParcelizeRuntime();
    }

    /** Les racines des sources générées KSP. */
    public List<Path> viewRootsKsp() {
        return rootsKsp;
    }

    /** Les racines Java additionnelles (ex. R.java généré). */
    public List<Path> viewRootsJavaAdditional() {
        return rootsJavaAdditional;
    }

    // ---- Localisation des plugins déclarés (chantier 10) --------------------

    /**
     * Les jars localisés des plugins compilateur DÉCLARÉS du module — les
     * présents seulement (l'oracle ne retient que ce qui existe, l'exécution
     * refuse francement un jar déclaré introuvable).
     */
    private List<Path> jarsDeclaredPlugins() {
        List<Path> jars = new ArrayList<>();
        for (String id : module.kotlinCompilerPlugins()) {
            KotlinCompilerPlugins plugin = KotlinCompilerPlugins.ofDeclared(id);
            if (plugin == null) {
                continue;
            }
            Path jar = plugin.jar(engineHome);
            if (jar != null && Files.isRegularFile(jar)) {
                jars.add(jar);
            }
        }
        return jars;
    }

    /**
     * Le jar du runtime parcelize localisé — null si le module ne déclare pas
     * parcelize ou si le jar est introuvable.
     */
    private Path jarParcelizeRuntime() {
        boolean declared = module.kotlinCompilerPlugins().stream().anyMatch(
                id -> KotlinCompilerPlugins.ofDeclared(id)
                        == KotlinCompilerPlugins.PARCELIZE);
        if (!declared) {
            return null;
        }
        return KotlinCompilerPlugins.jarParcelizeRuntime(engineHome);
    }
}
