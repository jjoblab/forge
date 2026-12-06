package jo.forge.engine.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du codec {@code forge.json} : lecture valide, conventions par défaut,
 * round-trip d'écriture, et rejets ciblés (chaque règle de validation a son test).
 */
class ModelCodecTest {

    @TempDir
    Path temporary;

    @Test
    void readsModelComplete() throws IOException {
        Files.writeString(temporary.resolve("forge.json"), """
                {
                  "modelVersion": 1,
                  "repositories": ["https://exemple.fr/maven"],
                  "modules": [
                    {
                      "name": "core",
                      "type": "java-library",
                      "javaRelease": 17,
                      "sources": ["src/main/java", "src/généré/java"],
                      "resources": ["src/main/resources"]
                    },
                    {
                      "name": "app",
                      "type": "java-library",
                      "dependencies": [
                        { "project": "core", "scope": "api" },
                        { "maven": "com.exemple:outils:1.2.3", "scope": "compileOnly" }
                      ]
                    }
                  ]
                }
                """);
        ForgeModel model = ModelCodec.read(temporary);

        assertEquals(1, model.modelVersion());
        assertEquals(2, model.modules().size());
        ForgeModule core = model.module("core").orElseThrow();
        assertEquals(ModuleType.JAVA_LIBRARY, core.type());
        assertEquals(17, core.javaRelease());
        assertEquals(2, core.sources().size());
        ForgeModule app = model.module("app").orElseThrow();
        assertEquals(2, app.dependencies().size());
        ModuleDependency.MavenDependency maven = assertInstanceOf(
                ModuleDependency.MavenDependency.class, app.dependencies().get(1));
        assertEquals("com.exemple:outils:1.2.3", maven.coordinate());
        assertEquals(DependencyScope.COMPILE_ONLY, maven.scope());
    }

    @Test
    void conventionsPerDefaultOfPaths() throws IOException {
        Files.writeString(temporary.resolve("forge.json"), """
                { "modelVersion": 1, "modules": [ { "name": "seul", "type": "java-library" } ] }
                """);
        ForgeModule module = ModelCodec.read(temporary).module("seul").orElseThrow();
        assertEquals(java.util.List.of("src/main/java"), module.sources());
        assertEquals(java.util.List.of("src/main/resources"), module.resources());
        assertEquals(ForgeModule.DEFAULT_JAVA_RELEASE, module.javaRelease());
        assertEquals(Optional.empty(), module.android());
    }

    @Test
    void listExpliciteEmptyDisablesConvention() throws IOException {
        Files.writeString(temporary.resolve("forge.json"), """
                { "modelVersion": 1,
                  "modules": [ { "name": "seul", "type": "java-library", "sources": [] } ] }
                """);
        ForgeModule module = ModelCodec.read(temporary).module("seul").orElseThrow();
        assertTrue(module.sources().isEmpty());
    }

    @Test
    void languageKotlinPerDefaultJavaAndConventions() throws IOException {
        // Absent : Java, convention Java.
        Files.writeString(temporary.resolve("forge.json"), """
                { "modelVersion": 1, "modules": [ { "name": "a", "type": "java-library" } ] }
                """);
        ForgeModule moduleJava = ModelCodec.read(temporary).module("a").orElseThrow();
        assertEquals(ForgeModule.LANGUAGE_JAVA, moduleJava.language());
        assertTrue(!moduleJava.isKotlin());
        assertEquals(java.util.List.of("src/main/java"), moduleJava.sources());

        // Kotlin : convention étendue au répertoire Kotlin PUIS Java, round-trip.
        Files.writeString(temporary.resolve("forge.json"), """
                { "modelVersion": 1,
                  "modules": [ { "name": "b", "type": "java-library",
                                 "language": "kotlin" } ] }
                """);
        ForgeModule kotlin = ModelCodec.read(temporary).module("b").orElseThrow();
        assertEquals(ForgeModule.LANGUAGE_KOTLIN, kotlin.language());
        assertTrue(kotlin.isKotlin());
        assertEquals(java.util.List.of("src/main/kotlin", "src/main/java"),
                kotlin.sources(), "le Kotlin cohabite avec le Java du module");
        assertEquals(kotlin, ModelCodec.parse(ModelCodec.write(
                ModelCodec.read(temporary))).module("b").orElseThrow(),
                "le langage survit au round-trip");
    }

    @Test
    void languageUnknownRefusedKotlinAndroidAdmis() throws IOException {
        Files.writeString(temporary.resolve("forge.json"), """
                { "modelVersion": 1,
                  "modules": [ { "name": "a", "type": "java-library",
                                 "language": "cobol" } ] }
                """);
        ModelException unknown = assertThrows(ModelException.class,
                () -> ModelCodec.read(temporary));
        assertTrue(unknown.getMessage().contains("langage inconnu"),
                "le message cite le langage refusé : " + unknown.getMessage());

        // Kotlin sur un module Android : ADMIS depuis v0.2.11 — la chaîne
        // Android enchaîne compileKotlin (compilation jointe, R compris) avant
        // compileJava. (Refusé en v0.2.9-v0.2.10, « feuille de route ».)
        Files.writeString(temporary.resolve("forge.json"), """
                { "modelVersion": 1,
                  "modules": [ { "name": "app", "type": "application",
                                 "language": "kotlin",
                                 "android": { "manifest": "AndroidManifest.xml",
                                              "minSdk": 28, "targetSdk": 34,
                                              "namespace": "demo.app" } } ] }
                """);
        ForgeModule app = ModelCodec.read(temporary).module("app").orElseThrow();
        assertTrue(app.isKotlin(),
                "le module application Kotlin est admis tel quel");
        assertEquals(java.util.List.of("src/main/kotlin", "src/main/java"),
                app.sources(), "les sources Kotlin précèdent le Java du module");
    }

    @Test
    void facetAndroidMandatoryAndInterdite() throws IOException {
        Files.writeString(temporary.resolve("forge.json"), """
                { "modelVersion": 1,
                  "modules": [ { "name": "a", "type": "application" } ] }
                """);
        ModelException withoutFacet = assertThrows(ModelException.class,
                () -> ModelCodec.read(temporary));
        assertTrue(withoutFacet.getMessage().contains("facette Android"),
                "le message doit citer la facette manquante : " + withoutFacet.getMessage());

        Files.writeString(temporary.resolve("forge.json"), """
                { "modelVersion": 1,
                  "modules": [ { "name": "a", "type": "java-library",
                                 "android": { "manifest": "AndroidManifest.xml",
                                              "minSdk": 28, "targetSdk": 34,
                                              "namespace": "demo.app" } } ] }
                """);
        ModelException facetInterdite = assertThrows(ModelException.class,
                () -> ModelCodec.read(temporary));
        assertTrue(facetInterdite.getMessage().contains("interdite"),
                "le message doit citer l'interdiction : " + facetInterdite.getMessage());
    }

    @Test
    void readsFacetAndroidComplete() throws IOException {
        Files.writeString(temporary.resolve("forge.json"), """
                { "modelVersion": 1,
                  "modules": [ { "name": "app", "type": "application",
                    "android": { "manifest": "src/main/AndroidManifest.xml",
                                 "res": ["src/main/res"], "assets": ["src/main/assets"],
                                 "minSdk": 28, "targetSdk": 34,
                                 "applicationId": "demo.app", "namespace": "demo.app" } } ] }
                """);
        AndroidFacet facet = ModelCodec.read(temporary).module("app").orElseThrow()
                .android().orElseThrow();
        assertEquals(28, facet.minSdk());
        assertEquals(34, facet.targetSdk());
        assertEquals("demo.app", facet.namespace());
        assertEquals(1, facet.resourceDirs().size());
    }

    @Test
    void roundTripWritingRead() throws IOException {
        String json = """
                { "modelVersion": 1,
                  "repositories": ["https://exemple.fr/maven"],
                  "modules": [ { "name": "core", "type": "java-library" },
                    { "name": "app", "type": "java-library", "javaRelease": 21,
                      "dependencies": [ { "project": "core", "scope": "api" },
                        { "maven": "com.exemple:outils:2.0" } ] } ] }
                """;
        ForgeModel model = ModelCodec.parse(json);
        ForgeModel reread = ModelCodec.parse(ModelCodec.write(model));
        assertEquals(model, reread, "le round-trip doit donner un modèle égal");
    }

    /**
     * Lot L3 : le source set de test fait le round-trip — dépendances de test
     * et sources de test explicites, conventions comprises.
     */
    @Test
    void roundTripOfSourceSetOfTest() throws IOException {
        String json = """
                { "modelVersion": 1,
                  "repositories": [],
                  "modules": [
                    { "name": "core", "type": "java-library",
                      "testDependencies": [ { "maven": "junit:junit:4.13.2" } ] },
                    { "name": "app", "type": "java-library",
                      "testSources": ["src/test/integration"],
                      "testResources": ["src/test/ressources"],
                      "testDependencies": [
                        { "maven": "org.exemple:outils:1.0", "scope": "runtimeOnly" } ] } ] }
                """;
        ForgeModel model = ModelCodec.parse(json);
        assertEquals(List.of("junit:junit:4.13.2"),
                model.module("core").orElseThrow().testDependencies().stream()
                        .map(of -> ((jo.forge.engine.model.ModuleDependency.MavenDependency) of)
                                .coordinate())
                        .toList(),
                "les dépendances de test se lisent");
        assertEquals(List.of("src/test/java"),
                model.module("core").orElseThrow().testSources(),
                "la convention des sources de test s'applique");
        assertEquals(List.of("src/test/integration"),
                model.module("app").orElseThrow().testSources(),
                "les sources de test explicites restent");
        ForgeModel reread = ModelCodec.parse(ModelCodec.write(model));
        assertEquals(model, reread, "le round-trip du source set de test est stable");
    }

    @Test
    void rejectionsTargeted() {
        assertRejection("{ \"modelVersion\": 2, \"modules\": [] }", "Version de modèle");
        assertRejection("{ \"modelVersion\": 1 }", "modules");
        assertRejection("{ \"modelVersion\": 1, \"modules\": [] }", "au moins un module");
        assertRejection("""
                { "modelVersion": 1, "modules": [
                  { "name": "a", "type": "java-library" },
                  { "name": "a", "type": "java-library" } ] }
                """, "dupliqué");
        assertRejection("""
                { "modelVersion": 1, "modules": [
                  { "name": "a", "type": "inconnu" } ] }
                """, "Type de module inconnu");
        assertRejection("""
                { "modelVersion": 1, "modules": [
                  { "name": "a", "type": "java-library",
                    "dependencies": [ { "project": "fantôme" } ] } ] }
                """, "module inconnu");
        assertRejection("""
                { "modelVersion": 1, "modules": [
                  { "name": "a", "type": "java-library",
                    "dependencies": [ { "project": "a" } ] } ] }
                """, "lui-même");
        assertRejection("""
                { "modelVersion": 1, "modules": [
                  { "name": "a", "type": "java-library",
                    "dependencies": [ { "maven": "mal:formé" } ] } ] }
                """, "Coordonnée Maven mal formée");
        assertRejection("""
                { "modelVersion": 1, "modules": [
                  { "name": "a", "type": "java-library", "sources": ["/absolu"] } ] }
                """, "relatif");
        assertRejection("""
                { "modelVersion": 1, "modules": [
                  { "name": "a", "type": "java-library", "sources": ["../ext"] } ] }
                """, "relatif");
        assertRejection("""
                { "modelVersion": 1, "modules": [
                  { "name": "a", "type": "java-library",
                    "dependencies": [ { "project": "a", "scope": "nimp" } ] } ] }
                """, "Portée");
    }

    @Test
    void projectWithoutForgeJson() {
        ModelException absent = assertThrows(ModelException.class,
                () -> ModelCodec.read(temporary));
        assertTrue(absent.getMessage().contains("forge.json"));
    }

    /**
     * v0.2.18 : la facette Android porte les versions, les fonctionnalités de
     * génération, les champs BuildConfig et les marqueurs de manifeste — en
     * lecture, en round-trip d'écriture, et l'ABSENCE des champs reste valide
     * (défauts AGP 8 : rien de demandé).
     */
    @Test
    void facetAndroidGenerationAndVersionsRoundTrip() throws IOException {
        Files.writeString(temporary.resolve("forge.json"), """
                {
                  "modelVersion": 1,
                  "repositories": [],
                  "modules": [
                    { "name": "app", "type": "application",
                      "android": {
                        "manifest": "src/main/AndroidManifest.xml",
                        "minSdk": 28, "targetSdk": 34,
                        "namespace": "demo.app",
                        "applicationId": "com.exemple.appli",
                        "versionCode": 7, "versionName": "1.7",
                        "buildFeatures": { "buildConfig": true, "viewBinding": true },
                        "buildConfigFields": [
                          { "type": "String", "name": "API_HOST",
                            "value": "\\\"https://api.exemple.com\\\"" } ],
                        "manifestPlaceholders": { "hôteDeFrais": "frais.exemple.com" }
                      } }
                  ]
                }
                """);
        AndroidFacet facet = ModelCodec.read(temporary).module("app")
                .orElseThrow().android().orElseThrow();
        assertEquals(7, facet.versionCode());
        assertEquals("1.7", facet.versionName());
        assertTrue(facet.buildFeatures().buildConfig());
        assertTrue(facet.buildFeatures().viewBinding());
        assertEquals(1, facet.buildConfigFields().size());
        assertEquals("API_HOST", facet.buildConfigFields().get(0).name());
        assertEquals("frais.exemple.com",
                facet.manifestPlaceholders().get("hôteDeFrais"));
        // Identifiant effectif et marqueurs dérivés.
        assertEquals("com.exemple.appli", facet.applicationIdEffective());
        assertEquals("com.exemple.appli",
                facet.markersOfManifest().get("applicationId"));

        // Round-trip : l'écriture relit avec les mêmes valeurs.
        String rewritten = ModelCodec.write(ModelCodec.read(temporary));
        AndroidFacet relue = ModelCodec.parse(rewritten).module("app")
                .orElseThrow().android().orElseThrow();
        assertEquals(facet, relue, "le round-trip est stable");

        // Sans les nouveaux champs : défauts AGP 8 (rien de demandé) et
        // identifiant effectif = namespace.
        Files.writeString(temporary.resolve("forge.json"), """
                { "modelVersion": 1, "repositories": [],
                  "modules": [ { "name": "app", "type": "application",
                    "android": { "manifest": "src/main/AndroidManifest.xml",
                                 "minSdk": 28, "targetSdk": 34,
                                 "namespace": "demo.app" } } ] }
                """);
        AndroidFacet clean = ModelCodec.read(temporary).module("app")
                .orElseThrow().android().orElseThrow();
        assertFalse(clean.buildFeatures().buildConfig());
        assertFalse(clean.buildFeatures().viewBinding());
        assertEquals(AndroidFacet.DEFAULT_VERSION_CODE, clean.versionCode());
        assertEquals(AndroidFacet.DEFAULT_VERSION_NAME, clean.versionName());
        assertTrue(clean.buildConfigFields().isEmpty());
        assertEquals("demo.app", clean.applicationIdEffective(),
                "sans applicationId déclaré, le namespace l'emporte");

        // Rejets ciblés des nouveaux champs.
        assertRejection("""
                { "modelVersion": 1, "modules": [ { "name": "app",
                  "type": "application", "android": {
                    "manifest": "m", "minSdk": 28, "targetSdk": 34,
                    "namespace": "n",
                    "buildFeatures": { "buildConfig": "oui" } } } ] }
                """, "booléen attendu");
        assertRejection("""
                { "modelVersion": 1, "modules": [ { "name": "app",
                  "type": "application", "android": {
                    "manifest": "m", "minSdk": 28, "targetSdk": 34,
                    "namespace": "n",
                    "buildConfigFields": [ { "type": "String",
                      "name": "9INVALIDE", "value": "x" } ] } } ] }
                """, "identifiant Java");
    }

    /**
     * Vérifie qu'un contenu invalide est rejeté avec un message contenant l'indice.
     */
    private void assertRejection(String json, String index) {
        ModelException error = assertThrows(ModelException.class,
                () -> ModelCodec.parse(json));
        assertTrue(error.getMessage().contains(index),
                "le message doit contenir \"" + index + "\", trouvé : "
                        + error.getMessage());
    }
}
