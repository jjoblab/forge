package jo.forge.engine.importgradle;

import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ModelException;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModuleDependency;
import jo.forge.engine.model.ModuleType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.util.List;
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
    Path temporary;

    @Test
    void anyProjectTypique() throws IOException {
        write("settings.gradle", """
                rootProject.name = 'demo'
                include ':core', ':app'
                """);
        write("build.gradle", """
                repositories {
                    google()
                    mavenCentral()
                }
                """);
        write("core/build.gradle", """
                plugins {
                    id 'java-library'
                }
                dependencies {
                    api 'com.exemple:outils:1.2.3'
                    implementation 'org.autre:chose:2.0'
                }
                """);
        write("app/build.gradle", """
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

        ImportGradle.ResultImport result = ImportGradle.importWarned(temporary);
        ForgeModel model = result.model();

        assertEquals(2, model.modules().size());
        assertEquals(2, model.repositories().size(),
                "google() et mavenCentral() du build racine");
        ForgeModule core = model.module("core").orElseThrow();
        assertEquals(ModuleType.JAVA_LIBRARY, core.type());
        assertEquals(2, core.dependencies().size());
        ModuleDependency.MavenDependency api = (ModuleDependency.MavenDependency)
                core.dependencies().get(0);
        assertEquals(jo.forge.engine.model.DependencyScope.API, api.scope());

        ForgeModule app = model.module("app").orElseThrow();
        assertEquals(ModuleType.APPLICATION, app.type());
        var facet = app.android().orElseThrow();
        assertEquals(28, facet.minSdk());
        assertEquals(34, facet.targetSdk());
        assertEquals("demo.app", facet.namespace());
        assertEquals("fr.demo.app", facet.applicationId());
        assertTrue(app.dependencies().stream()
                        .anyMatch(of -> of instanceof ModuleDependency.ProjectDependency p
                                && p.module().equals("core")),
                "la dépendance de projet est reconnue");
        assertTrue(result.warnings().isEmpty(),
                "aucune construction ignorée dans ce projet typique : "
                        + result.warnings());
    }

    @Test
    void ModelReimportedIsConstruisablePerCodec() throws IOException {
        write("settings.gradle", "include ':core'\n");
        write("core/build.gradle", """
                plugins { id 'java-library' }
                dependencies { implementation 'com.exemple:o:1.0' }
                """);
        ForgeModel model = ImportGradle.importer(temporary);
        // Le JSON produit est relu par le codec officiel : l'import ne crée jamais
        // un modèle que le moteur refuserait.
        ForgeModel reread = jo.forge.engine.model.ModelCodec.parse(
                jo.forge.engine.model.ModelCodec.write(model));
        assertEquals(model, reread);
    }

    @Test
    void constructionsUnknownIgnoredWithWarning() throws IOException {
        write("settings.gradle", "include ':a'\n");
        write("build.gradle", """
                repositories {
                    ivy { url 'https://perso.fr/ivy' }
                }
                """);
        write("a/build.gradle", """
                plugins { id 'java-library' }
                dependencies {
                    implementation "$outilsVersion"
                    testImplementation 'junit:junit:4.13'
                }
                """);

        ImportGradle.ResultImport result = ImportGradle.importWarned(temporary);
        assertTrue(result.warnings().stream().anyMatch(a ->
                        a.contains("perso.fr")),
                "dépôt ivy ignoré avec avertissement : "
                        + result.warnings());
        assertTrue(result.warnings().stream().anyMatch(a ->
                        a.contains("outilsVersion")),
                "interpolation non résolue signalée : " + result.warnings());
        // Lot L3 : testImplementation est IMPORTÉE comme dépendance de test —
        // plus jamais ignorée (le constat F-6 est fermé).
        ForgeModule moduleA = result.model().module("a").orElseThrow();
        assertTrue(moduleA.testDependencies().stream()
                        .anyMatch(of -> of instanceof ModuleDependency.MavenDependency m
                                && "junit".equals(m.group())
                                && "4.13".equals(m.version())),
                "testImplementation 'junit:junit:4.13' devient une dépendance de"
                        + " test : " + moduleA.testDependencies());
        assertTrue(result.warnings().stream()
                        .noneMatch(a -> a.contains("testImplementation")),
                "plus d'avertissement sur testImplementation : "
                        + result.warnings());
        assertTrue(moduleA.dependencies().isEmpty());
    }

    @Test
    void applicationWithoutNamespaceRefusedWithMessageClear() throws IOException {
        write("settings.gradle", "include ':app'\n");
        write("app/build.gradle", """
                plugins { id 'com.android.application' }
                android {
                    compileSdk 34
                }
                """);
        ModelException refusal = assertThrows(
                ModelException.class,
                () -> ImportGradle.importer(temporary));
        assertTrue(refusal.getMessage().contains("namespace"),
                "le message cite le champ manquant : " + refusal.getMessage());
    }

    @Test
    void withoutSettingsGradleRefusalClean() {
        ModelException refusal = assertThrows(
                ModelException.class,
                () -> ImportGradle.importer(temporary));
        assertTrue(refusal.getMessage().contains("settings.gradle"));
    }

    /**
     * v0.2.18 : les constructions de génération de code et de configuration
     * du script sont importées — buildFeatures, buildConfigField,
     * versionCode/versionName, manifestPlaceholders, compileOptions (niveau
     * Java), plugin Kotlin (langage du module).
     */
    @Test
    void anyGenerationAndConfiguration() throws IOException {
        write("settings.gradle", "include ':app'\n");
        write("app/build.gradle", """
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

        ImportGradle.ResultImport result = ImportGradle.importWarned(temporary);
        ForgeModule app = result.model().module("app").orElseThrow();
        var facet = app.android().orElseThrow();

        assertTrue(app.isKotlin(),
                "le plugin org.jetbrains.kotlin.android importe le module comme Kotlin");
        assertEquals(17, app.javaRelease(),
                "compileOptions.sourceCompatibility devient le niveau Java du module");
        assertEquals(7, facet.versionCode());
        assertEquals("1.7", facet.versionName());
        assertTrue(facet.buildFeatures().viewBinding());
        assertTrue(facet.buildFeatures().buildConfig());
        assertEquals(1, facet.buildConfigFields().size());
        assertEquals("API_HOST", facet.buildConfigFields().get(0).name());
        assertEquals("\"https://api.exemple.com\"",
                facet.buildConfigFields().get(0).value(),
                "l'expression Java passe verbatim (guillemets inclus)");
        assertEquals("frais.exemple.com",
                facet.manifestPlaceholders().get("hôteDeFrais"));
        assertTrue(result.warnings().isEmpty(),
                "une écriture Gradle moderne s'importe sans bruit : "
                        + result.warnings());

        // Le modèle réimporté est relisible par le codec (boucle import →
        // forge.json → moteur).
        ForgeModel reread = jo.forge.engine.model.ModelCodec.parse(
                jo.forge.engine.model.ModelCodec.write(result.model()));
        assertEquals(result.model(), reread);
    }

    /**
     * Critère d'acceptation 6.7.3 : pour une fixture Groovy, la version KTS
     * ÉQUIVALENTE produit un ForgeModel égal — les deux DSL disent la même
     * chose, l'import le comprend pareil (test de propriété du lot L1).
     */
    @Test
    void parityGroovyAndKts() throws IOException {
        // Groovy (DSL originel).
        write("settings.gradle", String.join("\n",
                "dependencyResolutionManagement {",
                "    repositories {",
                "        mavenCentral()",
                "        google()",
                "    }",
                "}",
                "include ':core', ':app'",
                ""));
        write("core/build.gradle", String.join("\n",
                "plugins { id 'java-library' }",
                "repositories { mavenCentral() }",
                "dependencies {",
                "    api 'com.exemple:outils:1.2.3'",
                "    implementation project(':core')".replace("':core'", "':app'"),
                "}",
                "compileOptions { sourceCompatibility JavaVersion.VERSION_17 }",
                ""));
        write("app/build.gradle", String.join("\n",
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

        ImportGradle.ResultImport groovy = ImportGradle.importWarned(temporary);
        assertTrue(groovy.warnings().isEmpty(),
                "la fixture Groovy s'importe sans bruit : " + groovy.warnings());

        // KTS : mêmes déclarations, autre syntaxe.
        java.nio.file.Files.move(temporary.resolve("settings.gradle"),
                temporary.resolve("settings.gradle.kts"));
        write("settings.gradle.kts", String.join("\n",
                "dependencyResolutionManagement {",
                "    repositories {",
                "        mavenCentral()",
                "        google()",
                "    }",
                "}",
                "include(\":core\", \":app\")",
                ""));
        java.nio.file.Files.deleteIfExists(temporary.resolve("core/build.gradle"));
        write("core/build.gradle.kts", String.join("\n",
                "plugins { id(\"java-library\") }",
                "repositories { mavenCentral() }",
                "dependencies {",
                "    api(\"com.exemple:outils:1.2.3\")",
                "    implementation(project(\":app\"))",
                "}",
                "compileOptions { sourceCompatibility = JavaVersion.VERSION_17 }",
                ""));
        java.nio.file.Files.deleteIfExists(temporary.resolve("app/build.gradle"));
        write("app/build.gradle.kts", String.join("\n",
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

        ImportGradle.ResultImport kts = ImportGradle.importWarned(temporary);
        assertTrue(kts.warnings().isEmpty(),
                "la fixture KTS s'importe sans bruit : " + kts.warnings());
        assertEquals(groovy.model(), kts.model(),
                "les deux DSL produisent le MÊME modèle (critère 6.7.3)");
    }

    private void write(String path, String content) throws IOException {
        Path file = temporary.resolve(path);
        file.getParent().toFile().mkdirs();
        java.nio.file.Files.writeString(file, content);
    }

    /**
     * Correctif F-1 (KTS) : les formes parenthésées
     * {@code id("com.android.application")} et
     * {@code implementation("g:a:v")} s'importent comme leurs formes Groovy —
     * un module Android ne devient plus un java-library silencieux.
     */
    @Test
    void ktsParenthesizedAnyAndroidAndDependencies() throws IOException {
        write("settings.gradle.kts", """
                include(":app")
                """);
        write("app/build.gradle.kts", """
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

        ImportGradle.ResultImport result = ImportGradle.importWarned(temporary);
        ForgeModule app = result.model().module("app").orElseThrow();
        assertEquals(ModuleType.APPLICATION, app.type(),
                "id(\"com.android.application\") est reconnu (KTS)");
        assertEquals("demo.app", app.android().orElseThrow().namespace(),
                "namespace = \"x\" (KTS, avec =) est lu");
        assertEquals(28, app.android().orElseThrow().minSdk(),
                "minSdk = 28 (KTS, avec =) est lu");
        assertTrue(app.dependencies().stream()
                        .anyMatch(of -> of instanceof ModuleDependency.MavenDependency m
                                && "androidx.core".equals(m.group())),
                "implementation(\"g:a:v\") est reconnu (KTS)");
        assertTrue(result.warnings().isEmpty(),
                "aucune construction inconnue : " + result.warnings());
    }

    /**
     * Correctif F-2 (mesuré au rapport, annexe A) : une interpolation
     * {@code "${v}"} dans une coordonnée ne ferme plus le bloc dependencies —
     * les dépendances qui suivent ne disparaissent plus, et la version non
     * résolue est signalée (jamais une perte silencieuse).
     */
    @Test
    void interpolationNeTruncatedPlusDependencies() throws IOException {
        write("settings.gradle", "include ':app'\n");
        write("app/build.gradle", """
                plugins { id 'java-library' }
                dependencies {
                    implementation "com.exemple:outils:${outilsVersion}"
                    implementation 'com.exemple:autre:2.0'
                    implementation project(':core')
                }
                """);
        write("core/build.gradle", "plugins { id 'java-library' }\n");

        ImportGradle.ResultImport result = ImportGradle.importWarned(temporary);
        ForgeModule app = result.model().module("app").orElseThrow();
        assertEquals(3, app.dependencies().size(),
                "les trois dépendances sont importées, l'interpolation incluse : "
                        + app.dependencies());
        assertTrue(result.warnings().stream()
                        .anyMatch(a -> a.contains("version interpolée non résolue")),
                "la version non résolue est signalée : " + result.warnings());
        assertEquals(1, result.warnings().size(),
                "une seule construction non comprise (l'interpolation) : "
                        + result.warnings());
    }

    /**
     * Correctif F-4 (mesuré : le dépôt Forge lui-même importait ZÉRO dépôt) :
     * {@code dependencyResolutionManagement { repositories { … } }} du
     * settings.gradle est lu — la forme Gradle 7+.
     */
    @Test
    void repositoriesOfDependencyResolutionManagementRead() throws IOException {
        write("settings.gradle", """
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
        write("a/build.gradle", "plugins { id 'java-library' }\n");

        ImportGradle.ResultImport result = ImportGradle.importWarned(temporary);
        assertEquals(2, result.model().repositories().size(),
                "mavenCentral() et google() du settings : "
                        + result.model().repositories());
        assertTrue(result.warnings().isEmpty(),
                "pluginManagement est hors périmètre (silencieux) et repositoriesMode "
                        + "n'est pas pris pour un dépôt : " + result.warnings());
    }

    /**
     * Correctif F-5 (mesuré) : un {@code include} multi-lignes — parenthèses ou
     * virgules en continuation — est réuni, et un module imbriqué
     * {@code :libs:core} vit dans le répertoire {@code libs/core}.
     */
    @Test
    void includeMultiLinesAndModulesNested() throws IOException {
        write("settings.gradle", """
                include(
                        ':app',
                        ':libs:core'
                )
                """);
        write("app/build.gradle", """
                plugins { id 'java-library' }
                dependencies {
                    implementation project(':libs:core')
                }
                """);
        write("libs/core/build.gradle", "plugins { id 'java-library' }\n");

        ImportGradle.ResultImport result = ImportGradle.importWarned(temporary);
        assertEquals(2, result.model().modules().size(),
                "l'include multi-lignes est réuni : " + result.model().modules());
        assertTrue(result.model().module("libs:core").isPresent(),
                "le module imbriqué garde son nom Gradle comme clé");
        ForgeModule app = result.model().module("app").orElseThrow();
        assertTrue(app.dependencies().stream()
                        .anyMatch(of -> of instanceof ModuleDependency.ProjectDependency p
                                && p.module().equals("libs:core")),
                "project(':libs:core') réfère le module imbriqué");
        assertTrue(result.warnings().isEmpty(),
                "aucun avertissement parasite : " + result.warnings());
    }

    /**
     * Correctif F-8 (mesuré : 15 des 49 avertissements du dépôt Forge étaient
     * du bruit de commentaire) : les commentaires ne sont plus signalés.
     */
    @Test
    void commentsWithoutWarningParasite() throws IOException {
        write("settings.gradle", "include ':a'\n");
        write("a/build.gradle", """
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

        ImportGradle.ResultImport result = ImportGradle.importWarned(temporary);
        assertTrue(result.warnings().isEmpty(),
                "aucun avertissement sur du commentaire : "
                        + result.warnings());
        assertEquals(1, result.model().module("a").orElseThrow()
                        .dependencies().size(),
                "la dépendance commentée est ignorée, l'autre est importée");
    }

    /**
     * Critère d'acceptation 6.7.1 : le dépôt Forge LUI-MÊME s'importe — six
     * modules, dépôts non vides (F-4), et zéro avertissement parasite : les
     * seuls signalements sont les dépendances test*, les configurations
     * propres du moteur (kotlinCompiler, composeCompiler) — et, depuis le
     * constat F1 du rapport d'analyse, les constructions qui changent les
     * sorties (tasks.*, apply, signingConfigs, sourceSets.*) : le dépôt Forge
     * lui-même en utilise, et l'import le DIT au lieu de se taire.
     */
    @Test
    void RepositoryForgeLuiSameSimporteCleanly() {
        Path rootRepository = Path.of("..").toAbsolutePath().normalize();
        ImportGradle.ResultImport result =
                ImportGradle.importWarned(rootRepository);
        assertEquals(10, result.model().modules().size(),
                "api, json, client, setup, engine, ecj-art, swap, bench, fidelity, app : "
                        + result.model().modules().stream()
                        .map(ForgeModule::name).toList());
        assertTrue(!result.model().repositories().isEmpty(),
                "les dépôts du dependencyResolutionManagement sont lus (F-4)");
        assertTrue(result.warnings().stream()
                        .noneMatch(a -> a.contains("//") || a.contains("source unique")),
                "aucun avertissement parasite (commentaires, F-8) : "
                        + result.warnings());
        assertTrue(result.warnings().stream()
                        .allMatch(a -> a.contains("test") || a.contains("kotlinCompiler")
                                || a.contains("composeCompiler")
                                || a.contains("kspFrontend")
                                // Chantier 10 : les configurations des plugins
                                // compilateur serialization/parcelize et du
                                // runtime parcelize — mêmes termes que
                                // kotlinCompiler/composeCompiler ci-dessus.
                                || a.contains("serializationCompilerPlugin")
                                || a.contains("parcelizeCompilerPlugin")
                                || a.contains("parcelizeRuntime")
                                // La garde de publication JVM de la coquille
                                // (if (providers.gradleProperty('forge.jvmOnly')…) { return })
                                // : jamais évaluée par l'import statique — la
                                // limite D-24 documentée, signalée honnêtement.
                                || a.contains("jamais évaluée")
                                // Constat F1 : les constructions qui changent
                                // les sorties — tasks.withType/named/register,
                                // apply, sourceSets.*, signingConfigs — passent
                                // en WARN depuis F1 (le dépôt Forge en utilise).
                                || a.contains("changer les sorties")
                                // Constat F3 : les plugins non pris en charge
                                // (maven-publish pour la publication locale du
                                // dépôt) — aucun effet sous Forge, dit tel quel.
                                || a.contains("non pris en charge")
                                // Constat F2 : les tâches personnalisées du
                                // dépôt (tasks.register des tests d'art, de la
                                // javadoc française…) — DÉTECTÉES nommément.
                                || a.contains("tâche personnalisée")
                                // Le banc (chantier 0) : le bloc application()
                                // du plugin Gradle et les dépendances projet À
                                // CONFIGURATION (project(path:…, configuration:…)
                                // — les ensembles réflexés du moteur) ne sont
                                // pas du périmètre de l'import — dit tel quel.
                                || a.contains("construction non comprise")
                                // D-42 : le module ecj-art — les dépendances
                                // projet vers :ecj-art (la configuration sortante
                                // sortieEcjArt, le module du patcheur) et la
                                // configuration propre configurationEcj (le jar
                                // ecj à patcher) ne sont pas du périmètre de
                                // l'import : le module est un outil de BUILD du
                                // dépôt, jamais construit par le moteur — dit
                                // tel quel.
                                || a.contains(":ecj-art'")
                                || a.contains("configurationEcj")
                                // Chantier 9, étape 2 : le module :swap compile
                                // contre android.jar PAR FICHIER (la référence
                                // de plate-forme n'est pas une coordonnée
                                // Maven) — compileOnly(files(androidJarPath)).
                                || a.contains("androidJar")),
                "seuls test*, les configurations propres (kotlinCompiler, "
                        + "composeCompiler, kspFrontend, serializationCompilerPlugin, "
                        + "parcelizeCompilerPlugin, parcelizeRuntime), la garde D-24,"
                        + " les "
                        + "constructions changeant les sorties (F1) et les plugins "
                        + "non pris en charge (F3) sont signalés : "
                        + result.warnings());
        ForgeModule app = result.model().module("app").orElseThrow();
        assertEquals(ModuleType.APPLICATION, app.type());
        assertEquals("jo.forge.app", app.android().orElseThrow().namespace());
        assertEquals(28, app.android().orElseThrow().minSdk());
        ForgeModule engine = result.model().module("engine").orElseThrow();
        assertTrue(engine.dependencies().stream()
                        .anyMatch(of -> of instanceof ModuleDependency.ProjectDependency p
                                && p.module().equals("api")));
    }

    /**
     * Chantier 5 (banc de fidélité, corpus — markor) : le style Gradle
     * CLASSIQUE déclare les dépôts dans {@code allprojects { repositories { … } }}
     * et en URL EXPLICITES ({@code maven { url '…' }} — jitpack.io…). Sans ces
     * lectures, « Aucun dépôt déclaré » tuait le build avant toute tâche ; le
     * modèle porte pourtant des dépôts arbitraires depuis l'origine
     * (forge.json). Les deux sont importés, le rapport le DIT (INFO).
     */
    @Test
    void depotsAllprojectsEtMavenUrlImportes() throws IOException {
        write("settings.gradle", "include ':a'\n");
        write("build.gradle", """
                allprojects {
                    repositories {
                        mavenCentral()
                        maven { url 'https://jitpack.io' }
                        maven { url "https://maven.google.com" }
                    }
                }
                """);
        write("a/build.gradle", """
                plugins { id 'java-library' }
                """);
        ImportGradle.ResultImport result = ImportGradle.importWarned(temporary);
        List<String> depots = result.model().repositories();
        assertTrue(depots.contains("https://repo.maven.apache.org/maven2"),
                "mavenCentral de allprojects : " + depots);
        assertTrue(depots.contains("https://jitpack.io"),
                "maven url simple de allprojects : " + depots);
        assertTrue(depots.contains("https://maven.google.com"),
                "maven url double guillemet de allprojects : " + depots);
        assertTrue(result.infos().stream().anyMatch(a -> a.contains("allprojects")),
                "l'import des dépôts de allprojects se dit (INFO) : "
                        + result.infos());
    }
}
