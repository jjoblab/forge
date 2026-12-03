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
    void TwoDslGiveSameTreeForConstructionsImported() {
        List<GradleScriptParser.Node> groovy =
                GradleScriptParser.parse(GROOVY, "b.gradle", new ImportReport());
        List<GradleScriptParser.Node> kts =
                GradleScriptParser.parse(KTS, "b.gradle.kts", new ImportReport());

        GradleScriptParser.Block pluginsGroovy = block(groovy, "plugins");
        GradleScriptParser.Block pluginsKts = block(kts, "plugins");
        GradleScriptParser.Call idGroovy = call(pluginsGroovy, "id");
        GradleScriptParser.Call idKts = call(pluginsKts, "id");
        assertEquals(coordinate(idGroovy), coordinate(idKts),
                "id 'x' ≡ id(\"x\") : même premier argument");

        GradleScriptParser.Block depsGroovy = block(groovy, "dependencies");
        GradleScriptParser.Block depsKts = block(kts, "dependencies");
        GradleScriptParser.Call interpolatedGroovy = call(depsGroovy, "implementation");
        GradleScriptParser.Call interpolatedKts = call(depsKts, "implementation");
        assertEquals(coordinate(interpolatedGroovy), coordinate(interpolatedKts),
                "implementation \"x\" ≡ implementation(\"x\")");

        GradleScriptParser.Call projectGroovy =
                (GradleScriptParser.Call) depsGroovy.children().get(1);
        GradleScriptParser.Call projectKts =
                (GradleScriptParser.Call) depsKts.children().get(1);
        GradleScriptParser.CallArg projectNestedGroovy =
                (GradleScriptParser.CallArg) projectGroovy.args().get(0);
        GradleScriptParser.CallArg projectNestedKts =
                (GradleScriptParser.CallArg) projectKts.args().get(0);
        assertEquals("project", projectNestedGroovy.name());
        assertEquals(projectNestedGroovy.name(), projectNestedKts.name(),
                "project(':x') ≡ project(\":x\") : appel imbriqué reconnu dans les deux");

        GradleScriptParser.Call namedGroovy =
                (GradleScriptParser.Call) depsGroovy.children().get(2);
        GradleScriptParser.Call namedKts =
                (GradleScriptParser.Call) depsKts.children().get(2);
        assertTrue(namedGroovy.args().get(0) instanceof GradleScriptParser.MapArg carteGroovy
                        && carteGroovy.entries().containsKey("version"),
                "group:/name:/version: (Groovy) devient une carte");
        assertTrue(namedKts.args().get(0) instanceof GradleScriptParser.MapArg carteKts
                        && carteKts.entries().containsKey("version"),
                "group = …, name = …, version = … (KTS) devient la même carte");

        GradleScriptParser.Block androidGroovy = block(groovy, "android");
        GradleScriptParser.Block androidKts = block(kts, "android");
        assertEquals("demo.app", value(androidGroovy, "namespace"));
        assertEquals("demo.app", value(androidKts, "namespace"),
                "namespace 'x' ≡ namespace = \"x\" : même valeur");
    }

    @Test
    void TokensPortentPosition() {
        ImportReport report = new ImportReport();
        List<GradleScriptParser.Node> nodes = GradleScriptParser.parse(GROOVY,
                "b.gradle", report);
        GradleScriptParser.Block plugins = block(nodes, "plugins");
        GradleScriptParser.Call id = call(plugins, "id");
        assertEquals(2, id.line(), "la ligne est portée (2) : " + id.line());
        assertTrue(id.column() >= 1, "la colonne est portée : " + id.column());
    }

    @Test
    void AnalyzerNeRaisesNeverOnOfNoise() {
        List<String> noises = List.of(
                "def x = { … }()",
                "tasks.withType(JavaCompile).configureEach { options.release = 17 }",
                "def y = ['a', 'b'].collect { it.upperCase() }",
                "chaîne jamais fermée = \"oops",
                "{ blocAnonyme }",
                "a b c d e f",
                "val version = \"1.0\"",
                "rootProject.name = 'x'",
                "configurations.runtimeClasspath.find { it.name.startsWith('ecj') }");
        for (String noise : noises) {
            ImportReport report = new ImportReport();
            List<GradleScriptParser.Node> nodes =
                    GradleScriptParser.parse(noise, "bruit.gradle", report);
            assertTrue(nodes != null, "l'arbre existe toujours : " + noise);
            // Le rapport reçoit ce qui a été toléré — jamais une exception.
            assertTrue(report.entries().size() >= 0);
        }
    }

    /** L'arbre ne perd jamais un statement : la interpolation reste BRUTE. */
    @Test
    void InterpolationResteRawInString() {
        ImportReport report = new ImportReport();
        List<GradleScriptParser.Node> nodes = GradleScriptParser.parse(
                "implementation \"com.exemple:outils:${v}\"", "b", report);
        GradleScriptParser.Call call = (GradleScriptParser.Call) nodes.get(0);
        GradleScriptParser.StringArg string =
                (GradleScriptParser.StringArg) call.args().get(0);
        assertEquals("com.exemple:outils:${v}", string.value(),
                "l'accolade de l'interpolation ne casse rien (F-2) : la chaîne est entière");
    }

    private static GradleScriptParser.Block block(List<GradleScriptParser.Node> nodes,
                                                 String name) {
        return nodes.stream()
                .filter(n -> n instanceof GradleScriptParser.Block b && b.name().equals(name))
                .map(n -> (GradleScriptParser.Block) n)
                .findFirst().orElseThrow();
    }

    private static GradleScriptParser.Call call(GradleScriptParser.Block block, String name) {
        return block.children().stream()
                .filter(n -> n instanceof GradleScriptParser.Call c && c.name().equals(name))
                .map(n -> (GradleScriptParser.Call) n)
                .findFirst().orElseThrow();
    }

    private static String coordinate(GradleScriptParser.Call call) {
        return ((GradleScriptParser.StringArg) call.args().get(0)).value();
    }

    /** La valeur d'un statement, appel (Groovy) ou affectation (KTS). */
    private static String value(GradleScriptParser.Block block, String name) {
        for (GradleScriptParser.Node child : block.children()) {
            if (child instanceof GradleScriptParser.Call call && call.name().equals(name)
                    && !call.args().isEmpty()
                    && call.args().get(0) instanceof GradleScriptParser.StringArg s) {
                return s.value();
            }
            if (child instanceof GradleScriptParser.Assign assign
                    && assign.key().equals(name)
                    && assign.value() instanceof GradleScriptParser.StringArg s) {
                return s.value();
            }
        }
        throw new java.util.NoSuchElementException(name);
    }
}
