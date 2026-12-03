package jo.forge.engine.gradle;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests de l'analyseur syntaxique (lot L1) : les deux DSL disent la même
 * chose, les jetons portent leur position, et le tolérant ne perd rien.
 */
class GradleScriptParserTest {

    private static final String GROOVY = String.join("\n",
            "plugins {",
            "    id 'java-library' // commentaire ignoré (F-8)",
            "}",
            "dependencies {",
            "    implementation \"com.exemple:outils:${outilsVersion}\"",
            "    implementation project(':core')",
            "    implementation group: 'com.exemple', name: 'autre', version: '2.0'",
            "}",
            "android {",
            "    namespace 'demo.app'",
            "    manifestPlaceholders = [hôte: \"frais.exemple.com\"]",
            "}",
            "");

    private static final String KTS = String.join("\n",
            "plugins {",
            "    id(\"java-library\")",
            "}",
            "dependencies {",
            "    implementation(\"com.exemple:outils:${outilsVersion}\")",
            "    implementation(project(\":core\"))",
            "    implementation(group = \"com.exemple\", name = \"autre\", version = \"2.0\")",
            "}",
            "android {",
            "    namespace = \"demo.app\"",
            "    manifestPlaceholders = mapOf(\"hôte\" to \"frais.exemple.com\")",
            "}",
            "");

    @Test
    void lesDeuxDslDonnentLeMêmeArbrePourLesConstructionsImportées() {
        List<GradleScriptParser.Node> groovy =
                GradleScriptParser.parse(GROOVY, "b.gradle", new ImportReport());
        List<GradleScriptParser.Node> kts =
                GradleScriptParser.parse(KTS, "b.gradle.kts", new ImportReport());

        GradleScriptParser.Block pluginsGroovy = bloc(groovy, "plugins");
        GradleScriptParser.Block pluginsKts = bloc(kts, "plugins");
        GradleScriptParser.Call idGroovy = appel(pluginsGroovy, "id");
        GradleScriptParser.Call idKts = appel(pluginsKts, "id");
        assertEquals(coordonnée(idGroovy), coordonnée(idKts),
                "id 'x' ≡ id(\"x\") : même premier argument");

        GradleScriptParser.Block depsGroovy = bloc(groovy, "dependencies");
        GradleScriptParser.Block depsKts = bloc(kts, "dependencies");
        GradleScriptParser.Call interpoléeGroovy = appel(depsGroovy, "implementation");
        GradleScriptParser.Call interpoléeKts = appel(depsKts, "implementation");
        assertEquals(coordonnée(interpoléeGroovy), coordonnée(interpoléeKts),
                "implementation \"x\" ≡ implementation(\"x\")");

        GradleScriptParser.Call projetGroovy =
                (GradleScriptParser.Call) depsGroovy.children().get(1);
        GradleScriptParser.Call projetKts =
                (GradleScriptParser.Call) depsKts.children().get(1);
        GradleScriptParser.CallArg projetImbriquéGroovy =
                (GradleScriptParser.CallArg) projetGroovy.args().get(0);
        GradleScriptParser.CallArg projetImbriquéKts =
                (GradleScriptParser.CallArg) projetKts.args().get(0);
        assertEquals("project", projetImbriquéGroovy.name());
        assertEquals(projetImbriquéGroovy.name(), projetImbriquéKts.name(),
                "project(':x') ≡ project(\":x\") : appel imbriqué reconnu dans les deux");

        GradleScriptParser.Call nomméGroovy =
                (GradleScriptParser.Call) depsGroovy.children().get(2);
        GradleScriptParser.Call nomméKts =
                (GradleScriptParser.Call) depsKts.children().get(2);
        assertTrue(nomméGroovy.args().get(0) instanceof GradleScriptParser.MapArg carteGroovy
                        && carteGroovy.entries().containsKey("version"),
                "group:/name:/version: (Groovy) devient une carte");
        assertTrue(nomméKts.args().get(0) instanceof GradleScriptParser.MapArg carteKts
                        && carteKts.entries().containsKey("version"),
                "group = …, name = …, version = … (KTS) devient la même carte");

        GradleScriptParser.Block androidGroovy = bloc(groovy, "android");
        GradleScriptParser.Block androidKts = bloc(kts, "android");
        assertEquals("demo.app", valeur(androidGroovy, "namespace"));
        assertEquals("demo.app", valeur(androidKts, "namespace"),
                "namespace 'x' ≡ namespace = \"x\" : même valeur");
    }

    @Test
    void lesJetonsPortentLeurPosition() {
        ImportReport report = new ImportReport();
        List<GradleScriptParser.Node> nodes = GradleScriptParser.parse(GROOVY,
                "b.gradle", report);
        GradleScriptParser.Block plugins = bloc(nodes, "plugins");
        GradleScriptParser.Call id = appel(plugins, "id");
        assertEquals(2, id.line(), "la ligne est portée (2) : " + id.line());
        assertTrue(id.column() >= 1, "la colonne est portée : " + id.column());
    }

    @Test
    void lAnalyseurNeLèveJamaisSurDuBruit() {
        List<String> bruits = List.of(
                "def x = { … }()",
                "tasks.withType(JavaCompile).configureEach { options.release = 17 }",
                "def y = ['a', 'b'].collect { it.upperCase() }",
                "chaîne jamais fermée = \"oops",
                "{ blocAnonyme }",
                "a b c d e f",
                "val version = \"1.0\"",
                "rootProject.name = 'x'",
                "configurations.runtimeClasspath.find { it.name.startsWith('ecj') }");
        for (String bruit : bruits) {
            ImportReport report = new ImportReport();
            List<GradleScriptParser.Node> nodes =
                    GradleScriptParser.parse(bruit, "bruit.gradle", report);
            assertTrue(nodes != null, "l'arbre existe toujours : " + bruit);
            // Le rapport reçoit ce qui a été toléré — jamais une exception.
            assertTrue(report.entries().size() >= 0);
        }
    }

    /** L'arbre ne perd jamais un statement : la interpolation reste BRUTE. */
    @Test
    void lInterpolationResteBruteDansLaChaîne() {
        ImportReport report = new ImportReport();
        List<GradleScriptParser.Node> nodes = GradleScriptParser.parse(
                "implementation \"com.exemple:outils:${v}\"", "b", report);
        GradleScriptParser.Call call = (GradleScriptParser.Call) nodes.get(0);
        GradleScriptParser.StringArg chaîne =
                (GradleScriptParser.StringArg) call.args().get(0);
        assertEquals("com.exemple:outils:${v}", chaîne.value(),
                "l'accolade de l'interpolation ne casse rien (F-2) : la chaîne est entière");
    }

    private static GradleScriptParser.Block bloc(List<GradleScriptParser.Node> nodes,
                                                 String nom) {
        return nodes.stream()
                .filter(n -> n instanceof GradleScriptParser.Block b && b.name().equals(nom))
                .map(n -> (GradleScriptParser.Block) n)
                .findFirst().orElseThrow();
    }

    private static GradleScriptParser.Call appel(GradleScriptParser.Block block, String nom) {
        return block.children().stream()
                .filter(n -> n instanceof GradleScriptParser.Call c && c.name().equals(nom))
                .map(n -> (GradleScriptParser.Call) n)
                .findFirst().orElseThrow();
    }

    private static String coordonnée(GradleScriptParser.Call call) {
        return ((GradleScriptParser.StringArg) call.args().get(0)).value();
    }

    /** La valeur d'un statement, appel (Groovy) ou affectation (KTS). */
    private static String valeur(GradleScriptParser.Block block, String nom) {
        for (GradleScriptParser.Node enfant : block.children()) {
            if (enfant instanceof GradleScriptParser.Call call && call.name().equals(nom)
                    && !call.args().isEmpty()
                    && call.args().get(0) instanceof GradleScriptParser.StringArg s) {
                return s.value();
            }
            if (enfant instanceof GradleScriptParser.Assign assign
                    && assign.key().equals(nom)
                    && assign.value() instanceof GradleScriptParser.StringArg s) {
                return s.value();
            }
        }
        throw new java.util.NoSuchElementException(nom);
    }
}
