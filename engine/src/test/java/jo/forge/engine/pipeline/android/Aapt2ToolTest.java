package jo.forge.engine.pipeline.android;

import jo.forge.engine.diag.Diagnostic;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests unitaires du wrapper aapt2 : analyse des lignes de diagnostic (localisées et
 * bruit) et messages de l'autotest.
 */
class Aapt2ToolTest {

    @Test
    void analysisLineLocalized() {
        Diagnostic diagnostic = Aapt2Tool.parserLine(
                "res/layout/main.xml:3:15-3:23: error: attribute android:toto not found.");
        assertEquals(jo.forge.api.BuildEvent.Severity.ERROR, diagnostic.severity());
        assertEquals("res/layout/main.xml", diagnostic.file());
        assertEquals(3, diagnostic.line());
        assertEquals(15, diagnostic.column());
        assertEquals("aapt2", diagnostic.code());
        assertTrue(diagnostic.message().contains("toto"));
        assertEquals("aapt2", diagnostic.tool());
    }

    @Test
    void analysisWarningWithoutColumn() {
        Diagnostic diagnostic = Aapt2Tool.parserLine(
                "res/values/strings.xml:7: warning: resource name 'a-b' is invalid.");
        assertEquals(jo.forge.api.BuildEvent.Severity.WARNING, diagnostic.severity());
        assertEquals(7, diagnostic.line());
        assertEquals(0, diagnostic.column());
    }

    @Test
    void noiseAndEmptyIgnored() {
        assertNull(Aapt2Tool.parserLine(""));
        assertNull(Aapt2Tool.parserLine("   "));
        assertNull(Aapt2Tool.parserLine("Note: some input files use unchecked"));
    }

    /**
     * R6 (constat L-7, mesuré) : plus de faux positif sur les décomptes et
     * négations sains — « BUILD SUCCESSFUL, 0 errors » et « Note: no error
     * found in tests » ne sont PAS des erreurs.
     */
    @Test
    void countsAndNegationsHealthyNeAreStepOfErrors() {
        assertNull(Aapt2Tool.parserLine("BUILD SUCCESSFUL, 0 errors"),
                "un décompte à zéro n'est pas une erreur");
        assertNull(Aapt2Tool.parserLine("12 errors, 3 warnings"),
                "un décompte n'est pas une erreur");
        assertNull(Aapt2Tool.parserLine("Note: no error found in tests"),
                "une négation n'est pas une erreur");
        assertNull(Aapt2Tool.parserLine("terminé sans erreur"),
                "une négation française n'est pas une erreur");
    }

    /**
     * R6 (constat L-7, mesuré) : « Error: … » avec MAJUSCULE — la casse ne
     * filtre plus l'erreur ; et la ligne localisée aussi.
     */
    @Test
    void errorNoLocalizedBecomesDiagnosticGlobal() {
        Diagnostic diagnostic = Aapt2Tool.parserLine(
                "error: failed parsing manifest.");
        assertEquals(jo.forge.api.BuildEvent.Severity.ERROR, diagnostic.severity());
        assertEquals("", diagnostic.file());
        assertTrue(diagnostic.message().contains("manifest"));

        Diagnostic majuscule = Aapt2Tool.parserLine(
                "Error: unresolved reference: foo");
        assertEquals(jo.forge.api.BuildEvent.Severity.ERROR,
                majuscule.severity(),
                "« Error: » en majuscule est une erreur (avant : ignoré, la casse)");

        Diagnostic localized = Aapt2Tool.parserLine(
                "src/Main.kt:12:5: Error: unresolved reference: foo");
        assertEquals(jo.forge.api.BuildEvent.Severity.ERROR,
                localized.severity(),
                "la ligne localisée à majuscule est reconnue aussi");
        assertEquals("src/Main.kt", localized.file());
        assertEquals(12, localized.line());
        assertEquals(5, localized.column());
    }

    @Test
    void autotestBinaryAbsent() {
        Aapt2Tool tool = new Aapt2Tool(java.nio.file.Path.of(
                "/chemin/inexistant/aapt2"));
        List<String> lines = tool.autotest();
        assertEquals(1, lines.size());
        List<String> buffer = new ArrayList<>();
        assertTrue(lines.get(0).contains("[diagnostic]"));
    }

    @Test
    void binaryWithoutBitExecutableIsRepaired() throws Exception {
        // Le composant installé reçoit +x de l'installateur, mais un binaire
        // copié à la main ou pointé par forge.aapt2 peut perdre le droit : la
        // première exécution doit le poser plutôt qu'échouer d'un Permission
        // denied nu. Vrai binaire (Maven) : la réparation se prouve en exécutant.
        java.nio.file.Path binary = jo.forge.engine.testutil.AndroidTestTools
                .extractAapt2();
        org.junit.jupiter.api.Assumptions.assumeTrue(binary != null,
                "binaire aapt2 de test absent du classpath");
        assertTrue(binary.toFile().setExecutable(false, false),
                "le test sait retirer le droit d'exécution");
        Aapt2Tool tool = new Aapt2Tool(binary);
        List<String> lines = tool.autotest();
        assertTrue(java.nio.file.Files.isExecutable(binary),
                "le droit est réparé par la première exécution");
        assertTrue(lines.get(0).contains("aapt2 version répond"),
                "le binaire s'exécute après réparation : " + lines);
    }
}
