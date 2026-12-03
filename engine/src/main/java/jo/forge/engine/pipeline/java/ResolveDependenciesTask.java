package jo.forge.engine.pipeline.java;

import jo.forge.api.BuildEvent;
import jo.forge.engine.deps.ConflictPolicy;
import jo.forge.engine.deps.Coordinate;
import jo.forge.engine.deps.DependencyResolver;
import jo.forge.engine.deps.DownloadProgress;
import jo.forge.engine.deps.ResolutionResultCache;
import jo.forge.engine.deps.ResolverCache;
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
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Tâche {@code <module>:resolveDependencies} : résout les dépendances Maven du module
 * (directes + exportées par les modules frères en portée {@code api}) dans le cache du
 * projet et écrit le fichier de classpath consommé par la compilation.
 *
 * <p>Entrées de l'oracle : la liste triée des dépendances à résoudre (coordonnées et
 * portées) et les dépôts — toute variation de {@code forge.json} à ce sujet change
 * l'empreinte. Sortie : le fichier de classpath (atomique). Les téléchargements vont
 * dans le cache Maven du projet ({@code .forge/deps}), jamais dans les sources.</p>
 *
 * <p>Politique de médiation : la plus récente gagne (comportement Gradle) —
 * l'échec-sur-conflit et la plus proche existent dans le résolveur et restent à
 * exposer dans le modèle (écart consigné).</p>
 */
public final class ResolveDependenciesTask implements Task {

    /** Version du code de cette tâche. */
    static final String TASK_VERSION = "1";

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final List<DependencyResolver.RootDependency> roots;
    private final List<DependencyResolver.RootDependency> rootsTest;
    private final List<String> repositories;
    private final boolean offline;
    private final Path cacheShared;

    /**
     * Crée la tâche.
     *
     * @param module     module concerné.
     * @param layout     disposition du projet.
     * @param racines    dépendances à résoudre (directes + exportées par les frères).
     * @param dépôts     dépôts Maven du projet (URLs).
     * @param horsLigne  mode hors ligne (cache seul).
     */
    public ResolveDependenciesTask(ForgeModule module, ProjectLayout layout,
                                   List<DependencyResolver.RootDependency> roots,
                                   List<String> repositories, boolean offline) {
        this(module, layout, roots, List.of(), repositories, offline, null);
    }

    /**
     * Crée la tâche avec racines de TEST (lot L3) : les dépendances de test se
     * résolvent dans un fichier de classpath PROPRE — la compilation principale
     * ne les voit jamais, comme Gradle.
     *
     * @param module     module concerné.
     * @param layout     disposition du projet.
     * @param racines    dépendances principales à résoudre.
     * @param racinesTest dépendances de test à résoudre.
     * @param dépôts     dépôts Maven du projet (URLs).
     * @param horsLigne  mode hors ligne (cache seul).
     */
    public ResolveDependenciesTask(ForgeModule module, ProjectLayout layout,
                                   List<DependencyResolver.RootDependency> roots,
                                   List<DependencyResolver.RootDependency> rootsTest,
                                   List<String> repositories, boolean offline) {
        this(module, layout, roots, rootsTest, repositories, offline, null);
    }

    /**
     * Crée la tâche avec cache partagé entre projets (décision D-18) : la réplique
     * Maven et les résultats de résolution vivent sous
     * {@code cachePartagé/maven} et {@code cachePartagés/résolutions} (racine
     * {@code <forgeHome>/cache} du moteur) — une réimportation de projet ne les
     * perd plus, et deux projets aux dépendances communes se partagent tout. La clé
     * du cache de résolution (racines + dépôts + cible + médiation) est déjà
     * indépendante du projet : le partage est sûr par construction.
     *
     * @param module     module concerné.
     * @param layout     disposition du projet.
     * @param racines    dépendances à résoudre (directes + exportées par les frères).
     * @param dépôts     dépôts Maven du projet (URLs).
     * @param horsLigne  mode hors ligne (cache seul).
     * @param cachePartagé racine des caches partagés (null : cache du projet,
     *                     comportement d'avant — développement et tests).
     */
    public ResolveDependenciesTask(ForgeModule module, ProjectLayout layout,
                                   List<DependencyResolver.RootDependency> roots,
                                   List<String> repositories, boolean offline,
                                   Path cacheShared) {
        this(module, layout, roots, List.of(), repositories, offline, cacheShared);
    }

    /**
     * Constructeur complet avec racines de test et cache partagé.
     *
     * @param module     module concerné.
     * @param layout     disposition du projet.
     * @param racines    dépendances principales à résoudre.
     * @param racinesTest dépendances de test à résoudre (lot L3).
     * @param dépôts     dépôts Maven du projet (URLs).
     * @param horsLigne  mode hors ligne (cache seul).
     * @param cachePartagé racine des caches partagés (null : cache du projet).
     */
    public ResolveDependenciesTask(ForgeModule module, ProjectLayout layout,
                                   List<DependencyResolver.RootDependency> roots,
                                   List<DependencyResolver.RootDependency> rootsTest,
                                   List<String> repositories, boolean offline,
                                   Path cacheShared) {
        this.module = module;
        this.layout = layout;
        this.roots = List.copyOf(roots);
        this.rootsTest = List.copyOf(rootsTest);
        this.repositories = List.copyOf(repositories);
        this.offline = offline;
        this.cacheShared = cacheShared;
    }

    @Override
    public String name() {
        return module.name() + ":resolveDependencies";
    }

    @Override
    public List<String> dependencies() {
        return List.of();
    }

    @Override
    public TaskIO io() {
        Map<String, String> properties = new TreeMap<>();
        properties.put("dépôts", String.join("|", repositories));
        roots.forEach(root -> properties.put(
                "dép:" + root.coordinate(),
                root.scope().wireName()));
        rootsTest.forEach(root -> properties.put(
                "dépTest:" + root.coordinate(),
                root.scope().wireName()));
        List<Path> outputs = new ArrayList<>(List.of(pathClasspath()));
        if (!rootsTest.isEmpty() || Files.isRegularFile(pathClasspathTest())) {
            outputs.add(pathClasspathTest());
        }
        return new TaskIO(List.of(), List.of(), properties, outputs, TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        if (roots.isEmpty()) {
            ClasspathFile.write(pathClasspath(), List.of(), List.of());
            context.logger().info("aucune dépendance Maven à résoudre");
            resolveTests(context,
                    cacheShared != null ? cacheShared.resolve("maven")
                            : layout.root().resolve(".forge").resolve("deps"),
                    cacheShared != null ? cacheShared.resolve("résolutions")
                            : layout.root().resolve(".forge").resolve("résolutions"));
            return;
        }
        AtomicLong downloaded = new AtomicLong();
        DownloadProgress progress = progressToEvents(context,
                downloaded);
        // D-18 : réplique et résultats sous le cache partagé du moteur quand il
        // existe (survit à une réimportation du projet), sinon dans le projet
        // (comportement d'avant — développement et tests).
        Path rootDeps = cacheShared != null
                ? cacheShared.resolve("maven")
                : layout.root().resolve(".forge").resolve("deps");
        Path rootResolutions = cacheShared != null
                ? cacheShared.resolve("résolutions")
                : layout.root().resolve(".forge").resolve("résolutions");
        DependencyResolver resolver = new DependencyResolver(repositories,
                new ResolverCache(rootDeps),
                offline,
                warning -> context.logger().warn(warning),
                module.type() == jo.forge.engine.model.ModuleType.APPLICATION
                        || module.type() == jo.forge.engine.model.ModuleType.ANDROID_LIBRARY,
                module.android().map(jo.forge.engine.model.AndroidFacet::targetSdk)
                        .orElse(-1),
                new ResolutionResultCache(rootResolutions),
                context.cancellation()::isCancelled,
                progress);
        context.checkCancelled();
        DependencyResolver.Result result = resolver.resolve(module.name(), roots,
                ConflictPolicy.NEWEST);
        if (resolver.lastSinceCache()) {
            // Le graphe n'a pas été re-marché : sortie produite en relisant le cache
            // de résolution — l'état FROM_CACHE dit exactement ça à la coquille.
            context.markSinceCache();
            context.logger().info(result.compileClasspath().size()
                    + " dépendance(s) relue(s) du cache de résolution — aucune requête"
                    + " réseau");
        }

        List<ClasspathFile.Entered> compilation = new ArrayList<>();
        result.compileClasspath().forEach(artefact -> compilation.add(
                new ClasspathFile.Entered(artefact.coordinate().toString(),
                        artefact.jar(), artefact.sha256(),
                        artefact.packaging(), artefact.exploded())));
        List<ClasspathFile.Entered> execution = new ArrayList<>();
        result.runtimeClasspath().forEach(artefact -> execution.add(
                new ClasspathFile.Entered(artefact.coordinate().toString(),
                        artefact.jar(), artefact.sha256(),
                        artefact.packaging(), artefact.exploded())));
        ClasspathFile.write(pathClasspath(), compilation, execution);
        long aars = compilation.stream().filter(ClasspathFile.Entered::isAar).count();
        context.logger().info(compilation.size() + " dépendance(s) au classpath"
                + " de compilation, " + execution.size() + " à l'exécution"
                + (aars > 0 ? " (dont " + aars + " AAR)" : "")
                + (downloaded.get() > 0
                        ? ", " + downloaded.get() + " téléchargée(s)"
                        : ", cache complet"));
        resolveTests(context, rootDeps, rootResolutions);
    }

    /**
     * Lot L3 : les dépendances de TEST se résolvent à part — le classpath de
     * test porte les entrées de compilation principales ET de test (les tests
     * voient tout, la compilation principale ne voit pas les tests).
     */
    private void resolveTests(TaskContext context, Path rootDeps,
                               Path rootResolutions) throws IOException {
        if (rootsTest.isEmpty()) {
            ClasspathFile.write(pathClasspathTest(), List.of(), List.of());
            return;
        }
        DependencyResolver resolverTest = new DependencyResolver(repositories,
                new ResolverCache(rootDeps),
                offline,
                warning -> context.logger().warn(warning),
                module.type() == jo.forge.engine.model.ModuleType.APPLICATION
                        || module.type() == jo.forge.engine.model.ModuleType.ANDROID_LIBRARY,
                module.android().map(jo.forge.engine.model.AndroidFacet::targetSdk)
                        .orElse(-1),
                new ResolutionResultCache(rootResolutions),
                context.cancellation()::isCancelled,
                new DownloadProgress() {
                    // Résolution de test : silencieuse sur le canal — les
                    // téléchargements des dépendances principales l'ont déjà dit.
                });
        try {
            DependencyResolver.Result result = resolverTest.resolve(
                    module.name() + "-test", rootsTest, ConflictPolicy.NEWEST);
            List<ClasspathFile.Entered> entries = new ArrayList<>();
            if (Files.isRegularFile(pathClasspath())) {
                entries.addAll(ClasspathFile.readEntriesCompilation(pathClasspath()));
                // v0.4.2 (parité Gradle : testRuntimeClasspath étend runtimeClasspath)
                // : l'EXÉCUTION du principal rejoint le classpath de test — fermeture
                // runtime des frères incluse (voir runtimePerBrothers).
                for (ClasspathFile.Entered execution :
                        ClasspathFile.readEntriesExecution(pathClasspath())) {
                    if (entries.stream().noneMatch(alreadyPresent ->
                            alreadyPresent.jar().equals(execution.jar()))) {
                        entries.add(execution);
                    }
                }
            }
            for (var artefact : result.compileClasspath()) {
                entries.add(new ClasspathFile.Entered(artefact.coordinate().toString(),
                        artefact.jar(), artefact.sha256(), artefact.packaging(),
                        artefact.exploded()));
            }
            // v0.4.2 : l'EXÉCUTION de test rejoint aussi le classpath de test —
            // une dépendance testRuntimeOnly (ex. junit-platform-launcher, la
            // forme canonique d'un projet Gradle Jupiter) tombait sinon du
            // classpath d'exécution des tests : la tâche test voyait les classes
            // mais pas le lanceur. Le classpath de test est lu aux DEUX sections
            // par la tâche test, mais un seul fichier les porte.
            for (var artefact : result.runtimeClasspath()) {
                if (entries.stream().noneMatch(alreadyPresent ->
                        alreadyPresent.jar().equals(artefact.jar()))) {
                    entries.add(new ClasspathFile.Entered(
                            artefact.coordinate().toString(),
                            artefact.jar(), artefact.sha256(), artefact.packaging(),
                            artefact.exploded()));
                }
            }
            ClasspathFile.write(pathClasspathTest(), entries, entries);
            context.logger().info(result.compileClasspath().size()
                    + " dépendance(s) de test au classpath de test");
        } catch (Exception failure) {
            throw new IllegalStateException("échec de résolution des dépendances"
                    + " de test de " + module.name() + " : " + failure.getMessage(), failure);
        }
    }

    /**
     * Adapte la progression des téléchargements en événements structurés vers la
     * coquille — chaque fichier vu passer, jamais de silence réseau long.
     */
    private static DownloadProgress progressToEvents(
            TaskContext context, AtomicLong downloaded) {
        String buildId = context.buildId();
        Consumer<BuildEvent.DownloadEvent> sink = context.downloads();
        return new DownloadProgress() {
            @Override
            public void start(String resource, long totalExpected) {
                sink.accept(new BuildEvent.DownloadEvent(buildId,
                        System.currentTimeMillis(), resource, 0, totalExpected, false));
            }

            @Override
            public void ahead(long read, long total) {
                sink.accept(new BuildEvent.DownloadEvent(buildId,
                        System.currentTimeMillis(), "", read, total, false));
            }

            @Override
            public void end(String resource, long bytes) {
                downloaded.incrementAndGet();
                sink.accept(new BuildEvent.DownloadEvent(buildId,
                        System.currentTimeMillis(), resource, bytes, bytes, true));
            }
        };
    }

    /**
     * Chemin du fichier de classpath du module.
     *
     * @return {@code build/<module>/resolved/classpath.json}.
     */
    public Path pathClasspath() {
        return layout.root().resolve("build").resolve(module.name())
                .resolve("resolved").resolve("classpath.json");
    }

    /**
     * Chemin du fichier de classpath de TEST du module (lot L3).
     *
     * @return {@code build/<module>/resolved/classpath-test.json}.
     */
    public Path pathClasspathTest() {
        return layout.root().resolve("build").resolve(module.name())
                .resolve("resolved").resolve("classpath-test.json");
    }

    /**
     * Racines de résolution d'un module : ses dépendances Maven directes (portées de
     * compilation et d'exécution), les dépendances Maven exportées par ses modules
     * frères en portée {@code api}, et — depuis v0.4.2 — la fermeture RUNTIME des
     * frères (voir {@link #runtimePerBrothers}).
     *
     * @param modules   tous les modules du projet, indexés par nom.
     * @param module    le module à câbler.
     * @return les racines (sans doublon, ordre stable).
     */
    public static List<DependencyResolver.RootDependency> rootsOf(
            Map<String, ForgeModule> modules, ForgeModule module) {
        List<DependencyResolver.RootDependency> roots = new ArrayList<>();
        for (ModuleDependency dependency : module.dependencies()) {
            if (dependency instanceof ModuleDependency.MavenDependency maven) {
                roots.add(new DependencyResolver.RootDependency(
                        new Coordinate(maven.group(), maven.artifact(),
                                maven.version()), maven.scope()));
            }
        }
        exportedPerBrothers(modules, module, new java.util.HashSet<>(), roots);
        runtimePerBrothers(modules, module, new java.util.HashSet<>(), roots);
        return roots;
    }

    /**
     * Les racines de TEST d'un module (lot L3) : ses dépendances Maven de test
     * seules — le classpath de test ajoute ensuite les entrées principales.
     *
     * @param module le module à câbler.
     * @return les racines de test (sans doublon, ordre stable).
     */
    public static List<DependencyResolver.RootDependency> rootsTestOf(
            ForgeModule module) {
        List<DependencyResolver.RootDependency> roots = new ArrayList<>();
        for (ModuleDependency dependency : module.testDependencies()) {
            if (dependency instanceof ModuleDependency.MavenDependency maven) {
                roots.add(new DependencyResolver.RootDependency(
                        new Coordinate(maven.group(), maven.artifact(),
                                maven.version()), maven.scope()));
            }
        }
        return roots;
    }

    /**
     * La fermeture RUNTIME des dépendances de projet (v0.4.2, parité Gradle) :
     * les dépendances Maven d'EXÉCUTION des frères ({@code api},
     * {@code implementation}, {@code runtimeOnly} — jamais {@code compileOnly},
     * jamais les dépendances de test) rejoignent le classpath d'exécution du
     * consommateur comme racines {@code runtimeOnly}.
     *
     * <p>Sans elle, la stdlib d'une bibliothèque Kotlin déclarée en
     * {@code implementation} manquait au dex de l'application qui la consomme :
     * l'APK s'installait et s'écroulait à la première classe chargée — le
     * consommateur compilait (la portée n'est pas exportée, à juste titre) mais
     * n'exécutait pas (la fermeture manquait). Constaté en construisant
     * {@code examples/application-bibliotheque}.</p>
     *
     * <p>Une coordonnée déjà racine directe ou exportée garde SA portée (la plus
     * forte) : la fermeture ne fait qu'AJOUTER l'exécution, jamais rétrograder.</p>
     */
    private static void runtimePerBrothers(Map<String, ForgeModule> modules,
            ForgeModule module, java.util.Set<String> seen,
            List<DependencyResolver.RootDependency> roots) {
        if (!seen.add(module.name())) {
            return;
        }
        for (ModuleDependency dependency : module.dependencies()) {
            if (!(dependency instanceof ModuleDependency.ProjectDependency project)
                    || project.scope() == DependencyScope.COMPILE_ONLY) {
                continue;
            }
            ForgeModule brother = modules.get(project.module());
            if (brother == null) {
                continue;
            }
            for (ModuleDependency depBrother : brother.dependencies()) {
                if (depBrother instanceof ModuleDependency.MavenDependency maven
                        && depBrother.scope() != DependencyScope.COMPILE_ONLY
                        && roots.stream().noneMatch(root -> root.coordinate().equals(
                                new Coordinate(maven.group(), maven.artifact(),
                                        maven.version())))) {
                    roots.add(new DependencyResolver.RootDependency(
                            new Coordinate(maven.group(), maven.artifact(),
                                    maven.version()), DependencyScope.RUNTIME_ONLY));
                }
            }
            runtimePerBrothers(modules, brother, seen, roots);
        }
    }

    /**
     * Ajoute les dépendances Maven exportées ({@code api}) par les modules frères dont
     * le module dépend, directement ou par export transitif.
     */
    private static void exportedPerBrothers(Map<String, ForgeModule> modules,
            ForgeModule module, java.util.Set<String> seen,
            List<DependencyResolver.RootDependency> roots) {
        if (!seen.add(module.name())) {
            return;
        }
        for (ModuleDependency dependency : module.dependencies()) {
            if (dependency instanceof ModuleDependency.ProjectDependency project
                    && project.scope().exported()) {
                ForgeModule brother = modules.get(project.module());
                if (brother == null) {
                    continue;
                }
                for (ModuleDependency depBrother : brother.dependencies()) {
                    if (depBrother instanceof ModuleDependency.MavenDependency maven
                            && depBrother.scope().exported()) {
                        roots.add(new DependencyResolver.RootDependency(
                                new Coordinate(maven.group(), maven.artifact(),
                                        maven.version()), DependencyScope.API));
                    }
                }
                exportedPerBrothers(modules, brother, seen, roots);
            }
        }
    }
}
