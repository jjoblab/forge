package jo.forge.engine.importgradle;

import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ModelException;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModuleDependency;
import jo.forge.engine.model.ModuleType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests de l'import Gradle statique : projet multi-modules typique, portées, dépôts,
 * bloc android, limites (constructions ignorées avec avertissement, namespace
 * obligatoire pour une application).
 */
class ImportGradleTest {

    @TempDir
    Path temporaire;

    @Test
    void importeUnProjetTypique() throws IOException {
        écrire("settings.gradle", """
                rootProject.name = 'demo'
                include ':core', ':app'
                """);
        écrire("build.gradle", """
                repositories {
                    google()
                    mavenCentral()
                }
                """);
        écrire("core/build.gradle", """
                plugins {
                    id 'java-library'
                }
                dependencies {
                    api 'com.exemple:outils:1.2.3'
                    implementation 'org.autre:chose:2.0'
                }
                """);
        écrire("app/build.gradle", """
                plugins {
                    id 'com.android.application'
                }
                android {
                    namespace 'demo.app'
                    compileSdk 34
                    defaultConfig {
                        applicationId 'fr.demo.app'
                        minSdk 28
                        targetSdk 34
                    }
                }
                dependencies {
                    implementation project(':core')
                    compileOnly 'com.exemple:annots:5.0'
                }
                """);

        ImportGradle.RésultatImport résultat = ImportGradle.importerAverti(temporaire);
        ForgeModel modèle = résultat.modèle();

        assertEquals(2, modèle.modules().size());
        assertEquals(2, modèle.repositories().size(),
                "google() et mavenCentral() du build racine");
        ForgeModule core = modèle.module("core").orElseThrow();
        assertEquals(ModuleType.JAVA_LIBRARY, core.type());
        assertEquals(2, core.dependencies().size());
        ModuleDependency.MavenDependency api = (ModuleDependency.MavenDependency)
                core.dependencies().get(0);
        assertEquals(jo.forge.engine.model.DependencyScope.API, api.scope());

        ForgeModule app = modèle.module("app").orElseThrow();
        assertEquals(ModuleType.APPLICATION, app.type());
        var facette = app.android().orElseThrow();
        assertEquals(28, facette.minSdk());
        assertEquals(34, facette.targetSdk());
        assertEquals("demo.app", facette.namespace());
        assertEquals("fr.demo.app", facette.applicationId());
        assertTrue(app.dependencies().stream()
                        .anyMatch(d -> d instanceof ModuleDependency.ProjectDependency p
                                && p.module().equals("core")),
                "la dépendance de projet est reconnue");
        assertTrue(résultat.avertissements().isEmpty(),
                "aucune construction ignorée dans ce projet typique : "
                        + résultat.avertissements());
    }

    @Test
    void leModèleRéimportéEstConstruisableParLeCodec() throws IOException {
        écrire("settings.gradle", "include ':core'\n");
        écrire("core/build.gradle", """
                plugins { id 'java-library' }
                dependencies { implementation 'com.exemple:o:1.0' }
                """);
        ForgeModel modèle = ImportGradle.importer(temporaire);
        // Le JSON produit est relu par le codec officiel : l'import ne crée jamais
        // un modèle que le moteur refuserait.
        ForgeModel relu = jo.forge.engine.model.ModelCodec.parse(
                jo.forge.engine.model.ModelCodec.write(modèle));
        assertEquals(modèle, relu);
    }

    @Test
    void constructionsInconnuesIgnoréesAvecAvertissement() throws IOException {
        écrire("settings.gradle", "include ':a'\n");
        écrire("build.gradle", """
                repositories {
                    maven { url 'https://perso.fr/maven' }
                }
                """);
        écrire("a/build.gradle", """
                plugins { id 'java-library' }
                dependencies {
                    implementation "$outilsVersion"
                    testImplementation 'junit:junit:4.13'
                }
                """);

        ImportGradle.RésultatImport résultat = ImportGradle.importerAverti(temporaire);
        assertTrue(résultat.avertissements().stream().anyMatch(a ->
                        a.contains("perso.fr")),
                "dépôt personnalisé ignoré avec avertissement : "
                        + résultat.avertissements());
        assertTrue(résultat.avertissements().stream().anyMatch(a ->
                        a.contains("outilsVersion")),
                "interpolation non résolue signalée : " + résultat.avertissements());
        // Lot L3 : testImplementation est IMPORTÉE comme dépendance de test —
        // plus jamais ignorée (le constat F-6 est fermé).
        ForgeModule moduleA = résultat.modèle().module("a").orElseThrow();
        assertTrue(moduleA.testDependencies().stream()
                        .anyMatch(d -> d instanceof ModuleDependency.MavenDependency m
                                && "junit".equals(m.group())
                                && "4.13".equals(m.version())),
                "testImplementation 'junit:junit:4.13' devient une dépendance de"
                        + " test : " + moduleA.testDependencies());
        assertTrue(résultat.avertissements().stream()
                        .noneMatch(a -> a.contains("testImplementation")),
                "plus d'avertissement sur testImplementation : "
                        + résultat.avertissements());
        assertTrue(moduleA.dependencies().isEmpty());
    }

    @Test
    void applicationSansNamespaceRefuséeAvecMessageClair() throws IOException {
        écrire("settings.gradle", "include ':app'\n");
        écrire("app/build.gradle", """
                plugins { id 'com.android.application' }
                android {
                    compileSdk 34
                }
                """);
        ModelException refus = assertThrows(
                ModelException.class,
                () -> ImportGradle.importer(temporaire));
        assertTrue(refus.getMessage().contains("namespace"),
                "le message cite le champ manquant : " + refus.getMessage());
    }

    @Test
    void sansSettingsGradleRefusPropre() {
        ModelException refus = assertThrows(
                ModelException.class,
                () -> ImportGradle.importer(temporaire));
        assertTrue(refus.getMessage().contains("settings.gradle"));
    }

    /**
     * v0.2.18 : les constructions de génération de code et de configuration
     * du script sont importées — buildFeatures, buildConfigField,
     * versionCode/versionName, manifestPlaceholders, compileOptions (niveau
     * Java), plugin Kotlin (langage du module).
     */
    @Test
    void importeGénérationEtConfiguration() throws IOException {
        écrire("settings.gradle", "include ':app'\n");
        écrire("app/build.gradle", """
                plugins {
                    id 'com.android.application'
                    id 'org.jetbrains.kotlin.android'
                }
                android {
                    namespace 'demo.app'
                    compileSdk 34
                    compileOptions {
                        sourceCompatibility JavaVersion.VERSION_17
                    }
                    defaultConfig {
                        applicationId 'fr.demo.app'
                        minSdk 28
                        targetSdk 34
                        versionCode 7
                        versionName "1.7"
                        manifestPlaceholders = [hôteDeFrais: "frais.exemple.com"]
                        buildConfigField "String", "API_HOST", "\\"https://api.exemple.com\\""
                    }
                    buildFeatures {
                        viewBinding true
                        buildConfig true
                    }
                }
                """);

        ImportGradle.RésultatImport résultat = ImportGradle.importerAverti(temporaire);
        ForgeModule app = résultat.modèle().module("app").orElseThrow();
        var facette = app.android().orElseThrow();

        assertTrue(app.estKotlin(),
                "le plugin org.jetbrains.kotlin.android importe le module comme Kotlin");
        assertEquals(17, app.javaRelease(),
                "compileOptions.sourceCompatibility devient le niveau Java du module");
        assertEquals(7, facette.versionCode());
        assertEquals("1.7", facette.versionName());
        assertTrue(facette.buildFeatures().viewBinding());
        assertTrue(facette.buildFeatures().buildConfig());
        assertEquals(1, facette.buildConfigFields().size());
        assertEquals("API_HOST", facette.buildConfigFields().get(0).name());
        assertEquals("\"https://api.exemple.com\"",
                facette.buildConfigFields().get(0).value(),
                "l'expression Java passe verbatim (guillemets inclus)");
        assertEquals("frais.exemple.com",
                facette.manifestPlaceholders().get("hôteDeFrais"));
        assertTrue(résultat.avertissements().isEmpty(),
                "une écriture Gradle moderne s'importe sans bruit : "
                        + résultat.avertissements());

        // Le modèle réimporté est relisible par le codec (boucle import →
        // forge.json → moteur).
        ForgeModel relu = jo.forge.engine.model.ModelCodec.parse(
                jo.forge.engine.model.ModelCodec.write(résultat.modèle()));
        assertEquals(résultat.modèle(), relu);
    }

    /**
     * Critère d'acceptation 6.7.3 : pour une fixture Groovy, la version KTS
     * ÉQUIVALENTE produit un ForgeModel égal — les deux DSL disent la même
     * chose, l'import le comprend pareil (test de propriété du lot L1).
     */
    @Test
    void paritéGroovyEtKts() throws IOException {
        // Groovy (DSL originel).
        écrire("settings.gradle", String.join("\n",
                "dependencyResolutionManagement {",
                "    repositories {",
                "        mavenCentral()",
                "        google()",
                "    }",
                "}",
                "include ':core', ':app'",
                ""));
        écrire("core/build.gradle", String.join("\n",
                "plugins { id 'java-library' }",
                "repositories { mavenCentral() }",
                "dependencies {",
                "    api 'com.exemple:outils:1.2.3'",
                "    implementation project(':core')".replace("':core'", "':app'"),
                "}",
                "compileOptions { sourceCompatibility JavaVersion.VERSION_17 }",
                ""));
        écrire("app/build.gradle", String.join("\n",
                "plugins {",
                "    id 'com.android.application'",
                "    id 'org.jetbrains.kotlin.android'",
                "}",
                "android {",
                "    namespace 'demo.app'",
                "    compileSdk 34",
                "    defaultConfig {",
                "        applicationId 'fr.demo.app'",
                "        minSdk 28",
                "        targetSdk 34",
                "        versionCode 7",
                "        versionName '1.7'",
                "        manifestPlaceholders = [hôte: 'frais.exemple.com']",
                "        buildConfigField 'String', 'API_HOST', '\"https://api.exemple.com\"'",
                "    }",
                "    buildFeatures {",
                "        viewBinding true",
                "    }",
                "    compileOptions {",
                "        sourceCompatibility JavaVersion.VERSION_17",
                "    }",
                "}",
                "dependencies {",
                "    implementation 'androidx.core:core:1.12.0'",
                "    implementation project(':core')",
                "}",
                ""));

        ImportGradle.RésultatImport groovy = ImportGradle.importerAverti(temporaire);
        assertTrue(groovy.avertissements().isEmpty(),
                "la fixture Groovy s'importe sans bruit : " + groovy.avertissements());

        // KTS : mêmes déclarations, autre syntaxe.
        java.nio.file.Files.move(temporaire.resolve("settings.gradle"),
                temporaire.resolve("settings.gradle.kts"));
        écrire("settings.gradle.kts", String.join("\n",
                "dependencyResolutionManagement {",
                "    repositories {",
                "        mavenCentral()",
                "        google()",
                "    }",
                "}",
                "include(\":core\", \":app\")",
                ""));
        java.nio.file.Files.deleteIfExists(temporaire.resolve("core/build.gradle"));
        écrire("core/build.gradle.kts", String.join("\n",
                "plugins { id(\"java-library\") }",
                "repositories { mavenCentral() }",
                "dependencies {",
                "    api(\"com.exemple:outils:1.2.3\")",
                "    implementation(project(\":app\"))",
                "}",
                "compileOptions { sourceCompatibility = JavaVersion.VERSION_17 }",
                ""));
        java.nio.file.Files.deleteIfExists(temporaire.resolve("app/build.gradle"));
        écrire("app/build.gradle.kts", String.join("\n",
                "plugins {",
                "    id(\"com.android.application\")",
                "    id(\"org.jetbrains.kotlin.android\")",
                "}",
                "android {",
                "    namespace = \"demo.app\"",
                "    compileSdk = 34",
                "    defaultConfig {",
                "        applicationId = \"fr.demo.app\"",
                "        minSdk = 28",
                "        targetSdk = 34",
                "        versionCode = 7",
                "        versionName = \"1.7\"",
                "        manifestPlaceholders = mapOf(\"hôte\" to \"frais.exemple.com\")",
                "        buildConfigField(\"String\", \"API_HOST\", \"\\\"https://api.exemple.com\\\"\")",
                "    }",
                "    buildFeatures {",
                "        viewBinding = true",
                "    }",
                "    compileOptions {",
                "        sourceCompatibility = JavaVersion.VERSION_17",
                "    }",
                "}",
                "dependencies {",
                "    implementation(\"androidx.core:core:1.12.0\")",
                "    implementation(project(\":core\"))",
                "}",
                ""));

        ImportGradle.RésultatImport kts = ImportGradle.importerAverti(temporaire);
        assertTrue(kts.avertissements().isEmpty(),
                "la fixture KTS s'importe sans bruit : " + kts.avertissements());
        assertEquals(groovy.modèle(), kts.modèle(),
                "les deux DSL produisent le MÊME modèle (critère 6.7.3)");
    }

    private void écrire(String chemin, String contenu) throws IOException {
        Path fichier = temporaire.resolve(chemin);
        fichier.getParent().toFile().mkdirs();
        java.nio.file.Files.writeString(fichier, contenu);
    }

    /**
     * Correctif F-1 (KTS) : les formes parenthésées
     * {@code id("com.android.application")} et
     * {@code implementation("g:a:v")} s'importent comme leurs formes Groovy —
     * un module Android ne devient plus un java-library silencieux.
     */
    @Test
    void ktsParenthéséImporteAndroidEtDépendances() throws IOException {
        écrire("settings.gradle.kts", """
                include(":app")
                """);
        écrire("app/build.gradle.kts", """
                plugins {
                    id("com.android.application")
                }
                android {
                    namespace = "demo.app"
                    compileSdk = 34
                    defaultConfig {
                        minSdk = 28
                        targetSdk = 34
                    }
                }
                dependencies {
                    implementation("androidx.core:core:1.12.0")
                }
                """);

        ImportGradle.RésultatImport résultat = ImportGradle.importerAverti(temporaire);
        ForgeModule app = résultat.modèle().module("app").orElseThrow();
        assertEquals(ModuleType.APPLICATION, app.type(),
                "id(\"com.android.application\") est reconnu (KTS)");
        assertEquals("demo.app", app.android().orElseThrow().namespace(),
                "namespace = \"x\" (KTS, avec =) est lu");
        assertEquals(28, app.android().orElseThrow().minSdk(),
                "minSdk = 28 (KTS, avec =) est lu");
        assertTrue(app.dependencies().stream()
                        .anyMatch(d -> d instanceof ModuleDependency.MavenDependency m
                                && "androidx.core".equals(m.group())),
                "implementation(\"g:a:v\") est reconnu (KTS)");
        assertTrue(résultat.avertissements().isEmpty(),
                "aucune construction inconnue : " + résultat.avertissements());
    }

    /**
     * Correctif F-2 (mesuré au rapport, annexe A) : une interpolation
     * {@code "${v}"} dans une coordonnée ne ferme plus le bloc dependencies —
     * les dépendances qui suivent ne disparaissent plus, et la version non
     * résolue est signalée (jamais une perte silencieuse).
     */
    @Test
    void interpolationNeTronquePlusLesDépendances() throws IOException {
        écrire("settings.gradle", "include ':app'\n");
        écrire("app/build.gradle", """
                plugins { id 'java-library' }
                dependencies {
                    implementation "com.exemple:outils:${outilsVersion}"
                    implementation 'com.exemple:autre:2.0'
                    implementation project(':core')
                }
                """);
        écrire("core/build.gradle", "plugins { id 'java-library' }\n");

        ImportGradle.RésultatImport résultat = ImportGradle.importerAverti(temporaire);
        ForgeModule app = résultat.modèle().module("app").orElseThrow();
        assertEquals(3, app.dependencies().size(),
                "les trois dépendances sont importées, l'interpolation incluse : "
                        + app.dependencies());
        assertTrue(résultat.avertissements().stream()
                        .anyMatch(a -> a.contains("version interpolée non résolue")),
                "la version non résolue est signalée : " + résultat.avertissements());
        assertEquals(1, résultat.avertissements().size(),
                "une seule construction non comprise (l'interpolation) : "
                        + résultat.avertissements());
    }

    /**
     * Correctif F-4 (mesuré : le dépôt Forge lui-même importait ZÉRO dépôt) :
     * {@code dependencyResolutionManagement { repositories { … } }} du
     * settings.gradle est lu — la forme Gradle 7+.
     */
    @Test
    void dépôtsDuDependencyResolutionManagementLus() throws IOException {
        écrire("settings.gradle", """
                pluginManagement {
                    repositories {
                        google()
                        mavenCentral()
                        gradlePluginPortal()
                    }
                }
                dependencyResolutionManagement {
                    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
                    repositories {
                        mavenCentral()
                        google()
                    }
                }
                include ':a'
                """);
        écrire("a/build.gradle", "plugins { id 'java-library' }\n");

        ImportGradle.RésultatImport résultat = ImportGradle.importerAverti(temporaire);
        assertEquals(2, résultat.modèle().repositories().size(),
                "mavenCentral() et google() du settings : "
                        + résultat.modèle().repositories());
        assertTrue(résultat.avertissements().isEmpty(),
                "pluginManagement est hors périmètre (silencieux) et repositoriesMode "
                        + "n'est pas pris pour un dépôt : " + résultat.avertissements());
    }

    /**
     * Correctif F-5 (mesuré) : un {@code include} multi-lignes — parenthèses ou
     * virgules en continuation — est réuni, et un module imbriqué
     * {@code :libs:core} vit dans le répertoire {@code libs/core}.
     */
    @Test
    void includeMultiLignesEtModulesImbriqués() throws IOException {
        écrire("settings.gradle", """
                include(
                        ':app',
                        ':libs:core'
                )
                """);
        écrire("app/build.gradle", """
                plugins { id 'java-library' }
                dependencies {
                    implementation project(':libs:core')
                }
                """);
        écrire("libs/core/build.gradle", "plugins { id 'java-library' }\n");

        ImportGradle.RésultatImport résultat = ImportGradle.importerAverti(temporaire);
        assertEquals(2, résultat.modèle().modules().size(),
                "l'include multi-lignes est réuni : " + résultat.modèle().modules());
        assertTrue(résultat.modèle().module("libs:core").isPresent(),
                "le module imbriqué garde son nom Gradle comme clé");
        ForgeModule app = résultat.modèle().module("app").orElseThrow();
        assertTrue(app.dependencies().stream()
                        .anyMatch(d -> d instanceof ModuleDependency.ProjectDependency p
                                && p.module().equals("libs:core")),
                "project(':libs:core') réfère le module imbriqué");
        assertTrue(résultat.avertissements().isEmpty(),
                "aucun avertissement parasite : " + résultat.avertissements());
    }

    /**
     * Correctif F-8 (mesuré : 15 des 49 avertissements du dépôt Forge étaient
     * du bruit de commentaire) : les commentaires ne sont plus signalés.
     */
    @Test
    void commentairesSansAvertissementParasite() throws IOException {
        écrire("settings.gradle", "include ':a'\n");
        écrire("a/build.gradle", """
                plugins {
                    // java-library, pas autre chose
                    id 'java-library' // le plugin du module
                }
                dependencies {
                    /* une dépendance commentée ne compte pas
                    implementation 'com.exemple:parti:1.0'
                    */
                    implementation 'com.exemple:present:1.0'
                }
                """);

        ImportGradle.RésultatImport résultat = ImportGradle.importerAverti(temporaire);
        assertTrue(résultat.avertissements().isEmpty(),
                "aucun avertissement sur du commentaire : "
                        + résultat.avertissements());
        assertEquals(1, résultat.modèle().module("a").orElseThrow()
                        .dependencies().size(),
                "la dépendance commentée est ignorée, l'autre est importée");
    }

    /**
     * Critère d'acceptation 6.7.1 : le dépôt Forge LUI-MÊME s'importe — six
     * modules, dépôts non vides (F-4), et zéro avertissement parasite : les
     * seuls signalements sont les dépendances test* et les configurations
     * propres du moteur (kotlinCompiler, composeCompiler).
     */
    @Test
    void leDépôtForgeLuiMêmeSimporteProprement() {
        Path racineDépôt = Path.of("..").toAbsolutePath().normalize();
        ImportGradle.RésultatImport résultat =
                ImportGradle.importerAverti(racineDépôt);
        assertEquals(6, résultat.modèle().modules().size(),
                "api, json, client, setup, engine, app : "
                        + résultat.modèle().modules().stream()
                        .map(ForgeModule::name).toList());
        assertTrue(!résultat.modèle().repositories().isEmpty(),
                "les dépôts du dependencyResolutionManagement sont lus (F-4)");
        assertTrue(résultat.avertissements().stream()
                        .noneMatch(a -> a.contains("//") || a.contains("source unique")),
                "aucun avertissement parasite (commentaires, F-8) : "
                        + résultat.avertissements());
        assertTrue(résultat.avertissements().stream()
                        .allMatch(a -> a.contains("test") || a.contains("kotlinCompiler")
                                || a.contains("composeCompiler")),
                "seuls test* et les configurations propres sont signalés (jusqu'au "
                        + "lot L3) : " + résultat.avertissements());
        ForgeModule app = résultat.modèle().module("app").orElseThrow();
        assertEquals(ModuleType.APPLICATION, app.type());
        assertEquals("jo.forge.app", app.android().orElseThrow().namespace());
        assertEquals(28, app.android().orElseThrow().minSdk());
        ForgeModule engine = résultat.modèle().module("engine").orElseThrow();
        assertTrue(engine.dependencies().stream()
                        .anyMatch(d -> d instanceof ModuleDependency.ProjectDependency p
                                && p.module().equals("api")));
    }
}
