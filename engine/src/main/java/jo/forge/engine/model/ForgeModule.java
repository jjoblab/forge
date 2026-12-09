package jo.forge.engine.model;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Un module d'un projet Forge (décision D-11).
 *
 * <p>Le module est purement déclaratif : des chemins relatifs, des dépendances, des
 * options. Toute la logique de build vit dans les tâches, pas ici. Le répertoire du
 * module sur le disque porte son nom ({@code <racine>/<nom>/} — le nom-chemin Gradle
 * d'un module imbriqué se traduit, {@code libs:core} vit en {@code libs/core}).</p>
 *
 * <p>Depuis le lot L3, le module porte un SOURCE SET DE TEST : répertoires et
 * dépendances propres ({@code testSources}, {@code testResources},
 * {@code testDependencies} — conventions {@code src/test/java},
 * {@code src/test/resources}). Les tâches {@code <module>:compileTestJava} et
 * {@code <module>:test} l'exécutent (les agrégats {@code test} et {@code build}
 * existent dès lors — le constat F-6 est fermé).</p>
 *
 * @param name        nom unique du module (identifiant de répertoire et de tâche).
 * @param type        type du module (pipeline applicable).
 * @param javaRelease niveau Java de compilation ({@code --release} du compilateur —
 *                    cible JVM de kotlinc pour un module Kotlin).
 * @param sources     répertoires sources, relatifs au répertoire du module (Java,
 *                    Kotlin ou les deux selon {@code language}).
 * @param resources   répertoires de ressources Java, relatifs au répertoire du module.
 * @param dependencies dépendances du module (projets frères et coordonnées Maven).
 * @param android     facette Android (types {@code application} et
 *                    {@code android-library} uniquement, sinon absente).
 * @param language    langage principal du module depuis v0.2.9 : {@code java}
 *                    (défaut) ou {@code kotlin} (feuille de route langages —
 *                    {@code compileKotlin} avant {@code compileJava}).
 * @param testSources répertoires sources de TEST (convention selon le langage :
 *                    {@code src/test/java} PUIS {@code src/test/kotlin} pour un
 *                    module Kotlin — null = convention, liste vide = aucun test).
 * @param testResources répertoires de ressources de TEST (null =
 *                    {@code src/test/resources}).
 * @param testDependencies dépendances de TEST ({@code testImplementation} et sœurs —
 *                    jamais sur le classpath de la compilation principale).
 * @param annotationProcessors coordonnées Maven des processeurs d'annotations JAVA
 *                    ({@code annotationProcessor 'g:a:v'} — v0.4.3 : ils s'exécutent
 *                    à la compilation Java du module, ECJ exécutant en processus
 *                    les processeurs {@code javax.annotation.processing} ; sources
 *                    générées sous {@code <module>/build/generated/sources/annotations}).
 * @param kaptProcessors coordonnées des processeurs KAPT ({@code kapt 'g:a:v'}) — LUS
 *                    mais JAMAIS EXÉCUTÉS (limite documentée : kapt exige le
 *                    frontal javac et sa génération de stubs, non livrable sous
 *                    Forge) ; leur présence échoue la compilation du module avec
 *                    un diagnostic honnête plutôt qu'un mur de références non
 *                    résolues — KSP est le chemin exécuté (v0.4.4).
 * @param kspOptions   options des processeurs KSP ({@code ksp { arg("clef",
 *                    "valeur") }} — constat F7 : {@code room.schemaLocation} et
 *                    compagnie rejoignent la tâche {@code <module>:kspKotlin}),
 *                    statiques, lues de l'import.
 * @param kspProcessors coordonnées des processeurs KSP ({@code ksp 'g:a:v'} — v0.4.4 :
 *                    ils S'EXÉCUTENT à la tâche {@code <module>:kspKotlin},
 *                    AVANT les compilations, par le frontal autonome KSP2 chargé
 *                    par réflexion ; les sources générées vivent sous
 *                    {@code <module>/build/generated/sources/ksp} et rejoignent
 *                    la compilation jointe Kotlin comme Java — voir
 *                    {@link jo.forge.engine.pipeline.java.KspTask}).
 */
public record ForgeModule(String name, ModuleType type, int javaRelease,
                          List<String> sources, List<String> resources,
                          List<ModuleDependency> dependencies,
                          Optional<AndroidFacet> android, String language,
                          List<String> testSources, List<String> testResources,
                          List<ModuleDependency> testDependencies,
                          List<String> annotationProcessors,
                          List<String> kaptProcessors,
                          List<String> kspProcessors,
                          Map<String, String> kspOptions,
                          List<String> kotlinCompilerPlugins) {

    /** Langage par défaut quand le modèle ne le précise pas. */
    public static final String LANGUAGE_JAVA = "java";

    /** Langage Kotlin (feuille de route langages, v0.2.9). */
    public static final String LANGUAGE_KOTLIN = "kotlin";

    /** Niveau Java par défaut quand le modèle ne le précise pas. */
    public static final int DEFAULT_JAVA_RELEASE = 17;

    /**
     * Constructeur historique sans langage (défaut : Java) — modules et tests
     * existants.
     *
     * @param name        nom unique du module.
     * @param type        type du module.
     * @param javaRelease niveau Java de compilation.
     * @param sources     répertoires sources Java.
     * @param resources   répertoires de ressources.
     * @param dependencies dépendances du module.
     * @param android     facette Android (facultative).
     */
    public ForgeModule(String name, ModuleType type, int javaRelease,
                       List<String> sources, List<String> resources,
                       List<ModuleDependency> dependencies,
                       Optional<AndroidFacet> android) {
        this(name, type, javaRelease, sources, resources, dependencies, android,
                LANGUAGE_JAVA);
    }

    /**
     * Constructeur avec langage, sans source set de test (conventions appliquées).
     *
     * @param name        nom unique du module.
     * @param type        type du module.
     * @param javaRelease niveau Java de compilation.
     * @param sources     répertoires sources.
     * @param resources   répertoires de ressources.
     * @param dependencies dépendances du module.
     * @param android     facette Android (facultative).
     * @param language    langage principal du module.
     */
    public ForgeModule(String name, ModuleType type, int javaRelease,
                       List<String> sources, List<String> resources,
                       List<ModuleDependency> dependencies,
                       Optional<AndroidFacet> android, String language) {
        this(name, type, javaRelease, sources, resources, dependencies, android,
                language, null, null, null, List.of(), List.of());
    }

    /**
     * Constructeur historique à treize arguments (processeurs kapt/KSP confondus —
     * les sites d'avant la v0.4.4) : la liste devient KAPT seul, KSP vide.
     *
     * @param name        nom unique du module.
     * @param type        type du module.
     * @param javaRelease niveau Java de compilation.
     * @param sources     répertoires sources.
     * @param resources   répertoires de ressources.
     * @param dependencies dépendances du module.
     * @param android     facette Android (facultative).
     * @param language    langage principal du module.
     * @param testSources répertoires sources de TEST.
     * @param testResources répertoires de ressources de TEST.
     * @param testDependencies dépendances de TEST.
     * @param annotationProcessors processeurs d'annotations JAVA.
     * @param kaptProcessors processeurs KAPT/KSP d'avant la v0.4.4 (KAPT ici).
     */
    public ForgeModule(String name, ModuleType type, int javaRelease,
                       List<String> sources, List<String> resources,
                       List<ModuleDependency> dependencies,
                       Optional<AndroidFacet> android, String language,
                       List<String> testSources, List<String> testResources,
                       List<ModuleDependency> testDependencies,
                       List<String> annotationProcessors,
                       List<String> kaptProcessors) {
        this(name, type, javaRelease, sources, resources, dependencies, android,
                language, testSources, testResources, testDependencies,
                annotationProcessors, kaptProcessors, List.of(), Map.of(),
                List.of());
    }

    /**
     * Constructeur historique à onze arguments (source set de test, sans processeurs
     * d'annotations) — les sites d'avant la v0.4.3.
     *
     * @param name        nom unique du module.
     * @param type        type du module.
     * @param javaRelease niveau Java de compilation.
     * @param sources     répertoires sources.
     * @param resources   répertoires de ressources.
     * @param dependencies dépendances du module.
     * @param android     facette Android (facultative).
     * @param language    langage principal du module.
     * @param testSources répertoires sources de TEST.
     * @param testResources répertoires de ressources de TEST.
     * @param testDependencies dépendances de TEST.
     */
    public ForgeModule(String name, ModuleType type, int javaRelease,
                       List<String> sources, List<String> resources,
                       List<ModuleDependency> dependencies,
                       Optional<AndroidFacet> android, String language,
                       List<String> testSources, List<String> testResources,
                       List<ModuleDependency> testDependencies) {
        this(name, type, javaRelease, sources, resources, dependencies, android,
                language, testSources, testResources, testDependencies,
                List.of(), List.of());
    }

    /**
     * Valide et fige le module.
     *
     * @throws ModelException si un nom est vide, si le langage est inconnu, si la
     *                        facette Android manque là où elle est obligatoire ou est
     *                        présente là où elle est interdite.
     */
    public ForgeModule {
        if (name == null || name.isBlank()) {
            throw new ModelException("Module sans nom");
        }
        javaRelease = javaRelease <= 0 ? DEFAULT_JAVA_RELEASE : javaRelease;
        sources = sources == null ? List.of() : List.copyOf(sources);
        resources = resources == null ? List.of() : List.copyOf(resources);
        dependencies = dependencies == null ? List.of() : List.copyOf(dependencies);
        android = android == null ? Optional.empty() : android;
        language = language == null || language.isBlank() ? LANGUAGE_JAVA : language;
        // Source set de test (L3) : null = convention du langage, liste explicite
        // (même vide) = la valeur déclarée.
        testSources = testSources == null
                ? (LANGUAGE_KOTLIN.equals(language)
                ? List.of("src/test/kotlin", "src/test/java")
                : List.of("src/test/java"))
                : List.copyOf(testSources);
        testResources = testResources == null
                ? List.of("src/test/resources") : List.copyOf(testResources);
        testDependencies = testDependencies == null
                ? List.of() : List.copyOf(testDependencies);
        annotationProcessors = annotationProcessors == null
                ? List.of() : List.copyOf(annotationProcessors);
        kaptProcessors = kaptProcessors == null
                ? List.of() : List.copyOf(kaptProcessors);
        kspProcessors = kspProcessors == null
                ? List.of() : List.copyOf(kspProcessors);
        kspOptions = kspOptions == null ? Map.of() : Map.copyOf(kspOptions);
        // Chantier 10 : les plugins compilateur Kotlin DÉCLARÉS (identifiants
        // Gradle canoniques — les alias de parcelize y sont normalisés).
        kotlinCompilerPlugins = kotlinCompilerPlugins == null
                ? List.of() : List.copyOf(kotlinCompilerPlugins);
        boolean androidType = type == ModuleType.APPLICATION
                || type == ModuleType.ANDROID_LIBRARY;
        if (!LANGUAGE_JAVA.equals(language) && !LANGUAGE_KOTLIN.equals(language)) {
            throw new ModelException("Module " + name + " : langage inconnu \""
                    + language + "\" (attendu : " + LANGUAGE_JAVA + " ou "
                    + LANGUAGE_KOTLIN + ")");
        }
        // Android+Kotlin est admis depuis v0.2.11 : la chaîne Android enchaîne
        // compileKotlin (compilation jointe avec le R.java compris) avant
        // compileJava — même politique que les java-library. Compose, lui, reste
        // au-delà (plugin compilateur + dépendances, feuille de route).
        if (androidType && android.isEmpty()) {
            throw new ModelException("Module " + name
                    + " : le type " + type.wireName() + " exige une facette Android");
        }
        if (!androidType && android.isPresent()) {
            throw new ModelException("Module " + name
                    + " : facette Android interdite pour le type " + type.wireName());
        }
    }

    /**
     * Indique si le module est Android (facette présente : {@code application}
     * ou {@code android-library}) — les noms de tâches y sont les noms AGP de
     * la variante debug (D-44).
     *
     * @return {@code true} pour un module Android.
     */
    public boolean isAndroid() {
        return android.isPresent();
    }

    /**
     * Indique si le module est écrit en Kotlin (tâche {@code compileKotlin} en tête
     * de chaîne).
     *
     * @return {@code true} pour un module Kotlin.
     */
    public boolean isKotlin() {
        return LANGUAGE_KOTLIN.equals(language);
    }

    /**
     * Les sources de test du module, convention comprise — null se résout
     * (convention du langage), une liste explicite reste telle quelle.
     *
     * @return les répertoires de sources de test (jamais nul).
     */
    public List<String> effectiveTestSources() {
        return testSources;
    }

    /**
     * Nom de la tâche de compilation des tests de ce module (module JVM :
     * le nom du plugin Java — les modules Android n'ont pas de tâche de test).
     *
     * @return {@code <module>:compileTestJava}.
     */
    public String compileTestTaskName() {
        return name + ":compileTestJava";
    }

    /**
     * Nom de la tâche d'exécution des tests de ce module (module JVM).
     *
     * @return {@code <module>:test}.
     */
    public String testTaskName() {
        return name + ":test";
    }

    /**
     * Nom de la tâche de compilation Java de ce module — le nom AGP de la
     * variante debug pour un module Android, le nom du plugin Java sinon
     * (D-44).
     *
     * @return {@code <module>:compileDebugJavaWithJavac} (Android) ou
     *         {@code <module>:compileJava} (JVM).
     */
    public String compileTaskName() {
        return name + (isAndroid()
                ? ":compileDebugJavaWithJavac" : ":compileJava");
    }

    /**
     * Nom de la tâche de compilation Kotlin de ce module — le nom AGP de la
     * variante debug pour un module Android, le nom du plugin Kotlin sinon
     * (D-44).
     *
     * @return {@code <module>:compileDebugKotlin} (Android) ou
     *         {@code <module>:compileKotlin} (JVM).
     */
    public String kotlinCompileTaskName() {
        return name + (isAndroid()
                ? ":compileDebugKotlin" : ":compileKotlin");
    }

    /**
     * Nom de la tâche de génération KSP de ce module (v0.4.4) — le nom du
     * frontal KSP2 pour un module Android (vérifié sur build réel AGP,
     * D-44).
     *
     * @return {@code <module>:kspDebugKotlin} (Android) ou
     *         {@code <module>:kspKotlin} (JVM).
     */
    public String kspTaskName() {
        return name + (isAndroid() ? ":kspDebugKotlin" : ":kspKotlin");
    }

    /**
     * Nom de la tâche de compilation Kotlin des TESTS de ce module (v0.4.2 :
     * les sources {@code .kt} du source set de test compilent enfin — avant,
     * elles étaient déclarées dans le modèle et jamais compilées). Module
     * JVM seulement.
     *
     * @return {@code <module>:compileTestKotlin}.
     */
    public String kotlinCompileTestTaskName() {
        return name + ":compileTestKotlin";
    }

    /**
     * Nom de la tâche de packaging jar de ce module. Un module Android de
     * type {@code android-library} produit AUSSI un jar (V1 : la chaîne
     * s'arrête aux classes, l'AAR est l'écart consigné — D-44 refuse de
     * nommer {@code bundleDebugAar} un jar qui n'est pas un AAR).
     *
     * @return {@code <module>:jar}.
     */
    public String jarTaskName() {
        return name + ":jar";
    }
}
