package jo.forge.engine.pipeline.java;

import jo.forge.api.BuildEvent;
import jo.forge.engine.deps.ConflictPolicy;
import jo.forge.engine.deps.Coordinate;
import jo.forge.engine.deps.DependencyResolver;
import jo.forge.engine.deps.DownloadProgress;
import jo.forge.engine.deps.ResolutionResultCache;
import jo.forge.engine.deps.ResolverCache;
import jo.forge.engine.exec.OperationIds;
import jo.forge.engine.model.DependencyScope;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModuleDependency;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskIO;
import jo.forge.engine.tasks.TaskCancelledException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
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
    private final boolean refresh;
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
     * {@code cachePartagé/maven} et {@code cachePartagé/resolutions} (racine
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
        this(module, layout, roots, rootsTest, repositories, offline, cacheShared, false);
    }

    /**
     * Constructeur complet avec rafraîchissement ({@code --refresh-dependencies},
     * constats C1-C2, protocole 10) : le résolveur ignore le cache négatif et
     * re-vérifie les artefacts en cache contre les sommes publiées.
     *
     * @param module     module concerné.
     * @param layout     disposition du projet.
     * @param racines    dépendances principales à résoudre.
     * @param racinesTest dépendances de test à résoudre.
     * @param dépôts     dépôts Maven du projet (URLs).
     * @param horsLigne  mode hors ligne (cache seul).
     * @param cachePartagé racine des caches partagés (null : cache du projet).
     * @param rafraîchir équivalent {@code --refresh-dependencies}.
     */
    public ResolveDependenciesTask(ForgeModule module, ProjectLayout layout,
                                   List<DependencyResolver.RootDependency> roots,
                                   List<DependencyResolver.RootDependency> rootsTest,
                                   List<String> repositories, boolean offline,
                                   Path cacheShared, boolean refresh) {
        this.module = module;
        this.layout = layout;
        this.roots = List.copyOf(roots);
        this.rootsTest = List.copyOf(rootsTest);
        this.repositories = List.copyOf(repositories);
        this.offline = offline;
        this.refresh = refresh;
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
        // v0.4.3 : les processeurs d'annotations font partie de l'oracle —
        // changer un processeur (version, ajout, retrait) invalide la compilation
        // aval, exactement comme une dépendance de classpath.
        module.annotationProcessors().forEach(coordinate -> properties.put(
                "processor:" + coordinate, "annotationProcessor"));
        // v0.4.4 : les processeurs KSP rejoignent l'oracle — même règle que
        // l'apt : changer un processeur régénère.
        module.kspProcessors().forEach(coordinate -> properties.put(
                "processorKsp:" + coordinate, "ksp"));
        List<Path> outputs = new ArrayList<>(List.of(pathClasspath()));
        if (!rootsTest.isEmpty() || Files.isRegularFile(pathClasspathTest())) {
            outputs.add(pathClasspathTest());
        }
        if (!module.annotationProcessors().isEmpty()
                || Files.isRegularFile(pathClasspathProcessors())) {
            outputs.add(pathClasspathProcessors());
        }
        if (!module.kspProcessors().isEmpty()
                || Files.isRegularFile(pathClasspathKsp())) {
            outputs.add(pathClasspathKsp());
        }
        return new TaskIO(List.of(), List.of(), properties, outputs, TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        if (roots.isEmpty()) {
            ClasspathFile.write(pathClasspath(), List.of(), List.of());
            context.logger().info(context.texts().noMavenDependencies());
            resolveTests(context,
                    cacheShared != null ? cacheShared.resolve("maven")
                            : layout.root().resolve(".forge").resolve("deps"),
                    cacheShared != null ? cacheShared.resolve("resolutions")
                            : layout.root().resolve(".forge").resolve("resolutions"));
            resolveProcessors(context,
                    cacheShared != null ? cacheShared.resolve("maven")
                            : layout.root().resolve(".forge").resolve("deps"),
                    cacheShared != null ? cacheShared.resolve("resolutions")
                            : layout.root().resolve(".forge").resolve("resolutions"));
            resolveKsp(context,
                    cacheShared != null ? cacheShared.resolve("maven")
                            : layout.root().resolve(".forge").resolve("deps"),
                    cacheShared != null ? cacheShared.resolve("resolutions")
                            : layout.root().resolve(".forge").resolve("resolutions"));
            return;
        }
        AtomicLong downloaded = new AtomicLong();
        // D-18 : réplique et résultats sous le cache partagé du moteur quand il
        // existe (survit à une réimportation du projet), sinon dans le projet
        // (comportement d'avant — développement et tests).
        Path rootDeps = cacheShared != null
                ? cacheShared.resolve("maven")
                : layout.root().resolve(".forge").resolve("deps");
        Path rootResolutions = cacheShared != null
                ? cacheShared.resolve("resolutions")
                : layout.root().resolve(".forge").resolve("resolutions");
        // Protocole 12 (constat B7) : la résolution de la configuration
        // PRINCIPALE rejoint l'arbre d'opérations — entre deux téléchargements,
        // la lecture des POM et la médiation n'émettaient RIEN ; ses
        // téléchargements s'y rattachent comme ENFANTS.
        long idResolve = openResolve(context, name(), "compileClasspath");
        DownloadProgress progress = progressToEvents(context, name(),
                downloaded, idResolve);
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
                progress, refresh, context.texts());
        context.checkCancelled();
        DependencyResolver.Result result;
        try {
            result = resolver.resolve(module.name(), roots,
                    ConflictPolicy.NEWEST);
        } catch (RuntimeException failure) {
            // Règle 1 : tout début a une issue — même l'annulation (le résultat
            // diffère : ANNULÉE n'est pas un échec).
            closeResolve(context, idResolve,
                    failure instanceof TaskCancelledException
                            ? BuildEvent.OperationOutcome.CANCELLED
                            : BuildEvent.OperationOutcome.FAILED,
                    causeReadable(failure));
            throw failure;
        }
        closeResolve(context, idResolve, BuildEvent.OperationOutcome.SUCCESS,
                "");
        if (resolver.lastSinceCache()) {
            // Le graphe n'a pas été re-marché : sortie produite en relisant le cache
            // de résolution — l'état FROM_CACHE dit exactement ça à la coquille.
            context.markSinceCache();
            context.logger().info(context.texts()
                    .dependenciesFromCache(result.compileClasspath().size()));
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
        context.logger().info(context.texts().dependenciesResolved(compilation.size(),
                execution.size(), aars, downloaded.get()));
        resolveTests(context, rootDeps, rootResolutions);
        resolveProcessors(context, rootDeps, rootResolutions);
        resolveKsp(context, rootDeps, rootResolutions);
    }

    /**
     * v0.4.3 : les processeurs d'annotations JAVA du module
     * ({@code annotationProcessor 'g:a:v'}) se résolvent dans un fichier de
     * classpath PROPRE — jamais sur le classpath de compilation du module (un
     * processeur n'est pas une bibliothèque) : c'est le chemin de processeurs
     * ({@code -processorpath}) d'ECJ.
     *
     * <p>Les processeurs Kotlin ({@code kapt}/{@code KSP}) ne se résolvent PAS :
     * ils ne s'exécutent jamais (limite documentée) et la compilation du module
     * échoue d'un diagnostic honnête avant d'en avoir besoin.</p>
     */
    private void resolveProcessors(TaskContext context, Path rootDeps,
                                    Path rootResolutions) throws IOException {
        if (module.annotationProcessors().isEmpty()) {
            if (Files.isRegularFile(pathClasspathProcessors())) {
                ClasspathFile.write(pathClasspathProcessors(), List.of(), List.of());
            }
            return;
        }
        List<DependencyResolver.RootDependency> rootsProcessors = new ArrayList<>();
        for (String coordinate : module.annotationProcessors()) {
            String[] parts = coordinate.split(":");
            rootsProcessors.add(new DependencyResolver.RootDependency(
                    new Coordinate(parts[0], parts[1], parts[2]),
                    DependencyScope.IMPLEMENTATION));
        }
        AtomicLong downloadedProcessors = new AtomicLong();
        // Protocole 12 (B7) : la résolution des PROCESSEURS rejoint l'arbre —
        // chaque configuration compte, pas seulement la principale.
        long idResolveProcessors = openResolve(context, name(), "processors");
        DependencyResolver resolverProcessors = new DependencyResolver(repositories,
                new ResolverCache(rootDeps),
                offline,
                warning -> context.logger().warn(warning),
                false, -1,
                new ResolutionResultCache(rootResolutions),
                context.cancellation()::isCancelled,
                progressToEvents(context, name(), downloadedProcessors,
                        idResolveProcessors), refresh, context.texts());
        try {
            DependencyResolver.Result result = resolverProcessors.resolve(
                    module.name() + "-processors", rootsProcessors,
                    ConflictPolicy.NEWEST);
            closeResolve(context, idResolveProcessors,
                    BuildEvent.OperationOutcome.SUCCESS, "");
            List<ClasspathFile.Entered> entries = new ArrayList<>();
            for (var artefact : result.compileClasspath()) {
                entries.add(new ClasspathFile.Entered(artefact.coordinate().toString(),
                        artefact.jar(), artefact.sha256(), artefact.packaging(),
                        artefact.exploded()));
            }
            ClasspathFile.write(pathClasspathProcessors(), entries, entries);
            context.logger().info(context.texts()
                    .processorsResolved(entries.size(), downloadedProcessors.get()));
        } catch (RuntimeException failure) {
            closeResolve(context, idResolveProcessors,
                    failure instanceof TaskCancelledException
                            ? BuildEvent.OperationOutcome.CANCELLED
                            : BuildEvent.OperationOutcome.FAILED,
                    causeReadable(failure));
            throw new IllegalStateException(context.texts()
                    .processorsResolutionFailed(module.name(), String.valueOf(
                            failure.getMessage())),
                    failure);
        }
    }

    /**
     * v0.4.4 : les processeurs KSP du module ({@code ksp 'g:a:v'}) se
     * résolvent dans un fichier de classpath PROPRE — le même contrat que le
     * chemin de processeurs apt : un processeur n'est pas une bibliothèque,
     * il ne rejoint JAMAIS le classpath du module ; la tâche
     * {@code <module>:kspKotlin} le consomme seule.
     */
    private void resolveKsp(TaskContext context, Path rootDeps,
                            Path rootResolutions) throws IOException {
        if (module.kspProcessors().isEmpty()) {
            if (Files.isRegularFile(pathClasspathKsp())) {
                ClasspathFile.write(pathClasspathKsp(), List.of(), List.of());
            }
            return;
        }
        List<DependencyResolver.RootDependency> rootsKsp = new ArrayList<>();
        for (String coordinate : module.kspProcessors()) {
            String[] parts = coordinate.split(":");
            rootsKsp.add(new DependencyResolver.RootDependency(
                    new Coordinate(parts[0], parts[1], parts[2]),
                    DependencyScope.IMPLEMENTATION));
        }
        AtomicLong downloadedKsp = new AtomicLong();
        // Protocole 12 (B7) : la résolution KSP rejoint l'arbre.
        long idResolveKsp = openResolve(context, name(), "ksp");
        DependencyResolver resolverKsp = new DependencyResolver(repositories,
                new ResolverCache(rootDeps),
                offline,
                warning -> context.logger().warn(warning),
                false, -1,
                new ResolutionResultCache(rootResolutions),
                context.cancellation()::isCancelled,
                progressToEvents(context, name(), downloadedKsp, idResolveKsp),
                refresh, context.texts());
        try {
            DependencyResolver.Result result = resolverKsp.resolve(
                    module.name() + "-ksp", rootsKsp,
                    ConflictPolicy.NEWEST);
            closeResolve(context, idResolveKsp,
                    BuildEvent.OperationOutcome.SUCCESS, "");
            List<ClasspathFile.Entered> entries = new ArrayList<>();
            for (var artefact : result.compileClasspath()) {
                entries.add(new ClasspathFile.Entered(artefact.coordinate().toString(),
                        artefact.jar(), artefact.sha256(), artefact.packaging(),
                        artefact.exploded()));
            }
            ClasspathFile.write(pathClasspathKsp(), entries, entries);
            context.logger().info(context.texts()
                    .kspProcessorsResolved(entries.size(), downloadedKsp.get()));
        } catch (RuntimeException failure) {
            closeResolve(context, idResolveKsp,
                    failure instanceof TaskCancelledException
                            ? BuildEvent.OperationOutcome.CANCELLED
                            : BuildEvent.OperationOutcome.FAILED,
                    causeReadable(failure));
            throw new IllegalStateException(context.texts()
                    .kspResolutionFailed(module.name(), String.valueOf(
                            failure.getMessage())),
                    failure);
        }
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
        // Protocole 12 (constats B4/B7) : la résolution de TEST rejoint l'arbre
        // — elle émettait les MÊMES téléchargements que la principale depuis le
        // chantier B4, mais sa propre marche restait invisible.
        long idResolveTest = openResolve(context, name(), "testClasspath");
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
                // Constat B4 : la résolution de test n'est plus muette — ses
                // téléchargements émettent les MÊMES événements identifiés que
                // les principaux (des minutes de silence sur un premier build
                // de tests, c'était un plantage présumé).
                progressToEvents(context, name(), new AtomicLong(),
                        idResolveTest), refresh, context.texts());
        try {
            DependencyResolver.Result result = resolverTest.resolve(
                    module.name() + "-test", rootsTest, ConflictPolicy.NEWEST);
            closeResolve(context, idResolveTest,
                    BuildEvent.OperationOutcome.SUCCESS, "");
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
            context.logger().info(context.texts()
                    .testDependencies(result.compileClasspath().size()));
        } catch (RuntimeException failure) {
            closeResolve(context, idResolveTest,
                    failure instanceof TaskCancelledException
                            ? BuildEvent.OperationOutcome.CANCELLED
                            : BuildEvent.OperationOutcome.FAILED,
                    causeReadable(failure));
            throw new IllegalStateException(context.texts()
                    .testResolutionFailed(module.name(), String.valueOf(
                            failure.getMessage())), failure);
        }
    }

    /**
     * Adapte la progression des téléchargements en événements structurés vers la
     * coquille (constats B1-B3) : chaque transfert est IDENTIFIÉ (id, tâche,
     * coordonnée, dépôt), la ressource est remplie à CHAQUE événement (deux
     * téléchargements parallèles se rattachent), et l'issue est GARANTIE — end
     * en succès, failed (done+failed) en échec, jamais d'orphelin.
     *
     * <p>Protocole 12 (§10) : chaque téléchargement rejoint AUSSI l'arbre
     * d'opérations — {@code OperationStarted} enfant de la résolution qui le
     * porte, progression en OCTETS cadencée (le transport borne à 250 ms),
     * issue typée. Le {@code DownloadEvent} en est DÉRIVÉ (compatibilité des
     * coquilles plus anciennes) : les deux canaux racontent le même transfert,
     * l'un structuré en arbre, l'autre plat et historique.</p>
     *
     * @param context     le contexte du build (puits d'événements).
     * @param taskName    le nom de LA tâche qui télécharge.
     * @param downloaded  compteur de téléchargements réussis (résumé de tâche).
     * @param idResolve   l'opération de RÉSOLUTION parente (protocole 12).
     * @return l'observateur branché sur le puits.
     */
    private static DownloadProgress progressToEvents(
            TaskContext context, String taskName, AtomicLong downloaded,
            long idResolve) {
        String buildId = context.buildId();
        Consumer<BuildEvent.DownloadEvent> sink = context.downloads();
        Consumer<BuildEvent.OperationEvent> operations = context.operations();
        // Les vagues de marche et les téléchargements d'artefacts émettent
        // DEPUIS PLUSIEURS FILS (rapport appareil v0.4.12) : la table des
        // opérations ouvertes est concurrente ; chaque téléchargement garde
        // son propre fil du début à la fin (une entrée, un fil).
        Map<Long, long[]> operationsDownload = new java.util.concurrent.ConcurrentHashMap<>();
        return new DownloadProgress() {
            @Override
            public void start(Download download) {
                long idOperation = OperationIds.next();
                operationsDownload.put(download.id(), new long[] {idOperation,
                        System.currentTimeMillis()});
                operations.accept(new BuildEvent.OperationStarted(buildId,
                        System.currentTimeMillis(), idOperation, idResolve,
                        BuildEvent.OperationKind.DOWNLOAD, download.resource(),
                        taskName, details(download)));
                sink.accept(new BuildEvent.DownloadEvent(buildId,
                        System.currentTimeMillis(), download.resource(),
                        0, download.totalExpected(), false,
                        download.id(), taskName, download.coordinate(), false));
            }

            @Override
            public void ahead(Download download, long read) {
                long[] opened = operationsDownload.get(download.id());
                if (opened != null) {
                    operations.accept(new BuildEvent.OperationProgress(buildId,
                            System.currentTimeMillis(), opened[0], read,
                            download.totalExpected(),
                            BuildEvent.ProgressUnit.BYTES, ""));
                }
                sink.accept(new BuildEvent.DownloadEvent(buildId,
                        System.currentTimeMillis(), download.resource(),
                        read, download.totalExpected(), false,
                        download.id(), taskName, download.coordinate(), false));
            }

            @Override
            public void end(Download download, long bytes) {
                downloaded.incrementAndGet();
                close(download, BuildEvent.OperationOutcome.SUCCESS, "");
                sink.accept(new BuildEvent.DownloadEvent(buildId,
                        System.currentTimeMillis(), download.resource(),
                        bytes, bytes, true,
                        download.id(), taskName, download.coordinate(), false));
            }

            @Override
            public void failed(Download download, long read, String cause) {
                // Constat B3 : l'échec EST une fin — done=true, failed=true —
                // l'application ferme la barre ; la cause part au journal du
                // résolveur (warnings), l'événement porte l'issue TYPÉE.
                close(download, BuildEvent.OperationOutcome.FAILED, cause);
                sink.accept(new BuildEvent.DownloadEvent(buildId,
                        System.currentTimeMillis(), download.resource(),
                        read, download.totalExpected(), true,
                        download.id(), taskName, download.coordinate(), true));
            }

            /** Clos l'opération du téléchargement (règle 1 : toute issue). */
            private void close(Download download, BuildEvent.OperationOutcome outcome,
                               String cause) {
                long[] opened = operationsDownload.remove(download.id());
                if (opened == null) {
                    return;
                }
                operations.accept(new BuildEvent.OperationFinished(buildId,
                        System.currentTimeMillis(), opened[0], outcome,
                        System.currentTimeMillis() - opened[1], cause));
            }

            /** Le résumé du contexte d'un téléchargement (coordonnée, dépôt). */
            private static String details(Download download) {
                StringBuilder details = new StringBuilder();
                if (!download.coordinate().isEmpty()) {
                    details.append(download.coordinate());
                }
                if (!download.repository().isEmpty()) {
                    if (details.length() > 0) {
                        details.append(" — ");
                    }
                    details.append(repositoryShort(download.repository()));
                }
                return details.toString();
            }
        };
    }

    /** Le nom lisible d'un dépôt (hôte de l'URL, ex. {@code dl.google.com}). */
    private static String repositoryShort(String repository) {
        try {
            String host = java.net.URI.create(repository).getHost();
            return host == null ? repository : host;
        } catch (Exception unreadable) {
            return repository;
        }
    }

    /**
     * Ouvre l'opération de RÉSOLUTION d'une configuration (protocole 12,
     * constat B7) : la marche du graphe — lecture des POM, médiation des
     * versions — devient VISIBLE entre deux téléchargements, pour TOUTE
     * configuration (principale, test, processeurs, KSP).
     *
     * @param context       le contexte du build.
     * @param taskName      la tâche qui résout (ex. {@code app:resolveDependencies}).
     * @param configuration le nom de la configuration (ex. {@code testClasspath}).
     * @return l'identifiant de l'opération ouverte.
     */
    private static long openResolve(TaskContext context, String taskName,
                                    String configuration) {
        long id = OperationIds.next();
        context.operations().accept(new BuildEvent.OperationStarted(
                context.buildId(), System.currentTimeMillis(), id,
                context.operationId(), BuildEvent.OperationKind.RESOLVE,
                configuration, taskName, ""));
        return id;
    }

    /**
     * Clos l'opération de RÉSOLUTION (règle 1 : tout début a une issue, même
     * en échec — la cause lisible accompagne alors l'événement).
     *
     * @param context le contexte du build.
     * @param id      l'identifiant ouvert par {@link #openResolve}.
     * @param outcome l'issue (réussite, échec, annulation).
     * @param failure la cause d'un échec (chaîne vide sinon).
     */
    private static void closeResolve(TaskContext context, long id,
                                     BuildEvent.OperationOutcome outcome,
                                     String failure) {
        context.operations().accept(new BuildEvent.OperationFinished(
                context.buildId(), System.currentTimeMillis(), id, outcome,
                0, failure == null ? "" : failure));
    }

    /** La cause lisible d'un échec de résolution (jamais nulle). */
    private static String causeReadable(RuntimeException failure) {
        return failure.getMessage() == null
                ? failure.getClass().getSimpleName() : failure.getMessage();
    }

    /**
     * Chemin du fichier de classpath du module.
     *
     * @return {@code <module>/build/intermediates/resolved/classpath.json}.
     */
    public Path pathClasspath() {
        return layout.intermediatesDir(module.name())
                .resolve("resolved").resolve("classpath.json");
    }

    /**
     * Chemin du fichier de classpath de TEST du module (lot L3).
     *
     * @return {@code <module>/build/intermediates/resolved/classpath-test.json}.
     */
    public Path pathClasspathTest() {
        return layout.intermediatesDir(module.name())
                .resolve("resolved").resolve("classpath-test.json");
    }

    /**
     * Chemin du fichier du chemin de PROCESSEURS du module (v0.4.3) : la fermeture
     * Maven des {@code annotationProcessor}, consommée comme
     * {@code -processorpath} par la compilation Java.
     *
     * @return {@code <module>/build/intermediates/resolved/classpath-processors.json}.
     */
    public Path pathClasspathProcessors() {
        return layout.intermediatesDir(module.name())
                .resolve("resolved").resolve("classpath-processors.json");
    }

    /**
     * Chemin du fichier du chemin de processeurs KSP du module (v0.4.4) : la
     * fermeture Maven des {@code ksp}, consommée par la tâche
     * {@code <module>:kspKotlin}.
     *
     * @return {@code <module>/build/intermediates/resolved/classpath-ksp.json}.
     */
    public Path pathClasspathKsp() {
        return layout.intermediatesDir(module.name())
                .resolve("resolved").resolve("classpath-ksp.json");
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
        // AVANT les frères : la stdlib implicite DU module doit exister comme
        // racine de COMPILATION — les fermetures des frères la voient alors et
        // ne la rétrogradent jamais en exécution seule.
        stdlibKotlinImplicite(module, roots);
        exportedPerBrothers(modules, module, new java.util.HashSet<>(), roots);
        runtimePerBrothers(modules, module, new java.util.HashSet<>(), roots);
        return roots;
    }

    /**
     * La bibliothèque standard Kotlin IMPLICITE d'un module Kotlin (rapport
     * appareil v0.4.12 — application-parcelize) : le plugin Kotlin de Gradle
     * pose {@code org.jetbrains.kotlin:kotlin-stdlib}, à la version de SON
     * compilateur, pour tout module Kotlin — personne ne la déclare à la main
     * côté Gradle. Sur l'appareil, le chargeur ne définit pas les octets
     * {@code .class} d'un jar dexé : sans cette injection, le module compilait
     * en quatorze erreurs « Cannot access built-in declaration 'kotlin.Any' ».
     * Sur la JVM du moteur (développement, bancs), le classpath du compilateur
     * SERT déjà la stdlib : aucune racine Maven ne s'ajoute. Une stdlib
     * DÉCLARÉE prime — l'injection ne double jamais une identité déjà racine.
     */
    static void stdlibKotlinImplicite(ForgeModule module,
            List<DependencyResolver.RootDependency> roots) {
        stdlibKotlinOf(module, KotlinCompiler.jarOfClazz(
                "kotlin.jvm.internal.Intrinsics")).ifPresent(stdlib -> {
            boolean declared = roots.stream().anyMatch(root ->
                    root.coordinate().gav().equals(stdlib.gav()));
            if (!declared) {
                roots.add(new DependencyResolver.RootDependency(
                        stdlib, DependencyScope.IMPLEMENTATION));
            }
        });
    }

    /**
     * La stdlib implicite d'un module Kotlin : la version du compilateur du
     * moteur — ou {@link java.util.Optional#empty} quand le moteur n'en a pas
     * besoin (version inconnue, ou le classpath du moteur sert déjà la
     * stdlib : JVM de développement et bancs).
     *
     * @param module        le module (langage regardé).
     * @param stdlibMoteur  le jar de stdlib localisé sur le classpath du moteur
     *                      (null : le moteur ne la sert pas — le cas de l'appareil).
     */
    static java.util.Optional<Coordinate> stdlibKotlinOf(ForgeModule module,
            Path stdlibMoteur) {
        if (!module.isKotlin()) {
            return java.util.Optional.empty();
        }
        if (stdlibMoteur != null) {
            return java.util.Optional.empty();
        }
        String version = KotlinCompiler.compilerVersion();
        if (version == null || version.isBlank() || "inconnue".equals(version)
                || "absent".equals(version) || "0.0".equals(version)) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(new Coordinate("org.jetbrains.kotlin",
                "kotlin-stdlib", version));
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
            // La stdlib IMPLICITE du frère Kotlin rejoint l'exécution du
            // consommateur — la fermeture le fait pour toute dépendance Maven
            // déclarée du frère, elle le fait aussi pour celle que le moteur
            // injecte (sinon l'APK d'un consommateur Java embarquerait une
            // bibliothèque Kotlin sans sa stdlib).
            stdlibKotlinOf(brother, KotlinCompiler.jarOfClazz(
                    "kotlin.jvm.internal.Intrinsics")).ifPresent(stdlib -> {
                if (roots.stream().noneMatch(root ->
                        root.coordinate().gav().equals(stdlib.gav()))) {
                    roots.add(new DependencyResolver.RootDependency(
                            stdlib, DependencyScope.RUNTIME_ONLY));
                }
            });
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
