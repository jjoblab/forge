package jo.forge.engine.pipeline;

import jo.forge.api.TaskDescription;
import jo.forge.engine.graph.GraphException;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.text.Texts;
import jo.forge.engine.tasks.TaskContext;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Tâches de cycle de vie et répertoire des tâches (protocole 5-6, décisions
 * D-22/D-23) : le moteur est la source de vérité de CE QUI PEUT TOURNER.
 *
 * <p>Les tâches d'agrégation vivent HORS du graphe concret par défaut : un build
 * complet ne doit pas nettoyer ce qu'il construit — elles s'injectent à la
 * demande, quand la requête ({@code BuildOptions.tasks}) les nomme.</p>
 *
 * <p>Le répertoire ({@link #descripteurs}) expose les tâches concrètes — groupe et
 * description dérivés du vocabulaire du pipeline — puis le cycle de vie, marqué
 * {@code lifecycle} : la coquille affiche, elle ne devine plus. Depuis le
 * protocole 6 (D-23), le répertoire se demande aussi PAR SOUS-ENSEMBLE de
 * modules ({@code gradlew :core:tasks}) : la vue expose alors les agrégats
 * propres à chaque module ({@code core:assemble}, {@code core:clean}) — le NOM
 * est le périmètre, jamais d'agrégat global redéfini en silence.</p>
 *
 * <p>Honnêteté des alias (D-23) : {@code build} agrège les terminales ET les
 * tâches de vérification qui EXISTENT — aujourd'hui aucune, il vaut exactement
 * {@code assemble} et ses dépendances le montrent ; {@code check}/{@code lint}/
 * {@code test} n'apparaissent dans le répertoire QUE SI des tâches de
 * vérification ({@code :lint}, {@code :test}) existent dans le graphe. Le
 * vocabulaire des suffixes ({@link #SUFFIXES_VÉRIFICATION}) est LE point unique
 * : la tâche concrète {@code app:lint} ajoutée à un pipeline fera vivre
 * {@code lint} et {@code check} d'elle-même — aucun registre parallèle.</p>
 */
public final class LifecycleTasks {

    /** Nom de la tâche d'agrégation des sorties (l'équivalent Gradle). */
    public static final String ASSEMBLE = "assemble";

    /** Nom de la tâche de nettoyage des sorties (l'équivalent Gradle). */
    public static final String CLEAN = "clean";

    /** Nom de la tâche d'agrégation complète : sorties + vérifications
     *  existantes (protocole 6, D-23 — l'alias HONNÊTE : il vaut aujourd'hui
     *  {@code assemble} et ses dépendances le disent). */
    public static final String BUILD = "build";

    /** Nom de l'agrégat des vérifications (présent SI ET SEULEMENT SI des
     *  tâches de vérification existent). */
    public static final String CHECK = "check";

    /** Nom de l'agrégat des tâches de lint (présent SI ET SEULEMENT SI des
     *  tâches de lint existent). */
    public static final String LINT = "lint";

    /** Nom de l'agrégat des tâches de test (présent SI ET SEULEMENT SI des
     *  tâches de test existent). */
    public static final String TEST = "test";

    /**
     * Nom de l'agrégat des classes compilées (rapport appareil v0.4.12 — la
     * cible de vérification rapide de Gradle, celle de l'éditeur) :
     * compilation et ressources de chaque module, JAMAIS le packaging (dex,
     * APK, signature).
     */
    public static final String CLASSES = "classes";

    /**
     * Nom de l'agrégat des classes de TEST (D-44, le geste Gradle
     * {@code testClasses} — « Assembles test classes. ») : les compilations
     * de test de chaque module, JAMAIS leur exécution ({@code test} la fait).
     */
    public static final String TEST_CLASSES = "testClasses";

    /**
     * Nom de la tâche d'installation (D-44, protocole 17) : le geste Gradle
     * « Installs the Debug build. » — Forge CONSTRUIT (packageDebug) puis
     * DÉLÈGUE l'installation à la coquille par la trame INSTALL_REQUEST
     * (seule elle a le contexte de l'activité).
     */
    public static final String INSTALL_DEBUG = "installDebug";

    /**
     * Suffixes des tâches qui PRODUISENT les classes de TEST d'un module :
     * compilations de test, KSP de test — l'agrégat {@code testClasses}.
     */
    static final Set<String> SUFFIXES_TEST_CLASSES = Set.of(
            "compileTestJava", "compileTestKotlin", "kspTestKotlin",
            "processTestResources");

    /**
     * Suffixes des tâches qui PRODUISENT les classes d'un module : résolution,
     * génération, KSP, compilation — l'agrégat {@code classes} de Gradle (le
     * jar d'une bibliothèque et la chaîne dex/APK d'une application restent à
     * {@code assemble}). Les DEUX vocabulaires vivent côte à côte (D-44) :
     * noms des plugins Java/Kotlin pour un module JVM, noms AGP de la
     * variante debug pour un module Android.
     */
    static final Set<String> SUFFIXES_CLASSES = Set.of("resolveDependencies",
            "generateBuildConfig", "generateViewBinding", "processResources",
            "kspKotlin", "compileKotlin", "compileJava", "rewriteHilt",
            "generateDebugBuildConfig", "generateDebugViewBinding",
            "processDebugResources", "kspDebugKotlin", "compileDebugKotlin",
            "compileDebugJavaWithJavac", "hiltJavaCompileDebug");

    /** Suffixes des tâches concrètes de vérification : LE vocabulaire qui fait
     *  exister {@code check}/{@code lint}/{@code test} — ajouter une tâche
     *  {@code app:lint} au pipeline suffit, l'alias apparaît. */
    static final Set<String> SUFFIXES_VERIFICATION = Set.of("lint", "test");

    /** Nom de l'agrégat des sorties RELEASE (chantier 7 — la chaîne de
     *  publication : minification, signature, bundle). */
    public static final String ASSEMBLE_RELEASE = "assembleRelease";

    /** Nom de l'agrégat des bundles AAB (chantier 7). */
    public static final String BUNDLE_RELEASE = "bundleRelease";

    /** Suffixes des tâches TERMINALES de la chaîne release (chantier 7) :
     *  elles ne rejoignent PAS {@code assemble}/{@code build} (la variante du
     *  quotidien reste la debug), seul {@code assembleRelease} les agrège —
     *  depuis D-44, l'APK release SIGNÉ vit à {@code packageRelease} (la
     *  signature y est absorbée, comme AGP). */
    static final Set<String> SUFFIXES_RELEASE = Set.of("packageRelease",
            "bundleRelease");

    /** Suffixes de TOUTE la chaîne release (chantier 7, noms D-44 — les
     *  suffixes release d'AGP) : le graphe COMPLET par défaut (demande vide)
     *  reste la variante debug — la chaîne release ne s'exécute que DEMANDÉE
     *  (assembleRelease, bundleRelease, app:packageRelease…). */
    static final Set<String> SUFFIXES_RELEASE_CHAIN = Set.of(
            "processReleaseResources", "minifyReleaseWithR8", "packageRelease",
            "bundleReleaseResources", "bundleRelease");

    /**
     * Les ALIAS du renommage D-44 : suffixe historique → suffixe actuel. Les
     * anciens noms restent acceptés en ENTRÉE (coquille 0.4.12, JoIDE, muscle
     * mémoire Gradle-Forge) : chacun se résout contre le graphe, module par
     * module — un nom sans équivalent dans le graphe reste inconnu (le refus
     * honnête cite les candidats).
     */
    static final Map<String, String> ALIASES_SUFFIXES = Map.ofEntries(
            Map.entry("compileKotlin", "compileDebugKotlin"),
            Map.entry("compileJava", "compileDebugJavaWithJavac"),
            Map.entry("kspKotlin", "kspDebugKotlin"),
            Map.entry("generateBuildConfig", "generateDebugBuildConfig"),
            Map.entry("generateViewBinding", "generateDebugViewBinding"),
            Map.entry("rewriteHilt", "hiltJavaCompileDebug"),
            Map.entry("dex", "dexBuilderDebug"),
            Map.entry("processResources", "processDebugResources"),
            Map.entry("packageApk", "packageDebug"),
            // La signature vit dans packageDebug/packageRelease depuis D-44.
            Map.entry("signApk", "packageDebug"),
            Map.entry("signRelease", "packageRelease"),
            // Les anciens suffixes release de Forge (processResourcesRelease,
            // linkResourcesBundle) suivent les noms AGP.
            Map.entry("processResourcesRelease", "processReleaseResources"),
            Map.entry("linkResourcesBundle", "bundleReleaseResources"));

    private LifecycleTasks() {
    }

    /**
     * Tâche {@code assemble} : agrégat des tâches terminales du graphe concret.
     *
     * <p>Ne fait rien elle-même (une tâche d'agrégation, comme Gradle) — son travail
     * EST sa liste de dépendances : demander {@code assemble} revient à demander
     * les sorties de chaque module, l'exécuteur fait le reste.</p>
     *
     * @param concrètes les tâches concrètes du projet (graphe non injecté).
     * @return la tâche {@code assemble}.
     */
    public static Task taskAssemble(List<Task> concrete) {
        return new TaskAggregate(ASSEMBLE, tasksTerminal(concrete));
    }

    /**
     * Tâche {@code build} : l'alias HONNÊTE (protocole 6, D-23) — agrégat des
     * terminales ET des tâches de vérification qui EXISTENT dans le graphe.
     *
     * <p>Aujourd'hui, aucun pipeline ne produit de tâche de vérification : ses
     * dépendances sont exactement celles d'{@code assemble}, et c'est VISIBLE
     * (le répertoire liste les dépendances, la description le dit). Quand des
     * tâches {@code :lint}/{@code :test} existeront, {@code build} les agrègera
     * automatiquement — le modèle de Gradle, sans jamais mentir en avance.</p>
     *
     * @param concrètes les tâches concrètes du projet.
     * @return la tâche {@code build}.
     */
    public static Task taskBuild(List<Task> concrete) {
        return new TaskAggregate(BUILD, targetOfBuild(concrete));
    }

    /**
     * Tâche {@code clean} : supprime les répertoires {@code build/} du projet —
     * celui de la RACINE (intermédiaires partagés) et celui de CHAQUE MODULE
     * (constat D4 : les sorties vivent désormais dans {@code <module>/build/}).
     *
     * <p>Les sorties seules — les sources, {@code forge.json} et l'état
     * {@code .forge/} (empreintes) restent intacts : le build d'après recompile
     * depuis zéro mais garde son incrémental (le modèle du {@code clean} de
     * Gradle, qui ne touche jamais le cache).</p>
     *
     * @param racine   racine du projet.
     * @param concrètes les tâches concrètes du projet (les modules s'y lisent).
     * @return la tâche {@code clean}.
     */
    public static Task taskClean(Path root, List<Task> concrete) {
        List<String> modules = new ArrayList<>();
        for (Task task : concrete) {
            String name = task.name();
            int separator = name.indexOf(':');
            if (separator > 0) {
                String module = name.substring(0, separator);
                if (!modules.contains(module)) {
                    modules.add(module);
                }
            }
        }
        List<Path> directories = new ArrayList<>(modules.size() + 1);
        directories.add(root.resolve("build"));
        ProjectLayout layout = new ProjectLayout(root);
        for (String module : modules) {
            directories.add(layout.buildDir(module));
        }
        return new TaskClean(CLEAN, directories);
    }

    /**
     * Tâche {@code module:assemble} : agrégat des terminales D'UN module —
     * l'équivalent de {@code gradlew :core:assemble}. Le nom EST le périmètre :
     * {@code core:assemble} ne construit jamais les sorties d'un autre module.
     *
     * @param concrètes les tâches concrètes du projet (graphe complet).
     * @param module    le module demandé (doit exister dans le graphe).
     * @return la tâche {@code module:assemble}.
     */
    static Task taskAssembleOfModule(List<Task> concrete, String module) {
        return new TaskAggregate(module + ":" + ASSEMBLE,
                tasksTerminal(tasksOfModule(concrete, module)));
    }

    /**
     * Tâche {@code classes} : agrégat des tâches de classes de TOUS les
     * modules (résolution, génération, KSP, compilation — jamais packaging) :
     * la cible de vérification rapide de Gradle, celle que l'éditeur demande
     * pour valider un code sans payer le dex ni l'APK.
     *
     * @param concrètes les tâches concrètes du projet.
     * @return la tâche {@code classes}.
     */
    public static Task taskClasses(List<Task> concrete) {
        return new TaskAggregate(CLASSES, tasksOfSuffixes(concrete,
                SUFFIXES_CLASSES));
    }

    /**
     * Tâche {@code module:classes} : les classes d'UN module — l'équivalent de
     * {@code gradlew :core:classes}. Le nom EST le périmètre.
     */
    /**
     * L'agrégat {@code testClasses} racine : les compilations de test de
     * TOUS les modules (une demande sans périmètre — le geste Gradle).
     */
    public static Task taskTestClasses(List<Task> concrete) {
        return new TaskAggregate(TEST_CLASSES, tasksOfSuffixes(concrete,
                SUFFIXES_TEST_CLASSES));
    }

    /**
     * L'agrégat {@code <module>:testClasses} : les compilations de test du
     * module SEUL.
     */
    static Task taskTestClassesOfModule(List<Task> concrete, String module) {
        return new TaskAggregate(module + ":" + TEST_CLASSES,
                tasksOfSuffixes(tasksOfModule(concrete, module),
                        SUFFIXES_TEST_CLASSES));
    }

    /**
     * La tâche {@code installDebug} (D-44, protocole 17) : elle DÉPEND des
     * {@code packageDebug} des modules application (le paquet est CONSTRUIT
     * et SIGNÉ), puis son exécution DÉLÈGUE l'installation à la coquille —
     * le moteur, pur Java, n'a pas le contexte de l'activité
     * (PackageInstaller) ; la trame INSTALL_REQUEST part à l'issue du build
     * côté serveur (protocole 17 négocié), et le journal de la tâche le dit
     * honnêtement dans toutes les langues.
     */
    static Task taskInstall(List<Task> concrete, Texts texts) {
        List<String> packaging = concrete.stream().map(Task::name)
                .filter(name -> suffixed(name).equals("packageDebug"))
                .toList();
        return new Task() {
            @Override
            public String name() {
                return INSTALL_DEBUG;
            }

            @Override
            public List<String> dependencies() {
                return packaging;
            }

            @Override
            public void execute(jo.forge.engine.tasks.TaskContext context) {
                context.logger().lifecycle(texts.installDelegated());
            }
        };
    }

    static Task taskClassesOfModule(List<Task> concrete, String module) {
        return new TaskAggregate(module + ":" + CLASSES,
                tasksOfSuffixes(tasksOfModule(concrete, module),
                        SUFFIXES_CLASSES));
    }

    /**
     * Tâche {@code module:assembleRelease} : agrégat des terminales RELEASE
     * d'un module (chantier 7) — l'équivalent de {@code gradlew
     * :app:assembleRelease}. Même périmètre que {@code module:assemble}, la
     * variante en plus.
     */
    static Task taskAssembleReleaseOfModule(List<Task> concrete, String module) {
        return new TaskAggregate(module + ":" + ASSEMBLE_RELEASE,
                tasksOfSuffixes(tasksOfModule(concrete, module),
                        SUFFIXES_RELEASE));
    }

    /**
     * Tâche {@code module:clean} : supprime le répertoire
     * {@code <module>/build/} (constat D4 : les sorties vivent DANS le module,
     * comme Gradle) — les sorties du module seul, jamais les sources ni l'état
     * {@code .forge/}. Le nom qualifié ({@code core:clean}) est le périmètre.
     *
     * @param racine racine du projet.
     * @param module le module demandé.
     * @return la tâche {@code module:clean}.
     */
    static Task taskCleanOfModule(Path root, String module) {
        return new TaskClean(module + ":" + CLEAN,
                List.of(new ProjectLayout(root).buildDir(module)));
    }

    /**
     * La cible effective d'une requête : tâches concrètes augmentées des tâches
     * de cycle de vie demandées, puis réduites à la clôture des noms demandés
     * (la clôture des dépendances se calcule côté moteur — jamais côté coquille).
     *
     * <p>Demande vide : tout le graphe concret, la forme historique. Un nom
     * inconnu échoue proprement avec les candidats — le refus de Gradle
     * (« Task 'xxx' not found in root project », liste des disponibles). Les
     * agrégats de vérification ({@code check}/{@code lint}/{@code test}) ne
     * s'injectent QUE s'ils sont sous-tendus par des tâches concrètes — sinon
     * le nom reste inconnu : aucun alias prometteur. Les agrégats de module
     * ({@code core:assemble}, {@code core:clean}) s'injectent pour tout module
     * existant ; un module inconnu est refusé avec les modules disponibles.</p>
     *
     * @param racine    racine du projet (pour {@code clean}).
     * @param concrètes les tâches concrètes du projet.
     * @param demandées les noms demandés par la requête (éventuellement vide).
     * @return les tâches à exécuter (ordre indifférent : le graphe re-classe).
     * @throws GraphException si un nom ou un module demandé est inconnu.
     */
    public static List<Task> target(Path root, List<Task> concrete,
                                   List<String> requested) {
        return target(root, concrete, requested, Texts.FRENCH);
    }

    /**
     * La cible effective avec EXCLUSIONS ({@code -x <tâche>}, protocole 17,
     * D-44) : chaque tâche exclue — son CHEMIN Gradle et ses ALIAS
     * historiques acceptés — quitte la clôture, ses DÉPENDANTES transitives
     * avec elle (rien ne peut courir sans une dépendance exclue : le geste
     * de Gradle).
     *
     * @param racine    racine du projet.
     * @param concrètes les tâches concrètes du projet.
     * @param demandées les noms demandés (éventuellement vide).
     * @param texts     la langue des refus honnêtes.
     * @param exclues   les noms exclus ({@code -x}), éventuellement vide.
     * @return la clôture des noms demandés, amoindrie des exclusions.
     * @throws GraphException si un nom ou module demandé est inconnu.
     */
    public static List<Task> target(Path root, List<Task> concrete,
                                   List<String> requested, Texts texts,
                                   List<String> excluded) {
        Set<String> excludedSet = new LinkedHashSet<>();
        if (excluded != null) {
            for (String name : excluded) {
                // Le chemin Gradle se retire, les alias historiques se
                // résolvent CONTRE le graphe (un -x app:dex vise dexBuilderDebug).
                String bare = name.startsWith(":") ? name.substring(1) : name;
                String module = moduleOf(bare);
                String alias = module != null
                        && ALIASES_SUFFIXES.get(suffixed(bare)) != null
                        ? module + ":" + ALIASES_SUFFIXES.get(suffixed(bare))
                        : bare;
                excludedSet.add(alias);
            }
        }
        return target(root, concrete, requested, texts, excludedSet);
    }

    /**
     * Les tâches à exécuter pour la cible demandée, dans la LANGUE du build
     * (protocole 8 — les refus honnêtes citent les candidats dans la langue
     * demandée).
     */
    public static List<Task> target(Path root, List<Task> concrete,
                                   List<String> requested, Texts texts) {
        return target(root, concrete, requested, texts, Set.of());
    }

    /**
     * La méthode porteuse : la clôture des demandes, AMOINDRIE des exclusions.
     */
    private static List<Task> target(Path root, List<Task> concrete,
                                   List<String> requested, Texts texts,
                                   Set<String> excluded) {
        if (requested == null || requested.isEmpty()) {
            // Chantier 7 : la demande vide reste le graphe DEBUG — la forme
            // historique. La chaîne release ne s'exécute que DEMANDÉE.
            return concrete.stream()
                    .filter(task -> !SUFFIXES_RELEASE_CHAIN.contains(
                            suffixed(task.name())))
                    .toList();
        }
        // Constat F9 : les habitudes de l'IDE. assembleDebug est l'ALIAS honnête
        // d'assemble (Forge construit la variante debug — celle du quotidien) ;
        // bundleRelease et assembleRelease existent DEPUIS le chantier 7 (la
        // chaîne de publication) ; bundle/bundleDebug/install ont un refus
        // DÉDIÉ qui dit quoi demander, pas le mur des candidats.
        // D-44 : le chemin Gradle (:app:compileDebugKotlin) et les ANCIENS noms
        // (app:compileKotlin, app:dex…) sont acceptés — les alias se résolvent
        // CONTRE LE GRAPHE (module par module), un nom sans équivalent reste
        // inconnu et le refus cite les candidats.
        List<String> normalized = new ArrayList<>(requested.size());
        for (String asked : requested) {
            // D-44 : le chemin Gradle (:app:compileDebugKotlin) est accepté —
            // le nom nu suit.
            String bare = asked.startsWith(":") ? asked.substring(1) : asked;
            switch (bare) {
                case "assembleDebug" -> normalized.add(ASSEMBLE);
                case "bundleDebug", "bundle" ->
                        throw new GraphException(texts.taskBundleNotBuilt(asked));
                case "installDebug", "install" -> normalized.add(INSTALL_DEBUG);
                default -> normalized.add(bare);
            }
        }
        requested = resolveAliases(normalized, concrete);
        Set<String> namesConcrete = new java.util.HashSet<>();
        for (Task task : concrete) {
            namesConcrete.add(task.name());
        }
        List<Task> increased = new ArrayList<>(concrete);
        // Un nom de cycle de vie ne remplace JAMAIS une tâche concrète homonyme
        // (sécurité du jour où un pipeline définirait son propre :assemble).
        if (requested.contains(CLEAN) && !namesConcrete.contains(CLEAN)) {
            increased.add(taskClean(root, concrete));
        }
        if (requested.contains(ASSEMBLE) && !namesConcrete.contains(ASSEMBLE)) {
            increased.add(taskAssemble(concrete));
        }
        if (requested.contains(BUILD) && !namesConcrete.contains(BUILD)) {
            increased.add(taskBuild(concrete));
        }
        // classes (rapport appareil v0.4.12) : injecté SI ET SEULEMENT SI des
        // tâches de classes le sous-tendent — sinon le nom reste inconnu et le
        // refus cite les candidats (un projet sans sources n'a pas de classes).
        if (requested.contains(CLASSES) && !namesConcrete.contains(CLASSES)) {
            List<String> classes = tasksOfSuffixes(concrete, SUFFIXES_CLASSES);
            if (!classes.isEmpty()) {
                increased.add(taskClasses(concrete));
            }
        }
        // testClasses (D-44, le geste Gradle) : injecté SI ET SEULEMENT SI
        // des tâches de test le sous-tendent — sinon le nom reste inconnu
        // (un projet sans source set de test n'a pas de classes de test).
        if (requested.contains(TEST_CLASSES)
                && !namesConcrete.contains(TEST_CLASSES)) {
            List<String> tests = tasksOfSuffixes(concrete,
                    SUFFIXES_TEST_CLASSES);
            if (!tests.isEmpty()) {
                increased.add(taskTestClasses(concrete));
            }
        }
        // installDebug (D-44, protocole 17) : la tâche EXISTE (le « non-écart »
        // d'alors reposait sur la mauvaise référence) — elle construit puis
        // DÉLÈGUE l'installation à la coquille.
        if (requested.contains(INSTALL_DEBUG)
                && !namesConcrete.contains(INSTALL_DEBUG)
                && !tasksOfSuffixes(concrete, Set.of("packageDebug"))
                        .isEmpty()) {
            increased.add(taskInstall(concrete, texts));
        }
        injectAliasVerification(increased, concrete, requested, CHECK,
                SUFFIXES_VERIFICATION);
        injectAliasVerification(increased, concrete, requested, LINT,
                Set.of("lint"));
        injectAliasVerification(increased, concrete, requested, TEST,
                Set.of("test"));
        // Chantier 7 : les alias de la chaîne RELEASE — injectés SI ET SEULEMENT
        // SI des tâches les sous-tendent (sinon le nom reste inconnu, le refus
        // cite les candidats — un projet sans module application n'a pas de
        // chaîne release).
        if (requested.contains(ASSEMBLE_RELEASE)
                && !namesConcrete.contains(ASSEMBLE_RELEASE)) {
            List<String> release = tasksOfSuffixes(concrete, SUFFIXES_RELEASE);
            if (!release.isEmpty()) {
                increased.add(new TaskAggregate(ASSEMBLE_RELEASE, release));
            }
        }
        if (requested.contains(BUNDLE_RELEASE)
                && !namesConcrete.contains(BUNDLE_RELEASE)) {
            List<String> bundles = tasksOfSuffixes(concrete,
                    Set.of(BUNDLE_RELEASE));
            if (!bundles.isEmpty()) {
                increased.add(new TaskAggregate(BUNDLE_RELEASE, bundles));
            }
        }
        for (String asked : requested) {
            String module = moduleOfAggregate(asked, ASSEMBLE);
            if (module != null && !namesConcrete.contains(asked)) {
                verifyModule(concrete, module, texts);
                increased.add(taskAssembleOfModule(concrete, module));
            }
            module = moduleOfAggregate(asked, ASSEMBLE_RELEASE);
            if (module != null && !namesConcrete.contains(asked)) {
                verifyModule(concrete, module, texts);
                increased.add(taskAssembleReleaseOfModule(concrete, module));
            }
            module = moduleOfAggregate(asked, CLEAN);
            if (module != null && !namesConcrete.contains(asked)) {
                verifyModule(concrete, module, texts);
                increased.add(taskCleanOfModule(root, module));
            }
            module = moduleOfAggregate(asked, CLASSES);
            if (module != null && !namesConcrete.contains(asked)) {
                verifyModule(concrete, module, texts);
                increased.add(taskClassesOfModule(concrete, module));
            }
            module = moduleOfAggregate(asked, TEST_CLASSES);
            if (module != null && !namesConcrete.contains(asked)
                    && !tasksOfSuffixes(tasksOfModule(concrete, module),
                            SUFFIXES_TEST_CLASSES).isEmpty()) {
                verifyModule(concrete, module, texts);
                increased.add(taskTestClassesOfModule(concrete, module));
            }
        }
        List<Task> closure = closure(increased, requested, texts);
        return exclude(closure, excluded);
    }

    /**
     * La cible effective avec EXCLUSIONS ({@code -x <tâche>}, protocole 17,
     * D-44) : chaque tâche exclue (ses alias historiques acceptés, son chemin
     * Gradle aussi) quitte la clôture — et ses DÉPENDANTES TRANSITIVES avec
     * elle : rien ne peut courir sans une dépendance exclue, le geste de
     * Gradle.
     *
     * @param closure  la clôture complète des noms demandés.
     * @param excluded les noms exclus (déjà résolus par alias, préfixe nu).
     * @return la clôture amoindrie des tâches exclues et de leurs dépendantes.
     */
    static List<Task> exclude(List<Task> closure, Set<String> excluded) {
        if (excluded == null || excluded.isEmpty()) {
            return closure;
        }
        // Les dépendantes inverses du graphe de la clôture : qui dépend de
        // qui, pour retirer la sous-arbre de chaque exclue.
        Map<String, List<String>> dependents = new java.util.HashMap<>();
        for (Task task : closure) {
            for (String dependency : task.dependencies()) {
                dependents.computeIfAbsent(dependency,
                        key -> new ArrayList<>()).add(task.name());
            }
        }
        Set<String> removed = new java.util.HashSet<>();
        java.util.ArrayDeque<String> stack = new java.util.ArrayDeque<>(
                excluded);
        while (!stack.isEmpty()) {
            String name = stack.pop();
            if (!removed.add(name)) {
                continue;
            }
            for (String dependent : dependents.getOrDefault(name,
                    List.of())) {
                stack.push(dependent);
            }
        }
        return closure.stream()
                .filter(task -> !removed.contains(task.name())).toList();
    }

    /**
     * Résout les ALIAS du renommage D-44 contre le graphe concret : un nom
     * demandé absent du graphe dont l'ÉQUIVALENT (table
     * {@link #ALIASES_SUFFIXES}, appliquée au SUFFIXE du nom) existe prend sa
     * place — un ancien nom ({@code app:dex}, {@code app:compileKotlin}) et
     * une demande de tâche disparue ({@code app:signApk}, absorbée dans
     * {@code packageDebug}) continuent de fonctionner. Un nom sans équivalent
     * dans le graphe reste TEL QUEL : la clôture refusera avec les candidats
     * (le refus honnête, jamais un alias inventé).
     *
     * @param demandés les noms demandés (sans préfixe de chemin).
     * @param concrètes les tâches concrètes du projet.
     * @return les noms résolus, dans l'ordre de la demande.
     */
    private static List<String> resolveAliases(List<String> requested,
                                                List<Task> concrete) {
        Set<String> namesConcrete = new java.util.HashSet<>();
        for (Task task : concrete) {
            namesConcrete.add(task.name());
        }
        List<String> resolved = new ArrayList<>(requested.size());
        for (String asked : requested) {
            String module = moduleOf(asked);
            String suffix = suffixed(asked);
            String target = ALIASES_SUFFIXES.get(suffix);
            String alias = module != null && target != null
                    ? module + ":" + target : target;
            resolved.add(alias != null && namesConcrete.contains(alias)
                    ? alias : asked);
        }
        return resolved;
    }

    /**
     * Vérifie qu'un module d'agrégat demandé existe dans le graphe — sinon
     * refus honnête avec les modules disponibles.
     */
    private static void verifyModule(List<Task> concrete, String module, Texts texts) {
        boolean exists = concrete.stream()
                .anyMatch(t -> module.equals(moduleOf(t.name())));
        if (!exists) {
            Set<String> existing = new LinkedHashSet<>();
            for (Task task : concrete) {
                String present = moduleOf(task.name());
                if (present != null) {
                    existing.add(present);
                }
            }
            throw new GraphException(texts.moduleUnknown(module,
                    existing.stream().sorted().toList()));
        }
    }

    /**
     * Injecte l'agrégat de vérification demandé, SI ET SEULEMENT SI des tâches
     * le sous-tendent : sinon le nom reste inconnu et le refus cite les
     * candidats — le répertoire ne promet rien.
     */
    private static void injectAliasVerification(List<Task> increased,
                                                  List<Task> concrete,
                                                  List<String> requested,
                                                  String alias, Set<String> suffixes) {
        if (!requested.contains(alias)) {
            return;
        }
        List<String> underTendues = tasksOfSuffixes(concrete, suffixes);
        if (underTendues.isEmpty()) {
            return; // inconnu : la clôture refusera avec les candidats.
        }
        increased.add(new TaskAggregate(alias, underTendues));
    }

    /**
     * Clôture des dépendances des noms demandés dans la liste donnée.
     *
     * @param tâches    les tâches candidates (concrètes + cycle de vie injecté).
     * @param demandées les noms demandés.
     * @return les tâches demandées et toutes leurs dépendances transitives.
     * @throws GraphException si un nom est absent de la liste (candidats cités).
     */
    private static List<Task> closure(List<Task> tasks, List<String> requested,
                                      Texts texts) {
        var perName = new java.util.LinkedHashMap<String, Task>();
        for (Task task : tasks) {
            perName.put(task.name(), task);
        }
        for (String asked : requested) {
            if (!perName.containsKey(asked)) {
                throw new GraphException(texts.taskRequestedUnknown(asked,
                        perName.keySet().stream().sorted().toList()));
            }
        }
        Set<String> retained = new LinkedHashSet<>();
        java.util.ArrayDeque<String> atVisit = new java.util.ArrayDeque<>(requested);
        while (!atVisit.isEmpty()) {
            String name = atVisit.pop();
            if (!retained.add(name)) {
                continue;
            }
            atVisit.addAll(perName.get(name).dependencies());
        }
        return tasks.stream().filter(t -> retained.contains(t.name())).toList();
    }

    /**
     * Le répertoire des tâches d'un projet (vue complète), pour la trame
     * {@code TASKS} : les descripteurs des tâches concrètes (ordre déterministe :
     * groupe, puis nom) puis le cycle de vie — la coquille affiche ce répertoire
     * sans rien deviner.
     *
     * @param concrètes les tâches concrètes du projet.
     * @return les descripteurs, concrets d'abord puis cycle de vie.
     */
    public static List<TaskDescription> descriptors(List<Task> concrete) {
        return descriptors(concrete, List.of());
    }

    /**
     * Le répertoire des tâches dans la LANGUE du moteur (protocole 8 — les
     * descripteurs partent sur le canal : la coquille les AFFICHE).
     */
    public static List<TaskDescription> descriptors(List<Task> concrete, Texts texts) {
        return descriptors(concrete, List.of(), texts);
    }

    /**
     * Le répertoire des tâches, éventuellement PAR SOUS-ENSEMBLE de modules
     * (protocole 6, D-23 — l'équivalent de {@code gradlew :core:tasks}).
     *
     * <p>Vue complète (modules vides) : concrets + {@code assemble},
     * {@code build} (honnête : dépendances réelles, description dérivée),
     * les agrégats de vérification SOUS-TENDUS, puis {@code clean}. Vue
     * sous-ensemble : les concrets des modules demandés + les agrégats propres
     * de chaque module ({@code module:assemble}, {@code module:clean}) — le nom
     * est le périmètre, le cycle de vie global n'y apparaît pas redéfini.</p>
     *
     * @param concrètes les tâches concrètes du projet.
     * @param modules   modules demandés (vide ou nul : tout le projet).
     * @return les descripteurs, concrets d'abord puis cycle de vie.
     * @throws GraphException si un module demandé est inconnu (candidats cités).
     */
    public static List<TaskDescription> descriptors(List<Task> concrete,
                                                     List<String> modules) {
        return descriptors(concrete, modules, Texts.FRENCH);
    }

    /**
     * Le répertoire des tâches, éventuellement PAR SOUS-ENSEMBLE de modules,
     * dans la LANGUE du moteur (protocole 8).
     */
    public static List<TaskDescription> descriptors(List<Task> concrete,
                                                     List<String> modules, Texts texts) {
        List<Task> perimeter = underTogether(concrete, modules, texts);
        List<TaskDescription> directory = perimeter.stream()
                .map(t -> new TaskDescription(t.name(), texts.groupOfTask(suffixed(t.name())),
                        texts.descriptionOfTask(suffixed(t.name())), t.dependencies(),
                        false))
                .sorted(Comparator.comparing(TaskDescription::group)
                        .thenComparing(TaskDescription::name))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        if (modules == null || modules.isEmpty()) {
            directory.add(new TaskDescription(ASSEMBLE, texts.lifecycleGroup(),
                    texts.assembleDescription(),
                    tasksTerminal(perimeter), true));
            directory.add(new TaskDescription(BUILD, texts.lifecycleGroup(),
                    descriptionBuild(perimeter, texts), targetOfBuild(perimeter), true));
            addAliasVerification(directory, perimeter, texts);
            // classes : listé SI ET SEULEMENT SI des tâches le sous-tendent —
            // le répertoire ne promet rien qu'aucune tâche ne tienne.
            List<String> classes = tasksOfSuffixes(perimeter, SUFFIXES_CLASSES);
            if (!classes.isEmpty()) {
                directory.add(new TaskDescription(CLASSES, texts.lifecycleGroup(),
                        texts.classesDescription(classes.size()), classes, true));
            }
            // testClasses (D-44, le geste Gradle) : listé SI ET SEULEMENT SI
            // des tâches de test le sous-tendent.
            List<String> testClasses = tasksOfSuffixes(perimeter,
                    SUFFIXES_TEST_CLASSES);
            if (!testClasses.isEmpty()) {
                directory.add(new TaskDescription(TEST_CLASSES,
                        texts.lifecycleGroup(),
                        texts.testClassesDescription(testClasses.size()),
                        testClasses, true));
            }
            // Les TÂCHES D'AIDE (D-44) : toujours listées — le répertoire de
            // Gradle montre help et tasks.
            for (String aide : List.of(HelpTasks.HELP, HelpTasks.TASKS,
                    HelpTasks.PROJECTS, HelpTasks.PROPERTIES,
                    HelpTasks.DEPENDENCIES)) {
                directory.add(new TaskDescription(aide,
                        texts.groupOfTask(aide), texts.descriptionOfTask(aide),
                        List.of(), true));
            }
            directory.add(new TaskDescription(CLEAN, texts.lifecycleGroup(),
                    texts.cleanDescription(), List.of(), true));
        } else {
            Set<String> requested = new LinkedHashSet<>(modules);
            for (String module : requested) {
                List<String> terminal = tasksTerminal(
                        tasksOfModule(perimeter, module));
                directory.add(new TaskDescription(module + ":" + ASSEMBLE,
                        texts.lifecycleGroup(),
                        texts.moduleAssembleDescription(module, terminal),
                        terminal, true));
                List<String> classes = tasksOfSuffixes(
                        tasksOfModule(perimeter, module), SUFFIXES_CLASSES);
                if (!classes.isEmpty()) {
                    directory.add(new TaskDescription(module + ":" + CLASSES,
                            texts.lifecycleGroup(),
                            texts.moduleClassesDescription(module,
                                    classes.size()),
                            classes, true));
                }
                directory.add(new TaskDescription(module + ":" + CLEAN,
                        texts.lifecycleGroup(),
                        texts.moduleCleanDescription(module), List.of(), true));
            }
        }
        return directory;
    }

    /**
     * Ajoute au répertoire les agrégats de vérification SOUS-TENDUS par le
     * graphe — et seulement eux : {@code check} (toutes les vérifications),
     * {@code lint}, {@code test}. Aucun aujourd'hui : aucun ajout.
     */
    private static void addAliasVerification(List<TaskDescription> directory,
                                                 List<Task> concrete, Texts texts) {
        List<String> verifications = tasksOfSuffixes(concrete,
                SUFFIXES_VERIFICATION);
        if (!verifications.isEmpty()) {
            directory.add(new TaskDescription(CHECK, texts.lifecycleGroup(),
                    texts.checkDescription(verifications.size()),
                    verifications, true));
        }
        List<String> lint = tasksOfSuffixes(concrete, Set.of("lint"));
        if (!lint.isEmpty()) {
            directory.add(new TaskDescription(LINT, texts.lifecycleGroup(),
                    texts.lintDescription(lint.size()), lint, true));
        }
        List<String> test = tasksOfSuffixes(concrete, Set.of("test"));
        if (!test.isEmpty()) {
            directory.add(new TaskDescription(TEST, texts.lifecycleGroup(),
                    texts.testDescription(test.size()), test, true));
        }
    }

    /**
     * Le sous-ensemble des tâches des modules demandés — un module inconnu est
     * refusé avec les modules disponibles (le même refus honnête que pour un
     * nom de tâche).
     *
     * @param concrètes les tâches concrètes du projet.
     * @param modules   modules demandés (vide ou nul : tout le projet).
     * @return les tâches des modules demandés, ordre du graphe conservé.
     * @throws GraphException si un module demandé est inconnu.
     */
    private static List<Task> underTogether(List<Task> concrete,
                                           List<String> modules, Texts texts) {
        if (modules == null || modules.isEmpty()) {
            return concrete;
        }
        Set<String> existing = new LinkedHashSet<>();
        for (Task task : concrete) {
            String module = moduleOf(task.name());
            if (module != null) {
                existing.add(module);
            }
        }
        for (String requested : modules) {
            if (!existing.contains(requested)) {
                throw new GraphException(texts.moduleUnknown(requested,
                        existing.stream().sorted().toList()));
            }
        }
        Set<String> requested = new LinkedHashSet<>(modules);
        return concrete.stream()
                .filter(t -> requested.contains(moduleOf(t.name())))
                .toList();
    }

    /**
     * Les tâches terminales d'un graphe concret : celles dont personne ne dépend —
     * les sorties finales du projet ({@code :signApk} d'une application,
     * {@code :jar} d'une bibliothèque).
     *
     * @param concrètes les tâches concrètes.
     * @return les noms des tâches sans dépendant, triés.
     */
    static List<String> tasksTerminal(List<Task> concrete) {
        Set<String> depended = new java.util.HashSet<>();
        for (Task task : concrete) {
            depended.addAll(task.dependencies());
        }
        return concrete.stream()
                .map(Task::name)
                .filter(name -> !depended.contains(name))
                // Les tâches de vérification (:test, :lint depuis le lot L3) sont
                // terminales sans être des SORTIES : assemble ne les exécute pas —
                // build les ajoute aux terminales (cibleDeBuild).
                .filter(name -> !SUFFIXES_VERIFICATION.contains(suffixed(name)))
                // Chantier 7 : les terminales RELEASE (signRelease, bundleRelease)
                // ne rejoignent PAS assemble/build — la variante du quotidien
                // reste la debug (assembleDebug est l'alias d'assemble) ;
                // assembleRelease les agrège, explicitement.
                .filter(name -> !SUFFIXES_RELEASE.contains(suffixed(name)))
                .sorted()
                .toList();
    }

    /**
     * Les tâches d'un module du graphe (préfixe {@code module:}).
     *
     * @param concrètes les tâches concrètes.
     * @param module    le module demandé.
     * @return les tâches du module, ordre du graphe conservé.
     */
    private static List<Task> tasksOfModule(List<Task> concrete, String module) {
        return concrete.stream()
                .filter(t -> module.equals(moduleOf(t.name())))
                .toList();
    }

    /**
     * Les noms des tâches concrètes dont le suffixe est dans le vocabulaire
     * donné, triés — la base des agrégats de vérification.
     */
    private static List<String> tasksOfSuffixes(List<Task> concrete,
                                                 Set<String> suffixes) {
        return concrete.stream()
                .map(Task::name)
                .filter(name -> suffixes.contains(suffixed(name)))
                .sorted()
                .toList();
    }

    /**
     * Les dépendances de {@code build} : les terminales ET les vérifications
     * existantes — dérivées du graphe, jamais affirmées. Une vérification
     * TERMINALE (rien n'en dépend) est déjà dans les terminales : l'union se
     * DÉDUPE, sinon le répertoire la montrerait deux fois.
     */
    private static List<String> targetOfBuild(List<Task> concrete) {
        Set<String> target = new LinkedHashSet<>(tasksTerminal(concrete));
        target.addAll(tasksOfSuffixes(concrete, SUFFIXES_VERIFICATION));
        return List.copyOf(target);
    }

    /**
     * La description de {@code build}, dérivée du graphe réel : ce qu'il fait
     * AUJOURD'HUI, pas ce que Gradle ferait.
     */
    private static String descriptionBuild(List<Task> concrete, Texts texts) {
        List<String> verifications = tasksOfSuffixes(concrete,
                SUFFIXES_VERIFICATION);
        if (verifications.isEmpty()) {
            return texts.buildDescriptionAssembleOnly();
        }
        return texts.buildDescriptionWithChecks(verifications.size());
    }

    /**
     * Le module d'un agrégat qualifié : {@code core:assemble} → {@code core},
     * {@code core:clean} → {@code core} ; {@code null} sinon (nom global ou
     * tâche concrète ordinaire).
     */
    static String moduleOfAggregate(String name, String aggregate) {
        String searched = ":" + aggregate;
        if (!name.endsWith(searched) || name.length() <= searched.length()) {
            return null;
        }
        return name.substring(0, name.length() - searched.length());
    }

    /**
     * Le module d'un nom de tâche : {@code app:compileJava} → {@code app} ;
     * {@code null} si le nom n'est pas qualifié.
     */
    private static String moduleOf(String name) {
        int twoPoints = name.lastIndexOf(':');
        return twoPoints < 0 ? null : name.substring(0, twoPoints);
    }

    /** Le suffixe d'un nom de tâche ({@code app:compileJava} → {@code compileJava}). */
    private static String suffixed(String name) {
        int twoPoints = name.lastIndexOf(':');
        return twoPoints < 0 ? name : name.substring(twoPoints + 1);
    }

    /** Une tâche d'agrégation : son travail est sa liste de dépendances. */
    private record TaskAggregate(String name, List<String> dependencies) implements Task {

        TaskAggregate {
            dependencies = List.copyOf(dependencies);
        }

        @Override
        public void execute(TaskContext context) {
            // Rien : une tâche de cycle de vie ne fait rien elle-même — ses
            // dépendances sont le travail. Elle SUCCEEDED dès qu'elles passent.
            context.progress(context.texts().aggregateProgress(name,
                    dependencies.size()));
        }
    }

    /** La tâche clean : suppression récursive, bornée aux répertoires qui lui
     *  sont donnés — le projet ({@code build/} de la racine et de chaque
     *  module) ou un module seul ({@code <module>/build/}). */
    private record TaskClean(String name, List<Path> directories) implements Task {

        @Override
        public String name() {
            return name;
        }

        @Override
        public void execute(TaskContext context) {
            for (Path directory : directories) {
                clean(directory, context);
            }
        }

        private static void clean(Path directory, TaskContext context) {
            if (Files.notExists(directory)) {
                return; // Rien à nettoyer : pas d'échec, pas de bruit.
            }
            try (Stream<Path> paths = Files.walk(directory)) {
                paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.delete(path);
                    } catch (IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                });
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
            context.progress(context.texts().cleaned(directory.toString()));
        }
    }
}
