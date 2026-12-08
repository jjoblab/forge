package jo.forge.engine.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModelException;
import jo.forge.engine.model.ProjectModelLoader;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.pipeline.java.ClasspathFile;
import jo.forge.engine.text.Texts;
import jo.forge.json.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Les tests de l'ÉMETTEUR du modèle d'espace de travail (partie I-B du
 * chantier forge-lsp) : le test D'OR sur une fixture déterministe
 * (l'horloge injectée), la CONFORMITÉ au schéma vendoré (workspace-model
 * 1.0.0) sur la fixture ET les exemples du dépôt (application-android,
 * application-compose, un module Java, un module Kotlin), les entrées
 * AAR EXPLOSÉES relues du classpath résolu, et l'écriture ATOMIQUE
 * (réémission identique silencieuse).
 */
class WorkspaceModelFileTest {

    /** La racine du dépôt (les exemples y vivent). */
    private static final Path ROOT_REPOSITORY = Path.of("..");

    /** L'horloge FIXE du test d'or (le fichier est déterministe). */
    private static final Clock HORLOGE_FIXE = Clock.fixed(
            Instant.parse("2026-12-08T10:15:30Z"), ZoneOffset.UTC);

    @TempDir
    Path temporary;

    // ------------------------------------------------------------------
    // La fixture : un projet synthétique complet (Kotlin + Android)
    // ------------------------------------------------------------------

    /**
     * Écrit la fixture : un module ANDROID KOTLIN (namespace, res/, un
     * layout, un manifeste, buildConfig DEMANDÉ) et un frère JAVA-LIBRARY
     * — le modèle déclaratif forge.json décrit tout.
     */
    private Path fixture() throws IOException {
        Path root = Files.createTempDirectory(temporary, "projet");
        Path app = root.resolve("app");
        Path core = root.resolve("core");
        Files.createDirectories(app.resolve("src/main/kotlin/demo"));
        Files.createDirectories(app.resolve("src/main/res/layout"));
        Files.createDirectories(app.resolve("src/main/res/values"));
        Files.createDirectories(app.resolve("src/test/kotlin/demo"));
        Files.createDirectories(core.resolve("src/main/java/demo/core"));
        Files.writeString(app.resolve("src/main/kotlin/demo/Main.kt"),
                "package demo\n\nclass Main\n");
        Files.writeString(app.resolve("src/main/res/layout/activity.xml"),
                "<?xml version=\"1.0\"?><LinearLayout/>\n");
        Files.writeString(app.resolve("src/main/res/values/strings.xml"),
                "<?xml version=\"1.0\"?><resources><string name=\"app_name\">Fixture</string></resources>\n");
        Files.writeString(app.resolve("src/main/AndroidManifest.xml"),
                "<manifest package=\"demo\"/>\n");
        Files.writeString(app.resolve("src/test/kotlin/demo/MainTest.kt"),
                "package demo\n\nclass MainTest\n");
        Files.writeString(core.resolve("src/main/java/demo/core/Boite.java"),
                "package demo.core;\n\npublic class Boite {}\n");
        Files.writeString(root.resolve("forge.json"), """
                {
                  "modelVersion": 1,
                  "modules": [
                    {
                      "name": "app",
                      "type": "application",
                      "language": "kotlin",
                      "javaRelease": 17,
                      "sources": ["src/main/kotlin", "src/main/java"],
                      "dependencies": [{"project": "core"}],
                      "android": {
                        "manifest": "src/main/AndroidManifest.xml",
                        "res": ["src/main/res"],
                        "assets": [],
                        "minSdk": 24,
                        "targetSdk": 34,
                        "namespace": "demo",
                        "buildFeatures": {"buildConfig": true, "viewBinding": false, "compose": false}
                      }
                    },
                    {
                      "name": "core",
                      "type": "java-library",
                      "javaRelease": 17,
                      "sources": ["src/main/java"]
                    }
                  ]
                }
                """);
        return root;
    }

    // ------------------------------------------------------------------
    // Le test d'or (déterministe : horloge fixe, arbre asserté)
    // ------------------------------------------------------------------

    @Test
    void leTestDOrDeLaFixtureKotlinAndroidEtJava() throws Exception {
        Path root = fixture();
        ForgeModel model = ProjectModelLoader.load(root, Texts.FRENCH).model();
        Map<String, Object> tree = WorkspaceModelFile.of(root, model, HORLOGE_FIXE);

        assertEquals("1.0.0", tree.get("schemaVersion"));
        assertEquals(root.toString(), tree.get("workspaceRoot"));
        assertEquals("2026-12-08T10:15:30Z", tree.get("generatedAt"),
                "l'horloge injectée rend le fichier déterministe");
        @SuppressWarnings("unchecked")
        Map<String, Object> generator = (Map<String, Object>) tree.get("generator");
        assertEquals("forge", generator.get("name"));
        assertEquals(jo.forge.engine.EngineVersion.CURRENT, generator.get("version"));

        @SuppressWarnings("unchecked")
        List<Object> modules = (List<Object>) tree.get("modules");
        assertEquals(2, modules.size(), "app puis core (l'ordre du modèle)");

        @SuppressWarnings("unchecked")
        Map<String, Object> app = (Map<String, Object>) modules.get(0);
        assertEquals(":app", app.get("id"), "l'id du contrat est le chemin Gradle");
        assertEquals(root.resolve("app").toString(), app.get("dir"));
        assertEquals("android-application", app.get("kind"));
        @SuppressWarnings("unchecked")
        Map<String, Object> language = (Map<String, Object>) app.get("language");
        assertEquals(17, language.get("javaRelease"));
        @SuppressWarnings("unchecked")
        Map<String, Object> kotlin = (Map<String, Object>) language.get("kotlin");
        assertEquals("17", kotlin.get("jvmTarget"));

        @SuppressWarnings("unchecked")
        List<Object> sourceSets = (List<Object>) app.get("sourceSets");
        assertEquals(2, sourceSets.size(), "main puis test");
        @SuppressWarnings("unchecked")
        Map<String, Object> main = (Map<String, Object>) sourceSets.get(0);
        assertEquals("main", main.get("name"));
        assertEquals(List.of(root.resolve("app/src/main/kotlin").toString()),
                main.get("kotlinRoots"), "le répertoire Kotlin d'abord");
        assertEquals(List.of(), main.get("javaRoots"),
                "src/main/java n'existe pas dans la fixture : aucune racine inventée");
        assertEquals(List.of(root.resolve("app/src/main/res").toString()),
                main.get("resourceRoots"), "les res/ de la facette Android");

        @SuppressWarnings("unchecked")
        Map<String, Object> dependencies = (Map<String, Object>) app.get("dependencies");
        @SuppressWarnings("unchecked")
        List<Object> brothers = (List<Object>) dependencies.get("modules");
        assertEquals(1, brothers.size());
        @SuppressWarnings("unchecked")
        Map<String, Object> brother = (Map<String, Object>) brothers.get(0);
        assertEquals(":core", brother.get("module"));

        @SuppressWarnings("unchecked")
        Map<String, Object> android = (Map<String, Object>) app.get("android");
        assertEquals("demo", android.get("namespace"));
        assertEquals(24, android.get("minSdk"));
        assertEquals(34, android.get("targetSdk"));
        @SuppressWarnings("unchecked")
        Map<String, Object> features = (Map<String, Object>) android.get("buildFeatures");
        assertEquals(true, features.get("buildConfig"));
        assertEquals(false, features.get("viewBinding"));

        @SuppressWarnings("unchecked")
        Map<String, Object> core = (Map<String, Object>) modules.get(1);
        assertEquals(":core", core.get("id"));
        assertEquals("java-library", core.get("kind"));
        assertFalse(core.containsKey("android"), "sans facette : pas de section android");
    }

    // ------------------------------------------------------------------
    // La conformité au schéma vendoré
    // ------------------------------------------------------------------

    @Test
    void laFixtureValideLeSchemaVendoré() throws Exception {
        Path root = fixture();
        ForgeModel model = ProjectModelLoader.load(root, Texts.FRENCH).model();
        assertTrue(valide(WorkspaceModelFile.of(root, model, HORLOGE_FIXE)),
                "le JSON de la fixture valide workspace-model 1.0.0");
    }

    @Test
    void lesExemplesDuDepotValidentLeSchema() throws Exception {
        // Le critère d'acceptation I-B : application-android,
        // application-compose, un module Java (multi-modules-java), un
        // module Kotlin (kotlin-ksp) — les modèles STATIQUES (aucune
        // résolution : les entrées vides sont des listes honnêtes).
        for (String example : List.of("application-android", "application-compose",
                "multi-modules-java", "kotlin-ksp")) {
            Path root = example(example);
            ForgeModel model = ProjectModelLoader.load(root, Texts.FRENCH).model();
            assertTrue(valide(WorkspaceModelFile.of(root, model, HORLOGE_FIXE)),
                    example + " : le modèle émis valide le schéma");
        }
    }

    @Test
    void leFichierEcritSeRelitEtValide() throws Exception {
        Path root = fixture();
        ForgeModel model = ProjectModelLoader.load(root, Texts.FRENCH).model();
        assertTrue(WorkspaceModelFile.emitIfChanged(root, model, HORLOGE_FIXE));
        Path emitted = root.resolve(WorkspaceModelFile.RELATIVE_PATH);
        assertTrue(Files.isRegularFile(emitted), "le fichier est écrit");
        Object relu = Json.parse(Files.readString(emitted));
        assertTrue(valide(relu), "le fichier relu (round-trip) valide le schéma");
        // Aucun résidu temporaire : le renommage atomique a nettoyé.
        try (var fichiers = Files.list(root.resolve(".forge"))) {
            assertTrue(fichiers.filter(f -> f.getFileName().toString()
                            .endsWith(".tmp")).toList().isEmpty(),
                    "aucun fichier temporaire résiduel");
        }
    }

    @Test
    void laReemissionIdentiqueEstSilencieuse() throws Exception {
        Path root = fixture();
        ForgeModel model = ProjectModelLoader.load(root, Texts.FRENCH).model();
        assertTrue(WorkspaceModelFile.emitIfChanged(root, model, HORLOGE_FIXE));
        assertFalse(WorkspaceModelFile.emitIfChanged(root, model, HORLOGE_FIXE),
                "une réémission IDENTIQUE ne réécrit pas (silence d'un état stable)");
    }

    // ------------------------------------------------------------------
    // Les entrées relues du classpath résolu (jar + AAR explosé)
    // ------------------------------------------------------------------

    @Test
    void lesEntreesResoluesDeviennentJarsEtAarExplodes() throws Exception {
        Path root = fixture();
        ForgeModule app = ProjectModelLoader.load(root, Texts.FRENCH)
                .model().module("app").orElseThrow();
        ProjectLayout layout = new ProjectLayout(root);

        // Un JAR direct + un AAR EXPLOSÉ (classes.jar, R.txt, res/,
        // manifeste, libs/un.jar) : ce que ResolveDependenciesTask écrit.
        Path jars = Files.createDirectories(root.resolve("jars"));
        Path bibli = Files.write(jars.resolve("bibli-1.0.jar"), new byte[]{0x50, 0x4b});
        Path explosion = Files.createDirectories(jars.resolve("materia-1.0"));
        Path classesMateria = Files.write(explosion.resolve("classes.jar"),
                new byte[]{0x50, 0x4b});
        Files.writeString(explosion.resolve("R.txt"), "int string titre 0x7f0e0001\n");
        Files.createDirectories(explosion.resolve("res"));
        Files.writeString(explosion.resolve("AndroidManifest.xml"),
                "<manifest package=\"materia\"/>\n");
        Files.createDirectories(explosion.resolve("libs"));
        Files.write(explosion.resolve("libs/nested.jar"), new byte[]{0x50, 0x4b});

        Path resolved = layout.intermediatesDir("app").resolve("resolved");
        ClasspathFile.write(resolved.resolve("classpath.json"),
                List.of(new ClasspathFile.Entered("g:a:biblio:1.0", bibli, "abc",
                                "jar", null),
                        new ClasspathFile.Entered("g:a:materia:1.0", classesMateria,
                                "def", "aar", explosion)),
                List.of());

        ForgeModel model = ProjectModelLoader.load(root, Texts.FRENCH).model();
        Map<String, Object> tree = WorkspaceModelFile.of(root, model, HORLOGE_FIXE);
        assertTrue(valide(tree), "le modèle avec dépendances résolues valide");

        @SuppressWarnings("unchecked")
        Map<String, Object> appTree = (Map<String, Object>) ((List<Object>) tree
                .get("modules")).get(0);
        @SuppressWarnings("unchecked")
        Map<String, Object> dependencies = (Map<String, Object>) appTree
                .get("dependencies");
        @SuppressWarnings("unchecked")
        List<Object> compile = (List<Object>) dependencies.get("compile");
        assertEquals(2, compile.size());

        @SuppressWarnings("unchecked")
        Map<String, Object> jar = (Map<String, Object>) compile.get(0);
        assertEquals("jar", jar.get("kind"));
        assertEquals(bibli.toString(), jar.get("path"));
        assertEquals("g:a:biblio:1.0", jar.get("coordinate"));

        @SuppressWarnings("unchecked")
        Map<String, Object> aar = (Map<String, Object>) compile.get(1);
        assertEquals("aar-exploded", aar.get("kind"));
        assertEquals(List.of(classesMateria.toString(),
                explosion.resolve("libs/nested.jar").toString()),
                aar.get("classes"), "classes.jar + libs/*.jar");
        assertEquals(explosion.resolve("R.txt").toString(), aar.get("rTxt"));
        assertEquals(explosion.resolve("res").toString(), aar.get("resDir"));
        assertEquals(explosion.resolve("AndroidManifest.xml").toString(),
                aar.get("manifest"));
    }

    // ------------------------------------------------------------------
    // Le générateur de la fixture d'extrémité à l'autre (procédure)
    // ------------------------------------------------------------------

    /**
     * La FIXTURE consommée par le test d'extrémité à l'autre du dépôt
     * frère forge-lsp (Forge émet → un serveur sert) : le modèle de
     * {@code application-compose} sous l'horloge fixe, écrit au chemin
     * passé par {@code -Dfixture.forge.modele=<cible>} (procédure
     * documentée au JOURNAL — le miroir de la re-signature des baselines
     * de parité : le générateur vit AVEC les tests, pas dans une script
     * qui pourrit).
     */
    @Test
    void regenerationDeLaFixtureForgeLsp() throws Exception {
        String cible = System.getProperty("fixture.forge.modele");
        org.junit.jupiter.api.Assumptions.assumeTrue(cible != null && !cible.isBlank(),
                "générateur : -Dfixture.forge.modele=<cible> (procédure du JOURNAL)");
        Path root = example("application-compose");
        ForgeModel model = ProjectModelLoader.load(root, Texts.FRENCH).model();
        java.nio.file.Files.writeString(Path.of(cible),
                Json.write(WorkspaceModelFile.of(root, model, HORLOGE_FIXE)) + "\n");
        assertTrue(java.nio.file.Files.isRegularFile(Path.of(cible)),
                "la fixture est écrite : " + cible);
    }

    // ------------------------------------------------------------------
    // Les outils
    // ------------------------------------------------------------------

    /** Valide un arbre (Map/List du parseur maison) contre le schéma vendoré. */
    private static boolean valide(Object tree) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        try (InputStream schemaStream = WorkspaceModelFileTest.class
                .getResourceAsStream(WorkspaceModelFile.SCHEMA_RESOURCE)) {
            if (schemaStream == null) {
                throw new IOException("schéma vendoré introuvable");
            }
            JsonSchema schema = JsonSchemaFactory
                    .getInstance(SpecVersion.VersionFlag.V202012)
                    .getSchema(schemaStream);
            Set<ValidationMessage> errors = schema.validate(mapper.valueToTree(tree));
            if (!errors.isEmpty()) {
                System.err.println("Écarts au schéma : " + errors);
            }
            return errors.isEmpty();
        }
    }

    private static Path example(String name) throws IOException {
        Path root = ROOT_REPOSITORY.resolve("examples").resolve(name).toAbsolutePath()
                .normalize();
        if (!Files.isDirectory(root)) {
            throw new IOException("exemple absent : " + root);
        }
        return root;
    }
}
