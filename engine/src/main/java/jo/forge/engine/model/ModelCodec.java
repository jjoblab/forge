package jo.forge.engine.model;

import jo.forge.engine.text.Texts;
import jo.forge.json.Json;
import jo.forge.json.JsonException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Lecture et écriture du modèle déclaratif {@code forge.json} (décision D-11).
 *
 * <p>L'analyse est stricte et les messages d'erreur sont actionnables : chaque rejet
 * cite le champ fautif sous forme de chemin JSON ({@code modules[1].dependencies[0]}),
 * la valeur trouvée et ce qui était attendu. Aucune valeur inconnue n'est ignorée
 * silencieusement — un modèle qui passe le codec est complet.</p>
 *
 * <p>Contraintes vérifiées : version du format exacte, noms de modules uniques et non
 * vides, dépendances de projet résolubles (pas d'inconnu, pas d'auto-dépendance),
 * coordonnées Maven bien formées, chemins relatifs sans remontée ({@code ..} refusé),
 * facette Android présente si et seulement si le type l'exige.</p>
 */
public final class ModelCodec {

    /** Nom du fichier de modèle à la racine d'un projet. */
    public static final String MODEL_FILE = "forge.json";

    private ModelCodec() {
    }

    /**
     * Lit et valide le modèle d'un projet.
     *
     * @param projectRoot racine du projet (répertoire contenant {@code forge.json}).
     * @return le modèle validé.
     * @throws ModelException si le fichier manque, est illisible ou invalide.
     */
    public static ForgeModel read(Path projectRoot) {
        return read(projectRoot, jo.forge.engine.text.Texts.FRENCH);
    }

    /**
     * Lit et valide le modèle d'un projet, dans la LANGUE du build (suite
     * de D-26 : les exceptions de validation se composent dedans).
     *
     * @param projectRoot racine du projet (répertoire contenant {@code forge.json}).
     * @param texts       le catalogue de la langue du build.
     * @return le modèle validé.
     * @throws ModelException si le fichier manque, est illisible ou invalide.
     */
    public static ForgeModel read(Path projectRoot, Texts texts) {
        Path file = projectRoot.resolve(MODEL_FILE);
        if (!Files.isRegularFile(file)) {
            throw new ModelException(texts.codecNoModelFile(projectRoot.toString()));
        }
        String text;
        try {
            text = Files.readString(file);
        } catch (IOException e) {
            throw new ModelException(texts.codecUnreadable(file.toString(),
                    e.getMessage()), e);
        }
        return parse(text, texts);
    }

    /**
     * Analyse et valide un contenu {@code forge.json}.
     *
     * @param json le texte du modèle.
     * @return le modèle validé.
     * @throws ModelException si le contenu est invalide (champ fautif cité).
     */
    public static ForgeModel parse(String json) {
        return parse(json, jo.forge.engine.text.Texts.FRENCH);
    }

    /**
     * Analyse et valide un contenu {@code forge.json}, dans la LANGUE du
     * build (suite de D-26 : les exceptions de validation se composent
     * dedans — le champ fautif reste cité tel quel, le verbe se traduit).
     *
     * @param json  le texte du modèle.
     * @param texts le catalogue de la langue du build.
     * @return le modèle validé.
     * @throws ModelException si le contenu est invalide (champ fautif cité).
     */
    public static ForgeModel parse(String json, Texts texts) {
        Object root;
        try {
            root = Json.parse(json);
        } catch (JsonException e) {
            throw new ModelException(texts.codecMalformedJson(e.getMessage()), e);
        }
        Map<String, Object> object = asObject(root, "$", texts);
        int version = asInt(object.get("modelVersion"), "$.modelVersion", texts);
        // Précédence : la version se vérifie avant tout le reste (un modèle d'une
        // version future peut ne pas être compris — on ne dit rien de son contenu).
        if (version != ForgeModel.CURRENT_MODEL_VERSION) {
            throw new ModelException(texts.codecModelVersionUnsupported(
                    String.valueOf(version),
                    String.valueOf(ForgeModel.CURRENT_MODEL_VERSION)));
        }
        List<String> repositories = asStringList(object.get("repositories"),
                "$.repositories", List.of(), texts);
        List<Map<String, Object>> modulesRaw = asObjectList(object.get("modules"),
                "$.modules", null, texts);
        if (modulesRaw == null) {
            throw new ModelException(texts.codecModulesMissing());
        }
        if (modulesRaw.isEmpty()) {
            throw new ModelException(texts.codecModulesEmpty());
        }

        Set<String> names = new HashSet<>();
        List<ForgeModule> modules = new ArrayList<>();
        for (int i = 0; i < modulesRaw.size(); i++) {
            ForgeModule module = readModule(modulesRaw.get(i), "$.modules[" + i + "]", texts);
            if (!names.add(module.name())) {
                throw new ModelException(texts.codecDuplicateModuleName(module.name()));
            }
            modules.add(module);
        }
        checkProjectDependencies(modules, texts);
        return new ForgeModel(version, repositories, modules);
    }

    /**
     * Écrit le modèle sous forme de texte {@code forge.json} (round-trip stable,
     * utilisé par l'import de scripts Gradle et les tests).
     *
     * @param model le modèle à sérialiser.
     * @return le texte JSON.
     */
    public static String write(ForgeModel model) {
        Map<String, Object> root = new java.util.LinkedHashMap<>();
        root.put("modelVersion", model.modelVersion());
        root.put("repositories", model.repositories());
        List<Object> modules = new ArrayList<>();
        for (ForgeModule module : model.modules()) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("name", module.name());
            m.put("type", module.type().wireName());
            if (!ForgeModule.LANGUAGE_JAVA.equals(module.language())) {
                m.put("language", module.language());
            }
            if (module.javaRelease() != ForgeModule.DEFAULT_JAVA_RELEASE) {
                m.put("javaRelease", module.javaRelease());
            }
            if (!module.sources().isEmpty()) {
                m.put("sources", module.sources());
            }
            if (!module.resources().isEmpty()) {
                m.put("resources", module.resources());
            }
            if (!module.dependencies().isEmpty()) {
                List<Object> deps = new ArrayList<>();
                for (ModuleDependency dep : module.dependencies()) {
                    Map<String, Object> of = new java.util.LinkedHashMap<>();
                    of = dependencyToJson(dep, of);
                    deps.add(of);
                }
                m.put("dependencies", deps);
            }
            // Source set de test (L3) : écrit seulement quand il s'écarte de la
            // convention (round-trip stable, fichier compact).
            List<String> conventionTestSources = ForgeModule.LANGUAGE_KOTLIN.equals(
                    module.language())
                    ? List.of("src/test/kotlin", "src/test/java")
                    : List.of("src/test/java");
            if (!module.testSources().equals(conventionTestSources)) {
                m.put("testSources", module.testSources());
            }
            if (!module.testResources().equals(List.of("src/test/resources"))) {
                m.put("testResources", module.testResources());
            }
            if (!module.testDependencies().isEmpty()) {
                List<Object> deps = new ArrayList<>();
                for (ModuleDependency dep : module.testDependencies()) {
                    Map<String, Object> of = new java.util.LinkedHashMap<>();
                    of = dependencyToJson(dep, of);
                    deps.add(of);
                }
                m.put("testDependencies", deps);
            }
            // Processeurs d'annotations (v0.4.3) : écrits seulement quand présents —
            // le fichier reste compact et le round-trip stable.
            if (!module.annotationProcessors().isEmpty()) {
                m.put("annotationProcessors", module.annotationProcessors());
            }
            if (!module.kaptProcessors().isEmpty()) {
                m.put("kaptProcessors", module.kaptProcessors());
            }
            // v0.4.4 : les processeurs KSP s'exécutent (tâche <module>:kspKotlin).
            if (!module.kspProcessors().isEmpty()) {
                m.put("kspProcessors", module.kspProcessors());
            }
            // Constat F7 : les options ksp { arg(...) } statiques.
            if (!module.kspOptions().isEmpty()) {
                m.put("kspOptions", module.kspOptions());
            }
            // Chantier 10 : les plugins compilateur Kotlin DÉCLARÉS
            // (serialization, parcelize — identifiants canoniques).
            if (!module.kotlinCompilerPlugins().isEmpty()) {
                m.put("kotlinCompilerPlugins", module.kotlinCompilerPlugins());
            }
            module.android().ifPresent(facet -> {
                Map<String, Object> a = new java.util.LinkedHashMap<>();
                a.put("manifest", facet.manifest());
                if (!facet.resourceDirs().isEmpty()) {
                    a.put("res", facet.resourceDirs());
                }
                if (!facet.assetDirs().isEmpty()) {
                    a.put("assets", facet.assetDirs());
                }
                a.put("minSdk", facet.minSdk());
                a.put("targetSdk", facet.targetSdk());
                a.put("namespace", facet.namespace());
                if (facet.applicationId() != null) {
                    a.put("applicationId", facet.applicationId());
                }
                if (facet.versionCode() != AndroidFacet.DEFAULT_VERSION_CODE) {
                    a.put("versionCode", facet.versionCode());
                }
                if (!AndroidFacet.DEFAULT_VERSION_NAME.equals(facet.versionName())) {
                    a.put("versionName", facet.versionName());
                }
                if (facet.buildFeatures().buildConfig()
                        || facet.buildFeatures().viewBinding()
                        || facet.buildFeatures().compose()) {
                    Map<String, Object> f = new java.util.LinkedHashMap<>();
                    if (facet.buildFeatures().buildConfig()) {
                        f.put("buildConfig", true);
                    }
                    if (facet.buildFeatures().viewBinding()) {
                        f.put("viewBinding", true);
                    }
                    if (facet.buildFeatures().compose()) {
                        f.put("compose", true);
                    }
                    a.put("buildFeatures", f);
                }
                if (!facet.buildConfigFields().isEmpty()) {
                    List<Object> fields = new ArrayList<>();
                    for (AndroidFacet.BuildConfigField field
                            : facet.buildConfigFields()) {
                        Map<String, Object> ch = new java.util.LinkedHashMap<>();
                        ch.put("type", field.type());
                        ch.put("name", field.name());
                        ch.put("value", field.value());
                        fields.add(ch);
                    }
                    a.put("buildConfigFields", fields);
                }
                if (!facet.manifestPlaceholders().isEmpty()) {
                    a.put("manifestPlaceholders", facet.manifestPlaceholders());
                }
                // Constat F4 : les resValue deviennent des entrées du R.
                if (!facet.resValues().isEmpty()) {
                    List<Object> resValues = new ArrayList<>();
                    for (AndroidFacet.ResValue resValue : facet.resValues()) {
                        Map<String, Object> r = new java.util.LinkedHashMap<>();
                        r.put("type", resValue.type());
                        r.put("name", resValue.name());
                        r.put("value", resValue.value());
                        resValues.add(r);
                    }
                    a.put("resValues", resValues);
                }
                // Chantier 7 : la variante release du bloc buildTypes.release.
                if (facet.release().declared()) {
                    Map<String, Object> r = new java.util.LinkedHashMap<>();
                    if (facet.release().minifyEnabled()) {
                        r.put("minifyEnabled", true);
                    }
                    if (facet.release().shrinkResources()) {
                        r.put("shrinkResources", true);
                    }
                    if (!facet.release().proguardFiles().isEmpty()) {
                        r.put("proguardFiles", facet.release().proguardFiles());
                    }
                    if (facet.release().signingStoreFile() != null) {
                        r.put("signingStoreFile", facet.release().signingStoreFile());
                    }
                    if (facet.release().signingKeyAlias() != null) {
                        r.put("signingKeyAlias", facet.release().signingKeyAlias());
                    }
                    if (!facet.release().buildConfigFields().isEmpty()) {
                        List<Object> fields = new ArrayList<>();
                        for (AndroidFacet.BuildConfigField field
                                : facet.release().buildConfigFields()) {
                            Map<String, Object> ch = new java.util.LinkedHashMap<>();
                            ch.put("type", field.type());
                            ch.put("name", field.name());
                            ch.put("value", field.value());
                            fields.add(ch);
                        }
                        r.put("buildConfigFields", fields);
                    }
                    if (!facet.release().resValues().isEmpty()) {
                        List<Object> resValues = new ArrayList<>();
                        for (AndroidFacet.ResValue resValue
                                : facet.release().resValues()) {
                            Map<String, Object> v = new java.util.LinkedHashMap<>();
                            v.put("type", resValue.type());
                            v.put("name", resValue.name());
                            v.put("value", resValue.value());
                            resValues.add(v);
                        }
                        r.put("resValues", resValues);
                    }
                    a.put("release", r);
                }
                // Chantier 8 : le niveau de compilation (champ pour champ le
                // contrat de l'espace de travail) et les drapeaux R — écrits
                // SEULEMENT s'ils s'écartent du défaut (targetSdk / AGP 8),
                // un modèle existant ne change pas de forme sans raison.
                if (facet.compileSdk() != facet.targetSdk()) {
                    a.put("compileSdk", facet.compileSdk());
                }
                if (!facet.nonTransitiveRClass()) {
                    a.put("nonTransitiveRClass", false);
                }
                if (!facet.nonFinalResIds()) {
                    a.put("nonFinalResIds", false);
                }
                m.put("android", a);
            });
            modules.add(m);
        }
        root.put("modules", modules);
        return Json.write(root);
    }

    /**
     * Lit un module depuis sa représentation JSON.
     *
     * <p>Conventions quand les champs {@code sources}/{@code resources} sont absents :
     * {@code src/main/java} et {@code src/main/resources} pour un module Java ;
     * {@code src/main/kotlin} PUIS {@code src/main/java} pour un module Kotlin
     * (les deux langages cohabitent — le Kotlin compile d'abord, le Java contre ses
     * classes). Une liste explicite, même vide, désactive la convention.</p>
     */
    private static ForgeModule readModule(Map<String, Object> raw, String path,
        Texts texts) {
        String name = asString(raw.get("name"), path + ".name", texts);
        ModuleType type = ModuleType.fromWire(
                asString(raw.get("type"), path + ".type", texts));
        String language = asString(raw.get("language"), path + ".language",
                ForgeModule.LANGUAGE_JAVA, texts);
        int javaRelease = asInt(raw.get("javaRelease"), path + ".javaRelease",
                ForgeModule.DEFAULT_JAVA_RELEASE, texts);
        // Convention des sources : Java → src/main/java ; Kotlin → src/main/kotlin
        // PUIS src/main/java (les deux langages cohabitent dans un module Kotlin —
        // le Java compile après le Kotlin, contre ses classes). Une liste
        // explicite, même vide, désactive la convention.
        List<String> sources = raw.containsKey("sources")
                ? asStringList(raw.get("sources"), path + ".sources", List.of(), texts)
                : ForgeModule.LANGUAGE_KOTLIN.equals(language)
                ? List.of("src/main/kotlin", "src/main/java")
                : List.of("src/main/java");
        List<String> resources = raw.containsKey("resources")
                ? asStringList(raw.get("resources"), path + ".resources", List.of(), texts)
                : List.of("src/main/resources");
        List<ModuleDependency> dependencies = readDependencies(
                asObjectList(raw.get("dependencies"), path + ".dependencies", List.of(), texts),
                path + ".dependencies", texts);
        // Source set de test (L3) : conventions quand absent — src/test/java
        // (plus src/test/kotlin pour un module Kotlin) et src/test/resources.
        List<String> testSources = raw.containsKey("testSources")
                ? asStringList(raw.get("testSources"), path + ".testSources", List.of(), texts)
                : ForgeModule.LANGUAGE_KOTLIN.equals(language)
                ? List.of("src/test/kotlin", "src/test/java")
                : List.of("src/test/java");
        List<String> testResources = raw.containsKey("testResources")
                ? asStringList(raw.get("testResources"), path + ".testResources", List.of(), texts)
                : List.of("src/test/resources");
        List<ModuleDependency> testDependencies = readDependencies(
                asObjectList(raw.get("testDependencies"), path + ".testDependencies",
                        List.of(), texts),
                path + ".testDependencies", texts);
        // Processeurs d'annotations (v0.4.3) : coordonnées Maven, listes vides par
        // défaut. Chaque coordonnée doit avoir la forme g:a:v (le résolveur sinon
        // échouera plus loin avec un message moins précis — le refus ici est le
        // plus proche du fichier fautif).
        List<String> annotationProcessors = asStringList(
                raw.get("annotationProcessors"), path + ".annotationProcessors",
                List.of(), texts);
        List<String> kaptProcessors = asStringList(
                raw.get("kaptProcessors"), path + ".kaptProcessors", List.of(), texts);
        // v0.4.4 : les processeurs KSP s'exécutent (tâche <module>:kspKotlin).
        List<String> kspProcessors = asStringList(
                raw.get("kspProcessors"), path + ".kspProcessors", List.of(), texts);
        for (String coordinate : annotationProcessors) {
            checkCoordinate(coordinate, path + ".annotationProcessors", texts);
        }
        for (String coordinate : kaptProcessors) {
            checkCoordinate(coordinate, path + ".kaptProcessors", texts);
        }
        for (String coordinate : kspProcessors) {
            checkCoordinate(coordinate, path + ".kspProcessors", texts);
        }
        // Constat F7 : les options ksp { arg(...) } statiques, paires chaînes.
        Map<String, String> kspOptions = new java.util.LinkedHashMap<>();
        Map<String, Object> kspOptionsRaw = asObject(
                raw.getOrDefault("kspOptions", java.util.Map.of()),
                path + ".kspOptions", texts);
        for (Map.Entry<String, Object> entered : kspOptionsRaw.entrySet()) {
            if (!(entered.getValue() instanceof String value)) {
                throw new ModelException(texts.codecStringExpected(
                        path + ".kspOptions." + entered.getKey()));
            }
            kspOptions.put(entered.getKey(), value);
        }
        // Chantier 10 : les plugins compilateur Kotlin DÉCLARÉS — chaque
        // identifiant doit être connu du registre (un identifiant inconnu
        // serait activé par personne, le refus ici est le plus proche du
        // fichier fautif).
        List<String> kotlinCompilerPlugins = asStringList(
                raw.get("kotlinCompilerPlugins"),
                path + ".kotlinCompilerPlugins", List.of(), texts);
        for (String id : kotlinCompilerPlugins) {
            if (jo.forge.engine.pipeline.java.KotlinCompilerPlugins.ofDeclared(id)
                    == null) {
                throw new ModelException(texts.codecPluginIdUnknown(path, id));
            }
        }
        Optional<AndroidFacet> android = raw.containsKey("android")
                ? Optional.of(readAndroidFacet(
                        asObject(raw.get("android"), path + ".android", texts), path + ".android", texts))
                : Optional.empty();
        checkRelativePaths(name, sources, "sources", texts);
        checkRelativePaths(name, resources, "resources", texts);
        checkRelativePaths(name, testSources, "testSources", texts);
        checkRelativePaths(name, testResources, "testResources", texts);
        return new ForgeModule(name, type, javaRelease, sources, resources, dependencies,
                android, language, testSources, testResources, testDependencies,
                annotationProcessors, kaptProcessors, kspProcessors, kspOptions,
                kotlinCompilerPlugins);
    }

    /**
     * Une dépendance vers sa forme JSON (partagée main et test).
     */
    private static Map<String, Object> dependencyToJson(ModuleDependency dep,
                                                          Map<String, Object> of) {
        if (dep instanceof ModuleDependency.ProjectDependency project) {
            of.put("project", project.module());
        } else if (dep instanceof ModuleDependency.MavenDependency maven) {
            of.put("maven", maven.coordinate());
        }
        if (dep.scope() != DependencyScope.IMPLEMENTATION) {
            of.put("scope", dep.scope().wireName());
        }
        return of;
    }

    /**
     * Lit les dépendances d'un module.
     */
    private static List<ModuleDependency> readDependencies(List<Map<String, Object>> raw,
                                                           String path, Texts texts) {
        List<ModuleDependency> deps = new ArrayList<>();
        for (int i = 0; i < raw.size(); i++) {
            String c = path + "[" + i + "]";
            Map<String, Object> of = raw.get(i);
            DependencyScope scope = of.containsKey("scope")
                    ? DependencyScope.fromWire(asString(of.get("scope"), c + ".scope", texts))
                    : DependencyScope.IMPLEMENTATION;
            if (of.containsKey("project") && of.containsKey("maven")) {
                throw new ModelException(texts.codecDependencyKind(c));
            }
            if (of.containsKey("project")) {
                deps.add(new ModuleDependency.ProjectDependency(
                        asString(of.get("project"), c + ".project", texts), scope));
            } else if (of.containsKey("maven")) {
                deps.add(parseCoordinate(asString(of.get("maven"), c + ".maven", texts), scope, texts));
            } else {
                throw new ModelException(texts.codecDependencyField(c));
            }
        }
        return deps;
    }

    /**
     * Analyse une coordonnée Maven de la forme {@code groupe:artefact:version}.
     */
    private static ModuleDependency.MavenDependency parseCoordinate(String coord,
                                                                    DependencyScope scope, Texts texts) {
        String[] parts = coord.split(":");
        if (parts.length != 3 || parts[0].isBlank() || parts[1].isBlank()
                || parts[2].isBlank()) {
            throw new ModelException(texts.codecCoordinateMalformed(coord));
        }
        return new ModuleDependency.MavenDependency(parts[0], parts[1], parts[2], scope);
    }

    /**
     * Lit la facette Android d'un module : les champs de génération (v0.2.18 —
     * {@code buildFeatures}, {@code buildConfigFields}, versions,
     * {@code manifestPlaceholders}) sont OPTIONNELS et désactivés par défaut
     * (position d'AGP 8 — un projet qui n'a rien demandé n'obtient pas de
     * classes surprises).
     */
    private static AndroidFacet readAndroidFacet(Map<String, Object> raw, String path,
        Texts texts) {
        List<String> res = asStringList(raw.get("res"), path + ".res", List.of(), texts);
        List<String> assets = asStringList(raw.get("assets"), path + ".assets", List.of(), texts);
        Map<String, Object> features = asObject(
                raw.getOrDefault("buildFeatures", java.util.Map.of()),
                path + ".buildFeatures", texts);
        List<AndroidFacet.BuildConfigField> fields = new ArrayList<>();
        List<Map<String, Object>> fieldsRaw = asObjectList(
                raw.get("buildConfigFields"), path + ".buildConfigFields",
                List.of(), texts);
        for (int i = 0; i < fieldsRaw.size(); i++) {
            String c = path + ".buildConfigFields[" + i + "]";
            Map<String, Object> field = fieldsRaw.get(i);
            fields.add(new AndroidFacet.BuildConfigField(
                    asString(field.get("type"), c + ".type", texts),
                    asString(field.get("name"), c + ".name", texts),
                    asString(field.get("value"), c + ".value", texts)));
        }
        Map<String, String> markers = new java.util.LinkedHashMap<>();
        Map<String, Object> markersRaw = asObject(
                raw.getOrDefault("manifestPlaceholders", java.util.Map.of()),
                path + ".manifestPlaceholders", texts);
        for (Map.Entry<String, Object> entered : markersRaw.entrySet()) {
            if (!(entered.getValue() instanceof String value) || value.isBlank()) {
                throw new ModelException(texts.codecPlaceholderNotString(path,
                        entered.getKey()));
            }
            markers.put(entered.getKey(), value);
        }
        AndroidFacet facet = new AndroidFacet(
                asString(raw.get("manifest"), path + ".manifest", texts),
                res,
                assets,
                asInt(raw.get("minSdk"), path + ".minSdk", texts),
                asInt(raw.get("targetSdk"), path + ".targetSdk", texts),
                raw.containsKey("applicationId")
                        ? asString(raw.get("applicationId"), path + ".applicationId", texts)
                        : null,
                asString(raw.get("namespace"), path + ".namespace", texts),
                asInt(raw.get("versionCode"), path + ".versionCode",
                        AndroidFacet.DEFAULT_VERSION_CODE, texts),
                asString(raw.get("versionName"), path + ".versionName",
                        AndroidFacet.DEFAULT_VERSION_NAME, texts),
                new AndroidFacet.BuildFeatures(
                        asBoolean(features.get("buildConfig"),
                                path + ".buildFeatures.buildConfig", false, texts),
                        asBoolean(features.get("viewBinding"),
                                path + ".buildFeatures.viewBinding", false, texts),
                        asBoolean(features.get("compose"),
                                path + ".buildFeatures.compose", false, texts)),
                fields,
                markers,
                readResValues(raw, path, texts),
                readReleaseType(raw, path, texts),
                // Chantier 8 : clés optionnelles — un modèle d'avant les
                // ignore et les défauts suivent (targetSdk, AGP 8).
                asInt(raw.get("compileSdk"), path + ".compileSdk",
                        asInt(raw.get("targetSdk"), path + ".targetSdk", texts), texts),
                asBoolean(raw.get("nonTransitiveRClass"),
                        path + ".nonTransitiveRClass", true, texts),
                asBoolean(raw.get("nonFinalResIds"),
                        path + ".nonFinalResIds", true, texts));
        checkRelativePaths(path, res, "res", texts);
        checkRelativePaths(path, assets, "assets", texts);
        return facet;
    }

    /**
     * La variante RELEASE de la facette (chantier 7) : objet optionnel
     * {@code release} — absent : {@link AndroidFacet.ReleaseBuildType#NONE}
     * (les défauts d'AGP, clé de débogage avec AVERTISSEMENT à la signature).
     */
    private static AndroidFacet.ReleaseBuildType readReleaseType(Map<String, Object> raw,
                                                                 String path, Texts texts) {
        if (!(raw.get("release") instanceof Map<?, ?>)) {
            return AndroidFacet.ReleaseBuildType.NONE;
        }
        Map<String, Object> release = asObject(raw.get("release"), path + ".release", texts);
        List<AndroidFacet.BuildConfigField> fields = new ArrayList<>();
        List<Map<String, Object>> fieldsRaw = asObjectList(
                release.get("buildConfigFields"), path + ".release.buildConfigFields",
                List.of(), texts);
        for (int i = 0; i < fieldsRaw.size(); i++) {
            String c = path + ".release.buildConfigFields[" + i + "]";
            Map<String, Object> field = fieldsRaw.get(i);
            fields.add(new AndroidFacet.BuildConfigField(
                    asString(field.get("type"), c + ".type", texts),
                    asString(field.get("name"), c + ".name", texts),
                    asString(field.get("value"), c + ".value", texts)));
        }
        List<AndroidFacet.ResValue> resValues = new ArrayList<>();
        List<Map<String, Object>> resRaw = asObjectList(
                release.get("resValues"), path + ".release.resValues", List.of(), texts);
        for (int i = 0; i < resRaw.size(); i++) {
            String c = path + ".release.resValues[" + i + "]";
            Map<String, Object> entry = resRaw.get(i);
            resValues.add(new AndroidFacet.ResValue(
                    asString(entry.get("type"), c + ".type", texts),
                    asString(entry.get("name"), c + ".name", texts),
                    asString(entry.get("value"), c + ".value", texts)));
        }
        return new AndroidFacet.ReleaseBuildType(
                asBoolean(release.get("minifyEnabled"),
                        path + ".release.minifyEnabled", false, texts),
                asBoolean(release.get("shrinkResources"),
                        path + ".release.shrinkResources", false, texts),
                asStringList(release.get("proguardFiles"),
                        path + ".release.proguardFiles", List.of(), texts),
                release.containsKey("signingStoreFile")
                        ? asString(release.get("signingStoreFile"),
                                path + ".release.signingStoreFile", texts)
                        : null,
                release.containsKey("signingKeyAlias")
                        ? asString(release.get("signingKeyAlias"),
                                path + ".release.signingKeyAlias", texts)
                        : null,
                fields, resValues);
    }

    /**
     * Les resValue de la facette (constat F4) : liste optionnelle
     * {@code [{type, name, value}]} — vide par défaut.
     */
    private static List<AndroidFacet.ResValue> readResValues(Map<String, Object> raw,
                                                             String path, Texts texts) {
        List<AndroidFacet.ResValue> resValues = new ArrayList<>();
        List<Map<String, Object>> rawList = asObjectList(
                raw.get("resValues"), path + ".resValues", List.of(), texts);
        for (int i = 0; i < rawList.size(); i++) {
            String c = path + ".resValues[" + i + "]";
            Map<String, Object> entry = rawList.get(i);
            resValues.add(new AndroidFacet.ResValue(
                    asString(entry.get("type"), c + ".type", texts),
                    asString(entry.get("name"), c + ".name", texts),
                    asString(entry.get("value"), c + ".value", texts)));
        }
        return resValues;
    }

    /**
     * Vérifie que les dépendances de projet pointent vers des modules connus.
     */
    private static void checkProjectDependencies(List<ForgeModule> modules,
            Texts texts) {
        Set<String> names = new HashSet<>();
        modules.forEach(m -> names.add(m.name()));
        for (ForgeModule module : modules) {
            for (ModuleDependency dep : module.dependencies()) {
                if (dep instanceof ModuleDependency.ProjectDependency project) {
                    if (project.module().equals(module.name())) {
                        throw new ModelException(texts.codecModuleSelfDependency(
                                module.name()));
                    }
                    if (!names.contains(project.module())) {
                        throw new ModelException(texts.codecModuleUnknownDependency(
                                module.name(), project.module()));
                    }
                }
            }
            // Mêmes règles pour le source set de test (L3).
            for (ModuleDependency dep : module.testDependencies()) {
                if (dep instanceof ModuleDependency.ProjectDependency project) {
                    if (project.module().equals(module.name())) {
                        throw new ModelException(texts.codecModuleSelfDependencyTest(
                                module.name()));
                    }
                    if (!names.contains(project.module())) {
                        throw new ModelException(texts.codecModuleUnknownDependencyTest(
                                module.name(), project.module()));
                    }
                }
            }
        }
    }

    /**
     * Refuse les chemins absolus et les remontées de répertoire.
     */
    private static void checkRelativePaths(String owner, List<String> paths,
            String field, Texts texts) {
        for (String path : paths) {
            Path p = Path.of(path);
            if (p.isAbsolute() || path.contains("..")) {
                throw new ModelException(texts.codecForbiddenPath(owner, field, path));
            }
        }
    }

    /**
     * Valide la forme d'une coordonnée Maven de processeur d'annotations
     * ({@code g:a:v} — exactement deux deux-points, aucune partie vide) : le refus
     * au plus près du champ fautif vaut mieux qu'un échec tardif du résolveur.
     */
    private static void checkCoordinate(String coordinate, String field, Texts texts) {
        String[] parts = coordinate == null ? new String[0] : coordinate.split(":");
        if (parts.length != 3 || parts[0].isBlank() || parts[1].isBlank()
                || parts[2].isBlank()) {
            throw new ModelException(texts.codecCoordinateInvalid(field, coordinate));
        }
    }

    /** Convertit en objet JSON avec message d'erreur contextualisé. */
    private static Map<String, Object> asObject(Object value, String path,
        Texts texts) {
        if (value instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) map;
            return result;
        }
        throw new ModelException(texts.codecObjectExpected(path,
                descriptionType(value, texts)));
    }

    /** Convertit en liste d'objets JSON (valeur par défaut si absent). */
    private static List<Map<String, Object>> asObjectList(Object value, String path,
                                                          List<Map<String, Object>> defaultValue,
                                                          Texts texts) {
        if (value == null) {
            if (defaultValue == null) {
                return null;
            }
            return defaultValue;
        }
        if (!(value instanceof List<?> list)) {
            throw new ModelException(texts.codecListExpected(path,
                    descriptionType(value, texts)));
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            result.add(asObject(list.get(i), path + "[" + i + "]", texts));
        }
        return result;
    }

    /** Convertit en chaîne non vide. */
    private static String asString(Object value, String path, String defaultValue,
        Texts texts) {
        return value == null ? defaultValue : asString(value, path, texts);
    }

    private static String asString(Object value, String path, Texts texts) {
        if (value instanceof String s && !s.isBlank()) {
            return s;
        }
        throw new ModelException(texts.codecNonEmptyStringExpected(path,
                descriptionType(value, texts)));
    }

    /** Convertit en entier (valeur par défaut si absent). */
    private static int asInt(Object value, String path, int defaultValue,
            Texts texts) {
        if (value == null) {
            return defaultValue;
        }
        return asInt(value, path, texts);
    }

    /** Convertit en entier obligatoire. */
    private static int asInt(Object value, String path, Texts texts) {
        if (value instanceof Long l) {
            if (l < Integer.MIN_VALUE || l > Integer.MAX_VALUE) {
                throw new ModelException(texts.codecIntegerOutOfRange(path, l));
            }
            return l.intValue();
        }
        if (value instanceof Double of && of == Math.floor(of) && !of.isInfinite()) {
            return (int) (double) of;
        }
        throw new ModelException(texts.codecIntegerExpected(path,
                descriptionType(value, texts)));
    }

    /** Convertit en liste de chaînes (valeur par défaut si absent). */
    private static List<String> asStringList(Object value, String path,
                                             List<String> defaultValue,
                                             Texts texts) {
        if (value == null) {
            return defaultValue;
        }
        if (!(value instanceof List<?> list)) {
            throw new ModelException(texts.codecStringListExpected(path,
                    descriptionType(value, texts)));
        }
        List<String> result = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            if (!(list.get(i) instanceof String s) || s.isBlank()) {
                throw new ModelException(texts.codecIndexedNonEmptyString(path, i));
            }
            result.add(s);
        }
        return result;
    }

    /** Convertit en booléen (valeur par défaut si absent). */
    private static boolean asBoolean(Object value, String path,
            boolean defaultValue, Texts texts) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        throw new ModelException(texts.codecBooleanExpected(path,
                descriptionType(value, texts)));
    }

    /** Description du type JSON trouvé, pour les messages d'erreur. */
    private static String descriptionType(Object value, Texts texts) {
        if (value == null) {
            return texts.codecTypeAbsent();
        }
        if (value instanceof String) {
            return texts.codecTypeString(value);
        }
        if (value instanceof Long || value instanceof Double) {
            return texts.codecTypeNumber(value);
        }
        if (value instanceof Boolean) {
            return texts.codecTypeBoolean(value);
        }
        if (value instanceof List) {
            return texts.codecTypeList();
        }
        return texts.codecTypeObject();
    }
}
