package jo.forge.engine.pipeline.android;

import jo.forge.engine.deps.Coordinate;
import jo.forge.engine.deps.DependencyResolver;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModuleDependency;
import jo.forge.engine.model.ModuleType;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.pipeline.java.CompileJavaTask;
import jo.forge.engine.pipeline.java.JavaPipeline;
import jo.forge.engine.pipeline.java.JarTask;
import jo.forge.engine.pipeline.java.KotlinCompiler;
import jo.forge.engine.pipeline.java.KotlinCompilerTask;
import jo.forge.engine.pipeline.java.KspTask;
import jo.forge.engine.pipeline.java.ModuleAbi;
import jo.forge.engine.pipeline.java.ResolveDependenciesTask;
import jo.forge.engine.tasks.Task;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Pipeline Android : chaîne complète d'un module {@code application} jusqu'à l'APK
 * signé, et chaîne réduite d'un module {@code android-library} (classes + jar — le
 * traitement des ressources de bibliothèque et l'AAR restent une évolution consignée).
 *
 * <p>Chaîne {@code application} : {@code resolveDependencies} →
 * {@code processResources} (aapt2 : APK de base + sources R) →
 * {@code generateBuildConfig}/{@code generateViewBinding} quand le module les
 * demande ({@code buildFeatures}, v0.2.18 — sémantique AGP 8 : opt-in) →
 * {@code compileKotlin} pour un module Kotlin (v0.2.11 : compilation jointe,
 * R.java et sources générées comprises) → {@code compileJava} (ECJ, R et
 * générées sur le chemin des sources, {@code android.jar} au classpath) →
 * {@code dex} (d8 en processus) → {@code packageApk} (assemblage déterministe) →
 * {@code signApk} (v1+v2, clé de débogage du projet).</p>
 */
public final class AndroidPipeline {

    /** Le runtime ViewBinding ajouté à la résolution quand la fonctionnalité
     * est demandée (AGP fait de même — dernière stable 8.x épinglée). */
    static final String RUNTIME_VIEWBINDING = "8.13.2";

    private AndroidPipeline() {
    }

    /**
     * Construit les tâches Android d'un module.
     *
     * @param module    module {@code application} ou {@code android-library}.
     * @param model     modèle complet (pour les dépendances).
     * @param projectRoot racine du projet.
     * @param horsLigne mode hors ligne pour la résolution.
     * @param abi       ABI de l'appareil (résolution du binaire aapt2).
     * @param engineHome répertoire du moteur installé (outils Android embarqués),
     *                   ou {@code null} (machine de développement : SDK local).
     * @return les tâches du module (le graphe les ordonne).
     */
    public static List<Task> tasksOf(ForgeModule module, ForgeModel model,
                                      Path projectRoot, boolean offline, String abi,
                                      Path engineHome) {
        return tasksOf(module, model, projectRoot, offline, abi, engineHome, null);
    }

    /**
     * Construit les tâches Android d'un module, avec caches partagés (décision
     * D-18 : réplique Maven, résultats de résolution et seaux de dex hors du
     * projet — une réimportation ne les perd plus).
     *
     * @param module    module {@code application} ou {@code android-library}.
     * @param model     modèle complet (pour les dépendances).
     * @param projectRoot racine du projet.
     * @param horsLigne mode hors ligne pour la résolution.
     * @param abi       ABI de l'appareil (résolution du binaire aapt2).
     * @param engineHome répertoire du moteur installé (outils Android embarqués),
     *                   ou {@code null} (machine de développement : SDK local).
     * @param cachesPartagés racine des caches partagés (null : cache projet).
     * @return les tâches du module (le graphe les ordonne).
     */
    public static List<Task> tasksOf(ForgeModule module, ForgeModel model,
                                      Path projectRoot, boolean offline, String abi,
                                      Path engineHome, Path cachesShared) {
        return tasksOf(module, model, projectRoot, offline, abi, engineHome,
                cachesShared, false);
    }

    /**
     * Construit les tâches Android d'un module, avec caches partagés (D-18) et
     * rafraîchissement ({@code --refresh-dependencies}, constats C1-C2,
     * protocole 10).
     *
     * @param module    module {@code application} ou {@code android-library}.
     * @param model     modèle complet (pour les dépendances).
     * @param projectRoot racine du projet.
     * @param horsLigne mode hors ligne pour la résolution.
     * @param abi       ABI de l'appareil (résolution du binaire aapt2).
     * @param engineHome répertoire du moteur installé (outils Android embarqués),
     *                   ou {@code null} (machine de développement : SDK local).
     * @param cachesPartagés racine des caches partagés (null : cache projet).
     * @param rafraîchir équivalent {@code --refresh-dependencies}.
     * @return les tâches du module (le graphe les ordonne).
     */
    public static List<Task> tasksOf(ForgeModule module, ForgeModel model,
                                      Path projectRoot, boolean offline, String abi,
                                      Path engineHome, Path cachesShared,
                                      boolean refresh) {
        return tasksOf(module, model, projectRoot, offline, abi, engineHome,
                cachesShared, refresh, null);
    }

    /**
     * Construit les tâches Android d'un module, avec caches partagés (D-18),
     * rafraîchissement (protocole 10) et CACHE DISTANT de bibliothèques
     * précompilées (chantier 6, D-36 — passe au dex des bibliothèques).
     *
     * @param module    module {@code application} ou {@code android-library}.
     * @param model     modèle complet (pour les dépendances).
     * @param projectRoot racine du projet.
     * @param horsLigne mode hors ligne pour la résolution.
     * @param abi       ABI de l'appareil (résolution du binaire aapt2).
     * @param engineHome répertoire du moteur installé (outils Android embarqués),
     *                   ou {@code null} (machine de développement : SDK local).
     * @param cachesPartagés racine des caches partagés (null : cache projet).
     * @param rafraîchir équivalent {@code --refresh-dependencies}.
     * @param distant   le cache distant de bibliothèques précompilées (null : jamais).
     * @return les tâches du module (le graphe les ordonne).
     */
    public static List<Task> tasksOf(ForgeModule module, ForgeModel model,
                                      Path projectRoot, boolean offline, String abi,
                                      Path engineHome, Path cachesShared,
                                      boolean refresh,
                                      jo.forge.engine.deps.RemoteDerivedCache distant) {
        Map<String, ForgeModule> perName = model.modules().stream()
                .collect(Collectors.toMap(ForgeModule::name, Function.identity()));
        ProjectLayout layout = new ProjectLayout(projectRoot);
        List<Task> tasks = new ArrayList<>();

        ResolveDependenciesTask resolve = new ResolveDependenciesTask(module, layout,
                rootsWithGeneration(perName, module), List.of(),
                model.repositories(), offline, cachesShared, refresh);
        tasks.add(resolve);

        List<String> dependenciesCompilation = new ArrayList<>();
        List<Path> classesDependencies = new ArrayList<>();
        for (ModuleDependency.ProjectDependency dep : CompileJavaTask.compileDeps(module)) {
            // Correctif v0.4.2 : la dépendance est le compileJAVA du frère —
            // pour un frère Kotlin, compileJava SUIT compileKotlin (les classes
            // Java du frère, le BuildConfig généré d'une android-library
            // compris, n'existent qu'après lui) : dépendre du seul compileKotlin
            // laissait le consommateur compiler contre un répertoire INCOMPLET.
            // D-44 : le nom suit le TYPE du frère — compileDebugJavaWithJavac
            // pour un module Android, compileJava pour un module JVM.
            ForgeModule brotherDep = perName.get(dep.module());
            dependenciesCompilation.add(brotherDep != null
                    ? brotherDep.compileTaskName()
                    : dep.module() + ":compileJava");
            // v0.4.5 (D-29) : un frère dont les classes sont réécrites par Hilt
            // doit voir sa réécriture FINIE avant la compilation du
            // consommateur — le consommateur collecte la COPIE (fermeture ci-dessous).
            ForgeModule brother = perName.get(dep.module());
            if (brother != null && RewriteHiltTask.onPath(brother)) {
                dependenciesCompilation.add(
                        RewriteHiltTask.taskName(brother.name()));
            }
        }
        // Correctif v0.4.3 (mesuré sur l'exemple application-moderne) : la
        // fermeture des dépendances de projet — un frère exporte (`api`) un
        // autre frère, le consommateur VOIT ses classes. Seuls les frères
        // DIRECTS étaient servis : l'application qui consomme :di (qui exporte
        // :data en api) ne voyait PAS les classes de :data — « Unresolved
        // reference » à la compilation Kotlin, classes absentes du DEX (un
        // NoClassDefFoundError à l'exécution). Même fermeture que le pipeline
        // JVM (déjà la sémantique des modules java-library).
        // Chantier 3 : les NOMS de la fermeture — leurs fichiers d'ABI
        // remplacent leurs répertoires dans l'oracle des consommateurs.
        LinkedHashSet<Path> fermeture = new LinkedHashSet<>();
        LinkedHashSet<String> brothers = closing(module, perName, projectRoot,
                fermeture);
        classesDependencies.addAll(fermeture);
        List<Path> abiBrothers = ModuleAbi.filesOf(layout,
                new ArrayList<>(brothers));
        Path jarKotlinCompiler = KotlinCompiler.jarComponent(engineHome);
        Path jarPluginComposed = KotlinCompiler.jarComposedPlugin(engineHome);

        if (module.type() == ModuleType.ANDROID_LIBRARY) {
            // V1 : une bibliothèque Android compile comme une bibliothèque Java
            // contre android.jar (pas de ressources, pas d'AAR — écart consigné).
            // La génération BuildConfig y est ADMISE (LIBRARY_PACKAGE_NAME) ;
            // ViewBinding y est refusé nettement — sans chaîne de ressources, la
            // classe générée ne compilerait pas (R.id introuvable).
            Path androidJar = AndroidToolsLocator.androidJar(
                    module.android().orElseThrow().targetSdk(), engineHome);
            List<String> depsJava = new ArrayList<>(dependenciesCompilation);
            List<Path> generated = List.of();
            if (module.android().orElseThrow().buildFeatures().buildConfig()) {
                GenerateBuildConfigTask buildConfig =
                        new GenerateBuildConfigTask(module, layout);
                tasks.add(buildConfig);
                depsJava.add(buildConfig.name());
                generated = List.of(buildConfig.exited());
            }
            if (module.android().orElseThrow().buildFeatures().viewBinding()) {
                throw new IllegalStateException("Module " + module.name()
                        + " : buildFeatures.viewBinding n'est pas livré pour une "
                        + "android-library (chaîne de ressources non livrée — "
                        + "voir limites-et-suite.md)");
            }
            // v0.4.4 : les processeurs KSP du module — la génération AVANT les
            // compilations, les sources générées dans la compilation jointe
            // (android.jar au classpath d'analyse : la plateforme perçue par les
            // processeurs est Android — Room y admet les DAO non suspendus).
            // v0.4.5 (D-29) : l'option Hilt disableAndroidSuperclassValidation
            // est passée quand la sonde voit hilt — la réécriture
            // post-compilation du moteur TIENT la promesse, la validation du
            // processeur ne verrait jamais la permutation faite APRÈS lui.
            boolean ksp = !module.kspProcessors().isEmpty();
            KspTask taskKsp = ksp
                    ? new KspTask(module, layout, dependenciesCompilation,
                            classesDependencies, abiBrothers,
                            List.of(androidJar),
                            resolve.pathClasspath(), resolve.pathClasspathKsp(),
                            optionsKsp(module),
                            engineHome)
                    : null;
            if (ksp) {
                tasks.add(taskKsp);
                depsJava.add(taskKsp.name());
            }
            List<Path> rootsKsp = ksp
                    ? List.of(taskKsp.generatedSourcesDir()) : List.of();
            if (module.isKotlin()) {
                List<String> depsKotlin = new ArrayList<>(dependenciesCompilation);
                if (ksp) {
                    depsKotlin.add(taskKsp.name());
                }
                tasks.add(new KotlinCompilerTask(module, layout,
                        depsKotlin, classesDependencies, abiBrothers,
                        List.of(androidJar), resolve.pathClasspath(),
                        generated, jarKotlinCompiler, jarPluginComposed,
                        rootsKsp, engineHome));
                depsJava.add(module.kotlinCompileTaskName());
            }
            List<Path> sourcesJava = new ArrayList<>(generated);
            sourcesJava.addAll(rootsKsp);
            // Chantier 3 : les FRÈRES par leur FICHIER D'ABI, les classes
            // PROPRES du module (Kotlin) par leur CONTENU.
            tasks.add(new CompileJavaTask(module, layout, depsJava,
                    classesDependencies,
                    module.isKotlin()
                            ? layout.classesMainDirs(module.name())
                            : List.of(),
                    abiBrothers, sourcesJava, List.of(androidJar),
                    resolve.pathClasspath(), resolve.pathClasspathProcessors()));
            // v0.4.5 (D-29) : la réécriture Hilt du module — une COPIE de la
            // sortie de compilation, JAMAIS en place ; le jar embarque la
            // copie (les classes permutées, les bases Hilt_ comprises).
            if (RewriteHiltTask.onPath(module)) {
                tasks.add(new RewriteHiltTask(module, layout));
                tasks.add(new JarTask(module, layout,
                        List.of(layout.classesHiltDir(module.name())),
                        List.of(RewriteHiltTask.taskName(module.name()))));
            } else {
                tasks.add(new JarTask(module, layout));
            }
            return tasks;
        }

        jo.forge.engine.model.AndroidFacet facet = module.android().orElseThrow();
        Aapt2Tool aapt2 = new Aapt2Tool(
                AndroidToolsLocator.aapt2(abi, engineHome));
        Path androidJar = AndroidToolsLocator.androidJar(facet.targetSdk(), engineHome);

        ProcessResourcesTask resources = new ProcessResourcesTask(module, layout,
                aapt2, androidJar, resolve.pathClasspath());
        tasks.add(resources);

        // Génération de code (v0.2.18, opt-in buildFeatures — position AGP 8) :
        // les sources générées rejoignent le chemin des sources des DEUX
        // compilateurs, comme les sources R.
        List<String> depsCompilation = new ArrayList<>(dependenciesCompilation);
        depsCompilation.add(resources.name());
        List<Path> sourcesGenerated = new ArrayList<>();
        sourcesGenerated.add(resources.sourcesR());
        if (facet.buildFeatures().buildConfig()) {
            GenerateBuildConfigTask buildConfig =
                    new GenerateBuildConfigTask(module, layout);
            tasks.add(buildConfig);
            depsCompilation.add(buildConfig.name());
            sourcesGenerated.add(buildConfig.exited());
        }
        if (facet.buildFeatures().viewBinding()) {
            GenerateViewBindingTask viewBinding =
                    new GenerateViewBindingTask(module, layout);
            tasks.add(viewBinding);
            depsCompilation.add(viewBinding.name());
            sourcesGenerated.add(viewBinding.exited());
        }
        // v0.4.4 : les processeurs KSP du module d'application — la
        // génération AVANT les compilations (après processResources : le R.java
        // participe à l'analyse), les sources générées dans la compilation
        // jointe (android.jar au classpath d'analyse — plateforme Android).
        // v0.4.5 (D-29) : l'option Hilt disableAndroidSuperclassValidation
        // quand la sonde voit hilt — la réécriture post-compilation du moteur
        // TIENT la promesse, APRÈS le processeur.
        boolean ksp = !module.kspProcessors().isEmpty();
        KspTask taskKsp = ksp
                ? new KspTask(module, layout, depsCompilation,
                        classesDependencies, abiBrothers, List.of(androidJar),
                        resolve.pathClasspath(), resolve.pathClasspathKsp(),
                        RewriteHiltTask.onPath(module)
                                ? java.util.Map.of(
                                        "dagger.hilt.android.internal.disableAndroidSuperclassValidation", "true")
                                : java.util.Map.of(),
                        engineHome)
                : null;
        if (ksp) {
            tasks.add(taskKsp);
            depsCompilation.add(taskKsp.name());
        }
        List<Path> rootsKsp = ksp
                ? List.of(taskKsp.generatedSourcesDir()) : List.of();
        if (module.isKotlin()) {
            // Kotlin d'application (v0.2.11) : compileKotlin suit processResources
            // — le R.java généré participe à la compilation jointe — et précède
            // compileJava ; le Kotlin et le Java partagent le répertoire de
            // classes, le dexeur n'y voit qu'un module.
            tasks.add(new KotlinCompilerTask(module, layout, depsCompilation,
                    classesDependencies, abiBrothers, List.of(androidJar),
                    resolve.pathClasspath(),
                    sourcesGenerated, jarKotlinCompiler,
                    jarPluginComposed, rootsKsp, engineHome));
            depsCompilation.add(module.kotlinCompileTaskName());
        }
        List<Path> sourcesCompiled = new ArrayList<>(sourcesGenerated);
        sourcesCompiled.addAll(rootsKsp);
        // Chantier 3 : les FRÈRES par leur FICHIER D'ABI, les classes
        // PROPRES du module (Kotlin) par leur CONTENU.
        tasks.add(new CompileJavaTask(module, layout, depsCompilation,
                classesDependencies,
                module.isKotlin()
                        ? layout.classesMainDirs(module.name())
                        : List.of(),
                abiBrothers, sourcesCompiled,
                List.of(androidJar), resolve.pathClasspath(),
                resolve.pathClasspathProcessors()));

        // v0.4.5 (D-29) : la réécriture Hilt — la transformation POST-compilation
        // du plugin Gradle de Hilt, en COPIE de la sortie de compilation, jamais
        // en place. Le dexeur collecte la copie, et dépend de la tâche quand elle
        // existe.
        boolean hilt = RewriteHiltTask.onPath(module);
        if (hilt) {
            tasks.add(new RewriteHiltTask(module, layout));
        }
        List<String> depsDex = new ArrayList<>(
                List.of(module.compileTaskName()));
        if (hilt) {
            depsDex.add(RewriteHiltTask.taskName(module.name()));
        }
        DexTask dex = new DexTask(module, layout, classesDependencies,
                resolve.pathClasspath(), androidJar,
                cachesShared != null ? cachesShared.resolve("dex") : null,
                RewriteHiltTask.classesEffective(layout, module), depsDex, distant);
        tasks.add(dex);

        // Constat C4 : les ressources Java du module ET de ses frères (la
        // fermeture des dépendances de projet) rejoignent l'APK.
        List<Path> javaResourceDirs = new ArrayList<>(layout.existingResourceDirs(module));
        collectResourceDirsOfBrothers(module, perName, projectRoot,
                javaResourceDirs, new HashSet<>());
        PackageApkTask packaging = new PackageApkTask(module, layout, resources, dex,
                javaResourceDirs);
        tasks.add(packaging);
        // D-44 : la signature est ABSORBÉE dans packageDebug (comme AGP) —
        // plus de tâche signApk séparée.

        // Chantier 7 (D-37) : la chaîne RELEASE — le chemin de publication.
        // Elle réutilise les classes compilées de la variante debug (mêmes
        // sources, même classpath) et vit sous ses propres intermédiaires
        // (intermediates/…/release/) : la liaison RELIE avec les règles de
        // conservation du manifeste, la minification R8 réduit le programme
        // ENTIER quand buildTypes.release le demande, l'empaquetage et la
        // signature produisent l'APK release, la liaison PROTO et l'assemblage
        // produisent le bundle AAB. Sans buildTypes.release DÉCLARÉ, la chaîne
        // reste les défauts d'AGP (pas de minification, clé de débogage avec
        // AVERTISSEMENT) — jamais un refus silencieux.
        if (module.type() == ModuleType.APPLICATION) {
            ProcessResourcesTask linkRelease = new ProcessResourcesTask(module,
                    layout, aapt2, androidJar, resolve.pathClasspath(),
                    ProjectLayout.VARIANT_RELEASE, false,
                    "processReleaseResources");
            tasks.add(linkRelease);
            MinifyReleaseTask minify = null;
            if (facet.release().minifyEnabled()) {
                // La minification suit la compilation (les classes effectives
                // du module, Hilt compris) et la liaison release (ses règles
                // de manifeste nourrissent R8).
                List<String> dependenciesMinify = new ArrayList<>(depsDex);
                dependenciesMinify.add(linkRelease.name());
                minify = new MinifyReleaseTask(module, layout, linkRelease,
                        RewriteHiltTask.classesEffective(layout, module),
                        classesDependencies, resolve.pathClasspath(), androidJar,
                        dependenciesMinify);
                tasks.add(minify);
            }
            // La dépendance de l'empaquetage release : la chaîne amont (liaison
            // release, puis la minification ou le DEX DEBUG — sans minification,
            // l'APK release embarque les dex de la variante debug).
            List<String> dependenciesPackagingRelease = new ArrayList<>(
                    List.of(linkRelease.name()));
            dependenciesPackagingRelease.add(minify != null ? minify.name()
                    : dex.name());
            // D-44 : packageRelease SIGNE aussi (comme AGP) — plus de tâche
            // signRelease séparée.
            PackageApkTask packagingRelease = new PackageApkTask(module, layout,
                    linkRelease, dex, javaResourceDirs,
                    ProjectLayout.VARIANT_RELEASE,
                    minify != null ? minify.directoryDex() : null,
                    "packageRelease", dependenciesPackagingRelease);
            tasks.add(packagingRelease);
            // Le bundle : la liaison PROTO (ressources et manifeste en protobuf)
            // puis l'assemblage AAB signé.
            ProcessResourcesTask linkBundle = new ProcessResourcesTask(module,
                    layout, aapt2, androidJar, resolve.pathClasspath(),
                    ProjectLayout.VARIANT_RELEASE, true, "bundleReleaseResources");
            tasks.add(linkBundle);
            List<String> dependenciesBundle = new ArrayList<>(
                    List.of(linkBundle.name()));
            // Sans minification, le bundle embarque les dex de la variante
            // debug : la tâche de dex est la dépendance.
            dependenciesBundle.add(minify != null ? minify.name() : dex.name());
            tasks.add(new BundleReleaseTask(module, layout, linkBundle,
                    minify != null ? minify.directoryDex() : dex.directoryDex(),
                    dependenciesBundle));
        }
        return tasks;
    }

    /**
     * Les racines de résolution du module, PLUS le runtime ViewBinding quand
     * la fonctionnalité est demandée (même comportement qu'AGP : la dépendance
     * arrive avec l'opt-in, le script du projet ne la porte pas) — sauf si le
     * projet la déclare déjà (sa version gagne).
     */
    private static List<DependencyResolver.RootDependency> rootsWithGeneration(
            Map<String, ForgeModule> perName, ForgeModule module) {
        List<DependencyResolver.RootDependency> roots =
                ResolveDependenciesTask.rootsOf(perName, module);
        if (module.android().isEmpty()
                || !module.android().orElseThrow().buildFeatures().viewBinding()) {
            return roots;
        }
        boolean alreadyDeclared = module.dependencies().stream()
                .filter(of -> of instanceof ModuleDependency.MavenDependency maven
                        && "androidx.databinding".equals(maven.group())
                        && "viewbinding".equals(maven.artifact()))
                .findFirst().isPresent();
        if (alreadyDeclared) {
            return roots;
        }
        List<DependencyResolver.RootDependency> with = new ArrayList<>(roots);
        with.add(new DependencyResolver.RootDependency(
                new Coordinate("androidx.databinding", "viewbinding",
                        RUNTIME_VIEWBINDING),
                jo.forge.engine.model.DependencyScope.IMPLEMENTATION));
        return with;
    }

    /**
     * Fermeture de classpath d'un module (déléguée au pipeline Java — même sémantique
     * de portées pour les dépendances de projet).
     *
     * @param module      le module.
     * @param parNom      index des modules.
     * @param projectRoot racine du projet.
     * @return les répertoires de classes (sans doublon, ordre stable).
     */
    /**
     * Les options de la tâche KSP (constat F7) : les {@code ksp { arg(...) }}
     * du script, FUSIONNÉS avec l'option interne de Hilt quand sa sonde la
     * voit — les options du module ne l'écrasent JAMAIS (elle tient la
     * promesse de la réécriture de bytecode).
     */
    private static Map<String, String> optionsKsp(ForgeModule module) {
        Map<String, String> options = new java.util.LinkedHashMap<>(module.kspOptions());
        if (RewriteHiltTask.onPath(module)) {
            options.put("dagger.hilt.android.internal.disableAndroidSuperclassValidation",
                    "true");
        }
        return options;
    }

    /**
     * Les répertoires de ressources JAVA des frères (constat C4) : la même
     * fermeture que les classes — dépendances directes puis exportations
     * {@code api} — collecte les {@code src/main/resources} de chacun ; l'APK
     * les embarque à la racine.
     */
    private static void collectResourceDirsOfBrothers(ForgeModule module,
            Map<String, ForgeModule> perName, Path projectRoot,
            List<Path> accumulator, Set<String> visits) {
        if (!visits.add(module.name())) {
            return;
        }
        ProjectLayout layout = new ProjectLayout(projectRoot);
        for (ModuleDependency.ProjectDependency dep : CompileJavaTask.compileDeps(module)) {
            ForgeModule target = perName.get(dep.module());
            if (target == null) {
                continue;
            }
            accumulator.addAll(layout.existingResourceDirs(target));
            collectResourceDirsOfBrothers(target, perName, projectRoot,
                    accumulator, visits);
        }
        for (ModuleDependency dep : module.dependencies()) {
            if (dep instanceof ModuleDependency.ProjectDependency project
                    && project.scope().exported()) {
                ForgeModule target = perName.get(project.module());
                if (target == null) {
                    continue;
                }
                accumulator.addAll(layout.existingResourceDirs(target));
                collectResourceDirsOfBrothers(target, perName, projectRoot,
                        accumulator, visits);
            }
        }
    }

    static LinkedHashSet<String> closing(ForgeModule module,
            Map<String, ForgeModule> perName, Path projectRoot,
            LinkedHashSet<Path> classpath) {
        LinkedHashSet<String> brothers = new LinkedHashSet<>();
        JavaPipeline.closingCompilationPublic(module, perName, classpath,
                brothers, new HashSet<>(), projectRoot);
        return brothers;
    }
}
