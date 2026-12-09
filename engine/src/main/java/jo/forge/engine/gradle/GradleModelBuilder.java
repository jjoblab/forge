package jo.forge.engine.gradle;

import jo.forge.engine.model.AndroidFacet;
import jo.forge.engine.model.DependencyScope;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModelException;
import jo.forge.engine.model.ModuleDependency;
import jo.forge.engine.model.ModuleType;
import jo.forge.engine.pipeline.ProjectLayout;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Constructeur du modèle Forge depuis les arbres de scripts Gradle (lot L1)
 * — le remplacement des regex ligne à ligne de l'import d'origine.
 *
 * <p>Politique d'erreur (rapport §6.4) — TROIS périmètres, jamais une perte
 * silencieuse :</p>
 * <ul>
 *   <li><b>Lu</b> : {@code include}, blocs {@code plugins} ({@code id},
 *       {@code kotlin("android")}), {@code repositories} ({@code google()},
 *       {@code mavenCentral()}), {@code dependencies} (coordonnées
 *       {@code 'g:a:v'}, {@code ("g:a:v")}, {@code group:/name:/version:},
 *       {@code project(':x')}), bloc {@code android} (namespace, defaultConfig,
 *       buildFeatures, buildConfigField, manifestPlaceholders, compileOptions,
 *       java), dépôts de {@code dependencyResolutionManagement} ;</li>
 *   <li><b>Hors périmètre documenté</b> (silencieux, jamais un avertissement —
 *       la matrice de support du rapport dit pourquoi) : {@code group},
 *       {@code version}, {@code publishing}, {@code tasks.*},
 *       {@code configurations}, {@code buildscript}, {@code subprojects},
 *       {@code buildTypes}, {@code productFlavors}, {@code signingConfigs}
 *       (au lot L3), {@code ext}/{@code val} (au lot L2),
 *       {@code pluginManagement}, les mots-clés du langage ({@code as},
 *       {@code if} évalué jamais — signalés, eux)… ;</li>
 *   <li><b>Signalé</b> : tout le reste — chaque entrée du rapport porte
 *       {@code fichier:ligne:colonne} (ImportReport) : dépendances de test
 *       (source set {@code test} au lot L3), alias et catalogue de versions
 *       (lot L2), BOM, versions interpolées, dépôts personnalisés, conditions
 *       et boucles (jamais évaluées, décision D-24).</li>
 * </ul>
 */
public final class GradleModelBuilder {

    /** Dépôt Maven Central (URL stable). */
    private static final String MAVEN_CENTRAL = "https://repo.maven.apache.org/maven2";

    /** Dépôt Google Maven. */
    private static final String GOOGLE_MAVEN = "https://dl.google.com/dl/android/maven2";

    /** Noms des scripts de réglages, par ordre de préférence. */
    private static final String[] SETTINGS_FILES = {"settings.gradle", "settings.gradle.kts"};

    /** Portées de dépendance comprises (les mêmes que le modèle Forge). */
    private static final Set<String> SCOPES = Set.of("implementation", "api",
            "compileOnly", "runtimeOnly");

    /** Portées de TEST comprises (lot L3 : source set de test, constat F-6). */
    private static final Set<String> TEST_SCOPES = Set.of("testImplementation",
            "testApi", "testCompileOnly", "testRuntimeOnly");

    /**
     * Blocs du script de module hors périmètre documenté — NEUTRES pour le
     * résultat du build (constat F1 du rapport d'analyse : ils restent INFO,
     * émis au niveau INFO et dans la trace).
     */
    private static final Set<String> MODULE_BLOCKS_OUT_OF_SCOPE = Set.of(
            "group", "version", "publishing", "configurations", "buildscript",
            "allprojects", "subprojects", "repositoriesMode", "wrapper",
            "useDependencyLocking", "dependencyLocking", "beforeEvaluate",
            "evaluationDependsOn", "description",
            "println", "print", "ext", "extra", "java", "plugins");

    /**
     * Blocs du script de module qui peuvent CHANGER LES SORTIES du build
     * (constat F1) : ils passent en WARN — jamais une disparition silencieuse
     * de ce que Gradle aurait fait d'autre.
     */
    private static final Set<String> MODULE_BLOCKS_CHANGING_OUTPUTS = Set.of(
            "apply", "tasks", "sourceSets", "afterEvaluate");

    /**
     * Préfixes hors périmètre documenté, NEUTRES (constat F1 : INFO).
     */
    private static final List<String> OUT_OF_SCOPE_PREFIXES = List.of(
            "rootProject.", "ext.", "project.");

    /**
     * Préfixes qui peuvent changer les sorties du build (constat F1 : WARN).
     */
    private static final List<String> OUTPUT_CHANGING_PREFIXES = List.of(
            "tasks.", "sourceSets.");

    /**
     * Blocs du bloc ANDROID hors périmètre documenté, NEUTRES (constat F1 : INFO).
     */
    private static final Set<String> ANDROID_BLOCKS_OUT_OF_SCOPE = Set.of(
            "sourceSets", "splits", "externalNativeBuild", "testOptions", "lint",
            "lintOptions", "dexOptions", "installationOptions", "adbOptions",
            "androidResources", "buildOutputs");

    /**
     * Blocs du bloc ANDROID qui peuvent changer les SORTIES (constat F1 : WARN) —
     * {@code viewBinding} est l'ancienne forme AGP 4.x ({@code viewBinding {
     * enabled = true }}) : sans sa lecture, la compilation échoue sur un
     * {@code cannot find symbol} sans cause visible.
     */
    private static final Set<String> ANDROID_BLOCKS_CHANGING_OUTPUTS = Set.of(
            "signingConfigs", "packaging", "packagingOptions", "composeOptions");

    /**
     * Plugins PRIS EN CHARGE (constat F3 du rapport d'analyse) : appliqués ou
     * lus avec effet sous Forge. Tout autre plugin est signalé — jamais accepté
     * en silence. Les plugins compilateur serialization et parcelize y
     * entrent au chantier 10 (activation par DÉCLARATION, jars livrés).
     */
    private static final Set<String> PLUGINS_SUPPORTED = Set.of(
            "com.android.application", "com.android.library",
            "org.jetbrains.kotlin.android", "org.jetbrains.kotlin.jvm",
            "org.jetbrains.kotlin.plugin.compose",
            "org.jetbrains.kotlin.plugin.serialization",
            "org.jetbrains.kotlin.plugin.parcelize",
            "kotlin-parcelize",
            "com.google.devtools.ksp",
            "com.google.dagger.hilt.android",
            "java", "java-library", "application");

    /**
     * Plugins qui GÉNÈRENT DU CODE (constat F3) : sans eux, la compilation ou
     * l'exécution ÉCHOUE — l'import REFUSE plutôt que de promettre un build
     * qui ne peut pas tenir. Les plugins serialization et parcelize en sont
     * SORTIS au chantier 10 : leurs jars compilateurs sont LIVRÉS (registre
     * KotlinCompilerPlugins, activation par déclaration).
     */
    private static final java.util.Map<String, String> PLUGINS_GENERATING_CODE =
            java.util.Map.of(
                    "androidx.navigation.safeargs",
                            "les classes Directions/Args de la navigation ne seront pas"
                                    + " générées — la compilation échouera sur ces symboles",
                    "androidx.navigation.safeargs.kotlin",
                            "les classes Directions/Args de la navigation ne seront pas"
                                    + " générées — la compilation échouera sur ces symboles",
                    "com.google.gms.google-services",
                            "les ressources Firebase ne seront pas générées depuis"
                                    + " google-services.json — Firebase échouera à"
                                    + " l'exécution");

    /** Mots-clés du langage : bruit d'expression, jamais des constructions Gradle. */
    private static final Set<String> LANGUAGE_KEYWORDS = Set.of(
            "as", "is", "in", "new", "instanceof", "assert", "return", "throw",
            "import", "package", "static", "final", "public", "private", "protected",
            "override", "open", "lateinit", "by", "get", "set", "else", "try",
            "catch", "finally");

    /** Constructions de contrôle : JAMAIS évaluées (D-24) — signalées localisées. */
    private static final Set<String> CONTROL_CONSTRUCTS = Set.of(
            "if", "for", "while", "switch", "when", "try");

    private final Path root;
    private final ImportReport report = new ImportReport();
    private final Set<String> repositories = new LinkedHashSet<>();
    private final GradleProperties properties = new GradleProperties();
    private VersionCatalog catalog;

    /**
     * Tâches personnalisées détectées (constat F2) : nom → type déclaré — une
     * ligne WARN dédiée par tâche à la fin de l'import, avec QUI en dépend
     * (l'accroche au build, ex. {@code preBuild.dependsOn(copyRes)}).
     */
    private final Map<String, String> customTasks = new LinkedHashMap<>();

    /** L'accroche d'une tâche personnalisée : nom → tâches de cycle de vie qui en dépendent. */
    private final Map<String, Set<String>> hooksOfCustomTask = new LinkedHashMap<>();

    /** Le fichier où une tâche personnalisée est déclarée (rendu du WARN). */
    private final Map<String, String> fileOfCustomTask = new LinkedHashMap<>();

    /** La position d'une tâche personnalisée (rendu du WARN). */
    private final Map<String, int[]> positionOfCustomTask = new LinkedHashMap<>();

    /**
     * Le nom du projet lu de {@code rootProject.name} (mission « parler
     * Gradle », D-44) : lu, plus JAMAIS « hors périmètre, ignorée » — le nom
     * voyage dans le rapport d'import (les rapports projects/properties
     * l'affichent).
     */
    private String projectName;

    private GradleModelBuilder(Path root) {
        this.root = root;
    }

    /**
     * Prépare le constructeur pour une racine de projet Gradle.
     *
     * @param projectRoot la racine (contient {@code settings.gradle[.kts]}).
     * @return le constructeur.
     */
    public static GradleModelBuilder on(Path projectRoot) {
        return new GradleModelBuilder(projectRoot);
    }

    /**
     * Le rapport d'import (entrées localisées).
     *
     * @return le rapport.
     */
    public ImportReport report() {
        return report;
    }

    /**
     * Construit le modèle : réglages, build racine, scripts des modules.
     *
     * @return le modèle validé.
     * @throws ModelException sans réglages, sans module inclus, ou modèle invalide.
     */
    /**
     * Le nom du projet lu de {@code rootProject.name} (null si absent).
     *
     * @return le nom du projet, ou null.
     */
    public String projectName() {
        return projectName;
    }

    public ForgeModel build() {
        Path settings = firstExisting(root, SETTINGS_FILES);
        if (settings == null) {
            throw new ModelException("Aucun settings.gradle dans " + root
                    + " : ce n'est pas un projet Gradle");
        }
        List<GradleScriptParser.Node> settingsNodes = parseScript(settings, null);
        // Lot L2 : les valeurs interpolées se résolvent — gradle.properties,
        // ext { } / extra { }, val/def des scripts ; le catalogue
        // gradle/libs.versions.toml sert les alias libs.*.
        properties.loadPropertiesFile(root);
        properties.collectScript(settingsNodes);
        catalog = VersionCatalog.load(root).orElse(null);
        Set<String> moduleNames = new LinkedHashSet<>();
        for (GradleScriptParser.Node node : settingsNodes) {
            if (node instanceof GradleScriptParser.Call call && call.name().equals("include")) {
                for (GradleScriptParser.Arg arg : call.args()) {
                    if (arg instanceof GradleScriptParser.StringArg inclusion) {
                        moduleNames.add(stripColon(inclusion.value()));
                    } else {
                        report.warn(settingsName(settings), call.line(), call.column(),
                                "include non compris, ignoré : " + render(arg));
                    }
                }
                continue;
            }
            visitSettingsStatement(settings, settingsName(settings), node);
        }
        if (moduleNames.isEmpty()) {
            throw new ModelException("settings.gradle n'inclut aucun module");
        }

        // Dépôts du build racine (réplique de la sémantique de repli de Gradle).
        Path rootBuild = firstExisting(root, "build.gradle", "build.gradle.kts");
        if (rootBuild != null) {
            String rootName = scriptName(rootBuild);
            List<GradleScriptParser.Node> rootNodes = parseScript(rootBuild, null);
            properties.collectScript(rootNodes);
            for (GradleScriptParser.Node node : rootNodes) {
                if (node instanceof GradleScriptParser.Block block
                        && block.name().equals("repositories")) {
                    readRepositories(block, rootName);
                } else if (node instanceof GradleScriptParser.Block block
                        && (block.name().equals("allprojects")
                        || block.name().equals("subprojects"))) {
                    // Banc de fidélité (chantier 5, corpus — markor) : le style
                    // Gradle CLASSIQUE déclare les dépôts dans
                    // allprojects { repositories { … } } — sans cette lecture,
                    // « Aucun dépôt déclaré » tuait le build avant toute tâche.
                    // Sémantique Gradle : ces dépôts s'appliquent à tous les
                    // modules — exactement ceux du script racine pour Forge.
                    // Le RESTE du bloc (tasks.matching…) reste signalé au
                    // rapport, comme avant.
                    for (GradleScriptParser.Node child : block.children()) {
                        if (child instanceof GradleScriptParser.Block repositories
                                && repositories.name().equals("repositories")) {
                            readRepositories(repositories, rootName);
                            report.info(rootName, block.line(), block.column(),
                                    "dépôts de « " + block.name()
                                            + " » importés (s'appliquent à tous"
                                            + " les modules)");
                        } else {
                            visitOutOfScopeStatement(child, rootName);
                        }
                    }
                } else {
                    visitOutOfScopeStatement(node, rootName);
                }
            }
        }

        List<ForgeModule> modules = new ArrayList<>();
        for (String name : moduleNames) {
            modules.add(readModule(name));
        }
        reportCustomTasks();
        return new ForgeModel(ForgeModel.CURRENT_MODEL_VERSION,
                new ArrayList<>(repositories), modules);
    }

    /**
     * La passe finale des tâches personnalisées (constat F2) : une ligne WARN
     * par tâche, avec son nom, son type et CE QUI EN DÉPEND — un projet qui
     * génère des sources, copie des assets ou écrit un fichier de version
     * avant le build produit un APK DIFFÉRENT, et l'import le DIT au lieu du
     * WARN générique d'avant.
     */
    private void reportCustomTasks() {
        for (Map.Entry<String, String> task : customTasks.entrySet()) {
            String name = task.getKey();
            String file = fileOfCustomTask.getOrDefault(name, "");
            int[] position = positionOfCustomTask.getOrDefault(name, new int[] {0, 0});
            Set<String> hooks = hooksOfCustomTask.getOrDefault(name, Set.of());
            String type = task.getValue() == null ? "?" : task.getValue();
            String dependence = hooks.isEmpty()
                    ? "aucune tâche du build n'en dépend"
                    : String.join(", ", hooks) + " en dépend";
            report.warn(file, position[0], position[1],
                    "tâche personnalisée « " + name + " » (" + type
                            + ") non exécutée — " + dependence
                            + " ; les sorties peuvent différer de Gradle");
        }
    }

    /**
     * Une déclaration de tâche personnalisée (constat F2) :
     * {@code tasks.register('copyRes', Copy) { … }},
     * {@code task copyRes(type: Copy) { … }} — nom et type extraits quand ils
     * sont statiques, l'accroche recherchée dans les dépendances lues.
     */
    private void visitTaskDeclaration(GradleScriptParser.Node node, String name,
                                      String fileName, int line, int column) {
        List<GradleScriptParser.Arg> args = node instanceof GradleScriptParser.Block block
                ? block.args() : statementArgs(node);
        String taskName = null;
        String type = null;
        for (GradleScriptParser.Arg arg : args) {
            if (taskName == null && arg instanceof GradleScriptParser.StringArg string) {
                taskName = string.value();
                continue;
            }
            if (taskName != null && type == null
                    && arg instanceof GradleScriptParser.IdentArg ident
                    && Character.isUpperCase(ident.name().charAt(0))) {
                type = ident.name();
            }
            if (arg instanceof GradleScriptParser.MapArg map
                    && map.entries().containsKey("type")
                    && map.entries().get("type") instanceof GradleScriptParser.IdentArg typeArg) {
                type = typeArg.name();
            }
        }
        // Groovy : task copyRes(type: Copy) — le NOM peut être le nom d'appel.
        if (taskName == null && "task".equals(name)) {
            taskName = null; // tâche anonyme ou forme non lue : le WARN générique suit.
        }
        if (taskName == null) {
            report.warn(fileName, line, column,
                    "déclaration de tâche non exécutée (nom non lisible) : "
                            + render(node));
            return;
        }
        if (customTasks.putIfAbsent(taskName, type) == null) {
            fileOfCustomTask.put(taskName, fileName);
            positionOfCustomTask.put(taskName, new int[] {line, column});
        }
        // Les dependsOn DANS la configuration de la tâche : vers d'autres tâches
        // personnalisées — la chaîne se raccorde au cycle de vie plus tard.
        if (node instanceof GradleScriptParser.Block block) {
            hooksOfBlock(block, taskName, fileName);
        }
    }

    /**
     * Les accroches d'un bloc de configuration : {@code dependsOn('x')} rend la
     * tâche courante dépendante de x — enregistrée comme accroche de x vers la
     * tâche courante (le sens du message : « x est attendue par … »).
     */
    private void hooksOfBlock(GradleScriptParser.Block block, String taskCurrent,
                              String fileName) {
        for (GradleScriptParser.Node child : block.children()) {
            if (child instanceof GradleScriptParser.Call call
                    && call.name().equals("dependsOn")) {
                for (GradleScriptParser.Arg arg : call.args()) {
                    String target = stringValue(arg);
                    if (target != null && customTasks.containsKey(target)) {
                        hooksOfCustomTask.computeIfAbsent(target,
                                k -> new LinkedHashSet<>()).add(taskCurrent);
                    }
                }
            }
        }
    }

    // ---- Réglages -------------------------------------------------------------

    /** Un statement du settings : include est traité ailleurs, le reste est trié. */
    private void visitSettingsStatement(Path settings, String fileName,
                                        GradleScriptParser.Node node) {
        if (node instanceof GradleScriptParser.Block block) {
            if (block.name().equals("dependencyResolutionManagement")) {
                // F-4 : les dépôts de la forme Gradle 7+ ; repositoriesMode et le
                // reste restent hors périmètre (documentés).
                for (GradleScriptParser.Node child : block.children()) {
                    if (child instanceof GradleScriptParser.Block repositories
                            && repositories.name().equals("repositories")) {
                        readRepositories(repositories, fileName);
                    } else {
                        visitOutOfScopeStatement(child, fileName);
                    }
                }
                return;
            }
            if (block.name().equals("pluginManagement")) {
                // Dépôts de PLUGINS, jamais résolus par Forge : hors périmètre.
                report.info(fileName, block.line(), block.column(),
                        "pluginManagement ignoré (dépôts de plugins hors périmètre)");
                return;
            }
        }
        visitOutOfScopeStatement(node, fileName);
    }

    // ---- Modules ---------------------------------------------------------------

    /** Lit le script d'un module (répertoire traduit du nom Gradle, F-5). */
    private ForgeModule readModule(String name) {
        Path script = firstExisting(root.resolve(ProjectLayout.toModuleDirectory(name)),
                "build.gradle", "build.gradle.kts");
        if (script == null) {
            report.warn(name, 0, 0,
                    "module " + name + " : aucun build.gradle, module java-library "
                            + "vide supposé");
            return new ForgeModule(name, ModuleType.JAVA_LIBRARY,
                    ForgeModule.DEFAULT_JAVA_RELEASE,
                    List.of("src/main/java"), List.of("src/main/resources"),
                    List.of(), java.util.Optional.empty());
        }
        String fileName = scriptName(script);
        List<GradleScriptParser.Node> nodes = parseScript(script, name);
        // Lot L2 : les valeurs locales du module (ext, val, def) complètent les
        // propriétés du projet — périmètre simplifié documenté.
        properties.collectScript(nodes);
        Set<String> plugins = new LinkedHashSet<>();
        List<ModuleDependency> dependencies = new ArrayList<>();
        List<ModuleDependency> testDependencies = new ArrayList<>();
        // Processeurs d'annotations (v0.4.3, KSP en v0.4.4) :
        // annotationProcessor → exécutés à la compilation Java (ECJ apt) ;
        // ksp → exécutés à la tâche <module>:kspKotlin (frontal autonome KSP2) ;
        // kapt → lus, portés au modèle, jamais exécutés (mur honnête — voir
        // AnnotationProcessing : KSP est le chemin Kotlin exécuté).
        List<String> annotationProcessors = new ArrayList<>();
        List<String> kaptProcessors = new ArrayList<>();
        List<String> kspProcessors = new ArrayList<>();
        // Constat F7 : les options ksp { arg("clef", "valeur") } statiques —
        // room.schemaLocation, room.generateKotlin… rejoignent la tâche kspKotlin.
        Map<String, String> kspOptions = new LinkedHashMap<>();
        // Sources par convention, remplaçables par un bloc sourceSets explicite (L3).
        // Le langage est pré-scanné (les plugins précèdent toujours sourceSets
        // dans les scripts réels) : les conventions sont justes dès la boucle —
        // un module Kotlin vit en src/main/kotlin PUIS src/main/java (convention
        // du codec, v0.2.9), un module Java en src/main/java.
        List<String> mainSources = new ArrayList<>(
                ForgeModule.LANGUAGE_KOTLIN.equals(languagePresumed(nodes))
                        ? List.of("src/main/kotlin", "src/main/java")
                        : List.of("src/main/java"));
        List<String> sourcesOfTest = new ArrayList<>(testSourcesOf(languagePresumed(nodes)));
        // Plusieurs blocs android { } dans un même script (réels : le dépôt
        // Forge en a trois) : Gradle les FUSIONNE — l'import fait pareil.
        List<GradleScriptParser.Block> androidBlocks = new ArrayList<>();
        int javaRelease = ForgeModule.DEFAULT_JAVA_RELEASE;
        for (GradleScriptParser.Node node : nodes) {
            if (node instanceof GradleScriptParser.Block block) {
                switch (block.name()) {
                    case "plugins" -> plugins.addAll(readPlugins(block, fileName));
                    case "repositories" -> readRepositories(block, fileName);
                    case "dependencies" -> readDependencies(block, fileName,
                            dependencies, testDependencies, annotationProcessors,
                            kaptProcessors, kspProcessors);
                    case "android" -> androidBlocks.add(block);
                    case "java", "compileOptions" -> javaRelease = readCompatibilityBlock(
                            javaRelease, block, fileName);
                    case "sourceSets" ->
                            readSourceSets(block, fileName, mainSources, sourcesOfTest);
                    case "ksp" -> readKspOptions(block, fileName, kspOptions);
                    default -> visitOutOfScopeStatement(node, fileName);
                }
                continue;
            }
            if (node instanceof GradleScriptParser.Call call
                    && call.name().equals("repositories")) {
                readRepositoriesCall(call, fileName);
                continue;
            }
            visitOutOfScopeStatement(node, fileName);
        }
        String language = ForgeModule.LANGUAGE_JAVA;
        for (String plugin : plugins) {
            if (plugin.startsWith("org.jetbrains.kotlin.multiplatform")) {
                report.warn(fileName, 0, 0,
                        "module " + name + " : Kotlin Multiplatform non livré — import "
                                + "best-effort comme un module Kotlin (ensembles de "
                                + "sources non reconnus)");
                language = ForgeModule.LANGUAGE_KOTLIN;
            } else if (plugin.startsWith("org.jetbrains.kotlin.")) {
                language = ForgeModule.LANGUAGE_KOTLIN;
            }
        }
        if (plugins.contains("com.android.application")
                || plugins.contains("com.android.library")) {
            AndroidFacet android = androidBlocks.isEmpty() ? null
                    : readAndroidFacet(androidBlocks, fileName, name);
            return androidModule(name, plugins.contains("com.android.application"),
                    language, javaRelease, dependencies, android, script, fileName,
                    sourcesOfTest, testDependencies, annotationProcessors,
                    kaptProcessors, kspProcessors, kspOptions,
                    declaredCompilerPlugins(plugins));
        }
        return new ForgeModule(name, ModuleType.JAVA_LIBRARY, javaRelease,
                List.copyOf(mainSources), List.of("src/main/resources"),
                dependencies, java.util.Optional.empty(), language,
                List.copyOf(sourcesOfTest), List.of("src/test/resources"),
                testDependencies, List.copyOf(annotationProcessors),
                List.copyOf(kaptProcessors), List.copyOf(kspProcessors),
                Map.copyOf(kspOptions), declaredCompilerPlugins(plugins));
    }

    /**
     * Les options du bloc {@code ksp { arg("clef", "valeur") }} (constat F7) :
     * les paires STATIQUES rejoignent la tâche {@code <module>:kspKotlin} —
     * Room y lit son {@code room.schemaLocation}. Les autres énoncés du bloc
     * ({@code kspTest { } }, dynamic properties…) sont signalés.
     */
    private void readKspOptions(GradleScriptParser.Block block, String fileName,
                                Map<String, String> kspOptions) {
        for (GradleScriptParser.Node child : block.children()) {
            if (child instanceof GradleScriptParser.Call call
                    && call.name().equals("arg") && call.args().size() == 2) {
                String key = stringValue(call.args().get(0));
                String value = stringValue(call.args().get(1));
                if (value == null) {
                    value = propertyString(call.args());
                }
                if (key != null && value != null) {
                    kspOptions.put(key, value);
                    continue;
                }
            }
            report.warn(fileName, childLine(child), childColumn(child),
                    "énoncé ksp non compris (seuls arg(\"clef\", \"valeur\")"
                            + " statiques sont lus) : " + render(child));
        }
    }

    /**
     * Les sources de test du module (convention du langage — L3).
     */
    private static List<String> testSourcesOf(String language) {
        return ForgeModule.LANGUAGE_KOTLIN.equals(language)
                ? List.of("src/test/kotlin", "src/test/java")
                : List.of("src/test/java");
    }

    /** Le langage présumé du module (pré-analyse des plugins, pour les conventions). */
    private String languagePresumed(List<GradleScriptParser.Node> nodes) {
        for (GradleScriptParser.Node node : nodes) {
            if (node instanceof GradleScriptParser.Block block
                    && block.name().equals("plugins")) {
                for (GradleScriptParser.Node child : block.children()) {
                    if (child instanceof GradleScriptParser.Call call
                            && call.name().equals("id") && !call.args().isEmpty()
                            && call.args().get(0) instanceof GradleScriptParser.StringArg id
                            && id.value().startsWith("org.jetbrains.kotlin.")) {
                        return ForgeModule.LANGUAGE_KOTLIN;
                    }
                    if (child instanceof GradleScriptParser.Call call
                            && call.name().equals("kotlin") && !call.args().isEmpty()
                            && call.args().get(0) instanceof GradleScriptParser.StringArg target) {
                        return ForgeModule.LANGUAGE_KOTLIN;
                    }
                    // Chantier 10 : l'ALIAS du catalogue peut porter le plugin
                    // Kotlin (alias(libs.plugins.kotlin.jvm) — le style du
                    // catalogue, maintenant que serialization et parcelize
                    // s'y déclarent aussi) : le résoudre, sinon la
                    // présomption verrait Java et les sources src/main/kotlin
                    // resteraient invisibles.
                    if (child instanceof GradleScriptParser.Call call
                            && call.name().equals("alias") && !call.args().isEmpty()
                            && call.args().get(0) instanceof GradleScriptParser.IdentArg ident
                            && ident.name().startsWith("libs.plugins.")
                            && catalog != null) {
                        String plugin = catalog.plugin(
                                ident.name().substring("libs.plugins.".length()))
                                .map(VersionCatalog.Plugin::id).orElse("");
                        if (plugin.startsWith("org.jetbrains.kotlin.")) {
                            return ForgeModule.LANGUAGE_KOTLIN;
                        }
                    }
                }
            }
        }
        return ForgeModule.LANGUAGE_JAVA;
    }

    /** Les plugins déclarés : id('x'), id("x"), alias(libs.plugins.x), kotlin("android"). */
    private Set<String> readPlugins(GradleScriptParser.Block block, String fileName) {
        Set<String> plugins = new LinkedHashSet<>();
        for (GradleScriptParser.Node child : block.children()) {
            if (child instanceof GradleScriptParser.Call call) {
                if (call.name().equals("id") && !call.args().isEmpty()
                        && call.args().get(0) instanceof GradleScriptParser.StringArg id) {
                    classifyPlugin(id.value(), fileName, call.line(), call.column());
                    plugins.add(id.value());
                    continue;
                }
                // id('x') version 'y' : la VERSION suit l'identifiant lu — le
                // numéro est l'affaire de Gradle (Forge lit l'identifiant),
                // rien à signaler. Sans cette tolérance, chaque déclaration
                // versionnée des projets réels criait au plugin méconnu (vu
                // au chantier 10 : serialization et parcelize s'y déclarent
                // avec leur version verrouillée sur le compilateur).
                if (call.name().equals("version")) {
                    continue;
                }
                // kotlin("android") ≡ id("org.jetbrains.kotlin.android").
                if (call.name().equals("kotlin") && !call.args().isEmpty()
                        && call.args().get(0) instanceof GradleScriptParser.StringArg target) {
                    classifyPlugin("org.jetbrains.kotlin." + target.value(),
                            fileName, call.line(), call.column());
                    plugins.add("org.jetbrains.kotlin." + target.value());
                    continue;
                }
                if (call.name().equals("alias")) {
                    resolveAlias(call, plugins, fileName);
                    continue;
                }
                // id('x') apply false — l'idiome de déclaration sans
                // application : le plugin est lu par l'id qui PRÉCÈDE (sa
                // version est résolue à la racine), le « apply false » ne
                // fait que ne PAS l'appliquer ici. Rien à signaler (le
                // dépôt lui-même s'importe proprement — ImportGradleTest).
                if (call.name().equals("apply") && call.args().size() == 1
                        && call.args().get(0) instanceof GradleScriptParser.IdentArg ident
                        && "false".equals(ident.name())) {
                    continue;
                }
            }
            report.warn(fileName, childLine(child), childColumn(child),
                    "plugin non reconnu, ignoré : " + render(child));
        }
        return plugins;
    }

    /**
     * Classe un plugin déclaré (constat F3) : pris en charge (silence),
     * générateur de code (REFUS de l'import — le build ne peut pas tenir),
     * kapt (WARN dédié — les kapt(…) sont déjà signalés), sinon WARN — le
     * plugin n'a AUCUN effet sous Forge, l'import le dit au lieu de se taire.
     * Kotlin Multiplatform garde son signalement best-effort dédié (plus bas,
     * avec le choix du langage).
     */
    private void classifyPlugin(String id, String fileName, int line, int column) {
        jo.forge.engine.pipeline.java.KotlinCompilerPlugins livré =
                jo.forge.engine.pipeline.java.KotlinCompilerPlugins.ofDeclared(id);
        if (livré != null && livré != jo.forge.engine.pipeline.java.KotlinCompilerPlugins.COMPOSE) {
            // Chantier 10 : plugin compilateur LIVRÉ, activation par
            // DÉCLARATION — dit en INFO, jamais muet (règle 0.3).
            report.info(fileName, line, column,
                    "plugin " + id + " pris en charge : le plugin compilateur "
                            + livré.idGradle() + " est livré avec le moteur"
                            + " (chantier 10)");
            return;
        }
        if (PLUGINS_SUPPORTED.contains(id)
                || id.startsWith("org.jetbrains.kotlin.multiplatform")) {
            return;
        }
        String breakage = PLUGINS_GENERATING_CODE.get(id);
        if (breakage != null) {
            throw new ModelException("plugin " + id + " non pris en charge : "
                    + breakage + " (supprimez-le ou migrez — l'import refuse un build"
                    + " qui ne peut pas tenir ; script " + fileName + ":" + line + ")");
        }
        if ("kotlin-kapt".equals(id) || "org.jetbrains.kotlin.kapt".equals(id)) {
            report.warn(fileName, line, column,
                    "plugin " + id + " non pris en charge : kapt n'est pas livrable sous"
                            + " Forge (KSP est le chemin exécuté — les kapt(…) sont"
                            + " signalés séparément)");
            return;
        }
        report.warn(fileName, line, column,
                "plugin " + id + " non pris en charge — aucun effet sous Forge :"
                        + " le build peut différer de Gradle");
    }

    /**
     * Les dépôts : {@code google()} et {@code mavenCentral()} sont importés ;
     * {@code maven { url '…' }} l'est AUSSI depuis le banc de fidélité
     * (chantier 5 — le corpus a mesuré le besoin : jitpack.io et
     * maven.google.com en URL explicite sont un style répandu, et le MODÈLE
     * porte déjà des dépôts arbitraires — {@code forge.json} les accepte
     * depuis l'origine) ; le reste (ivy, dépôts à identifiants…) est signalé.
     */
    private void readRepositories(GradleScriptParser.Block block, String fileName) {
        for (GradleScriptParser.Node child : block.children()) {
            if (child instanceof GradleScriptParser.Call call) {
                if (call.name().equals("google") && call.args().isEmpty()) {
                    repositories.add(GOOGLE_MAVEN);
                    continue;
                }
                if (call.name().equals("mavenCentral") && call.args().isEmpty()) {
                    repositories.add(MAVEN_CENTRAL);
                    continue;
                }
                if (call.name().equals("mavenLocal")) {
                    report.warn(fileName, call.line(), call.column(),
                            "mavenLocal non importé (le moteur a sa réplique locale)");
                    continue;
                }
            }
            if (child instanceof GradleScriptParser.Block blockMaven
                    && blockMaven.name().equals("maven")) {
                String url = findUrl(blockMaven);
                if (url != null) {
                    // Chantier 5 : un dépôt Maven à URL EXPLICITE rejoint le
                    // modèle tel quel — la résolution sait faire, l'import
                    // n'avait aucune raison de le refuser.
                    repositories.add(url);
                    report.info(fileName, blockMaven.line(), blockMaven.column(),
                            "dépôt maven importé : " + url);
                    continue;
                }
                report.warn(fileName, blockMaven.line(), blockMaven.column(),
                        "dépôt maven sans URL lisible, ignoré"
                                + " : dépôts personnalisés hors périmètre");
                continue;
            }
            if (child instanceof GradleScriptParser.Block blockIvy
                    && blockIvy.name().equals("ivy")) {
                String url = findUrl(blockIvy);
                report.warn(fileName, blockIvy.line(), blockIvy.column(),
                        "dépôt ivy non reconnu, ignoré"
                                + (url == null ? "" : " (URL " + url + ")")
                                + " : dépôts personnalisés hors périmètre");
                continue;
            }
            report.warn(fileName, childLine(child), childColumn(child),
                    "dépôt non reconnu, ignoré : " + render(child));
        }
    }

    /** Dépôts sans bloc : repositories google() d'une seule ligne. */
    private void readRepositoriesCall(GradleScriptParser.Call call, String fileName) {
        report.warn(fileName, call.line(), call.column(),
                "dépôt non reconnu, ignoré : " + render(call));
    }

    /** Cherche un {@code url '…'} dans un bloc de dépôt (pour le message). */
    private static String findUrl(GradleScriptParser.Block block) {
        for (GradleScriptParser.Node child : block.children()) {
            if (child instanceof GradleScriptParser.Assign assign
                    && assign.key().equals("url")
                    && assign.value() instanceof GradleScriptParser.StringArg url) {
                return url.value();
            }
            if (child instanceof GradleScriptParser.Call call && call.name().equals("url")
                    && !call.args().isEmpty()
                    && call.args().get(0) instanceof GradleScriptParser.StringArg url) {
                return url.value();
            }
        }
        return null;
    }

    /** Les dépendances d'un module : enfants DIRECTS du bloc dependencies. */
    private void readDependencies(GradleScriptParser.Block block, String fileName,
                                   List<ModuleDependency> dependencies,
                                   List<ModuleDependency> testDependencies,
                                   List<String> annotationProcessors,
                                   List<String> kaptProcessors,
                                   List<String> kspProcessors) {
        for (GradleScriptParser.Node child : block.children()) {
            if (child instanceof GradleScriptParser.Call call) {
                if (SCOPES.contains(call.name())) {
                    ModuleDependency dependency = readDependency(call, fileName);
                    if (dependency != null) {
                        dependencies.add(dependency);
                    }
                    continue;
                }
                // Lot L3 : le source set de test existe — testImplementation et
                // sœurs deviennent des dépendances DE TEST, plus jamais ignorées
                // (le constat F-6 est fermé). Les avertissements de l'intérieur
                // citent le nom ORIGINEL (testImplementation), pas le nom amputé.
                if (TEST_SCOPES.contains(call.name())) {
                    // Correctif v0.4.2 : l'amputation du préfixe « test » doit
                    // recaser l'initiale (testRuntimeOnly → runtimeOnly, pas
                    // RuntimeOnly) — la portée tombait sinon au défaut
                    // implementation (testRuntimeOnly lu comme implementation,
                    // constaté par l'exemple kotlin-dsl).
                    String nameStripped = call.name().substring("test".length());
                    nameStripped = Character.toLowerCase(nameStripped.charAt(0))
                            + nameStripped.substring(1);
                    GradleScriptParser.Call callTest = new GradleScriptParser.Call(
                            nameStripped, call.args(),
                            call.line(), call.column());
                    ModuleDependency dependency = readDependency(callTest, fileName,
                            render(child));
                    if (dependency != null) {
                        testDependencies.add(dependency);
                    }
                    continue;
                }
                // v0.4.3→v0.4.4 : processeurs d'annotations. annotationProcessor
                // s'exécute vraiment à la compilation Java du module (ECJ apt).
                // ksp s'exécute aussi (v0.4.4, tâche <module>:kspKotlin). kapt,
                // lui, reste LU et PORTÉ au modèle mais jamais exécuté — la
                // compilation du module échoue d'un diagnostic honnête, jamais
                // d'un mur de références non résolues (avant : « dépendance non
                // reconnue, ignorée », et l'échec revenait trois tâches plus tard).
                if ("annotationProcessor".equals(call.name())) {
                    String coordinate = processorOf(call, fileName, render(child));
                    if (coordinate != null) {
                        annotationProcessors.add(coordinate);
                        report.info(fileName, call.line(), call.column(),
                                "processeur d'annotations lu : " + coordinate
                                        + " (exécuté à la compilation Java du module)");
                    }
                    continue;
                }
                if ("testAnnotationProcessor".equals(call.name())) {
                    report.warn(fileName, call.line(), call.column(),
                            "testAnnotationProcessor n'est pas exécuté (pas d'apt au"
                                    + " source set de test — limite documentée) : "
                                    + render(child));
                    continue;
                }
                // ksp(...) (v0.4.4) : le processeur S'EXÉCUTE — tâche
                // <module>:kspKotlin, frontal autonome KSP2. Les variantes de
                // test (kspTest, kspAndroidTest) restent signalées, non
                // exécutées (aucun source set de test générateur livré).
                if ("ksp".equals(call.name())) {
                    String coordinate = processorOf(call, fileName, render(child));
                    if (coordinate != null) {
                        kspProcessors.add(coordinate);
                        report.info(fileName, call.line(), call.column(),
                                "processeur KSP lu : " + coordinate
                                        + " (exécuté à la tâche kspKotlin du module)");
                    }
                    continue;
                }
                if (call.name().startsWith("ksp")) {
                    String coordinate = processorOf(call, fileName, render(child));
                    if (coordinate != null) {
                        report.warn(fileName, call.line(), call.column(),
                                call.name() + " n'est pas exécuté (pas de génération"
                                        + " KSP au source set de test — limite"
                                        + " documentée) : " + coordinate);
                    }
                    continue;
                }
                if (call.name().startsWith("kapt")) {
                    String coordinate = processorOf(call, fileName, render(child));
                    if (coordinate != null) {
                        kaptProcessors.add(coordinate);
                        report.warn(fileName, call.line(), call.column(),
                                call.name() + " lu mais jamais exécuté — kapt"
                                        + " exige le frontal javac et sa génération de"
                                        + " stubs, non livrable ici : " + coordinate
                                        + " ; la compilation du module échouera"
                                        + " d'un diagnostic honnête — déclarez le"
                                        + " processeur en ksp(...) (le chemin KSP"
                                        + " s'exécute, lui) ou voir"
                                        + " docs/limites-et-suite.md");
                    }
                    continue;
                }
                // Configurations propres (kotlinCompiler, composeCompiler) et
                // dépendances de formes inconnues : signalées, jamais perdues.
                report.warn(fileName, call.line(), call.column(),
                        "dépendance non reconnue, ignorée : " + render(child));
                continue;
            }
            if (child instanceof GradleScriptParser.Block underBlock) {
                report.warn(fileName, underBlock.line(), underBlock.column(),
                        "sous-bloc non importé : " + underBlock.name());
                continue;
            }
            if (child instanceof GradleScriptParser.Unknown) {
                continue; // déjà signalé par l'analyseur, localisé
            }
            report.warn(fileName, childLine(child), childColumn(child),
                    "dépendance non reconnue, ignorée : " + render(child));
        }
    }

    /**
     * La coordonnée d'un processeur d'annotations ({@code annotationProcessor},
     * {@code kapt}, {@code ksp}). Formes comprises : {@code 'g:a:v'},
     * {@code ("g:a:v")}, {@code group:/name:/version:} et les alias du catalogue
     * de versions ({@code libs.room}). Le nom du processeur n'est pas résolu
     * autrement — c'est une coordonnée Maven, pas une dépendance Gradle.
     */
    private String processorOf(GradleScriptParser.Call call, String fileName,
                                 String display) {
        if (call.args().isEmpty()) {
            report.warn(fileName, call.line(), call.column(),
                    "processeur sans argument, ignoré : " + display);
            return null;
        }
        GradleScriptParser.Arg arg = call.args().get(0);
        if (arg instanceof GradleScriptParser.StringArg coordinate) {
            String resolved = properties.resolve(coordinate.value());
            if (resolved == null) {
                resolved = coordinate.value();
            }
            String[] parts = resolved.split(":");
            if (parts.length == 3 && !parts[0].isBlank() && !parts[1].isBlank()
                    && !parts[2].isBlank()) {
                return resolved;
            }
            report.warn(fileName, call.line(), call.column(),
                    "processeur non reconnu, ignoré : " + display);
            return null;
        }
        if (arg instanceof GradleScriptParser.IdentArg ident
                && ident.name().startsWith("libs.")) {
            String accessor = ident.name().substring("libs.".length());
            if (catalog == null) {
                report.warn(fileName, call.line(), call.column(),
                        "processeur par catalogue non résolu (pas de"
                                + " gradle/libs.versions.toml) : " + display);
                return null;
            }
            return catalog.library(accessor).map(library -> {
                if (library.version() == null) {
                    report.warn(fileName, call.line(), call.column(),
                            "version manquante pour l'alias libs." + accessor
                                    + " — ajoutez-la au catalogue");
                    return null;
                }
                return library.group() + ":" + library.artifact() + ":"
                        + library.version();
            }).orElseGet(() -> {
                report.warn(fileName, call.line(), call.column(),
                        "alias de catalogue inconnu : libs." + accessor
                                + " (connus : " + catalog.libraryAliases() + ")");
                return null;
            });
        }
        if (arg instanceof GradleScriptParser.MapArg named) {
            String group = stringValue(named.entries().get("group"));
            String name = stringValue(named.entries().get("name"));
            String version = stringValue(named.entries().get("version"));
            if (group != null && name != null && version != null) {
                return group + ":" + name + ":" + version;
            }
        }
        report.warn(fileName, call.line(), call.column(),
                "processeur non reconnu, ignoré : " + display);
        return null;
    }

    /**
     * Un bloc {@code sourceSets { main { java.srcDirs … } test { … } }} (L3,
     * déclaratif simple) : {@code srcDirs} AJOUTE aux conventions,
     * {@code setSrcDirs} les REMPLACE — les valeurs sont des chaînes ou des
     * listes, l'ensemble hors main/test est noté hors périmètre.
     */
    private void readSourceSets(GradleScriptParser.Block block, String fileName,
                                 List<String> mainSources, List<String> testSources) {
        for (GradleScriptParser.Node together : block.children()) {
            if (!(together instanceof GradleScriptParser.Block sourceSet)) {
                continue;
            }
            boolean main = sourceSet.name().equals("main");
            if (!main && !sourceSet.name().equals("test")) {
                report.info(fileName, sourceSet.line(), sourceSet.column(),
                        "ensemble de sources " + sourceSet.name()
                                + " hors périmètre, ignoré");
                continue;
            }
            for (GradleScriptParser.Node child : sourceSet.children()) {
                String name = statementName(child);
                if (name == null || !(name.endsWith(".srcDirs")
                        || name.endsWith(".setSrcDirs"))) {
                    continue;
                }
                List<String> directories = directories(statementArgs(child));
                if (directories == null) {
                    report.warn(fileName, statementLine(child),
                            statementColumn(child),
                            "sourceSets." + sourceSet.name() + "." + name
                                    + " non compris, ignoré");
                    continue;
                }
                List<String> target = main ? mainSources : testSources;
                if (name.endsWith(".setSrcDirs")) {
                    target.clear();
                }
                target.addAll(directories);
                report.info(fileName, statementLine(child), statementColumn(child),
                        "sourceSets." + sourceSet.name() + "." + name
                                + " appliqué : " + directories);
            }
        }
    }

    /** Les chaînes d'un srcDirs : une valeur unique ou une liste. */
    private static List<String> directories(List<GradleScriptParser.Arg> args) {
        List<String> values = new ArrayList<>();
        for (GradleScriptParser.Arg arg : args) {
            if (arg instanceof GradleScriptParser.StringArg string) {
                values.add(string.value());
            } else if (arg instanceof GradleScriptParser.ListArg list) {
                for (GradleScriptParser.Arg element : list.items()) {
                    if (!(element instanceof GradleScriptParser.StringArg string)) {
                        return null;
                    }
                    values.add(string.value());
                }
            } else {
                return null;
            }
        }
        return values;
    }

    /** Une dépendance : 'g:a:v', ("g:a:v"), group:/name:/version:, project(':x'), cartes. */
    private ModuleDependency readDependency(GradleScriptParser.Call call, String fileName) {
        return readDependency(call, fileName, render(call));
    }

    /**
     * Une dépendance, avec l'affichage ORIGINEL pour les avertissements (le nom
     * d'appel peut être amputé de son préfixe test — lot L3).
     */
    private ModuleDependency readDependency(GradleScriptParser.Call call, String fileName,
                                              String display) {
        DependencyScope scope = switch (call.name()) {
            case "api" -> DependencyScope.API;
            case "compileOnly" -> DependencyScope.COMPILE_ONLY;
            case "runtimeOnly" -> DependencyScope.RUNTIME_ONLY;
            default -> DependencyScope.IMPLEMENTATION;
        };
        if (call.args().isEmpty()) {
            report.warn(fileName, call.line(), call.column(),
                    "dépendance sans argument, ignorée : " + display);
            return null;
        }
        GradleScriptParser.Arg arg = call.args().get(0);
        if (arg instanceof GradleScriptParser.StringArg coordinate) {
            return mavenOrWarn(coordinate.value(), scope, call, fileName, display);
        }
        if (arg instanceof GradleScriptParser.IdentArg ident
                && ident.name().startsWith("libs.")) {
            return dependencyFromCatalog(ident, scope, call, fileName, display);
        }
        if (arg instanceof GradleScriptParser.CallArg nested) {
            if (nested.name().equals("project") && !nested.args().isEmpty()
                    && nested.args().get(0) instanceof GradleScriptParser.StringArg target) {
                return new ModuleDependency.ProjectDependency(stripColon(target.value()),
                        scope);
            }
            if (nested.name().equals("platform") || nested.name().equals("enforcedPlatform")) {
                report.warn(fileName, call.line(), call.column(),
                        "BOM non importé (contraintes d'alignement à venir) : "
                                + display);
                return null;
            }
        }
        if (arg instanceof GradleScriptParser.MapArg named) {
            String group = stringValue(named.entries().get("group"));
            String name = stringValue(named.entries().get("name"));
            String version = stringValue(named.entries().get("version"));
            if (group != null && name != null && version != null) {
                return mavenOrWarn(group + ":" + name + ":" + version, scope, call,
                        fileName, display);
            }
        }
        report.warn(fileName, call.line(), call.column(),
                "dépendance non reconnue, ignorée : " + display);
        return null;
    }

    /**
     * Une dépendance par catalogue (lot L2) : {@code implementation libs.okhttp}
     * → la coordonnée de l'alias, version comprise (version.ref résolue).
     */
    private ModuleDependency dependencyFromCatalog(GradleScriptParser.IdentArg ident,
                                                    DependencyScope scope,
                                                    GradleScriptParser.Call call,
                                                    String fileName, String display) {
        String accessor = ident.name().substring("libs.".length());
        if (catalog == null) {
            report.warn(fileName, call.line(), call.column(),
                    "dépendance par catalogue non résolue (pas de"
                            + " gradle/libs.versions.toml) : " + display);
            return null;
        }
        return catalog.library(accessor).map(library -> {
            if (library.version() == null) {
                report.warn(fileName, call.line(), call.column(),
                        "version manquante pour l'alias libs." + accessor
                                + " — ajoutez-la au catalogue");
                return null;
            }
            return (ModuleDependency) new ModuleDependency.MavenDependency(
                    library.group(), library.artifact(),
                    library.version(), scope);
        }).orElseGet(() -> {
            report.warn(fileName, call.line(), call.column(),
                    "alias de catalogue inconnu : libs." + accessor
                            + " (connus : " + catalog.libraryAliases() + ")");
            return null;
        });
    }

    /** Un alias de plugin (lot L2) : alias(libs.plugins.android.application). */
    private void resolveAlias(GradleScriptParser.Call call, Set<String> plugins,
                              String fileName) {
        String bootstrap = null;
        if (!call.args().isEmpty()
                && call.args().get(0) instanceof GradleScriptParser.IdentArg ident
                && ident.name().startsWith("libs.plugins.")) {
            bootstrap = ident.name().substring("libs.plugins.".length());
        }
        final String accessor = bootstrap;
        if (accessor == null || catalog == null) {
            report.warn(fileName, call.line(), call.column(),
                    "alias non résolu (catalogue " + (catalog == null ? "absent"
                            + " : gradle/libs.versions.toml" : "sans cet alias") + ") : "
                            + render(call));
            return;
        }
        catalog.plugin(accessor).ifPresentOrElse(
                plugin -> {
                    classifyPlugin(plugin.id(), fileName, call.line(), call.column());
                    plugins.add(plugin.id());
                },
                () -> report.warn(fileName, call.line(), call.column(),
                        "alias de plugin inconnu : libs.plugins." + accessor));
    }

    /**
     * Une coordonnée 'g:a:v' : les interpolations ${v}/$v se résolvent
     * (gradle.properties, ext, val — lot L2) ; une valeur manquante garde la
     * coordonnée BRUTE, avec un avertissement localisé — jamais une perte
     * silencieuse (rapport §6.4 ; le mode strict, lot L4, la refusera).
     */
    private ModuleDependency mavenOrWarn(String coordinate, DependencyScope scope,
                                         GradleScriptParser.Call call, String fileName,
                                         String display) {
        String resolved = properties.resolve(coordinate);
        if (resolved == null) {
            report.warn(fileName, call.line(), call.column(),
                    "version interpolée non résolue (" + coordinate + ") — déclarez la"
                            + " valeur dans gradle.properties, ext ou val ; la coordonnée"
                            + " passe telle quelle");
            resolved = coordinate;
        }
        String[] parts = resolved.split(":");
        if (parts.length != 3 || parts[0].isBlank() || parts[1].isBlank()
                || parts[2].isBlank()) {
            report.warn(fileName, call.line(), call.column(),
                    "dépendance non reconnue, ignorée : " + display);
            return null;
        }
        return new ModuleDependency.MavenDependency(parts[0], parts[1], parts[2], scope);
    }

    // ---- Android ---------------------------------------------------------------

    /**
     * Lit la facette Android des blocs android (plusieurs blocs = fusion,
     * comme Gradle ; sous-blocs connus lus à plat).
     */
    private AndroidFacet readAndroidFacet(List<GradleScriptParser.Block> blocks,
                                          String fileName, String moduleName) {
        Map<String, String> strings = new LinkedHashMap<>();
        Map<String, Integer> numbers = new LinkedHashMap<>();
        Map<String, Boolean> features = new LinkedHashMap<>();
        List<AndroidFacet.BuildConfigField> fields = new ArrayList<>();
        Map<String, String> placeholders = new LinkedHashMap<>();
        // Constat F4 : les resValue (defaultConfig comme buildTypes.debug).
        List<AndroidFacet.ResValue> resValues = new ArrayList<>();
        int javaRelease = ForgeModule.DEFAULT_JAVA_RELEASE;
        for (GradleScriptParser.Block block : blocks) {
            for (GradleScriptParser.Node child : block.children()) {
                javaRelease = readAndroidStatement(child, fileName, moduleName, strings,
                        numbers, features, fields, placeholders, resValues, javaRelease);
            }
        }
        int minSdk = firstNumber(numbers, 28, "minSdk", "minSdkVersion");
        // Chantier 8 : le niveau de COMPILATION entre dans la facette — c'est
        // lui que le contrat de l'espace de travail rapporte champ pour champ
        // (ContractAndroidEngine de lspjava l'exige ; le moteur compile
        // toujours contre android.jar du niveau cible — écart documenté).
        int compileSdk = firstNumber(numbers, 34, "compileSdk", "compileSdkVersion");
        int targetSdk = firstNumber(numbers, compileSdk,
                "targetSdk", "targetSdkVersion");
        String namespace = strings.get("namespace");
        if (namespace == null) {
            namespace = strings.get("applicationId");
        }
        if (namespace == null) {
            namespace = "import." + moduleName.replace(':', '.');
        }
        // Constat F4 : le suffixe d'identifiant de la VARIANTE DEBUG
        // (applicationIdSuffix '.debug') s'applique — sémantique AGP : il
        // s'ajoute à l'identifiant déclaré (ou au namespace par défaut).
        String applicationId = strings.get("applicationId");
        String suffix = strings.get("applicationIdSuffix");
        if (suffix != null && !suffix.isBlank()) {
            applicationId = (applicationId != null ? applicationId : namespace) + suffix;
        }
        int versionCode = firstNumber(numbers, AndroidFacet.DEFAULT_VERSION_CODE,
                "versionCode");
        String versionName = strings.getOrDefault("versionName",
                AndroidFacet.DEFAULT_VERSION_NAME);
        // Chantier 8 : les drapeaux R de gradle.properties (projet), défauts
        // AGP 8 — nonTransitiveRClass et nonFinalResIds tous deux VRAIS.
        boolean nonTransitiveRClass = booleanProperty(fileName,
                "android.nonTransitiveRClass", true);
        boolean nonFinalResIds = booleanProperty(fileName,
                "android.nonFinalResIds", true);
        return new AndroidFacet("src/main/AndroidManifest.xml",
                List.of("src/main/res"), List.of("src/main/assets"), minSdk,
                targetSdk, applicationId, namespace, versionCode,
                versionName,
                new AndroidFacet.BuildFeatures(
                        features.getOrDefault("buildConfig", false),
                        features.getOrDefault("viewBinding", false),
                        features.getOrDefault("compose", false)),
                fields, placeholders, resValues,
                readReleaseType(blocks, fileName, moduleName),
                compileSdk, nonTransitiveRClass, nonFinalResIds);
    }

    /**
     * Une propriété BOOLÉENNE du projet ({@code gradle.properties} et les
     * propriétés collectées des scripts) — les défauts d'AGP 8 pour les
     * drapeaux R (chantier 8).
     *
     * @param fileName le nom du script en cours (le rapport cite la source).
     * @param key    la clef (ex. {@code android.nonTransitiveRClass}).
     * @param fallback le défaut quand la propriété est absente ou illisible.
     * @return la valeur lue, sinon le défaut.
     */
    private boolean booleanProperty(String fileName, String key, boolean fallback) {
        String value = properties.resolve("${" + key + "}");
        if (value == null) {
            return fallback;
        }
        String cleaned = value.trim();
        if ("true".equalsIgnoreCase(cleaned)) {
            return true;
        }
        if ("false".equalsIgnoreCase(cleaned)) {
            return false;
        }
        report.warn(fileName, 0, 0,
                "propriété " + key + " non comprise : " + cleaned
                        + " (booléen attendu) — le défaut " + fallback + " suit");
        return fallback;
    }

    /**
     * La variante RELEASE du bloc {@code buildTypes.release} (chantier 7) :
     * minification R8, réduction des ressources, règles ProGuard du projet,
     * configuration de signature (le signingConfig RÉFÉRENCÉ, résolu dans les
     * blocs signingConfigs) — les mots de passe n'entrent JAMAIS dans le
     * modèle (ils arrivent par l'environnement du processus à la signature).
     *
     * <p>Les champs non compris sont signalés un par un — jamais jetés en
     * silence.</p>
     */
    private AndroidFacet.ReleaseBuildType readReleaseType(
            List<GradleScriptParser.Block> blocks, String fileName,
            String moduleName) {
        boolean minify = false;
        boolean shrink = false;
        List<String> proguardFiles = new ArrayList<>();
        List<AndroidFacet.BuildConfigField> fields = new ArrayList<>();
        List<AndroidFacet.ResValue> resValues = new ArrayList<>();
        String signingReference = null;
        boolean releaseSeen = false;
        // La structure du DSL : android { buildTypes { release { … } } } —
        // les blocs reçus sont ceux d'ANDROID, le bloc buildTypes est leur
        // ENFANT, le bloc release le sien.
        for (GradleScriptParser.Block android : blocks) {
            for (GradleScriptParser.Node statement : android.children()) {
                if (!(statement instanceof GradleScriptParser.Block buildTypes)
                        || !"buildTypes".equals(buildTypes.name())) {
                    continue;
                }
                    for (GradleScriptParser.Node child : buildTypes.children()) {
                        if (!(child instanceof GradleScriptParser.Block type)
                                || !"release".equals(type.name())) {
                            continue;
                        }
                releaseSeen = true;
                report.info(fileName, type.line(), type.column(),
                        "buildTypes.release lu (chantier 7) — minification, règles"
                                + " ProGuard et signature release construites");
                for (GradleScriptParser.Node releaseStatement : type.children()) {
                    String name = statementName(releaseStatement);
                    List<GradleScriptParser.Arg> args = statementArgs(releaseStatement);
                    switch (name == null ? "" : name) {
                        case "minifyEnabled", "isMinifyEnabled" -> {
                            Boolean value = booleanOf(releaseStatement, args);
                            if (value != null) {
                                minify = value;
                            } else {
                                report.warn(fileName, childLine(releaseStatement),
                                        childColumn(releaseStatement),
                                        "minifyEnabled non compris : "
                                                + render(releaseStatement));
                            }
                        }
                        case "shrinkResources", "isShrinkResources" -> {
                            Boolean value = booleanOf(releaseStatement, args);
                            if (value != null) {
                                shrink = value;
                            } else {
                                report.warn(fileName, childLine(releaseStatement),
                                        childColumn(releaseStatement),
                                        "shrinkResources non compris : "
                                                + render(releaseStatement));
                            }
                        }
                        case "proguardFiles", "proguardFile" -> {
                            // proguardFiles getDefaultProguardFile('…'), 'règles.pro'
                            // — getDefaultProguardFile est le geste AGP : ses
                            // règles par défaut sont EMBARQUÉES dans le moteur
                            // (l'équivalent de proguard-android-optimize), le
                            // NOM n'a rien à porter ; les chaînes nues sont les
                            // règles DU PROJET.
                            for (GradleScriptParser.Arg arg : args) {
                                if (arg instanceof GradleScriptParser.CallArg call
                                        && "getDefaultProguardFile".equals(call.name())) {
                                    report.info(fileName,
                                            childLine(releaseStatement),
                                            childColumn(releaseStatement),
                                            "getDefaultProguardFile lu — les règles"
                                                    + " par défaut d'AGP sont"
                                                    + " EMBARQUÉES dans le moteur");
                                    continue;
                                }
                                String file = fileOf(arg);
                                if (file != null) {
                                    proguardFiles.add(file);
                                } else {
                                    report.warn(fileName, childLine(releaseStatement),
                                            childColumn(releaseStatement),
                                            "règle proguard non comprise : "
                                                    + renderArg(arg));
                                }
                            }
                        }
                        case "signingConfig" -> {
                            // signingConfig signingConfigs.release (Groovy)
                            // ou signingConfig("release") — la RÉFÉRENCE.
                            if (!args.isEmpty()
                                    && args.get(0) instanceof GradleScriptParser.IdentArg ident) {
                                signingReference = ident.name();
                            } else if (!args.isEmpty()
                                    && args.get(0) instanceof GradleScriptParser.StringArg literal) {
                                signingReference = literal.value();
                            } else {
                                report.warn(fileName, childLine(releaseStatement),
                                        childColumn(releaseStatement),
                                        "signingConfig non compris : "
                                                + render(releaseStatement));
                            }
                        }
                        case "buildConfigField" -> {
                            List<String> values = stringsOf(args);
                            if (values.size() == 3) {
                                fields.add(new AndroidFacet.BuildConfigField(
                                        values.get(0), values.get(1), values.get(2)));
                            } else {
                                report.warn(fileName, childLine(releaseStatement),
                                        childColumn(releaseStatement),
                                        "buildConfigField de release non compris : "
                                                + render(releaseStatement));
                            }
                        }
                        case "resValue" -> {
                            List<String> values = stringsOf(args);
                            if (values.size() == 3) {
                                resValues.add(new AndroidFacet.ResValue(
                                        values.get(0), values.get(1), values.get(2)));
                            } else {
                                report.warn(fileName, childLine(releaseStatement),
                                        childColumn(releaseStatement),
                                        "resValue de release non compris : "
                                                + render(releaseStatement));
                            }
                        }
                        default -> report.info(fileName, childLine(releaseStatement),
                                childColumn(releaseStatement),
                                "énoncé buildTypes.release non compris, ignoré : "
                                        + render(releaseStatement));
                    }
                }
            }
        }
        }
        if (!releaseSeen) {
            return AndroidFacet.ReleaseBuildType.NONE;
        }
        // Le signingConfig RÉFÉRENCÉ : résolu dans les blocs signingConfigs.
        String storeFile = null;
        String keyAlias = null;
        if (signingReference != null) {
            String configuration = signingReference.contains(".")
                    ? signingReference.substring(signingReference.lastIndexOf('.') + 1)
                    : signingReference;
            for (GradleScriptParser.Block block : blocks) {
                if (!"signingConfigs".equals(block.name())) {
                    continue;
                }
                for (GradleScriptParser.Node child : block.children()) {
                    if (!(child instanceof GradleScriptParser.Block config)
                            || !configuration.equals(config.name())) {
                        continue;
                    }
                    for (GradleScriptParser.Node statement : config.children()) {
                        String name = statementName(statement);
                        List<GradleScriptParser.Arg> args = statementArgs(statement);
                        if ("storeFile".equals(name) && !args.isEmpty()) {
                            storeFile = fileOf(args.get(0));
                        } else if ("keyAlias".equals(name) && !args.isEmpty()
                                && args.get(0) instanceof GradleScriptParser.StringArg alias) {
                            keyAlias = alias.value();
                        } else {
                            // Les mots de passe NE VONT PAS dans le modèle — la
                            // coquille les demande, ils arrivent par
                            // l'environnement du processus (jamais écrits).
                            report.info(fileName, childLine(statement),
                                    childColumn(statement),
                                    "énoncé signingConfig." + configuration
                                            + " non compris (les mots de passe"
                                            + " arrivent par l'environnement) : "
                                            + render(statement));
                        }
                    }
                }
            }
        }
        return new AndroidFacet.ReleaseBuildType(minify, shrink, proguardFiles,
                storeFile, keyAlias, fields, resValues);
    }

    /** Le booléen d'un énoncé (affectation = ident, ou appel nu). */
    private static Boolean booleanOf(GradleScriptParser.Node statement,
                                     List<GradleScriptParser.Arg> args) {
        if (statement instanceof GradleScriptParser.Assign assign
                && assign.value() instanceof GradleScriptParser.IdentArg ident) {
            return "true".equals(ident.name()) ? Boolean.TRUE
                    : "false".equals(ident.name()) ? Boolean.FALSE : null;
        }
        if (!args.isEmpty()
                && args.get(0) instanceof GradleScriptParser.IdentArg ident) {
            return "true".equals(ident.name()) ? Boolean.TRUE
                    : "false".equals(ident.name()) ? Boolean.FALSE : null;
        }
        return null;
    }

    /** Les chaînes d'arguments nues (une liste d'Ident/String).
     * La chaîne "null" (KTS) vaut Java null — l'expression est écrite telle
     * quelle dans BuildConfig. */
    private static List<String> stringsOf(List<GradleScriptParser.Arg> args) {
        List<String> values = new ArrayList<>();
        for (GradleScriptParser.Arg arg : args) {
            if (arg instanceof GradleScriptParser.StringArg literal) {
                values.add(literal.value());
            } else if (arg instanceof GradleScriptParser.IdentArg ident) {
                values.add(ident.name());
            }
        }
        return values;
    }

    /**
     * Le CHEMIN d'un argument : une chaîne nue, ou l'appel Groovy
     * {@code file('chemin')} — les autres formes sont non comprises.
     */
    private static String fileOf(GradleScriptParser.Arg arg) {
        if (arg instanceof GradleScriptParser.StringArg literal) {
            return literal.value();
        }
        if (arg instanceof GradleScriptParser.CallArg call
                && ("file".equals(call.name()) || "rootFile".equals(call.name()))
                && !call.args().isEmpty()
                && call.args().get(0) instanceof GradleScriptParser.StringArg literal) {
            return literal.value();
        }
        return null;
    }

    /**
     * Un statement du bloc android (récursif pour les sous-blocs lus :
     * defaultConfig, buildFeatures, compileOptions) — les autres sous-blocs
     * sont hors périmètre documenté, silencieux.
     */
    private int readAndroidStatement(GradleScriptParser.Node node, String fileName,
                                     String moduleName, Map<String, String> strings,
                                     Map<String, Integer> numbers,
                                     Map<String, Boolean> features,
                                     List<AndroidFacet.BuildConfigField> fields,
                                     Map<String, String> placeholders,
                                     List<AndroidFacet.ResValue> resValues,
                                     int javaRelease) {
        if (node instanceof GradleScriptParser.Block block) {
            switch (block.name()) {
                case "defaultConfig", "buildFeatures" -> {
                    for (GradleScriptParser.Node child : block.children()) {
                        readAndroidStatement(child, fileName, moduleName, strings,
                                numbers, features, fields, placeholders, resValues,
                                javaRelease);
                    }
                    return javaRelease;
                }
                case "viewBinding" -> {
                    // Constat F4 : l'ancienne forme AGP 4.x — viewBinding {
                    // enabled = true } — est LUE : sans elle, la compilation
                    // échouait sur « cannot find symbol …Binding » sans cause
                    // visible (le bloc était jeté).
                    for (GradleScriptParser.Node child : block.children()) {
                        Boolean enabled = valueBoolean(child);
                        if (enabled != null) {
                            features.put("viewBinding", enabled);
                        } else {
                            report.warn(fileName, childLine(child), childColumn(child),
                                    "énoncé viewBinding non compris (seul enabled"
                                            + " est lu) : " + render(child));
                        }
                    }
                    return javaRelease;
                }
                case "buildTypes", "productFlavors" -> {
                    // Constat F4 : buildTypes.DEBUG est lu (champs, resValue,
                    // suffixe d'identifiant — Forge construit la variante debug) ;
                    // les autres types sont signalés, jamais jetés en silence.
                    for (GradleScriptParser.Node child : block.children()) {
                        if (child instanceof GradleScriptParser.Block type
                                && "debug".equals(type.name())) {
                            for (GradleScriptParser.Node statement : type.children()) {
                                readAndroidStatement(statement, fileName, moduleName,
                                        strings, numbers, features, fields, placeholders,
                                        resValues, javaRelease);
                            }
                            report.info(fileName, type.line(), type.column(),
                                    "buildTypes.debug lu (Forge construit la variante"
                                            + " debug) — champs, resValue et suffixe"
                                            + " d'identifiant appliqués");
                        } else if (child instanceof GradleScriptParser.Block type) {
                            if ("release".equals(type.name())) {
                                continue; // Lu par readReleaseType (chantier 7).
                            }
                            report.info(fileName, type.line(), type.column(),
                                    "buildTypes." + type.name() + " ignoré — Forge"
                                            + " construit les variantes debug et"
                                            + " release, cette variante n'existera"
                                            + " pas");
                        }
                    }
                    return javaRelease;
                }
                case "compileOptions" -> {
                    for (GradleScriptParser.Node child : block.children()) {
                        javaRelease = readCompatibility(child, javaRelease);
                    }
                    return javaRelease;
                }
                default -> {
                    if (ANDROID_BLOCKS_CHANGING_OUTPUTS.contains(block.name())) {
                        // Constat F1 : ce bloc peut changer les sorties du build
                        // — WARN, jamais une disparition silencieuse.
                        report.warn(fileName, block.line(), block.column(),
                                "bloc android « " + block.name() + " » ignoré"
                                        + " — il peut changer les sorties"
                                        + " (les liaisons, ressources ou signatures"
                                        + " qu'il déclare n'existeront pas)");
                        return javaRelease;
                    }
                    if (ANDROID_BLOCKS_OUT_OF_SCOPE.contains(block.name())
                            || LANGUAGE_KEYWORDS.contains(block.name())) {
                        report.info(fileName, block.line(), block.column(),
                                "bloc android « " + block.name() + " » hors périmètre"
                                        + " (documenté), ignoré");
                        return javaRelease;
                    }
                    if (CONTROL_CONSTRUCTS.contains(block.name())) {
                        report.warn(fileName, block.line(), block.column(),
                                "condition jamais évaluée (import statique, D-24) : "
                                        + block.name());
                        return javaRelease;
                    }
                    report.warn(fileName, block.line(), block.column(),
                            "construction non comprise dans android, ignorée : "
                                    + block.name());
                    return javaRelease;
                }
            }
        }
        String name = statementName(node);
        if (name == null) {
            if (node instanceof GradleScriptParser.Unknown) {
                return javaRelease; // déjà localisé par l'analyseur
            }
            return javaRelease;
        }
        if (LANGUAGE_KEYWORDS.contains(name) || CONTROL_CONSTRUCTS.contains(name)) {
            report.info(fileName, statementLine(node), statementColumn(node),
                    "expression du langage ignorée : " + name);
            return javaRelease;
        }
        List<GradleScriptParser.Arg> args = statementArgs(node);
        switch (name) {
            case "namespace", "applicationId", "versionName", "applicationIdSuffix" -> {
                String value = firstString(args);
                if (value == null) {
                    value = propertyString(args);
                }
                if (value != null) {
                    strings.putIfAbsent(name, value);
                }
                return javaRelease;
            }
            case "minSdk", "minSdkVersion", "targetSdk", "targetSdkVersion", "compileSdk",
                    "compileSdkVersion", "versionCode" -> {
                Integer value = firstNumber(args);
                if (value == null) {
                    value = propertyNumber(args);
                }
                if (value != null) {
                    numbers.putIfAbsent(name, value);
                }
                return javaRelease;
            }
            case "viewBinding", "buildConfig", "compose" -> {
                // Constat F4 : compose true est LU (la sonde du classpath reste
                // la vérité d'exécution) — plus de faux « non compris » sur un
                // projet Compose honnête.
                Boolean value = firstBoolean(args);
                if (value != null) {
                    features.putIfAbsent(name, value);
                }
                return javaRelease;
            }
            case "resValue" -> {
                // Constat F4 : resValue 'type', 'nom', 'valeur' devient une
                // entrée du R (ex. R.string.env) — générée comme AGP.
                if (args.size() == 3) {
                    String type = stringValue(args.get(0));
                    String resName = stringValue(args.get(1));
                    String value = stringValue(args.get(2));
                    if (type != null && resName != null && value != null) {
                        resValues.add(new AndroidFacet.ResValue(type, resName, value));
                    } else {
                        report.warn(fileName, statementLine(node), statementColumn(node),
                                "resValue non reconnu (valeurs statiques attendues) : "
                                        + render(node));
                    }
                } else {
                    report.warn(fileName, statementLine(node), statementColumn(node),
                            "resValue non reconnu : " + render(node));
                }
                return javaRelease;
            }
            case "dataBinding", "aidl", "renderScript", "shaders", "prefab" -> {
                // Constat F4 : un message DÉDIÉ par feature non prise en charge —
                // le WARN générique ne disait pas ce qui casserait.
                report.warn(fileName, statementLine(node), statementColumn(node),
                        "build feature " + name + " non prise en charge — "
                                + switch (name) {
                            case "dataBinding" -> "les layouts <layout> échoueront"
                                    + " à aapt2 (pas de génération de liaisons)";
                            case "aidl" -> "les interfaces .aidl ne seront ni"
                                    + " compilées ni générées";
                            case "renderScript" -> "les scripts .rs ne seront pas"
                                    + " compilés (déprécié par Android lui-même)";
                            case "shaders" -> "les shaders déclarés ne seront pas"
                                    + " compilés automatiquement";
                            default -> "les modules natifs préfabriqués ne seront"
                                    + " pas consommés";
                        });
                return javaRelease;
            }
            case "buildConfigField" -> {
                if (args.size() >= 3) {
                    String type = stringValue(args.get(0));
                    String fieldName = stringValue(args.get(1));
                    String value = stringValue(args.get(2));
                    if (type != null && fieldName != null && value != null) {
                        fields.add(new AndroidFacet.BuildConfigField(type, fieldName,
                                value));
                    } else {
                        report.warn(fileName, statementLine(node), statementColumn(node),
                                "buildConfigField non reconnu : " + render(node));
                    }
                }
                return javaRelease;
            }
            case "manifestPlaceholders" -> {
                if (args.size() == 1
                        && args.get(0) instanceof GradleScriptParser.MapArg map) {
                    for (Map.Entry<String, GradleScriptParser.Arg> entry
                            : map.entries().entrySet()) {
                        String value = stringValue(entry.getValue());
                        if (value != null) {
                            placeholders.putIfAbsent(entry.getKey(), value);
                        } else {
                            report.warn(fileName, statementLine(node),
                                    statementColumn(node),
                                    "entrée manifestPlaceholders non reconnue : "
                                            + entry.getKey());
                        }
                    }
                } else {
                    report.warn(fileName, statementLine(node), statementColumn(node),
                            "manifestPlaceholders multi-lignes non reconnu — "
                                    + "déclarez-les dans forge.json");
                }
                return javaRelease;
            }
            default -> {
                report.warn(fileName, statementLine(node), statementColumn(node),
                        "construction non comprise dans android, ignorée : "
                                + render(node));
                return javaRelease;
            }
        }
    }

    /**
     * La valeur booléenne d'un énoncé : {@code enabled = true} (Assign),
     * {@code enabled(true)} (Call) — null sinon (constat F4, viewBinding 4.x).
     */
    private static Boolean valueBoolean(GradleScriptParser.Node node) {
        if (node instanceof GradleScriptParser.Assign assign
                && "enabled".equals(assign.key())
                && assign.value() instanceof GradleScriptParser.IdentArg ident) {
            return "true".equals(ident.name()) ? Boolean.TRUE
                    : "false".equals(ident.name()) ? Boolean.FALSE : null;
        }
        if (node instanceof GradleScriptParser.Call call
                && "enabled".equals(call.name())) {
            return firstBoolean(call.args());
        }
        return null;
    }

    /** compileOptions/java : sourceCompatibility — JavaVersion.VERSION_17, "17", '1.8'. */
    private int readCompatibility(GradleScriptParser.Node node, int current) {
        String name = statementName(node);
        if (!"sourceCompatibility".equals(name)) {
            return current;
        }
        List<GradleScriptParser.Arg> args = statementArgs(node);
        if (args.isEmpty()) {
            return current;
        }
        GradleScriptParser.Arg arg = args.get(0);
        String raw = null;
        if (arg instanceof GradleScriptParser.IdentArg ident) {
            raw = ident.name();
            if (raw.startsWith("JavaVersion.")) {
                raw = raw.substring("JavaVersion.".length());
            }
            if (raw.startsWith("VERSION_")) {
                raw = raw.substring("VERSION_".length());
            }
        } else if (arg instanceof GradleScriptParser.StringArg string) {
            raw = string.value();
        }
        if (raw == null) {
            return current;
        }
        raw = raw.replace('.', '_');
        if (raw.startsWith("1_")) {
            raw = raw.substring(2);
        }
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException stepLevel) {
            return current;
        }
    }

    /**
     * Le niveau Java d'un bloc compileOptions/java de module
     * (sourceCompatibility, comme les deux DSL l'écrivent, imbriqué ou pas).
     */
    private int readCompatibilityBlock(int current, GradleScriptParser.Block block,
                                       String fileName) {
        int release = current;
        for (GradleScriptParser.Node child : block.children()) {
            release = readCompatibility(child, release);
        }
        report.info(fileName, block.line(), block.column(),
                "bloc " + block.name() + "{} lu pour sourceCompatibility, le reste"
                        + " hors périmètre");
        return release;
    }

    /** Le module Android : facette obligatoire, message clair si absente. */
    private ForgeModule androidModule(String name, boolean application, String language,
                                      int javaRelease, List<ModuleDependency> dependencies,
                                      AndroidFacet android, Path script, String fileName,
                                      List<String> testSources,
                                      List<ModuleDependency> testDependencies,
                                      List<String> annotationProcessors,
                                      List<String> kaptProcessors,
                                      List<String> kspProcessors,
                                      Map<String, String> kspOptions,
                                      List<String> pluginsCompiler) {
        if (android == null) {
            throw new ModelException("module " + name + " : ni namespace ni "
                    + "applicationId dans le bloc android — précisez-en un pour "
                    + "l'import (le modèle Forge l'exige)");
        }
        if (android.namespace().startsWith("import.") && application
                && android.namespace().equals("import." + name.replace(':', '.'))) {
            // Un namespace par défaut ne suffit pas à une application : le message
            // reste honnête (le modèle exige un namespace réel).
            throw new ModelException("module " + name + " : ni namespace ni "
                    + "applicationId dans le bloc android — précisez-en un pour "
                    + "l'import (le modèle Forge l'exige)");
        }
        List<String> sources = ForgeModule.LANGUAGE_KOTLIN.equals(language)
                ? List.of("src/main/kotlin", "src/main/java")
                : List.of("src/main/java");
        return new ForgeModule(name,
                application ? ModuleType.APPLICATION : ModuleType.ANDROID_LIBRARY,
                javaRelease, sources, List.of("src/main/resources"),
                dependencies, java.util.Optional.of(android), language,
                List.copyOf(testSources), List.of("src/test/resources"),
                testDependencies, List.copyOf(annotationProcessors),
                List.copyOf(kaptProcessors), List.copyOf(kspProcessors),
                kspOptions == null ? Map.of() : Map.copyOf(kspOptions),
                pluginsCompiler == null ? List.of() : List.copyOf(pluginsCompiler));
    }

    /**
     * Les plugins compilateur Kotlin DÉCLARÉS du module (chantier 10) : les
     * identifiants Gradle lus dans {@code plugins { … }} normalisés en
     * identifiants CANONIQUES du registre (les deux alias de parcelize mènent
     * au même plugin) — vide sans déclaration. Compose n'y vit pas : son
     * activation reste la SONDE du classpath (v0.2.15).
     */
    private static List<String> declaredCompilerPlugins(Set<String> plugins) {
        List<String> declared = new ArrayList<>();
        for (String id : plugins) {
            jo.forge.engine.pipeline.java.KotlinCompilerPlugins entered =
                    jo.forge.engine.pipeline.java.KotlinCompilerPlugins.ofDeclared(id);
            if (entered != null
                    && entered != jo.forge.engine.pipeline.java.KotlinCompilerPlugins.COMPOSE
                    && !declared.contains(entered.idGradle())) {
                declared.add(entered.idGradle());
            }
        }
        return declared;
    }

    // ---- Tri des statements hors périmètre ------------------------------------

    /**
     * Un statement de haut niveau : connu-hors-périmètre (silencieux, documenté),
     * mot-clé du langage (silencieux), contrôle (jamais évalué, signalé),
     * sinon signalé localisé.
     */
    private void visitOutOfScopeStatement(GradleScriptParser.Node node, String fileName) {
        String name = statementName(node);
        if (name != null) {
            // Constat F2 : détection DÉDIÉE des tâches personnalisées — nom,
            // type et accroches, une ligne par tâche (la passe finale compose).
            if (name.equals("tasks.register") || name.equals("task")) {
                visitTaskDeclaration(node, name, fileName,
                        statementLine(node), statementColumn(node));
                return;
            }
            if (name.endsWith(".dependsOn")) {
                // preBuild.dependsOn('copyRes') : l'accroche de la tâche
                // personnalisée au cycle de vie — le prefix porte le dépendant.
                String dependent = name.substring(0, name.length() - ".dependsOn".length());
                for (GradleScriptParser.Arg arg : statementArgs(node)) {
                    String target = stringValue(arg);
                    if (target != null && customTasks.containsKey(target)) {
                        hooksOfCustomTask.computeIfAbsent(target,
                                k -> new LinkedHashSet<>()).add(dependent);
                    }
                }
                report.warn(fileName, statementLine(node), statementColumn(node),
                        "construction « " + name + " » ignorée — elle peut"
                                + " changer les sorties du build (tâches ou"
                                + " sources déclarées ici ne s'exécuteront pas)");
                return;
            }
            if (name.equals("tasks.named") || name.equals("tasks.withType")
                    || name.startsWith("tasks.configure")) {
                // tasks.named('preBuild') { dependsOn('copyRes') } : le nom
                // qualifie le DÉPENDANT, le bloc porte la dépendance.
                List<GradleScriptParser.Arg> args = statementArgs(node);
                String dependent = args.isEmpty() ? null : stringValue(args.get(0));
                if (node instanceof GradleScriptParser.Block block) {
                    for (GradleScriptParser.Node child : block.children()) {
                        if (child instanceof GradleScriptParser.Call call
                                && call.name().equals("dependsOn") && dependent != null) {
                            for (GradleScriptParser.Arg arg : call.args()) {
                                String target = stringValue(arg);
                                if (target != null && customTasks.containsKey(target)) {
                                    hooksOfCustomTask.computeIfAbsent(target,
                                            k -> new LinkedHashSet<>()).add(dependent);
                                }
                            }
                        }
                    }
                }
                report.warn(fileName, statementLine(node), statementColumn(node),
                        "construction « " + name + " » ignorée — elle peut"
                                + " changer les sorties du build (tâches ou"
                                + " sources déclarées ici ne s'exécuteront pas)");
                return;
            }
            if (MODULE_BLOCKS_CHANGING_OUTPUTS.contains(name)
                    || OUTPUT_CHANGING_PREFIXES.stream().anyMatch(name::startsWith)) {
                // Constat F1 : ces constructions peuvent changer les sorties
                // du build (tâches accrochées, ensembles de sources, script
                // appliqué) — WARN, avec le pourquoi, jamais un silence.
                report.warn(fileName, statementLine(node), statementColumn(node),
                        "construction « " + name + " » ignorée — elle peut"
                                + " changer les sorties du build (tâches ou"
                                + " sources déclarées ici ne s'exécuteront pas)");
                return;
            }
            if ("rootProject.name".equals(name)) {
                // Mission « parler Gradle » (D-44) : rootProject.name est LU —
                // le nom voyage dans le rapport d'import, plus jamais
                // « hors périmètre, ignorée » pour lui.
                List<GradleScriptParser.Arg> args = statementArgs(node);
                if (!args.isEmpty()) {
                    String value = stringValue(args.get(0));
                    if (value != null) {
                        projectName = value;
                    }
                }
                return;
            }
            if (MODULE_BLOCKS_OUT_OF_SCOPE.contains(name)
                    || OUT_OF_SCOPE_PREFIXES.stream().anyMatch(name::startsWith)) {
                report.info(fileName, statementLine(node), statementColumn(node),
                        "construction hors périmètre (documentée), ignorée : " + name);
                return;
            }
            if (LANGUAGE_KEYWORDS.contains(name)) {
                report.info(fileName, statementLine(node), statementColumn(node),
                        "expression du langage ignorée : " + name);
                return;
            }
            if (CONTROL_CONSTRUCTS.contains(name)) {
                report.warn(fileName, statementLine(node), statementColumn(node),
                        "condition ou boucle jamais évaluée (import statique, D-24) : "
                                + name);
                return;
            }
        }
        if (node instanceof GradleScriptParser.Assign assign
                && assign.declaration() != null) {
            // def/val/var : une valeur locale — collectée par les propriétés
            // (L2) quand elle est statique ; un calcul reste hors périmètre,
            // jamais évalué (D-24).
            report.info(fileName, assign.line(), assign.column(),
                    "valeur locale « " + assign.key() + " » collectée si statique");
            return;
        }
        if (node instanceof GradleScriptParser.Unknown) {
            return; // déjà signalé par l'analyseur, localisé
        }
        report.warn(fileName, statementLine(node), statementColumn(node),
                "construction non comprise, ignorée : " + render(node));
    }

    // ---- Utilitaires -----------------------------------------------------------

    /** Analyse un script (tolérant) ; les erreurs lexicales partent au rapport. */
    private List<GradleScriptParser.Node> parseScript(Path script, String moduleName) {
        String source;
        try {
            source = Files.readString(script);
        } catch (IOException e) {
            throw new ModelException("Lecture impossible de " + script + " : "
                    + e.getMessage(), e);
        }
        return GradleScriptParser.parse(source, scriptName(script), report);
    }

    /** Nom de fichier relatif à la racine du projet (messages actionnables). */
    private String scriptName(Path script) {
        return moduleNameAwareName(root, script);
    }

    private String settingsName(Path settings) {
        return settings.getFileName().toString();
    }

    private static String moduleNameAwareName(Path root, Path script) {
        try {
            return root.relativize(script).toString().replace('\\', '/');
        } catch (IllegalArgumentException outsideRoot) {
            return script.getFileName().toString();
        }
    }

    private static Path firstExisting(Path directory, String... names) {
        for (String name : names) {
            Path candidate = directory.resolve(name);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /** Ôte les deux-points de tête d'un chemin Gradle (:app → app). */
    private static String stripColon(String name) {
        return name.startsWith(":") ? name.substring(1) : name;
    }

    private static int childLine(GradleScriptParser.Node node) {
        return node instanceof GradleScriptParser.Block b ? b.line()
                : node instanceof GradleScriptParser.Call c ? c.line()
                : node instanceof GradleScriptParser.Assign a ? a.line()
                : node instanceof GradleScriptParser.Unknown u ? u.line() : 0;
    }

    private static int childColumn(GradleScriptParser.Node node) {
        return node instanceof GradleScriptParser.Block b ? b.column()
                : node instanceof GradleScriptParser.Call c ? c.column()
                : node instanceof GradleScriptParser.Assign a ? a.column()
                : node instanceof GradleScriptParser.Unknown u ? u.column() : 0;
    }

    private static int statementLine(GradleScriptParser.Node node) {
        return childLine(node);
    }

    private static int statementColumn(GradleScriptParser.Node node) {
        return childColumn(node);
    }

    /** Le nom d'un statement (appel, bloc, affectation), sinon null. */
    private static String statementName(GradleScriptParser.Node node) {
        if (node instanceof GradleScriptParser.Call call) {
            return call.name();
        }
        if (node instanceof GradleScriptParser.Block block) {
            return block.name();
        }
        if (node instanceof GradleScriptParser.Assign assign) {
            return assign.key();
        }
        return null;
    }

    /** Les arguments d'un statement — une affectation porte sa valeur unique. */
    private static List<GradleScriptParser.Arg> statementArgs(GradleScriptParser.Node node) {
        if (node instanceof GradleScriptParser.Call call) {
            return call.args();
        }
        if (node instanceof GradleScriptParser.Block block) {
            return block.args();
        }
        if (node instanceof GradleScriptParser.Assign assign) {
            return List.of(assign.value());
        }
        return List.of();
    }

    private static String stringValue(GradleScriptParser.Arg arg) {
        return arg instanceof GradleScriptParser.StringArg s ? s.value() : null;
    }

    private static String firstString(List<GradleScriptParser.Arg> args) {
        for (GradleScriptParser.Arg arg : args) {
            String value = stringValue(arg);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static Integer firstNumber(List<GradleScriptParser.Arg> args) {
        for (GradleScriptParser.Arg arg : args) {
            if (arg instanceof GradleScriptParser.NumberArg count) {
                try {
                    return (int) Double.parseDouble(count.raw());
                } catch (NumberFormatException stepLevel) {
                    return null;
                }
            }
        }
        return null;
    }

    private static Boolean firstBoolean(List<GradleScriptParser.Arg> args) {
        for (GradleScriptParser.Arg arg : args) {
            if (arg instanceof GradleScriptParser.IdentArg ident) {
                if (ident.name().equals("true")) {
                    return true;
                }
                if (ident.name().equals("false")) {
                    return false;
                }
            }
        }
        return null;
    }

    /**
     * Un identifiant résolu en chaîne par les propriétés (lot L2) :
     * {@code versionName forgeVersion} → la valeur de gradle.properties.
     */
    private String propertyString(List<GradleScriptParser.Arg> args) {
        for (GradleScriptParser.Arg arg : args) {
            if (arg instanceof GradleScriptParser.IdentArg ident) {
                String value = properties.get(ident.name());
                if (value != null) {
                    return value;
                }
            }
        }
        return null;
    }

    /**
     * Un identifiant résolu en nombre par les propriétés (lot L2) :
     * {@code versionCode forgeVersionCode as Integer} → la valeur numérique.
     */
    private Integer propertyNumber(List<GradleScriptParser.Arg> args) {
        for (GradleScriptParser.Arg arg : args) {
            if (arg instanceof GradleScriptParser.IdentArg ident) {
                String value = properties.get(ident.name());
                if (value != null) {
                    try {
                        return (int) Double.parseDouble(value.trim());
                    } catch (NumberFormatException stepCount) {
                        return null;
                    }
                }
            }
        }
        return null;
    }

    private static int firstNumber(Map<String, Integer> numbers, int defaultValue,
                                   String... keys) {
        for (String key : keys) {
            Integer value = numbers.get(key);
            if (value != null) {
                return value;
            }
        }
        return defaultValue;
    }

    /** Rendu compact d'un nœud pour les messages (jamais le JSON, juste lisible). */
    private static String render(GradleScriptParser.Node node) {
        if (node instanceof GradleScriptParser.Call call) {
            return call.name() + renderArgs(call.args());
        }
        if (node instanceof GradleScriptParser.Block block) {
            return block.name() + renderArgs(block.args()) + " { … }";
        }
        if (node instanceof GradleScriptParser.Assign assign) {
            return assign.key() + " = " + renderArg(assign.value());
        }
        return node.toString();
    }

    private static String render(GradleScriptParser.Arg arg) {
        return renderArg(arg);
    }

    private static String renderArg(GradleScriptParser.Arg arg) {
        if (arg instanceof GradleScriptParser.StringArg s) {
            return "'" + s.value() + "'";
        }
        if (arg instanceof GradleScriptParser.NumberArg n) {
            return n.raw();
        }
        if (arg instanceof GradleScriptParser.IdentArg i) {
            return i.name();
        }
        if (arg instanceof GradleScriptParser.CallArg c) {
            return c.name() + renderArgs(c.args());
        }
        if (arg instanceof GradleScriptParser.ListArg l) {
            return renderArgs(l.items());
        }
        if (arg instanceof GradleScriptParser.MapArg m) {
            StringBuilder text = new StringBuilder("[");
            boolean first = true;
            for (Map.Entry<String, GradleScriptParser.Arg> entry : m.entries().entrySet()) {
                if (!first) {
                    text.append(", ");
                }
                first = false;
                text.append(entry.getKey()).append(": ").append(renderArg(entry.getValue()));
            }
            return text.append("]").toString();
        }
        return arg.toString();
    }

    private static String renderArgs(List<GradleScriptParser.Arg> args) {
        StringBuilder text = new StringBuilder("(");
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) {
                text.append(", ");
            }
            text.append(renderArg(args.get(i)));
        }
        return text.append(")").toString();
    }
}
