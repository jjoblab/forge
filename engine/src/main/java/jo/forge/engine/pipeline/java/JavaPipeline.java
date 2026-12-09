package jo.forge.engine.pipeline.java;

import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModuleDependency;
import jo.forge.engine.model.ModuleType;
import jo.forge.engine.model.ModelException;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.pipeline.android.AndroidToolsLocator;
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
 * Pipelines de build : transformation du modèle déclaratif en tâches (décision
 * D-11). Point d'entrée unique : chaque module reçoit la chaîne de son type.
 *
 * <p>Chaîne par module {@code java-library} : {@code resolveDependencies} (Maven,
 * étape 9), {@code compileJava} puis {@code jar}, câblées par les dépendances de
 * projet. La sémantique des portées est celle des bibliothèques Java Gradle : {@code api}
 * se transmet aux consommateurs, {@code implementation} reste locale,
 * {@code compileOnly}/{@code runtimeOnly} ne dépassent pas la compilation/l'exécution
 * du module.</p>
 *
 * <p>Les modules Android ({@code application}, {@code android-library}) reçoivent la
 * chaîne du pipeline Android (étape 10) : {@code application} va jusqu'à l'APK signé
 * (aapt2, d8, packaging, signature), {@code android-library} compile ses classes
 * contre {@code android.jar} (v1 — voir {@code AndroidPipeline}).</p>
 *
 * <p><b>Bibliothèque de plate-forme sur ART</b> (correctif v0.2.7) : un module
 * {@code java-library} compilé sur l'ART d'un appareil reçoit lui AUSSI
 * {@code android.jar} en bibliothèque de plate-forme. Sans elle, ECJ ne trouve
 * aucune classe {@code java.*} (le runtime expose des dex, pas un jimage) et
 * échoue sur {@code java.lang.Object} — le constat appareil v0.2.6. Sur une JVM
 * de bureau, la plate-forme reste vide : ECJ emprunte les classes de l'hôte,
 * sémantique JDK d'une bibliothèque Java.</p>
 */
public final class JavaPipeline {

    private JavaPipeline() {
    }

    /**
     * Construit les tâches de tous les modules du projet.
     *
     * @param model       modèle validé.
     * @param projectRoot racine du projet.
     * @return les tâches, dans un ordre quelconque (le graphe les ordonne).
     */
    public static List<Task> tasksFor(ForgeModel model, Path projectRoot) {
        return tasksFor(model, projectRoot, false, "arm64-v8a", null);
    }

    /**
     * Construit les tâches de tous les modules du projet, avec le mode réseau.
     *
     * @param model       modèle validé.
     * @param projectRoot racine du projet.
     * @param horsLigne   mode hors ligne : la résolution n'utilise que le cache.
     * @return les tâches, dans un ordre quelconque (le graphe les ordonne).
     */
    public static List<Task> tasksFor(ForgeModel model, Path projectRoot,
                                      boolean offline) {
        return tasksFor(model, projectRoot, offline, "arm64-v8a", null);
    }

    /**
     * Construit les tâches de tous les modules du projet, avec le mode réseau et
     * l'ABI de l'appareil (résolution du binaire aapt2 des modules Android).
     *
     * @param model       modèle validé.
     * @param projectRoot racine du projet.
     * @param horsLigne   mode hors ligne : la résolution n'utilise que le cache.
     * @param abi         ABI de l'appareil (ex. {@code arm64-v8a}).
     * @return les tâches, dans un ordre quelconque (le graphe les ordonne).
     */
    public static List<Task> tasksFor(ForgeModel model, Path projectRoot,
                                      boolean offline, String abi) {
        return tasksFor(model, projectRoot, offline, abi, null);
    }

    /**
     * Construit les tâches de tous les modules du projet, forme complète.
     *
     * @param model       modèle validé.
     * @param projectRoot racine du projet.
     * @param horsLigne   mode hors ligne : la résolution n'utilise que le cache.
     * @param abi         ABI de l'appareil (ex. {@code arm64-v8a}).
     * @param engineHome  répertoire du moteur installé (outils Android embarqués :
     *                   aapt2 par ABI, android.jar par API), ou {@code null} sur
     *                   machine de développement (SDK local).
     * @return les tâches, dans un ordre quelconque (le graphe les ordonne).
     */
    public static List<Task> tasksFor(ForgeModel model, Path projectRoot,
                                      boolean offline, String abi, Path engineHome) {
        return tasksFor(model, projectRoot, offline, abi, engineHome, null,
                EcjCompiler.onArt());
    }

    /**
     * Construit les tâches de tous les modules du projet, avec caches partagés
     * (décision D-18) : la réplique Maven, les résultats de résolution et les seaux
     * de dex vivent sous {@code cachesPartagés} (racine {@code <forgeHome>/cache}
     * du moteur) quand elle existe — ils survivent à une réimportation de projet.
     *
     * @param model         modèle validé.
     * @param projectRoot   racine du projet.
     * @param horsLigne     mode hors ligne : la résolution n'utilise que le cache.
     * @param abi           ABI de l'appareil (ex. {@code arm64-v8a}).
     * @param engineHome    répertoire du moteur installé (outils Android embarqués :
     *                   aapt2 par ABI, android.jar par API), ou {@code null} sur
     *                   machine de développement (SDK local).
     * @param cachesPartagés racine des caches partagés du moteur (null : chaque
     *                   projet utilise son propre {@code .forge/}).
     * @return les tâches, dans un ordre quelconque (le graphe les ordonne).
     */
    public static List<Task> tasksFor(ForgeModel model, Path projectRoot,
                                      boolean offline, String abi, Path engineHome,
                                      Path cachesShared) {
        return tasksFor(model, projectRoot, offline, abi, engineHome, cachesShared,
                EcjCompiler.onArt());
    }

    /**
     * Construit les tâches de tous les modules du projet, forme complète avec
     * détection ART injectée (tests : la plate-forme des bibliothèques Java
     * n'est câblée que sur ART).
     *
     * @param model       modèle validé.
     * @param projectRoot racine du projet.
     * @param horsLigne   mode hors ligne : la résolution n'utilise que le cache.
     * @param abi         ABI de l'appareil (ex. {@code arm64-v8a}).
     * @param engineHome  répertoire du moteur installé (outils Android embarqués :
     *                   aapt2 par ABI, android.jar par API), ou {@code null} sur
     *                   machine de développement (SDK local).
     * @param surArt      le moteur tourne sur l'ART d'un appareil.
     * @return les tâches, dans un ordre quelconque (le graphe les ordonne).
     */
    static List<Task> tasksFor(ForgeModel model, Path projectRoot,
                               boolean offline, String abi, Path engineHome,
                               boolean onArt) {
        return tasksFor(model, projectRoot, offline, abi, engineHome, null, onArt);
    }

    /**
     * Construit les tâches de tous les modules du projet, forme complète avec
     * détection ART injectée (tests : la plate-forme des bibliothèques Java
     * n'est câblée que sur ART) et caches partagés (D-18).
     *
     * @param model         modèle validé.
     * @param projectRoot   racine du projet.
     * @param horsLigne     mode hors ligne : la résolution n'utilise que le cache.
     * @param abi           ABI de l'appareil (ex. {@code arm64-v8a}).
     * @param engineHome    répertoire du moteur installé (outils Android embarqués :
     *                   aapt2 par ABI, android.jar par API), ou {@code null} sur
     *                   machine de développement (SDK local).
     * @param cachesPartagés racine des caches partagés (null : cache projet).
     * @param surArt        le moteur tourne sur l'ART d'un appareil.
     * @return les tâches, dans un ordre quelconque (le graphe les ordonne).
     */
    static List<Task> tasksFor(ForgeModel model, Path projectRoot,
                               boolean offline, String abi, Path engineHome,
                               Path cachesShared, boolean onArt) {
        return tasksFor(model, projectRoot, offline, abi, engineHome, cachesShared,
                onArt, false);
    }

    /**
     * Construit les tâches de tous les modules du projet, forme complète avec
     * détection ART injectée, caches partagés (D-18) et rafraîchissement
     * ({@code --refresh-dependencies}, constats C1-C2, protocole 10).
     *
     * @param model         modèle validé.
     * @param projectRoot   racine du projet.
     * @param horsLigne     mode hors ligne : la résolution n'utilise que le cache.
     * @param abi           ABI de l'appareil (ex. {@code arm64-v8a}).
     * @param engineHome    répertoire du moteur installé (outils Android embarqués :
     *                   aapt2 par ABI, android.jar par API), ou {@code null} sur
     *                   machine de développement (SDK local).
     * @param cachesPartagés racine des caches partagés (null : cache projet).
     * @param surArt        le moteur tourne sur l'ART d'un appareil.
     * @param rafraîchir    équivalent {@code --refresh-dependencies}.
     * @return les tâches, dans un ordre quelconque (le graphe les ordonne).
     */
    public static List<Task> tasksFor(ForgeModel model, Path projectRoot,
                               boolean offline, String abi, Path engineHome,
                               Path cachesShared, boolean onArt, boolean refresh) {
        return tasksFor(model, projectRoot, offline, abi, engineHome, cachesShared,
                onArt, refresh, null);
    }

    /**
     * Construit les tâches de tout le projet, avec CACHE DISTANT de
     * bibliothèques précompilées (chantier 6, D-36).
     *
     * @param model       modèle du projet.
     * @param projectRoot racine du projet.
     * @param offline     mode hors ligne.
     * @param abi         ABI de l'appareil.
     * @param engineHome  répertoire du moteur installé (null : JVM de développement).
     * @param cachesShared racine des caches partagés (null : cache projet).
     * @param onArt       le moteur tourne sur ART (frontal android.jar).
     * @param refresh     {@code --refresh-dependencies}.
     * @param distant     le cache distant de bibliothèques précompilées (null : jamais).
     * @return les tâches (le graphe les ordonne).
     */
    public static List<Task> tasksFor(ForgeModel model, Path projectRoot,
                               boolean offline, String abi, Path engineHome,
                               Path cachesShared, boolean onArt, boolean refresh,
                               jo.forge.engine.deps.RemoteDerivedCache distant) {
        Map<String, ForgeModule> perName = model.modules().stream()
                .collect(Collectors.toMap(ForgeModule::name, Function.identity()));

        // Plate-forme des modules sans facette Android : la plus haute facette
        // du projet (cohérence avec l'application), sinon la plus haute
        // plate-forme installée, sinon celle de la publication.
        List<Path> platformJava = onArt
                ? List.of(AndroidToolsLocator.androidJar(
                        apiTarget(model, engineHome), engineHome))
                : List.of();

        List<Task> tasks = new ArrayList<>();
        // Jar du composant kotlin-compiler (appareil) : maison Kotlin et racine
        // de configuration IntelliJ du compilateur — null sur la JVM de
        // développement (classpath de test, aucun besoin).
        Path jarKotlinCompiler = KotlinCompiler.jarComponent(engineHome);
        Path jarPluginComposed = KotlinCompiler.jarComposedPlugin(engineHome);
        for (ForgeModule module : model.modules()) {
            if (module.type() != ModuleType.JAVA_LIBRARY) {
                tasks.addAll(jo.forge.engine.pipeline.android.AndroidPipeline
                        .tasksOf(module, model, projectRoot, offline, abi, engineHome,
                                cachesShared, refresh, distant));
                continue;
            }
            ProjectLayout layout = new ProjectLayout(projectRoot);
            // La tâche de compilation d'une dépendance porte son langage : un
            // module Kotlin dépend des classes du compileKotlin de son frère.
            // Correctif v0.4.2 : la dépendance est le compileJAVA du frère —
            // pour un frère Kotlin, compileJava SUIT compileKotlin (il compile
            // les sources Java du module contre les classes Kotlin fraîches),
            // et le répertoire de classes du frère n'est COMPLET qu'à sa fin :
            // les classes Java du frère (le BuildConfig généré d'une
            // android-library compris) restaient invisibles du consommateur.
            List<String> dependencies = new ArrayList<>();
            for (ModuleDependency.ProjectDependency dep : CompileJavaTask.compileDeps(module)) {
                // D-44 : le nom suit le TYPE du frère — compileDebugJavaWithJavac
                // pour un module Android (frère android-library), compileJava pour
                // un module JVM.
                ForgeModule brotherDep = perName.get(dep.module());
                dependencies.add(brotherDep != null
                        ? brotherDep.compileTaskName()
                        : dep.module() + ":compileJava");
                // v0.4.5 (D-29) : un frère Android réécrit par Hilt doit finir
                // sa réécriture avant la compilation du consommateur.
                ForgeModule brother = perName.get(dep.module());
                if (brother != null && jo.forge.engine.pipeline.android.RewriteHiltTask.onPath(brother)) {
                    dependencies.add(jo.forge.engine.pipeline.android.RewriteHiltTask.taskName(brother.name()));
                }
            }
            LinkedHashSet<Path> classpath = new LinkedHashSet<>();
            // Chantier 3 : les noms des frères de la fermeture — leurs
            // fichiers d'ABI remplacent leurs répertoires de classes dans
            // l'oracle des consommateurs (le pacte du chantier 3).
            LinkedHashSet<String> brothers = new LinkedHashSet<>();
            closingCompilationPublic(module, perName, classpath, brothers,
                    new HashSet<>(), projectRoot);
            List<Path> abiBrothers = ModuleAbi.filesOf(layout,
                    new ArrayList<>(brothers));

            ResolveDependenciesTask resolve = new ResolveDependenciesTask(module, layout,
                    ResolveDependenciesTask.rootsOf(perName, module),
                    ResolveDependenciesTask.rootsTestOf(module),
                    model.repositories(), offline, cachesShared, refresh);
            tasks.add(resolve);
            // v0.4.4 : les processeurs KSP du module — la tâche de génération
            // AVANT les compilations (l'ordre du moteur de référence), les
            // sources générées dans la MÊME compilation jointe. La racine
            // générée rejoint les DEUX compilateurs, la dépendance aussi.
            // v0.4.5 (D-29) : l'option Hilt quand la sonde la voit (le module
            // Java pur n'est pas réécrit — il n'a pas de point d'entrée
            // Android — mais son processeur, lui, exige la promesse tenue).
            boolean ksp = !module.kspProcessors().isEmpty();
            KspTask taskKsp = ksp
                    ? new KspTask(module, layout, dependencies,
                            new ArrayList<>(classpath), abiBrothers,
                            platformJava,
                            resolve.pathClasspath(), resolve.pathClasspathKsp(),
                            optionsKsp(module),
                            engineHome)
                    : null;
            if (ksp) {
                tasks.add(taskKsp);
            }
            List<Path> rootsKsp = ksp
                    ? List.of(taskKsp.generatedSourcesDir()) : List.of();
            if (module.isKotlin()) {
                // Module Kotlin (v0.2.9) : le Kotlin compile d'abord — en
                // compilation JOINTE depuis v0.2.11 (les .java du module sont
                // parsés par kotlinc pour la résolution de symboles) — le Java
                // du module compile ensuite CONTRE ses classes (même répertoire
                // de sortie — le jar n'y voit qu'un module). Un module sans
                // source .kt passe sa compileKotlin sans rien faire.
                List<String> dependenciesKotlin = new ArrayList<>(dependencies);
                if (ksp) {
                    dependenciesKotlin.add(taskKsp.name());
                }
                tasks.add(new KotlinCompilerTask(module, layout, dependenciesKotlin,
                        new ArrayList<>(classpath), abiBrothers, platformJava,
                        resolve.pathClasspath(), List.of(), jarKotlinCompiler,
                        jarPluginComposed, rootsKsp, engineHome));
                List<String> dependenciesJava = new ArrayList<>(dependencies);
                dependenciesJava.add(module.kotlinCompileTaskName());
                // Chantier 3 : le Java du module compile contre les classes
                // Kotlin FRAÎCHES de SON module (par CONTENU) et contre les
                // FRÈRES par leur FICHIER D'ABI.
                tasks.add(new CompileJavaTask(module, layout, dependenciesJava,
                        new ArrayList<>(classpath),
                        layout.classesMainDirs(module.name()), abiBrothers,
                        rootsKsp, platformJava,
                        resolve.pathClasspath(), resolve.pathClasspathProcessors()));
            } else {
                List<String> dependenciesJava = new ArrayList<>(dependencies);
                if (ksp) {
                    dependenciesJava.add(taskKsp.name());
                }
                tasks.add(new CompileJavaTask(module, layout, dependenciesJava,
                        new ArrayList<>(classpath), List.of(), abiBrothers,
                        rootsKsp, platformJava,
                        resolve.pathClasspath(), resolve.pathClasspathProcessors()));
            }
            tasks.add(new JarTask(module, layout));
            // Source set de test (lot L3, constat F-6) : la compilation des
            // tests puis leur exécution — les agrégats test et build existent
            // dès lors. Le classpath de test est PROPRE : la compilation
            // principale ne voit jamais les dépendances de test.
            // v0.4.2 : les sources KOTLIN de test compilent d'abord (un module
            // Kotlin peut écrire ses tests en .kt — l'écart a été exposé par
            // l'exemple kotlin-dsl), le Java de test suit CONTRE ses classes.
            List<String> dependenciesTest = new ArrayList<>(dependencies);
            if (module.isKotlin()) {
                tasks.add(new KotlinTestCompilerTask(module, layout, dependencies,
                        new ArrayList<>(classpath),
                        layout.classesMainDirs(module.name()), abiBrothers,
                        platformJava,
                        resolve.pathClasspathTest(), jarKotlinCompiler,
                        jarPluginComposed));
            }
            tasks.add(new CompileTestJavaTask(module, layout, dependenciesTest,
                    new ArrayList<>(classpath), abiBrothers, platformJava,
                    resolve.pathClasspathTest()));
            tasks.add(new TestTask(module, layout, resolve.pathClasspathTest()));
        }
        return tasks;
    }

    /**
     * Niveau d'API de la plate-forme de compilation des modules sans facette
     * Android : le {@code targetSdk} le plus élevé du projet s'il en a un, sinon
     * la plus haute plate-forme installée dans le moteur, sinon celle de la
     * publication (34 à ce jour).
     */
    private static int apiTarget(ForgeModel model, Path engineHome) {
        int ofFacets = model.modules().stream()
                .flatMap(module -> module.android().stream())
                .mapToInt(facet -> facet.targetSdk())
                .max().orElse(-1);
        if (ofFacets > 0) {
            return ofFacets;
        }
        int installed = AndroidToolsLocator.platformPlusHigh(engineHome);
        return installed > 0 ? installed : 34;
    }

    /**
     * Classpath de compilation d'un module : classes des dépendances directes visibles
     * à la compilation, puis fermeture des dépendances {@code api} transitives (les
     * seules exportées au-delà du module qui les déclare).
     *
     * <p>Ordre stable (insertion), sans doublon. Garde anti-réentrance : un modèle
     * dégénéré ne peut pas boucler ici (les cycles de modules sont de toute façon
     * rejetés par le moteur de tâches).</p>
     *
     * @param module    module dont on calcule le classpath.
     * @param parNom    index des modules par nom.
     * @param accu      accumulateur ordonné des répertoires de classes.
     * @param visites   modules déjà développés.
     * @param projectRoot racine du projet (conventions de chemins).
     */
    /**
     * Fermeture de classpath (visible du pipeline Android — même sémantique).
     */
    /**
     * Les options de la tâche KSP (constat F7) : les {@code ksp { arg(...) }}
     * du script, FUSIONNÉS avec l'option interne de Hilt quand sa sonde la
     * voit — les options du module ne l'écrasent JAMAIS.
     */
    private static Map<String, String> optionsKsp(ForgeModule module) {
        Map<String, String> options = new java.util.LinkedHashMap<>(module.kspOptions());
        if (jo.forge.engine.pipeline.android.RewriteHiltTask.onPath(module)) {
            options.put("dagger.hilt.android.internal.disableAndroidSuperclassValidation",
                    "true");
        }
        return options;
    }

    public static void closingCompilationPublic(ForgeModule module,
            Map<String, ForgeModule> perName, LinkedHashSet<Path> accumulator,
            LinkedHashSet<String> brothers, Set<String> visits,
            Path projectRoot) {
        closingCompilation(module, perName, accumulator, brothers, visits,
                projectRoot);
    }

    private static void closingCompilation(ForgeModule module,
            Map<String, ForgeModule> perName, LinkedHashSet<Path> accumulator,
            LinkedHashSet<String> brothers, Set<String> visits,
            Path projectRoot) {
        if (!visits.add(module.name())) {
            return;
        }
        for (ModuleDependency.ProjectDependency dep : CompileJavaTask.compileDeps(module)) {
            ForgeModule target = perName.get(dep.module());
            // v0.4.5 (D-29) : le répertoire EFFECTIF d'un frère — la COPIE
            // réécrite par Hilt quand sa transformation est active, sa sortie
            // de compilation sinon (superclasses permutées + bases Hilt_).
            accumulator.addAll(jo.forge.engine.pipeline.android.RewriteHiltTask.classesEffective(
                    new ProjectLayout(projectRoot), target));
            // Chantier 3 : le NOM du frère — son FICHIER D'ABI est ce que les
            // consommateurs hashent (un corps de méthode touché chez lui ne
            // les réveille plus).
            if (target != null) {
                brothers.add(target.name());
            }
            // Les dépendances exportées par la cible (api) deviennent visibles aussi.
            closingApi(target, perName, accumulator, brothers, visits, projectRoot);
        }
    }

    /**
     * Développe uniquement les dépendances {@code api} d'un module (celles qui se
     * transmettent aux consommateurs).
     */
    private static void closingApi(ForgeModule module, Map<String, ForgeModule> perName,
            LinkedHashSet<Path> accumulator, LinkedHashSet<String> brothers,
            Set<String> visits, Path projectRoot) {
        if (!visits.add(module.name())) {
            return;
        }
        for (ModuleDependency dep : module.dependencies()) {
            if (dep instanceof ModuleDependency.ProjectDependency project
                    && project.scope().exported()) {
                ForgeModule target = perName.get(project.module());
                // v0.4.5 (D-29) : le répertoire EFFECTIF, comme la fermeture
                // directe — l'exemple application-moderne (v0.4.3) l'a mesuré :
                // un frère exporté invisible du consommateur est un échec de
                // compilation ET une absence du DEX.
                accumulator.addAll(jo.forge.engine.pipeline.android.RewriteHiltTask.classesEffective(
                        new ProjectLayout(projectRoot), target));
                if (target != null) {
                    brothers.add(target.name());
                }
                closingApi(target, perName, accumulator, brothers, visits, projectRoot);
            }
        }
    }
}
