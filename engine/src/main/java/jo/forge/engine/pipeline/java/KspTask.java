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
 * Tâche {@code <module>:kspKotlin} : exécute les processeurs KSP du module
 * ({@code ksp 'g:a:v'} — v0.4.4) et écrit leurs sources générées sous
 * {@code <module>/build/generated/sources/ksp/{kotlin,java,resources}} — la
 * racine que les compilations aval collectent ({@code compileKotlin} y prend
 * les {@code .kt} et les {@code .java} de la résolution jointe,
 * {@code compileJava} y prend les {@code .java}).
 *
 * <p><b>L'ordre</b> est celui du moteur de référence : la génération AVANT la
 * compilation — les sources générées sont des sources du module à part
 * entière. La tâche dépend de la résolution des dépendances (le chemin de
 * processeurs, résolu Maven dans {@code classpath-ksp.json}, n'est jamais sur
 * le classpath du module) et des compilations des frères dont les classes
 * servent l'analyse ({@code libraries} du passage KSP).</p>
 *
 * <p><b>Entrées de l'oracle d'up-to-date</b> : répertoires sources du module
 * (contenu haché — {@code .kt} ET {@code .java}, l'analyse dépend des deux),
 * répertoires de classes des dépendances, bibliothèque de plate-forme, le
 * fichier de classpath du module ET celui des processeurs (changer de version
 * de processeur régénère), les jars du frontal (le composant moteur qui
 * change invalide) ; propriétés : la liste des processeurs et la version du
 * language. Sortie : la racine des sources générées.</p>
 *
 * <p><b>La plateforme perçue</b> : {@code android.jar} (module Android)
 * rejoint le classpath d'analyse — les processeurs s'y adapte (Room y admet
 * les DAO non suspendus ; sur une plateforme JVM seule, il exige les
 * fonctions suspendues — la sémantique KMP réelle, mesurée au sondage v0.4.4).</p>
 */
public final class KspTask implements Task {

    /** Version du code de cette tâche. */
    static final String TASK_VERSION = "1";

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final List<String> dependenciesAnalysis;
    private final List<Path> classpathDirs;
    private final List<Path> platform;
    private final Path classpathFile;
    private final Path processorsFile;
    /** Options de processeurs passées au passage (v0.4.5, D-29 : la promesse
     * Hilt disableAndroidSuperclassValidation quand la réécriture est active). */
    private final java.util.Map<String, String> processorOptions;
    /** Répertoire du moteur installé (composant ksp de l'appareil), ou null. */
    private final Path engineHome;

    /**
     * Crée la tâche.
     *
     * @param module             module à générer.
     * @param layout             disposition du projet.
     * @param dependenciesAnalysis noms des tâches qui produisent les classes
     *                             de l'analyse (compilations des frères) et
     *                             la résolution, SANS la tâche KSP elle-même.
     * @param classpathDirs      répertoires de classes des dépendances de projet.
     * @param platform           bibliothèque de plate-forme ({@code android.jar}).
     * @param classpathFile      fichier de classpath Maven résolu du module.
     * @param processorsFile     fichier du chemin de processeurs KSP résolu.
     */
    public KspTask(ForgeModule module, ProjectLayout layout,
                   List<String> dependenciesAnalysis, List<Path> classpathDirs,
                   List<Path> platform, Path classpathFile,
                   Path processorsFile) {
        this(module, layout, dependenciesAnalysis, classpathDirs, platform,
                classpathFile, processorsFile, java.util.Map.of(), null);
    }

    /**
     * Crée la tâche avec options de processeurs et répertoire du moteur
     * (v0.4.5) — l'option Hilt {@code disableAndroidSuperclassValidation}
     * quand la réécriture post-compilation est active (D-29), et le répertoire
     * installé qui porte le composant {@code ksp} sur l'appareil.
     *
     * @param module             module à générer.
     * @param layout             disposition du projet.
     * @param dependenciesAnalysis noms des tâches qui produisent les classes
     *                             de l'analyse, SANS la tâche KSP elle-même.
     * @param classpathDirs      répertoires de classes des dépendances de projet.
     * @param platform           bibliothèque de plate-forme ({@code android.jar}).
     * @param classpathFile      fichier de classpath Maven résolu du module.
     * @param processorsFile     fichier du chemin de processeurs KSP résolu.
     * @param processorOptions   options passées aux processeurs.
     * @param engineHome         répertoire du moteur installé (peut être null).
     */
    public KspTask(ForgeModule module, ProjectLayout layout,
                   List<String> dependenciesAnalysis, List<Path> classpathDirs,
                   List<Path> platform, Path classpathFile,
                   Path processorsFile, java.util.Map<String, String> processorOptions,
                   Path engineHome) {
        this.module = module;
        this.layout = layout;
        this.dependenciesAnalysis = List.copyOf(dependenciesAnalysis);
        this.classpathDirs = List.copyOf(classpathDirs);
        this.platform = List.copyOf(platform);
        this.classpathFile = classpathFile;
        this.processorsFile = processorsFile;
        this.processorOptions = java.util.Map.copyOf(processorOptions);
        this.engineHome = engineHome;
    }

    @Override
    public String name() {
        return module.kspTaskName();
    }

    @Override
    public List<String> dependencies() {
        List<String> dependencies = new ArrayList<>(dependenciesAnalysis);
        dependencies.add(module.name() + ":resolveDependencies");
        return dependencies;
    }

    @Override
    public TaskIO io() {
        List<Path> entries = new ArrayList<>(layout.existingSourceDirs(module));
        entries.addAll(classpathDirs);
        List<Path> files = new ArrayList<>(List.of(classpathFile, processorsFile));
        files.addAll(platform);
        // Les jars du frontal : le classpath du moteur (JVM de développement
        // et tests) ou le composant installé (appareil — le jar dexé n'a plus
        // d'entrées .class, la sonde par classe y rend vide : c'est le FICHIER
        // qui invalide, motif du compilateur Kotlin).
        for (Path jar : KspRunner.jarsRunner(engineHome)) {
            files.add(jar);
        }
        java.util.Map<String, String> properties = new java.util.TreeMap<>(
                Map.of(
                        "processors", String.join("|", module.kspProcessors()),
                        "language", "ksp:2.0"));
        properties.putAll(processorOptions);
        return new TaskIO(files, entries, properties,
                List.of(generatedSourcesDir()), TASK_VERSION);
    }

    /**
     * La racine des sources générées du module — le chemin que les
     * compilations aval collectent.
     *
     * @return {@code <module>/build/generated/sources/ksp}.
     */
    public Path generatedSourcesDir() {
        return layout.generatedKspSourcesDir(module.name());
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        List<Path> sourcesKotlin = collect(KotlinCompiler::isSourceKotlin);
        List<Path> sourcesJava = collect(KotlinCompiler::isSourceJava);
        if (sourcesKotlin.isEmpty() && sourcesJava.isEmpty()) {
            Files.createDirectories(generatedSourcesDir());
            context.logger().info(context.texts().noKotlinSources());
            return;
        }
        List<Path> processors = processorsOf();
        if (processors.isEmpty()) {
            throw new IllegalStateException(context.texts()
                    .kspProcessorsMissing(module.name(),
                            String.join(", ", module.kspProcessors())));
        }
        List<Path> libraries = new ArrayList<>(classpathDirs);
        if (Files.isRegularFile(classpathFile)) {
            libraries.addAll(ClasspathFile.readJarsCompilation(classpathFile));
        }
        // La plate-forme (android.jar d'un module Android) rejoint l'analyse :
        // c'est elle qui dit la plateforme cible aux processeurs.
        libraries.addAll(platform);
        // INFO — ce que fait la tâche, comme le moteur de référence en -i :
        // les processeurs, les sources, le classpath d'analyse.
        context.logger().info(context.texts().kspRunDetail(
                module.kspProcessors().size(),
                String.join(", ", module.kspProcessors()),
                sourcesKotlin.size() + sourcesJava.size(),
                libraries.size()));
        context.progress(context.texts().kspRunDetail(
                module.kspProcessors().size(),
                String.join(", ", module.kspProcessors()),
                sourcesKotlin.size() + sourcesJava.size(),
                libraries.size()));
        // Chantier 1 : le passage KSP dans le TRAVAILLEUR CHAUD d'abord — le
        // frontal y vit avec kotlinc (tas dédié, JIT traversant les builds) ;
        // le repli (null) suit le chemin historique dans le moteur. L'opération
        // TOOL couvre les deux chemins.
        long idOutil = OutilTrace.ouvrir(context, name(), "ksp");
        KspRunner.Result result;
        try {
            KspRunner.Result chaud = CompilerWorker.ksp(module.name(),
                    context.texts(), sourcesKotlin, sourcesJava,
                    layout.existingSourceDirs(module), libraries, processors,
                    generatedSourcesDir(),
                    layout.generatedKspStateDir(module.name()),
                    context.diagnostics(), layout.moduleDir(module.name()),
                    processorOptions, engineHome);
            result = chaud != null ? chaud : KspRunner.run(module.name(),
                    context.texts(), sourcesKotlin, sourcesJava,
                    layout.existingSourceDirs(module), libraries, processors,
                    generatedSourcesDir(),
                    layout.generatedKspStateDir(module.name()),
                    context.diagnostics(), layout.moduleDir(module.name()),
                    processorOptions, engineHome);
        } catch (IOException echec) {
            OutilTrace.fermer(context, idOutil, "ksp", false, echec);
            throw echec;
        } catch (RuntimeException echec) {
            OutilTrace.fermer(context, idOutil, "ksp", false, echec);
            throw echec;
        }
        OutilTrace.fermer(context, idOutil, "ksp", result.success(), null);
        for (String line : result.consoleLines()) {
            context.logger().debug(line);
        }
        context.checkCancelled();
        if (!result.success()) {
            // Constat §4 : les erreurs KSP partent UNE fois — le diagnostic
            // structuré du compteur (KspRunner) les porte déjà : la console
            // les rend, l'éditeur saute ; le doublon logger().error()
            // disparaît.
            throw new IllegalStateException(context.texts()
                    .kspFailed(module.name(), result.errors()));
        }
        if (result.generatedTotal() > 0) {
            context.logger().info(context.texts().kspGenerated(
                    result.generatedKotlin(), result.generatedJava(),
                    result.generatedResources()));
        }
    }

    /** Les fichiers d'une extension des répertoires sources, triés (déterminisme). */
    private List<Path> collect(java.util.function.Predicate<Path> filter)
            throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path dir : layout.existingSourceDirs(module)) {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.filter(Files::isRegularFile).filter(filter)
                        .forEach(files::add);
            }
        }
        files.sort(Path::compareTo);
        return files;
    }

    /** Le chemin de processeurs résolu (vide si le fichier est absent). */
    private List<Path> processorsOf() throws IOException {
        if (processorsFile == null || !Files.isRegularFile(processorsFile)) {
            return List.of();
        }
        return ClasspathFile.readJarsCompilation(processorsFile);
    }
}
