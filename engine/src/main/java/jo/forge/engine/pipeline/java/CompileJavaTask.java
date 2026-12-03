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
 * <p>Entrées de l'oracle d'up-to-date : répertoires sources du module (contenu haché
 * récursivement), répertoires de classes des dépendances (le changement d'une classe
 * amont invalide la compilation — c'est l'incrémentalité par contenu, décision D-12),
 * bibliothèque de plate-forme (contenu — changer de composant platform recompile),
 * niveau Java, version du compilateur. Sortie : le répertoire de classes.</p>
 *
 * <p>Les diagnostics de compilation (erreurs localisées fichier/ligne/colonne) sont
 * déposés dans le puits du contexte AVANT l'échec : l'éditeur les reçoit même si la
 * tâche échoue.</p>
 */
public final class CompileJavaTask implements Task {

    /** Version du code de cette tâche (invalide les passages précédents si elle change). */
    static final String TASK_VERSION = "3";

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final List<String> compileDependencies;
    private final List<Path> classpathDirs;
    private final List<Path> sourcesAdditional;
    private final List<Path> platform;
    private final Path classpathFile;

    /**
     * Crée la tâche.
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
        this.module = module;
        this.layout = layout;
        this.compileDependencies = List.copyOf(compileDependencies);
        this.classpathDirs = List.copyOf(classpathDirs);
        this.sourcesAdditional = List.copyOf(sourcesAdditional);
        this.platform = List.copyOf(platform);
        this.classpathFile = classpathFile;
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
        return new TaskIO(files, entries,
                Map.of("release", Integer.toString(module.javaRelease()),
                        "compilateur", "ecj:" + EcjCompiler.compilerVersion()),
                List.of(layout.classesDir(module.name())), TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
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
        Path exited = layout.classesDir(module.name());
        if (sources.isEmpty()) {
            Files.createDirectories(exited);
            context.logger().info("aucune source Java — rien à compiler");
            return;
        }
        context.logger().debug(sources.size() + " fichiers à compiler");
        List<Path> classpath = new ArrayList<>(classpathDirs);
        if (Files.isRegularFile(classpathFile)) {
            classpath.addAll(ClasspathFile.readJarsCompilation(classpathFile));
        }
        EcjCompiler.CompileResult result = EcjCompiler.compile(sources, classpath,
                platform, exited, module.javaRelease(), context.diagnostics());
        for (String line : result.consoleLines()) {
            context.logger().debug(line);
        }
        context.checkCancelled();
        if (!result.success()) {
            throw new IllegalStateException("échec de compilation de " + module.name()
                    + " : " + countErrors(result) + " — voir les diagnostics");
        }
    }

    /**
     * Compte des erreurs pour le message d'échec (les diagnostics détaillés sont
     * déjà partis dans le puits).
     */
    private String countErrors(EcjCompiler.CompileResult result) {
        return result.errorCount() > 0 ? result.errorCount() + " erreur(s)"
                : "erreurs";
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
