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
    static final String TASK_VERSION = "4";

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final List<String> compileDependencies;
    private final List<Path> classpathDirs;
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
        this.module = module;
        this.layout = layout;
        this.compileDependencies = List.copyOf(compileDependencies);
        this.classpathDirs = List.copyOf(classpathDirs);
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
        entries.addAll(classpathDirs);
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
        // devient LISIBLE (worker=chaud|froid, attente, compilation, caches),
        // et son issue accompagne la fermeture (règle 1 : tout début a une fin).
        long idOutil = OutilTrace.ouvrir(context, name(), "ecj");
        EcjCompiler.CompileResult result;
        try {
            result = EcjCompiler.compile(sources, classpath,
                    platform, exited, module.javaRelease(), context.diagnostics(),
                    context.texts(), processors, generatedDir);
        } catch (RuntimeException echec) {
            OutilTrace.fermer(context, idOutil, "ecj", false, echec);
            throw echec;
        } catch (IOException echec) {
            OutilTrace.fermer(context, idOutil, "ecj", false, echec);
            throw echec;
        }
        OutilTrace.fermer(context, idOutil, "ecj", result.success(), null);
        // Chantier 0 (banc de performances) : ce que la tâche a réellement
        // compilé — aujourd'hui la recompilation est TOTALE par module ; quand
        // l'incrémental par fichier viendra (A-9), ce compteur en mesurera le
        // périmètre réel (il deviendra le sous-ensemble recompilé).
        context.counter("fichiersRecompiles", sources.size());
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
