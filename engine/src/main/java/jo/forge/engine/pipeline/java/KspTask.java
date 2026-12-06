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
 *
 * <p><b>Chantier 2.C — la génération incrémentale</b> : l'état
 * {@code .forge/state/<module>/ksp-incr.bin} (empreinte SHA-256 de chaque
 * source, contexte par résolution et par contenu) et l'empreinte du CONTEXTE
 * (classpath, processeurs, options, frontal) décident du diff ; le frontal
 * KSP2 l'exécute par son chemin incrémental officiel — ses caches suivent
 * les ORIGINES des générés (une source disparue y perd ses fichiers) et les
 * processeurs non isolants y retombent en complet TOUT SEULS. Le repli est
 * DIT (règle 0.3 : jamais un résultat faux, jamais un échec silencieux),
 * l'état ne s'écrit qu'après le succès.</p>
 */
public final class KspTask implements Task {

    /** Version du code de cette tâche. */
    static final String TASK_VERSION = "3";

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final List<String> dependenciesAnalysis;
    private final List<Path> classpathDirs;
    private final List<Path> abiBrothers;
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
        this(module, layout, dependenciesAnalysis, classpathDirs, List.of(),
                platform, classpathFile, processorsFile, processorOptions,
                engineHome);
    }

    /**
     * Crée la tâche avec le pacte d'ABI du chantier 3.
     *
     * @param abiBrothers fichiers d'ABI des frères — hashés À LA PLACE des
     *                    répertoires de classes des frères dans l'oracle et
     *                    le contexte incrémental : un frère reconstruit sans
     *                    changer d'ABI ne réveille pas ce module.
     */
    public KspTask(ForgeModule module, ProjectLayout layout,
                   List<String> dependenciesAnalysis, List<Path> classpathDirs,
                   List<Path> abiBrothers, List<Path> platform,
                   Path classpathFile, Path processorsFile,
                   java.util.Map<String, String> processorOptions,
                   Path engineHome) {
        this.module = module;
        this.layout = layout;
        this.dependenciesAnalysis = List.copyOf(dependenciesAnalysis);
        this.classpathDirs = List.copyOf(classpathDirs);
        this.abiBrothers = List.copyOf(abiBrothers);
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
        // Chantier 3 : les FRÈRES participent par leur FICHIER D'ABI (un
        // corps de méthode touché chez le frère ne réveille pas ce module) ;
        // sans fichiers d'ABI (les vieux montages), les répertoires de
        // classes restent l'entrée honnête.
        if (abiBrothers.isEmpty()) {
            entries.addAll(classpathDirs);
        }
        List<Path> files = new ArrayList<>(List.of(classpathFile, processorsFile));
        files.addAll(platform);
        files.addAll(abiBrothers);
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
            // Toutes les sources ont disparu : les générés d'avant sont des
            // ORPHELINS — le répertoire repart VIDE et l'état meurt (bogue
            // latent d'avant le chantier 2.C : les générés d'un module vidé
            // restaient des sources du module à jamais).
            deleteContent(generatedSourcesDir());
            Files.createDirectories(generatedSourcesDir());
            Files.deleteIfExists(layout.stateDir().resolve(module.name())
                    .resolve("ksp-incr.bin"));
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
        // Chantier 2.C : le PLAN incrémental — l'état (empreinte de chaque
        // source, .kt ET .java de la résolution jointe) et le CONTEXTE
        // (classpath par résolution et par contenu des frères, jars de
        // processeurs, options, frontal) décident du diff ; le frontal KSP2
        // exécute l'incrémental officiel, ses caches d'origines calculent ce
        // que le moteur ne peut pas (quelle source a généré quel fichier).
        // La moitié du module à régénérer vaut un complet (règle du chantier
        // 2, héritée de 2.A) — plus simple et aussi rapide.
        Path stateFile = layout.stateDir().resolve(module.name())
                .resolve("ksp-incr.bin");
        String contextFingerprint = KspIncremental.contextFingerprint(
                module.name(), classpathFile, processorsFile,
                abiBrothers.isEmpty() ? classpathDirs : List.of(),
                abiBrothers, platform, processorOptions,
                KspRunner.jarsRunner(engineHome),
                KspRunner.LANGUAGE_VERSION);
        KspIncremental.State state = KspIncremental.load(stateFile);
        KspRunner.Increment increment = KspRunner.Increment.FULL;
        boolean incremental = false;
        int total = sourcesKotlin.size() + sourcesJava.size();
        if (state != null
                && state.contextFingerprint().equals(contextFingerprint)) {
            KspIncremental.Changes changes = KspIncremental.diff(state,
                    sourcesKotlin, sourcesJava, layout.root());
            if (!changes.nothing()
                    && changes.modified().size() > total / 2) {
                context.logger().info(context.texts().kspFullBuild(
                        context.texts().incrementalReasonHalfModule(
                                changes.modified().size(), total)));
            } else {
                incremental = true;
                increment = new KspRunner.Increment(true, changes.modified(),
                        changes.removed());
                if (!changes.nothing()) {
                    context.logger().info(context.texts().kspIncrementalPlan(
                            changes.modified().size(), changes.removed().size(),
                            total));
                }
            }
        } else {
            context.logger().info(context.texts().kspFullBuild(
                    context.texts().incrementalReasonNoState()));
        }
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
        long toolId = ToolTrace.open(context, name(), "ksp");
        KspRunner.Result result;
        try {
            KspRunner.Result warm = CompilerWorker.ksp(module.name(),
                    context.texts(), sourcesKotlin, sourcesJava,
                    layout.existingSourceDirs(module), libraries, processors,
                    generatedSourcesDir(),
                    layout.generatedKspStateDir(module.name()),
                    context.diagnostics(), layout.moduleDir(module.name()),
                    processorOptions, engineHome, increment);
            result = warm != null ? warm : KspRunner.run(module.name(),
                    context.texts(), sourcesKotlin, sourcesJava,
                    layout.existingSourceDirs(module), libraries, processors,
                    generatedSourcesDir(),
                    layout.generatedKspStateDir(module.name()),
                    context.diagnostics(), layout.moduleDir(module.name()),
                    processorOptions, engineHome, increment);
        } catch (IOException failure) {
            ToolTrace.close(context, toolId, "ksp", false, failure);
            failIncremental(stateFile);
            throw failure;
        } catch (RuntimeException failure) {
            ToolTrace.close(context, toolId, "ksp", false, failure);
            failIncremental(stateFile);
            throw failure;
        }
        ToolTrace.close(context, toolId, "ksp", result.success(), null);
        for (String line : result.consoleLines()) {
            context.logger().debug(line);
        }
        context.checkCancelled();
        if (!result.success()) {
            // Constat §4 : les erreurs KSP partent UNE fois — le diagnostic
            // structuré du compteur (KspRunner) les porte déjà : la console
            // les rend, l'éditeur saute ; le doublon logger().error()
            // disparaît.
            failIncremental(stateFile);
            throw new IllegalStateException(context.texts()
                    .kspFailed(module.name(), result.errors()));
        }
        // Le repli DIT : l'incrémental était demandé, le frontal (ou le
        // travailleur) a servi un passage COMPLET — caches vidés, tout
        // régénéré, la raison se dit (règle 0.3).
        if (incremental && result.fallbackDetail() != null) {
            context.logger().warn(context.texts().kspIcFallback(
                    result.fallbackDetail()));
            incremental = false;
        }
        // L'état du build suivant : APRÈS le succès SEULEMENT — un passage
        // échoué a déjà tué le sien (failIncremental), il repart complet.
        // La liste des générés y est la table de ce que le passage a produit
        // (les intacts RÉTABLIS par le frontal depuis ses sauvegardes
        // compris — le geste du plugin Gradle, rejoué).
        KspIncremental.write(stateFile, contextFingerprint, sourcesKotlin,
                sourcesJava, layout.root(),
                KspIncremental.walkGenerated(generatedSourcesDir()));
        // Chantier 0 (banc de performances) : les sources réellement
        // retraitées par le plan — le complet y passe TOUTES les sources
        // pour modifiées (les caches d'origines s'y bâtissent, le motif du
        // plugin Gradle).
        context.counter("kspReprocessedSources", incremental
                ? increment.modified().size() + increment.removed().size()
                : total);
        if (result.generatedTotal() > 0) {
            context.logger().info(context.texts().kspGenerated(
                    result.generatedKotlin(), result.generatedJava(),
                    result.generatedResources()));
        }
    }

    /**
     * Un passage ÉCHOUÉ invalide l'état et vide les caches du frontal : le
     * suivant repart d'une génération complète, DITE — les caches d'un
     * passage mort sont des caches qui mentent (règle du chantier 2).
     */
    private void failIncremental(Path stateFile) {
        try {
            Files.deleteIfExists(stateFile);
        } catch (IOException ignored) {
            // L'état mort sera écrasé par le suivant.
        }
        KspIncremental.wipe(layout.generatedKspStateDir(module.name()));
    }

    /**
     * Vide un répertoire de sortie sans le supprimer (les générés d'un
     * module vidé ne restent pas des sources du module).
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
            // Répertoire illisible : la génération suivante le dira.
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
