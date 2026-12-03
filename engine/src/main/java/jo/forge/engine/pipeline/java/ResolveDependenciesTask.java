package jo.forge.engine.pipeline.java;

import jo.forge.api.BuildEvent;
import jo.forge.engine.deps.ConflictPolicy;
import jo.forge.engine.deps.Coordinate;
import jo.forge.engine.deps.DependencyResolver;
import jo.forge.engine.deps.ProgressionTéléchargement;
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
    private final List<DependencyResolver.RootDependency> racines;
    private final List<DependencyResolver.RootDependency> racinesTest;
    private final List<String> dépôts;
    private final boolean horsLigne;
    private final Path cachePartagé;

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
                                   List<DependencyResolver.RootDependency> racines,
                                   List<String> dépôts, boolean horsLigne) {
        this(module, layout, racines, List.of(), dépôts, horsLigne, null);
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
                                   List<DependencyResolver.RootDependency> racines,
                                   List<DependencyResolver.RootDependency> racinesTest,
                                   List<String> dépôts, boolean horsLigne) {
        this(module, layout, racines, racinesTest, dépôts, horsLigne, null);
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
                                   List<DependencyResolver.RootDependency> racines,
                                   List<String> dépôts, boolean horsLigne,
                                   Path cachePartagé) {
        this(module, layout, racines, List.of(), dépôts, horsLigne, cachePartagé);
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
                                   List<DependencyResolver.RootDependency> racines,
                                   List<DependencyResolver.RootDependency> racinesTest,
                                   List<String> dépôts, boolean horsLigne,
                                   Path cachePartagé) {
        this.module = module;
        this.layout = layout;
        this.racines = List.copyOf(racines);
        this.racinesTest = List.copyOf(racinesTest);
        this.dépôts = List.copyOf(dépôts);
        this.horsLigne = horsLigne;
        this.cachePartagé = cachePartagé;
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
        Map<String, String> propriétés = new TreeMap<>();
        propriétés.put("dépôts", String.join("|", dépôts));
        racines.forEach(racine -> propriétés.put(
                "dép:" + racine.coordinate(),
                racine.scope().wireName()));
        racinesTest.forEach(racine -> propriétés.put(
                "dépTest:" + racine.coordinate(),
                racine.scope().wireName()));
        List<Path> sorties = new ArrayList<>(List.of(cheminClasspath()));
        if (!racinesTest.isEmpty() || Files.isRegularFile(cheminClasspathTest())) {
            sorties.add(cheminClasspathTest());
        }
        return new TaskIO(List.of(), List.of(), propriétés, sorties, TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        if (racines.isEmpty()) {
            ClasspathFile.écrire(cheminClasspath(), List.of(), List.of());
            context.logger().info("aucune dépendance Maven à résoudre");
            résoudreTests(context,
                    cachePartagé != null ? cachePartagé.resolve("maven")
                            : layout.root().resolve(".forge").resolve("deps"),
                    cachePartagé != null ? cachePartagé.resolve("résolutions")
                            : layout.root().resolve(".forge").resolve("résolutions"));
            return;
        }
        AtomicLong téléchargées = new AtomicLong();
        ProgressionTéléchargement progression = progressionVersÉvénements(context,
                téléchargées);
        // D-18 : réplique et résultats sous le cache partagé du moteur quand il
        // existe (survit à une réimportation du projet), sinon dans le projet
        // (comportement d'avant — développement et tests).
        Path racineDéps = cachePartagé != null
                ? cachePartagé.resolve("maven")
                : layout.root().resolve(".forge").resolve("deps");
        Path racineRésolutions = cachePartagé != null
                ? cachePartagé.resolve("résolutions")
                : layout.root().resolve(".forge").resolve("résolutions");
        DependencyResolver résolveur = new DependencyResolver(dépôts,
                new ResolverCache(racineDéps),
                horsLigne,
                avertissement -> context.logger().warn(avertissement),
                module.type() == jo.forge.engine.model.ModuleType.APPLICATION
                        || module.type() == jo.forge.engine.model.ModuleType.ANDROID_LIBRARY,
                module.android().map(jo.forge.engine.model.AndroidFacet::targetSdk)
                        .orElse(-1),
                new ResolutionResultCache(racineRésolutions),
                context.cancellation()::isCancelled,
                progression);
        context.checkCancelled();
        DependencyResolver.Result résultat = résolveur.resolve(module.name(), racines,
                ConflictPolicy.NEWEST);
        if (résolveur.dernièreDepuisCache()) {
            // Le graphe n'a pas été re-marché : sortie produite en relisant le cache
            // de résolution — l'état FROM_CACHE dit exactement ça à la coquille.
            context.marquerDepuisCache();
            context.logger().info(résultat.compileClasspath().size()
                    + " dépendance(s) relue(s) du cache de résolution — aucune requête"
                    + " réseau");
        }

        List<ClasspathFile.Entrée> compilation = new ArrayList<>();
        résultat.compileClasspath().forEach(artefact -> compilation.add(
                new ClasspathFile.Entrée(artefact.coordinate().toString(),
                        artefact.jar(), artefact.sha256(),
                        artefact.packaging(), artefact.exploded())));
        List<ClasspathFile.Entrée> exécution = new ArrayList<>();
        résultat.runtimeClasspath().forEach(artefact -> exécution.add(
                new ClasspathFile.Entrée(artefact.coordinate().toString(),
                        artefact.jar(), artefact.sha256(),
                        artefact.packaging(), artefact.exploded())));
        ClasspathFile.écrire(cheminClasspath(), compilation, exécution);
        long aars = compilation.stream().filter(ClasspathFile.Entrée::estAar).count();
        context.logger().info(compilation.size() + " dépendance(s) au classpath"
                + " de compilation, " + exécution.size() + " à l'exécution"
                + (aars > 0 ? " (dont " + aars + " AAR)" : "")
                + (téléchargées.get() > 0
                        ? ", " + téléchargées.get() + " téléchargée(s)"
                        : ", cache complet"));
        résoudreTests(context, racineDéps, racineRésolutions);
    }

    /**
     * Lot L3 : les dépendances de TEST se résolvent à part — le classpath de
     * test porte les entrées de compilation principales ET de test (les tests
     * voient tout, la compilation principale ne voit pas les tests).
     */
    private void résoudreTests(TaskContext context, Path racineDéps,
                               Path racineRésolutions) throws IOException {
        if (racinesTest.isEmpty()) {
            ClasspathFile.écrire(cheminClasspathTest(), List.of(), List.of());
            return;
        }
        DependencyResolver résolveurTest = new DependencyResolver(dépôts,
                new ResolverCache(racineDéps),
                horsLigne,
                avertissement -> context.logger().warn(avertissement),
                module.type() == jo.forge.engine.model.ModuleType.APPLICATION
                        || module.type() == jo.forge.engine.model.ModuleType.ANDROID_LIBRARY,
                module.android().map(jo.forge.engine.model.AndroidFacet::targetSdk)
                        .orElse(-1),
                new ResolutionResultCache(racineRésolutions),
                context.cancellation()::isCancelled,
                new ProgressionTéléchargement() {
                    // Résolution de test : silencieuse sur le canal — les
                    // téléchargements des dépendances principales l'ont déjà dit.
                });
        try {
            DependencyResolver.Result résultat = résolveurTest.resolve(
                    module.name() + "-test", racinesTest, ConflictPolicy.NEWEST);
            List<ClasspathFile.Entrée> entrées = new ArrayList<>();
            if (Files.isRegularFile(cheminClasspath())) {
                entrées.addAll(ClasspathFile.lireEntréesCompilation(cheminClasspath()));
            }
            for (var artefact : résultat.compileClasspath()) {
                entrées.add(new ClasspathFile.Entrée(artefact.coordinate().toString(),
                        artefact.jar(), artefact.sha256(), artefact.packaging(),
                        artefact.exploded()));
            }
            ClasspathFile.écrire(cheminClasspathTest(), entrées, entrées);
            context.logger().info(résultat.compileClasspath().size()
                    + " dépendance(s) de test au classpath de test");
        } catch (Exception échec) {
            throw new IllegalStateException("échec de résolution des dépendances"
                    + " de test de " + module.name() + " : " + échec.getMessage(), échec);
        }
    }

    /**
     * Adapte la progression des téléchargements en événements structurés vers la
     * coquille — chaque fichier vu passer, jamais de silence réseau long.
     */
    private static ProgressionTéléchargement progressionVersÉvénements(
            TaskContext context, AtomicLong téléchargées) {
        String buildId = context.buildId();
        Consumer<BuildEvent.DownloadEvent> puits = context.téléchargements();
        return new ProgressionTéléchargement() {
            @Override
            public void début(String ressource, long totalAttendu) {
                puits.accept(new BuildEvent.DownloadEvent(buildId,
                        System.currentTimeMillis(), ressource, 0, totalAttendu, false));
            }

            @Override
            public void avance(long lus, long total) {
                puits.accept(new BuildEvent.DownloadEvent(buildId,
                        System.currentTimeMillis(), "", lus, total, false));
            }

            @Override
            public void fin(String ressource, long octets) {
                téléchargées.incrementAndGet();
                puits.accept(new BuildEvent.DownloadEvent(buildId,
                        System.currentTimeMillis(), ressource, octets, octets, true));
            }
        };
    }

    /**
     * Chemin du fichier de classpath du module.
     *
     * @return {@code build/<module>/resolved/classpath.json}.
     */
    public Path cheminClasspath() {
        return layout.root().resolve("build").resolve(module.name())
                .resolve("resolved").resolve("classpath.json");
    }

    /**
     * Chemin du fichier de classpath de TEST du module (lot L3).
     *
     * @return {@code build/<module>/resolved/classpath-test.json}.
     */
    public Path cheminClasspathTest() {
        return layout.root().resolve("build").resolve(module.name())
                .resolve("resolved").resolve("classpath-test.json");
    }

    /**
     * Racines de résolution d'un module : ses dépendances Maven directes (portées de
     * compilation et d'exécution) et les dépendances Maven exportées par ses modules
     * frères en portée {@code api}.
     *
     * @param modules   tous les modules du projet, indexés par nom.
     * @param module    le module à câbler.
     * @return les racines (sans doublon, ordre stable).
     */
    public static List<DependencyResolver.RootDependency> racinesDe(
            Map<String, ForgeModule> modules, ForgeModule module) {
        List<DependencyResolver.RootDependency> racines = new ArrayList<>();
        for (ModuleDependency dépendance : module.dependencies()) {
            if (dépendance instanceof ModuleDependency.MavenDependency maven) {
                racines.add(new DependencyResolver.RootDependency(
                        new Coordinate(maven.group(), maven.artifact(),
                                maven.version()), maven.scope()));
            }
        }
        exportedParFrères(modules, module, new java.util.HashSet<>(), racines);
        return racines;
    }

    /**
     * Les racines de TEST d'un module (lot L3) : ses dépendances Maven de test
     * seules — le classpath de test ajoute ensuite les entrées principales.
     *
     * @param module le module à câbler.
     * @return les racines de test (sans doublon, ordre stable).
     */
    public static List<DependencyResolver.RootDependency> racinesTestDe(
            ForgeModule module) {
        List<DependencyResolver.RootDependency> racines = new ArrayList<>();
        for (ModuleDependency dépendance : module.testDependencies()) {
            if (dépendance instanceof ModuleDependency.MavenDependency maven) {
                racines.add(new DependencyResolver.RootDependency(
                        new Coordinate(maven.group(), maven.artifact(),
                                maven.version()), maven.scope()));
            }
        }
        return racines;
    }

    /**
     * Ajoute les dépendances Maven exportées ({@code api}) par les modules frères dont
     * le module dépend, directement ou par export transitif.
     */
    private static void exportedParFrères(Map<String, ForgeModule> modules,
            ForgeModule module, java.util.Set<String> vus,
            List<DependencyResolver.RootDependency> racines) {
        if (!vus.add(module.name())) {
            return;
        }
        for (ModuleDependency dépendance : module.dependencies()) {
            if (dépendance instanceof ModuleDependency.ProjectDependency projet
                    && projet.scope().exported()) {
                ForgeModule frère = modules.get(projet.module());
                if (frère == null) {
                    continue;
                }
                for (ModuleDependency depFrère : frère.dependencies()) {
                    if (depFrère instanceof ModuleDependency.MavenDependency maven
                            && depFrère.scope().exported()) {
                        racines.add(new DependencyResolver.RootDependency(
                                new Coordinate(maven.group(), maven.artifact(),
                                        maven.version()), DependencyScope.API));
                    }
                }
                exportedParFrères(modules, frère, vus, racines);
            }
        }
    }
}
