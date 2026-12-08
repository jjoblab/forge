package jo.forge.engine.server;

import jo.forge.engine.EngineVersion;
import jo.forge.engine.model.AndroidFacet;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModelException;
import jo.forge.engine.model.ModuleType;
import jo.forge.engine.model.ProjectModelLoader;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.pipeline.java.ClasspathFile;
import jo.forge.engine.pipeline.java.ResolveDependenciesTask;
import jo.forge.engine.text.Texts;
import jo.forge.json.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * L'ÉMETTEUR du modèle d'espace de travail (partie I-B du chantier
 * forge-lsp) : Forge ÉCRIT {@code .forge/workspace.json} — le contrat
 * neutre versionné ({@code workspace-model} 1.0.0, schéma vendore sous
 * {@code engine/src/main/resources/jo/forge/engine/workspace/}) que les
 * serveurs LSP de forge-lsp relisent.
 *
 * <p>Ce fichier remplace, côté éditeur, le protocole 15 : le moteur n'a
 * plus de « pont » à alimenter, il publie un FAIT (un fichier JSON) —
 * écriture ATOMIQUE (temporaire puis renommage, jamais un fichier à moitié
 * écrit sous les yeux d'un lecteur), événement INFO à la console quand le
 * contenu CHANGE (une réémission identique ne dit rien : le silence
 * honnête d'un état stable).</p>
 *
 * <p>AUCUNE nouvelle résolution : l'émetteur RELIT l'état du moteur — le
 * modèle chargé (modules, sources, facette Android), les fichiers de
 * classpath que {@link ResolveDependenciesTask} a écrits (présents :
 * entrées ordonnées ; absents : listes vides, jamais des devinettes) et
 * les racines générées qui EXISTENT (BuildConfig, ViewBinding, KSP,
 * annotations, Hilt — le motif de {@link WorkspaceService#generatedRoots},
 * dont l'origine de chaque racine est ici rapportée).</p>
 *
 * <p>Critère d'acceptation I-B : AUCUNE classe de forge-lsp n'est
 * référencée — le contrat est le FICHIER de schéma (décision D4 du dépôt
 * frère), la conformité est prouvée par les tests de validation JSON
 * (bibliothèque de validation en portée de TEST seulement).</p>
 */
public final class WorkspaceModelFile {

    /** La version du contrat émise (celle du schéma vendore). */
    public static final String SCHEMA_VERSION = "1.0.0";

    /** L'emplacement du fichier émis, relatif à la racine du projet. */
    public static final String RELATIVE_PATH = ".forge/workspace.json";

    /** Le nom du générateur rapporté au contrat. */
    private static final String GENERATOR_NAME = "forge";

    /** La ressource du schéma vendore (test d'empreinte, jamais lue au run). */
    public static final String SCHEMA_RESOURCE =
            "/jo/forge/engine/workspace/workspace-model.schema.json";

    private WorkspaceModelFile() {
        // Un émetteur statique : l'état vient des fichiers du projet.
    }

    /**
     * Émet le modèle du projet si son contenu CHANGE : lecture de l'état,
     * comparaison au fichier existant, écriture atomique + {@code true}
     * quand le fichier a bougé (l'appelant journalise l'INFO).
     *
     * @param root  la racine du projet.
     * @param model le modèle chargé du projet (celui du build en cours).
     * @param clock l'horloge (l'horodatage du contrat ; injectée : les
     *              tests exigent un fichier DÉTERMINISTE).
     * @return {@code true} si le fichier a été (ré)écrit.
     * @throws ModelException si l'état est illisible.
     */
    public static boolean emitIfChanged(Path root, ForgeModel model, Clock clock)
            throws ModelException {
        String json = Json.write(of(root, model, clock)) + "\n";
        Path target = root.resolve(RELATIVE_PATH);
        String current = null;
        if (Files.isRegularFile(target)) {
            try {
                current = Files.readString(target, StandardCharsets.UTF_8);
            } catch (IOException unreadable) {
                current = null; // Illisible : on réécrit, jamais on dévie.
            }
        }
        if (json.equals(current)) {
            return false;
        }
        writeAtomically(target, json);
        return true;
    }

    /**
     * L'ARBRE du modèle (public pour les tests : le test d'or le compare
     * objet par objet, le test de conformité le valide contre le schéma).
     *
     * @param root  la racine du projet.
     * @param model le modèle chargé.
     * @param clock l'horloge (horodatage).
     * @return l'arbre JSON (LinkedHashMap : l'ordre des clés est stable).
     * @throws ModelException si le modèle est illisible.
     */
    public static Map<String, Object> of(Path root, ForgeModel model, Clock clock)
            throws ModelException {
        Map<String, Object> tree = new LinkedHashMap<>();
        tree.put("schemaVersion", SCHEMA_VERSION);
        Map<String, Object> generator = new LinkedHashMap<>();
        generator.put("name", GENERATOR_NAME);
        generator.put("version", EngineVersion.CURRENT);
        tree.put("generator", generator);
        tree.put("workspaceRoot", root.toString());
        tree.put("generatedAt", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
                OffsetDateTime.now(clock)));
        Map<String, Object> jdk = new LinkedHashMap<>();
        jdk.put("release", jdkRelease());
        jdk.put("home", System.getProperty("java.home"));
        tree.put("jdk", jdk);
        List<Object> modules = new ArrayList<>();
        List<Map<String, Object>> modelDiagnostics = new ArrayList<>();
        for (ForgeModule module : model.modules()) {
            modules.add(moduleOf(root, module));
            unresolvedDiagnostic(root, module).ifPresent(modelDiagnostics::add);
        }
        tree.put("modules", modules);
        if (!modelDiagnostics.isEmpty()) {
            tree.put("diagnostics", modelDiagnostics);
        }
        return tree;
    }

    /**
     * L'avertissement du contrat quand un module DÉCLARE des dépendances
     * Maven que la résolution n'a pas encore écrites ({@code classpath.json}
     * absent) : le champ {@code dependencies} du module est alors VIDE —
     * le consommateur doit savoir que c'est un état PARTIEL (le schéma :
     * « dégradation honnête : jamais un échec muet »), pas un module sans
     * dépendances.
     */
    private static Optional<Map<String, Object>> unresolvedDiagnostic(
            Path root, ForgeModule module) {
        long declarees = module.dependencies().stream()
                .filter(dependency -> dependency instanceof jo.forge.engine.model
                        .ModuleDependency.MavenDependency)
                .count();
        if (declarees == 0) {
            return Optional.empty();
        }
        Path classpath = new ProjectLayout(root).intermediatesDir(module.name())
                .resolve("resolved").resolve("classpath.json");
        if (Files.isRegularFile(classpath)) {
            return Optional.empty();
        }
        Map<String, Object> diagnostic = new LinkedHashMap<>();
        diagnostic.put("severity", "warning");
        diagnostic.put("module", moduleId(module.name()));
        diagnostic.put("message", declarees + " dépendance(s) Maven déclarée(s) "
                + "non résolue(s) — la section dependencies est vide tant qu'un "
                + "build n'a pas tourné");
        return Optional.of(diagnostic);
    }

    /**
     * Le niveau Java de la JVM qui émet, SANS {@code Runtime.Version} :
     * cette classe de la plate-forme est ABSENTE d'ART (l'audit de
     * surface SurfaceArtTest l'a pris de face — le moteur tourne aussi
     * sur appareil) — la propriété {@code java.version} se PARSE.
     */
    private static int jdkRelease() {
        String version = System.getProperty("java.version", "17");
        String majeur = version.split("[._+-]")[0];
        try {
            return Integer.parseInt(majeur);
        } catch (NumberFormatException pasUnEntier) {
            return 17;
        }
    }

    // ------------------------------------------------------------------
    // Les modules
    // ------------------------------------------------------------------

    /** Le module du contrat (id Gradle « :nom », racines, dépendances, Android). */
    private static Map<String, Object> moduleOf(Path root, ForgeModule module) {
        ProjectLayout layout = new ProjectLayout(root);
        Map<String, Object> tree = new LinkedHashMap<>();
        tree.put("id", moduleId(module.name()));
        tree.put("dir", layout.moduleDir(module.name()).toString());
        tree.put("kind", kindOf(module));
        Map<String, Object> variant = new LinkedHashMap<>();
        variant.put("active", "debug");
        variant.put("available", module.android()
                .map(facet -> facet.release().declared()
                        ? List.of("debug", "release") : List.of("debug"))
                .orElse(List.of("debug")));
        tree.put("variant", variant);

        Map<String, Object> language = new LinkedHashMap<>();
        language.put("javaRelease", module.javaRelease());
        if (module.isKotlin()) {
            Map<String, Object> kotlin = new LinkedHashMap<>();
            kotlin.put("jvmTarget", String.valueOf(module.javaRelease()));
            language.put("kotlin", kotlin);
        }
        tree.put("language", language);

        List<Object> sourceSets = new ArrayList<>();
        List<Path> mainResources = module.android().isPresent()
                ? androidResourceDirs(root, module)
                : layout.existingResourceDirs(module);
        sourceSets.add(sourceSetOf(module, "main",
                layout.existingSourceDirs(module), mainResources,
                generatedRoots(root, module)));
        List<Path> testSources = new ArrayList<>();
        for (String dir : module.effectiveTestSources()) {
            Path candidate = layout.moduleDir(module.name()).resolve(dir);
            if (Files.isDirectory(candidate)) {
                testSources.add(candidate);
            }
        }
        List<Path> testResources = new ArrayList<>();
        for (String dir : module.testResources()) {
            Path candidate = layout.moduleDir(module.name()).resolve(dir);
            if (Files.isDirectory(candidate)) {
                testResources.add(candidate);
            }
        }
        sourceSets.add(sourceSetOf(module, "test", testSources, testResources,
                List.of()));
        tree.put("sourceSets", sourceSets);

        tree.put("dependencies", dependenciesOf(root, module));
        tree.put("compilerPlugins", compilerPluginsOf(module));
        module.android().ifPresent(facet -> tree.put("android",
                androidOf(root, module, facet)));
        return tree;
    }

    /** L'id du contrat : le chemin Gradle (« libs:core » reste « libs:core »). */
    private static String moduleId(String name) {
        return name.startsWith(":") ? name : ":" + name;
    }

    /** La nature du contrat : Android d'abord, puis le langage JVM. */
    private static String kindOf(ForgeModule module) {
        if (module.type() == ModuleType.APPLICATION) {
            return "android-application";
        }
        if (module.type() == ModuleType.ANDROID_LIBRARY) {
            return "android-library";
        }
        return module.isKotlin() ? "kotlin-jvm" : "java-library";
    }

    /**
     * Un source set du contrat. La séparation java/kotlin suit la
     * CONVENTION des répertoires (un répertoire terminal {@code java} est
     * une racine Java — la compilation Forge est jointe, le contrat la
     * rapporte comme Gradle la verrait : {@code src/main/java} côté Java,
     * le reste côté Kotlin pour un module Kotlin).
     */
    private static Map<String, Object> sourceSetOf(ForgeModule module,
                                                   String name,
                                                   List<Path> sources,
                                                   List<Path> resources,
                                                   List<Map<String, Object>> generated) {
        Map<String, Object> tree = new LinkedHashMap<>();
        tree.put("name", name);
        List<String> javaRoots = new ArrayList<>();
        List<String> kotlinRoots = new ArrayList<>();
        for (Path dir : sources) {
            if (module.isKotlin() && !isJavaConventionDir(dir)) {
                kotlinRoots.add(dir.toString());
            } else {
                javaRoots.add(dir.toString());
            }
        }
        tree.put("javaRoots", javaRoots);
        tree.put("kotlinRoots", kotlinRoots);
        tree.put("resourceRoots", resources.stream().map(Path::toString).toList());
        tree.put("generatedRoots", generated);
        tree.put("dependsOn", List.of());
        return tree;
    }

    /** Un répertoire de convention JAVA ({@code …/java} terminal) ? */
    private static boolean isJavaConventionDir(Path dir) {
        String last = dir.getFileName() == null ? "" : dir.getFileName().toString();
        return "java".equals(last);
    }

    /** Les répertoires res/ de la facette Android (chemins absolus existants). */
    private static List<Path> androidResourceDirs(Path root, ForgeModule module) {
        ProjectLayout layout = new ProjectLayout(root);
        List<Path> dirs = new ArrayList<>();
        for (String dir : module.android().orElseThrow().resourceDirs()) {
            Path candidate = layout.moduleDir(module.name()).resolve(dir);
            if (Files.isDirectory(candidate)) {
                dirs.add(candidate);
            }
        }
        return dirs;
    }

    /**
     * Les racines GÉNÉRÉES existantes d'un module, AVEC LEUR ORIGINE —
     * le consommateur sait ce qu'il lit (BuildConfig, ViewBinding, KSP,
     * annotations de processeurs Java, classes réécrites Hilt). Seules
     * les racines qui EXISTENT : jamais un leurre.
     */
    private static List<Map<String, Object>> generatedRoots(Path root,
                                                            ForgeModule module) {
        ProjectLayout layout = new ProjectLayout(root);
        List<Map<String, Object>> roots = new ArrayList<>();
        addGenerated(roots, layout.buildDir(module.name())
                .resolve("generated").resolve("buildConfig"), "buildConfig");
        addGenerated(roots, layout.buildDir(module.name())
                .resolve("generated").resolve("viewbinding"), "viewbinding");
        addGenerated(roots, layout.generatedKspSourcesDir(module.name()), "ksp");
        addGenerated(roots, layout.generatedAnnotationsDir(module.name()),
                "annotations");
        addGenerated(roots, layout.classesHiltDir(module.name()), "hilt");
        return roots;
    }

    private static void addGenerated(List<Map<String, Object>> roots, Path dir,
                                     String origin) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("path", dir.toString());
        root.put("origin", origin);
        root.put("language", "java");
        roots.add(root);
    }

    // ------------------------------------------------------------------
    // Les dépendances (relues, jamais résolues ici)
    // ------------------------------------------------------------------

    /**
     * Les dépendances du contrat : les fichiers de classpath que la
     * résolution A ÉCRITS (présents : entrées ordonnées, AAR explosés
     * champ pour champ ; absents : listes vides — jamais de devinette),
     * les frères du modèle, les processeurs déclarés.
     */
    private static Map<String, Object> dependenciesOf(Path root, ForgeModule module) {
        ProjectLayout layout = new ProjectLayout(root);
        Map<String, Object> tree = new LinkedHashMap<>();
        tree.put("compile", entriesOf(layout, module, "classpath.json"));
        tree.put("test", entriesOf(layout, module, "classpath-test.json"));
        List<Map<String, Object>> brothers = new ArrayList<>();
        for (jo.forge.engine.model.ModuleDependency dependency
                : module.dependencies()) {
            if (dependency instanceof
                    jo.forge.engine.model.ModuleDependency.ProjectDependency project) {
                Map<String, Object> brother = new LinkedHashMap<>();
                brother.put("module", moduleId(project.module()));
                brother.put("scope", "compile");
                brothers.add(brother);
            }
        }
        tree.put("modules", brothers);
        // Les processeurs du contrat sont des JARS (chemins absolus) —
        // ce que la résolution a écrit (miroir du script Gradle : TOUS les
        // fichiers de la configuration) ; sans résolution : listes vides.
        tree.put("annotationProcessors",
                jarsOf(layout, module, "classpath-processors.json"));
        tree.put("kspProcessors",
                jarsOf(layout, module, "classpath-ksp.json"));
        return tree;
    }

    /**
     * Les jars d'un fichier de classpath résolu (processeurs : TOUTES les
     * entrées, triées et dédupliquées — le miroir du script Gradle qui
     * prend tous les fichiers de la configuration).
     */
    private static List<String> jarsOf(ProjectLayout layout, ForgeModule module,
                                        String file) {
        Path classpath = layout.intermediatesDir(module.name())
                .resolve("resolved").resolve(file);
        if (!Files.isRegularFile(classpath)) {
            return List.of();
        }
        try {
            List<String> jars = new ArrayList<>();
            for (Path jar : ClasspathFile.readJarsCompilation(classpath)) {
                jars.add(jar.toString());
            }
            return jars.stream().distinct().sorted().toList();
        } catch (IOException unreadable) {
            return List.of();
        }
    }

    /**
     * Les entrées d'un fichier de classpath résolu : jars directs et AAR
     * EXPLOSÉS ({@code classes.jar}, {@code R.txt}, {@code res/},
     * manifeste) — l'entrée {@code aar-exploded} du contrat.
     */
    private static List<Map<String, Object>> entriesOf(ProjectLayout layout,
                                                       ForgeModule module,
                                                       String file) {
        Path classpath = layout.intermediatesDir(module.name())
                .resolve("resolved").resolve(file);
        if (!Files.isRegularFile(classpath)) {
            return List.of();
        }
        try {
            List<Map<String, Object>> entries = new ArrayList<>();
            for (ClasspathFile.Entered entered
                    : ClasspathFile.readEntriesCompilation(classpath)) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("path", entered.jar().toString());
                if (entered.isAar()) {
                    entry.put("kind", "aar-exploded");
                    if (entered.coordinate() != null
                            && !entered.coordinate().isBlank()) {
                        entry.put("coordinate", entered.coordinate());
                    }
                    Path explosion = entered.exploded();
                    List<String> classes = new ArrayList<>();
                    if (Files.isRegularFile(entered.jar())) {
                        classes.add(entered.jar().toString());
                    }
                    Path libs = explosion.resolve("libs");
                    if (Files.isDirectory(libs)) {
                        try (var jars = Files.list(libs)) {
                            jars.filter(j -> j.getFileName().toString()
                                            .endsWith(".jar"))
                                    .sorted().forEach(j ->
                                            classes.add(j.toString()));
                        }
                    }
                    entry.put("classes", classes);
                    String rTxt = explosion.resolve("R.txt").toString();
                    if (Files.isRegularFile(Path.of(rTxt))) {
                        entry.put("rTxt", rTxt);
                    }
                    String res = explosion.resolve("res").toString();
                    if (Files.isDirectory(Path.of(res))) {
                        entry.put("resDir", res);
                    }
                    String manifest = explosion.resolve("AndroidManifest.xml")
                            .toString();
                    if (Files.isRegularFile(Path.of(manifest))) {
                        entry.put("manifest", manifest);
                    }
                } else {
                    entry.put("kind", "jar");
                    if (entered.coordinate() != null
                            && !entered.coordinate().isBlank()) {
                        entry.put("coordinate", entered.coordinate());
                    }
                }
                entries.add(entry);
            }
            return entries;
        } catch (IOException unreadable) {
            // Illisible : la liste VIDE, jamais une entrée inventée.
            return List.of();
        }
    }

    /** Les plugins compilateur Kotlin actifs du module (identifiants lus à l'import). */
    private static List<Map<String, Object>> compilerPluginsOf(ForgeModule module) {
        List<Map<String, Object>> plugins = new ArrayList<>();
        for (String id : module.kotlinCompilerPlugins()) {
            Map<String, Object> plugin = new LinkedHashMap<>();
            plugin.put("id", id);
            plugin.put("options", List.of());
            plugins.add(plugin);
        }
        return plugins;
    }

    // ------------------------------------------------------------------
    // La facette Android
    // ------------------------------------------------------------------

    /**
     * Les faits Android du contrat, champ pour champ la facette — la
     * plateforme ({@code android.jar}) résolue par les mêmes règles que
     * le moteur ({@code AndroidToolsLocator} introuvable : champ absent,
     * jamais un chemin inventé), le manifeste SOURCE du module (le
     * fusionné vit dans les intermédiaires du build — les ressources du
     * module sont déjà les siennes).
     */
    private static Map<String, Object> androidOf(Path root, ForgeModule module,
                                                 AndroidFacet facet) {
        ProjectLayout layout = new ProjectLayout(root);
        Map<String, Object> tree = new LinkedHashMap<>();
        tree.put("namespace", facet.namespace());
        if (facet.applicationId() != null && !facet.applicationId().isBlank()) {
            tree.put("applicationId", facet.applicationId());
        }
        if (facet.compileSdk() > 0) {
            tree.put("compileSdk", facet.compileSdk());
        }
        tree.put("minSdk", facet.minSdk());
        tree.put("targetSdk", facet.targetSdk());
        String platformJar = platformJarOf(facet);
        if (platformJar != null) {
            tree.put("platformJar", platformJar);
        }
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("source", layout.moduleDir(module.name())
                .resolve(facet.manifest()).toString());
        tree.put("manifest", manifest);
        List<String> resourceDirs = new ArrayList<>();
        for (String dir : facet.resourceDirs()) {
            resourceDirs.add(layout.moduleDir(module.name()).resolve(dir)
                    .toString());
        }
        tree.put("resourceDirs", resourceDirs);
        List<String> assetDirs = new ArrayList<>();
        for (String dir : facet.assetDirs()) {
            assetDirs.add(layout.moduleDir(module.name()).resolve(dir).toString());
        }
        tree.put("assetDirs", assetDirs);
        Map<String, Object> features = new LinkedHashMap<>();
        features.put("viewBinding", facet.buildFeatures().viewBinding());
        features.put("compose", facet.buildFeatures().compose());
        features.put("buildConfig", facet.buildFeatures().buildConfig());
        tree.put("buildFeatures", features);
        return tree;
    }

    /** La plateforme android.jar (mêmes règles que le moteur ; null si absente). */
    private static String platformJarOf(AndroidFacet facet) {
        try {
            Path jar = jo.forge.engine.pipeline.android.AndroidToolsLocator
                    .androidJar(facet.targetSdk(), null);
            if (Files.isRegularFile(jar)) {
                return jar.toString();
            }
        } catch (Exception absent) {
            // Introuvable : le champ reste absent (honnête).
        }
        return null;
    }

    // ------------------------------------------------------------------
    // L'écriture atomique
    // ------------------------------------------------------------------

    /**
     * L'écriture ATOMIQUE : un fichier temporaire DANS LE MÊME répertoire
     * (le renommage atomique n'est possible qu'au sein d'un système de
     * fichiers), puis le renommage — un lecteur voit l'ANCIEN fichier ou
     * le NOUVEAU, jamais un fichier à moitié écrit.
     */
    private static void writeAtomically(Path target, String json) {
        try {
            Files.createDirectories(target.getParent());
            Path temporary = Files.createTempFile(target.getParent(),
                    "workspace", ".json.tmp");
            Files.writeString(temporary, json, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, target,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException classic) {
                Files.move(temporary, target,
                        StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException unwritable) {
            // Le modèle d'espace de travail est un FAIT PUBLIÉ, pas une
            // étape du build : l'échec d'écriture n'échoue PAS le build
            // (l'éditeur relit l'ancien fichier — éventuellement périmé,
            // ce que le contrat de fraîcheur de forge-lsp détecte).
            System.err.println("Émission du modèle d'espace de travail impossible ("
                    + unwritable.getMessage() + ")");
        }
    }
}
