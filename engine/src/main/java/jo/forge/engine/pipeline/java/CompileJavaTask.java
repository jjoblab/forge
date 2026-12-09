package jo.forge.engine.pipeline.java;

import jo.forge.engine.model.DependencyScope;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModuleDependency;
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
 * Tâche {@code <module>:compileJava} : compile les sources Java du module avec le
 * compilateur embarqué, classpath des modules frères en entrée.
 *
 * <p>Depuis v0.4.3, la tâche exécute aussi les PROCESSEURS D'ANNOTATIONS JAVA du
 * module ({@code annotationProcessor 'g:a:v'}) : la compilation les découvre sur
 * le chemin de processeurs résolu par {@code resolveDependencies}, génère et
 * recompile les sources issues des processeurs — Room, Dagger et les autres
 * processeurs {@code javax.annotation.processing} tournent, sur la JVM de
 * développement comme sur l'appareil (voir {@link AnnotationProcessing}).
 * Les sources générées restent consultables sous
 * {@code <module>/build/generated/sources/annotations}.</p>
 *
 * <p>Entrées de l'oracle d'up-to-date : répertoires sources du module (contenu haché
 * récursivement), répertoires de classes des dépendances (le changement d'une classe
 * amont invalide la compilation — c'est l'incrémentalité par contenu, décision D-12),
 * bibliothèque de plate-forme (contenu — changer de composant platform recompile),
 * niveau Java, version du compilateur, chemin de processeurs. Sortie : le répertoire
 * de classes et le répertoire des sources générées.</p>
 *
 * <p>Les diagnostics de compilation (erreurs localisées fichier/ligne/colonne) sont
 * déposés dans le puits du contexte AVANT l'échec : l'éditeur les reçoit même si la
 * tâche échoue.</p>
 */
public final class CompileJavaTask implements Task {

    /** Version du code de cette tâche (invalide les passages précédents si elle change). */
    static final String TASK_VERSION = "5";

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final List<String> compileDependencies;
    private final List<Path> classpathDirs;
    private final List<Path> classesOwn;
    private final List<Path> abiBrothers;
    private final List<Path> sourcesAdditional;
    private final List<Path> platform;
    private final Path classpathFile;
    private final Path processorFile;

    /**
     * Crée la tâche, sans processeurs d'annotations (forme historique).
     *
     * @param module            module à compiler.
     * @param layout            disposition du projet.
     * @param compileDependencies noms des tâches {@code compileJava} des dépendances de
     *                            projet visibles à la compilation.
     * @param classpathDirs     répertoires de classes des dépendances de projet.
     * @param sourcesSupplémentaires répertoires de sources générées à compiler aussi
     *                               (ex. classes R d'un module Android).
     * @param plateforme        bibliothèque de plate-forme de la compilation
     *                          ({@code android.jar} — obligatoire sur ART où ECJ ne
     *                          peut emprunter aucune classe de l'hôte ; vide sur JVM
     *                          de bureau, qui prête les siennes).
     * @param classpathFile     fichier de classpath Maven résolu (entrée d'empreinte et
     *                          source des jars à l'exécution).
     */
    public CompileJavaTask(ForgeModule module, ProjectLayout layout,
                           List<String> compileDependencies, List<Path> classpathDirs,
                           List<Path> sourcesAdditional,
                           List<Path> platform, Path classpathFile) {
        this(module, layout, compileDependencies, classpathDirs, sourcesAdditional,
                platform, classpathFile, null);
    }

    /**
     * Crée la tâche, forme complète (v0.4.3) : le fichier du chemin de
     * processeurs ({@code null} ou absent : aucun).
     *
     * @param module            module à compiler.
     * @param layout            disposition du projet.
     * @param compileDependencies noms des tâches de compilation des dépendances de
     *                            projet visibles à la compilation.
     * @param classpathDirs     répertoires de classes des dépendances de projet.
     * @param sourcesSupplémentaires répertoires de sources générées à compiler aussi.
     * @param plateforme        bibliothèque de plate-forme de la compilation.
     * @param classpathFile     fichier de classpath Maven résolu.
     * @param processorFile     fichier du chemin de processeurs d'annotations
     *                          ({@code <module>/build/intermediates/resolved/classpath-processors.json}).
     */
    public CompileJavaTask(ForgeModule module, ProjectLayout layout,
                           List<String> compileDependencies, List<Path> classpathDirs,
                           List<Path> sourcesAdditional,
                           List<Path> platform, Path classpathFile,
                           Path processorFile) {
        this(module, layout, compileDependencies, classpathDirs, List.of(),
                List.of(), sourcesAdditional, platform, classpathFile,
                processorFile);
    }

    /**
     * Crée la tâche avec le pacte d'ABI du chantier 3.
     *
     * @param classesOwn    répertoires de classes PROPRES au module au
     *                      classpath (le Kotlin fraîchement compilé du
     *                      module Kotlin) — hashés par leur CONTENU.
     * @param abiBrothers   fichiers d'ABI des frères — hashés À LA PLACE des
     *                      répertoires de classes des frères : un frère
     *                      reconstruit sans changer d'ABI ne réveille plus
     *                      les consommateurs.
     */
    public CompileJavaTask(ForgeModule module, ProjectLayout layout,
                           List<String> compileDependencies, List<Path> classpathDirs,
                           List<Path> classesOwn, List<Path> abiBrothers,
                           List<Path> sourcesAdditional,
                           List<Path> platform, Path classpathFile,
                           Path processorFile) {
        this.module = module;
        this.layout = layout;
        this.compileDependencies = List.copyOf(compileDependencies);
        this.classpathDirs = List.copyOf(classpathDirs);
        this.classesOwn = List.copyOf(classesOwn);
        this.abiBrothers = List.copyOf(abiBrothers);
        this.sourcesAdditional = List.copyOf(sourcesAdditional);
        this.platform = List.copyOf(platform);
        this.classpathFile = classpathFile;
        this.processorFile = processorFile;
    }

    @Override
    public String name() {
        return module.compileTaskName();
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
        // Chantier 3 : les FRÈRES participent par leur FICHIER D'ABI — un
        // corps de méthode touché chez le frère ne réveille pas ce module ;
        // les répertoires PROPRES restent par CONTENU (le Kotlin du module
        // vient d'y être compilé). Sans fichiers d'ABI (les vieux montages),
        // les répertoires de classes restent l'entrée honnête.
        entries.addAll(abiBrothers.isEmpty()
                ? classpathDirs : classesOwn);
        // Les sources GÉNÉRÉES (R, BuildConfig, liaisons) participent à
        // l'empreinte PAR LEUR CONTENU : un BuildConfig modifié, un layout
        // renommé ou une ressource ajoutée recompile le module, même sans
        // toucher une seule source écrite à la main (v0.2.18 — l'oracle ne
        // voit que les entrées déclarées, re-exécuter la tâche génératrice
        // ne suffit pas).
        entries.addAll(sourcesAdditional);
        // La plate-forme participe à l'empreinte PAR SON CONTENU : un composant
        // platform mis à jour recompile les modules qui l'utilisent.
        List<Path> files = new ArrayList<>(List.of(classpathFile));
        files.addAll(platform);
        files.addAll(abiBrothers);
        // v0.4.3 : le chemin de processeurs (ses JARS, par contenu) et les
        // sources générées participent à l'oracle — changer de version de
        // processeur ou d'entrée générée recompile.
        Map<String, String> properties = new java.util.TreeMap<>(
                Map.of("release", Integer.toString(module.javaRelease()),
                        "compilateur", "ecj:" + EcjCompiler.compilerVersion()));
        if (processorFile != null) {
            files.add(processorFile);
            properties.put("processors", String.join("|",
                    module.annotationProcessors()));
        }
        List<Path> outputs = new ArrayList<>(List.of(
                layout.classesJavaDir(module.name())));
        if (!module.annotationProcessors().isEmpty()) {
            outputs.add(layout.generatedAnnotationsDir(module.name()));
        }
        return new TaskIO(files, entries, properties, outputs, TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        AnnotationProcessing.checkKaptWall(module, context);
        // v0.4.8 : la plate-forme substituée se signale ici, UNE fois par
        // module — le localisateur replie sur la plus proche installée quand
        // le composant exact manque, le build continue et l'utilisateur sait
        // pourquoi (rapport atelier : « android.jar (API 35) introuvable »
        // tuait le build avant toute tâche).
        module.android().ifPresent(facet -> {
            for (Path jar : platform) {
                int level = jo.forge.engine.pipeline.android.AndroidToolsLocator
                        .levelOfJar(jar);
                if (level > 0 && level != facet.targetSdk()) {
                    context.logger().warn(context.texts()
                            .platformSubstituted(facet.targetSdk(), level));
                }
            }
        });
        List<Path> sources = collectionSources();
        // Sources générées (R d'un module Android) : collectées comme les sources
        // propres, si elles existent déjà (premier build : la tâche génératrice
        // précède celle-ci dans le graphe).
        for (Path generated : sourcesAdditional) {
            if (Files.isDirectory(generated)) {
                try (Stream<Path> walk = Files.walk(generated)) {
                    walk.filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().endsWith(".java"))
                            .forEach(sources::add);
                }
                sources.sort(Path::compareTo);
            }
        }
        Path exited = layout.classesJavaDir(module.name());
        if (sources.isEmpty()) {
            Files.createDirectories(exited);
            // Chantier 3 : l'ABI du module reste celle de ses classes — même
            // vide de Java, le Kotlin du module (ou l'absence de classes)
            // s'y écrit pour les consommateurs.
            ModuleAbi.writeIfChanged(layout.moduleAbiFile(module.name()),
                    layout.classesMainDirs(module.name()));
            context.markNoSource();
            context.logger().info(context.texts().noJavaSources());
            return;
        }
        List<Path> classpath = new ArrayList<>();
        // Constat D9 : les répertoires de classes inexistants quittent le
        // classpath À L'EXÉCUTION (le module Kotlin du frère n'a créé son
        // répertoire que s'il a des classes — ECJ dit « incorrect classpath »
        // pour une entrée absente, même s'il compile malgré tout).
        for (Path dir : classpathDirs) {
            if (Files.isDirectory(dir)) {
                classpath.add(dir);
            }
        }
        // Chantier 3 : les classes PROPRES du module (le Kotlin fraîchement
        // compilé d'un module Kotlin) suivent les frères — l'ordre du montage
        // historique (frères, puis classes du module).
        for (Path dir : classesOwn) {
            if (Files.isDirectory(dir)) {
                classpath.add(dir);
            }
        }
        if (Files.isRegularFile(classpathFile)) {
            classpath.addAll(ClasspathFile.readJarsCompilation(classpathFile));
        }
        // INFO — ce que fait la tâche, comme le moteur de référence en -i :
        // le compilateur, les sources, le classpath.
        context.logger().info(context.texts().javaCompileDetail(
                EcjCompiler.compilerVersion(), sources.size(),
                classpath.size() + platform.size()));
        // v0.4.3 : les processeurs d'annotations du module. Le répertoire des
        // sources générées est NETTOYÉ avant le passage : un processeur retiré
        // ne laisse pas de fichier orphelin dans le build.
        List<Path> processors = processorsOf(context);
        Path generatedDir = null;
        if (!processors.isEmpty()) {
            generatedDir = layout.generatedAnnotationsDir(module.name());
            deleteContent(generatedDir);
            context.logger().info(context.texts().annotationProcessorsRun(
                    module.annotationProcessors().size(),
                    String.join(", ", module.annotationProcessors())));
            context.progress(context.texts().annotationProcessorsRun(
                    module.annotationProcessors().size(),
                    String.join(", ", module.annotationProcessors())));
        }
        // Chantier 1 : l'opération TOOL de la trace — la compilation ECJ y
        // devient LISIBLE (worker=warm|froid, attente, compilation, caches),
        // et son issue accompagne la fermeture (règle 1 : tout début a une fin).
        long toolId = ToolTrace.open(context, name(), "ecj");
        CompilationPass passage;
        try {
            // Chantier 2 : la compilation incrémentale — le plan (complet ou
            // partiel), les passes, la fermeture transitive, l'état du build
            // suivant. L'opération TOOL couvre TOUTES les passes.
            passage = compilerIncremental(context, sources, classpath,
                    processors, generatedDir, exited);
        } catch (RuntimeException failure) {
            ToolTrace.close(context, toolId, "ecj", false, failure);
            throw failure;
        } catch (IOException failure) {
            ToolTrace.close(context, toolId, "ecj", false, failure);
            throw failure;
        }
        ToolTrace.close(context, toolId, "ecj", passage.result().success(),
                null);
        EcjCompiler.CompileResult result = passage.result();
        // Chantier 0/2 : le périmètre RÉEL de la recompilation — le
        // sous-ensemble recompilé, plus le total pour contexte.
        context.counter("recompiledFiles", passage.recompiledFiles());
        context.counter("fichiersModule", sources.size());
        for (String line : result.consoleLines()) {
            context.logger().debug(line);
        }
        context.checkCancelled();
        if (!result.success()) {
            throw new IllegalStateException(context.texts()
                    .javaCompileFailed(module.name(), result.errorCount()));
        }
        if (generatedDir != null) {
            int generated = AnnotationProcessing.countGenerated(generatedDir);
            context.logger().info(context.texts()
                    .annotationProcessorsGenerated(generated,
                            layout.root().relativize(generatedDir).toString()));
        }
        // Chantier 3 : l'empreinte d'ABI du module — le pacte des
        // consommateurs. Elle couvre les répertoires java ET kotlin du
        // module (le jar n'y voit qu'un module), écrite SI ELLE CHANGE
        // seulement (la date du fichier est l'entrée de leurs oracles).
        ModuleAbi.writeIfChanged(layout.moduleAbiFile(module.name()),
                layout.classesMainDirs(module.name()));
    }

    // ---- La compilation incrémentale (chantier 2) ----------------------------

    /** Ce qu'une compilation (complète ou incrémentale) a donné. */
    private record CompilationPass(EcjCompiler.CompileResult result,
                                      int recompiledFiles) {
    }

    /**
     * Compile le module : par le PLAN incrémental quand l'état le permet,
     * en COMPLET sinon (la raison est dite en information) — jamais un
     * résultat faux (la règle du chantier 2 : le moindre doute vaut une
     * recompilation).
     *
     * <p>Les PASSES : la première recompile les sources modifiées et
     * ajoutées (le répertoire des classes existantes AU classpath — les
     * classes intactes y résolvent), puis la FERMETURE ajoute les fichiers
     * dont les classes dépendent d'une classe d'ABI changée ou constante
     * (jusqu'au point fixe, chaque passe re-sélectionne). La compilation
     * complète VIDE le répertoire de sortie d'abord : les classes orphelines
     * d'une suppression ne survivent plus au build (elles y survivaient
     * depuis l'origine — le JAR les embarquait).</p>
     */
    private CompilationPass compilerIncremental(TaskContext context,
                                                   List<Path> sources,
                                                   List<Path> classpath,
                                                   List<Path> processors,
                                                   Path generatedDir,
                                                   Path exited) throws IOException {
        Path stateFile = layout.stateDir().resolve(module.name())
                .resolve("java-incr.bin");
        String contextFingerprint = IncrementalState.contextFingerprint(
                module.javaRelease(), classpathFile,
                abiBrothers.isEmpty() ? classpathDirs : classesOwn,
                abiBrothers, platform);
        IncrementalState state = incrementalState(context, stateFile, contextFingerprint,
                processors);
        IncrementalCompilation planificateur = new IncrementalCompilation(
                state, sources, layout.root());
        IncrementalCompilation.Plan plan = planificateur.planifier(
                context.texts());
        if (plan.full()) {
            context.logger().info(context.texts().incrementalFullBuild(
                    plan.reason()));
            deleteContent(exited);
            EcjCompiler.CompileResult full = EcjCompiler.compile(sources,
                    classpath, platform, exited, module.javaRelease(),
                    context.diagnostics(), context.texts(), processors,
                    generatedDir);
            writeState(full, planificateur, contextFingerprint, stateFile, exited,
                    sources);
            return new CompilationPass(full, sources.size());
        }
        if (plan.rienAFaire()) {
            context.logger().info(context.texts().incrementalNothingToRebuild());
            return new CompilationPass(new EcjCompiler.CompileResult(
                    true, List.of(), 0), 0);
        }
        // Le classpath de l'incrémental : le répertoire des classes du module
        // EN TÊTE — les classes intactes y résolvent pour la liaison.
        List<Path> incrementalClasspath = new ArrayList<>();
        incrementalClasspath.add(exited);
        incrementalClasspath.addAll(classpath);
        supprimerClasses(plan.classesToDelete(), exited);

        java.util.Set<Path> recompilees = new java.util.LinkedHashSet<>();
        Map<String, List<String>> totalClasses = new java.util.LinkedHashMap<>();
        Map<String, BytecodeAnalysis.Analysis> freshAnalyses =
                new java.util.LinkedHashMap<>();
        // Les ANCIENNES classes des fichiers traités : celles-là seules
        // peuvent avoir DISPARU (les classes des fichiers intacts, elles,
        // n'ont pas été relues — elles ne sont PAS supprimées pour autant).
        java.util.Set<String> supprimees = new java.util.HashSet<>(
                plan.classesToDelete());
        for (Path source : plan.toCompile()) {
            IncrementalState.SourceState old = state == null ? null
                    : state.sources().get(IncrementalState.sourceKey(
                            layout.root(), source.toAbsolutePath()));
            if (old != null) {
                supprimees.addAll(old.classes());
            }
        }
        List<Path> toCompile = new ArrayList<>(plan.toCompile());
        if (toCompile.isEmpty()) {
            // Une suppression SANS compilation : la fermeture des classes
            // supprimées doit TOUJOURS tourner — les référenceurs partent
            // (et échouent honnêtement si la classe a disparu), jamais un
            // succès avec un .class périmé.
            toCompile = new ArrayList<>(planificateur.close(
                    java.util.Set.of(), java.util.Map.of(), supprimees));
        }
        int passes = 0;
        EcjCompiler.CompileResult result = null;
        while (!toCompile.isEmpty()) {
            passes++;
            result = EcjCompiler.compile(toCompile, incrementalClasspath,
                    platform, exited, module.javaRelease(),
                    context.diagnostics(), context.texts(), processors,
                    generatedDir);
            if (!result.success()) {
                // Une passe qui échoue : l'état n'est PAS écrit (le build
                // suivant repartira complet — honnête), l'échec remonte.
                return new CompilationPass(result,
                        recompilees.size() + toCompile.size());
            }
            recompilees.addAll(toCompile);
            totalClasses.putAll(result.classesBySource());
            for (List<String> classes : result.classesBySource().values()) {
                freshAnalyses.putAll(IncrementalCompilation.readAnalyses(
                        classes, exited));
            }
            // La fermeture : les dépendants des classes changeantes.
            toCompile = new ArrayList<>(planificateur.close(recompilees,
                    freshAnalyses, supprimees));
            if (toCompile.isEmpty()) {
                break;
            }
            if (recompilees.size() + toCompile.size()
                    > sources.size() * IncrementalCompilation.PART_COMPLETE) {
                // La fermeture a dépassé la moitié : le complet reste le plus
                // simple (la règle des 50 % s'applique AUSSI en cours de
                // route, pas seulement au plan initial).
                context.logger().info(context.texts().incrementalFullBuild(
                        context.texts().incrementalReasonClosureTooLarge()));
                deleteContent(exited);
                EcjCompiler.CompileResult full = EcjCompiler.compile(sources,
                        classpath, platform, exited, module.javaRelease(),
                        context.diagnostics(), context.texts(), processors,
                        generatedDir);
                writeState(full, planificateur, contextFingerprint, stateFile,
                        exited, sources);
                return new CompilationPass(full, sources.size());
            }
            context.checkCancelled();
        }
        context.logger().info(context.texts().incrementalPartialBuild(
                recompilees.size(), sources.size(), passes));
        IncrementalState newState = planificateur.newState(contextFingerprint,
                recompilees, totalClasses, freshAnalyses, exited);
        newState.write(stateFile);
        return new CompilationPass(result != null ? result
                : new EcjCompiler.CompileResult(true, List.of(), 0),
                recompilees.size());
    }

    /**
     * L'état à charger : null (compilation complète) si l'état est absent,
     * d'un autre contexte, ou si un processeur d'annotations NON ISOLANT est
     * actif — la règle de Gradle ({@code incremental.annotation.processors})
     * : un processeur qui ne déclare pas son isolation peut tout générer de
     * tout, la recompilation partielle serait fausse.
     */
    private IncrementalState incrementalState(TaskContext context,
                                            Path stateFile, String contextFingerprint,
                                            List<Path> processors) {
        if (!processors.isEmpty()
                && !AnnotationProcessing.isolesDeclaration(processors)) {
            return null;
        }
        IncrementalState payload = IncrementalState.load(stateFile);
        if (payload != null && !payload.contextFingerprint().equals(contextFingerprint)) {
            return null;
        }
        return payload;
    }

    /** Écrit l'état d'une compilation complète (si l'association est là). */
    private void writeState(EcjCompiler.CompileResult result,
                            IncrementalCompilation planificateur,
                            String contextFingerprint, Path stateFile, Path exited,
                            List<Path> sources) throws IOException {
        if (result.classesBySource().isEmpty() && !sources.isEmpty()) {
            // L'association source→classes manque (un vieux fourche) : ne
            // JAMAIS écrire un état appauvri — le prochain build sera complet.
            Files.deleteIfExists(stateFile);
            return;
        }
        Map<String, BytecodeAnalysis.Analysis> analyses =
                new java.util.LinkedHashMap<>();
        for (List<String> classes : result.classesBySource().values()) {
            analyses.putAll(IncrementalCompilation.readAnalyses(classes,
                    exited));
        }
        planificateur.fullState(contextFingerprint, result.classesBySource(),
                analyses, exited).write(stateFile);
    }

    /** Supprime les classes obsolètes du répertoire de sortie. */
    private static void supprimerClasses(List<String> classes, Path output) {
        for (String className : classes) {
            Path file = output.resolve(className + ".class");
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
                // Une classe indélétable : la compilation complète qui suit
                // (ou l'empaquetage) la dira — jamais un build pendu.
            }
        }
    }

    /**
     * Les jars du chemin de processeurs, lus du fichier résolu par
     * {@code resolveDependencies} — vide si le module n'en déclare pas.
     */
    private List<Path> processorsOf(TaskContext context) throws IOException {
        if (module.annotationProcessors().isEmpty()
                || processorFile == null || !Files.isRegularFile(processorFile)) {
            return List.of();
        }
        return ClasspathFile.readJarsCompilation(processorFile);
    }

    /**
     * Supprime le CONTENU d'un répertoire (le répertoire reste) : le build
     * régénère tout ce qu'il contient.
     */
    private static void deleteContent(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.list(dir)) {
            for (Path child : walk.toList()) {
                deleteRecursively(child);
            }
        }
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (Files.isDirectory(path)) {
            try (Stream<Path> walk = Files.list(path)) {
                for (Path child : walk.toList()) {
                    deleteRecursively(child);
                }
            }
        }
        Files.deleteIfExists(path);
    }

    /**
     * Collecte les fichiers {@code .java} des répertoires sources, triés (déterminisme
     * des diagnostics et de l'ordre de compilation).
     */
    private List<Path> collectionSources() throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path dir : layout.existingSourceDirs(module)) {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".java"))
                        .forEach(files::add);
            }
        }
        files.sort(Path::compareTo);
        return files;
    }

    /**
     * Dépendances de projet du module visibles à la compilation.
     *
     * @param module le module.
     * @return les dépendances de projet de portée compilation.
     */
    public static List<ModuleDependency.ProjectDependency> compileDeps(ForgeModule module) {
        return module.dependencies().stream()
                .filter(dep -> dep instanceof ModuleDependency.ProjectDependency)
                .map(dep -> (ModuleDependency.ProjectDependency) dep)
                .filter(dep -> dep.scope().onCompileClasspath())
                .toList();
    }

    /**
     * Portée exportée la plus large d'une dépendance pour la fermeture de classpath.
     *
     * @return toujours {@link DependencyScope#API} (les seules dépendances exportées).
     */
    static DependencyScope scopeExportee() {
        return DependencyScope.API;
    }
}
