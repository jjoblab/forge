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
    void analyseLigneLocalisée() {
        Diagnostic diagnostic = Aapt2Tool.parserLigne(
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
    void analyseAvertissementSansColonne() {
        Diagnostic diagnostic = Aapt2Tool.parserLigne(
                "res/values/strings.xml:7: warning: resource name 'a-b' is invalid.");
        assertEquals(jo.forge.api.BuildEvent.Severity.WARNING, diagnostic.severity());
        assertEquals(7, diagnostic.line());
        assertEquals(0, diagnostic.column());
    }

    @Test
    void bruitEtVideIgnorés() {
        assertNull(Aapt2Tool.parserLigne(""));
        assertNull(Aapt2Tool.parserLigne("   "));
        assertNull(Aapt2Tool.parserLigne("Note: some input files use unchecked"));
    }

    /**
     * R6 (constat L-7, mesuré) : plus de faux positif sur les décomptes et
     * négations sains — « BUILD SUCCESSFUL, 0 errors » et « Note: no error
     * found in tests » ne sont PAS des erreurs.
     */
    @Test
    void décomptesEtNégationsSainsNeSontPasDesErreurs() {
        assertNull(Aapt2Tool.parserLigne("BUILD SUCCESSFUL, 0 errors"),
                "un décompte à zéro n'est pas une erreur");
        assertNull(Aapt2Tool.parserLigne("12 errors, 3 warnings"),
                "un décompte n'est pas une erreur");
        assertNull(Aapt2Tool.parserLigne("Note: no error found in tests"),
                "une négation n'est pas une erreur");
        assertNull(Aapt2Tool.parserLigne("terminé sans erreur"),
                "une négation française n'est pas une erreur");
    }

    /**
     * R6 (constat L-7, mesuré) : « Error: … » avec MAJUSCULE — la casse ne
     * filtre plus l'erreur ; et la ligne localisée aussi.
     */
    @Test
    void erreurNonLocaliséeDevientDiagnosticGlobal() {
        Diagnostic diagnostic = Aapt2Tool.parserLigne(
                "error: failed parsing manifest.");
        assertEquals(jo.forge.api.BuildEvent.Severity.ERROR, diagnostic.severity());
        assertEquals("", diagnostic.file());
        assertTrue(diagnostic.message().contains("manifest"));

        Diagnostic majuscule = Aapt2Tool.parserLigne(
                "Error: unresolved reference: foo");
        assertEquals(jo.forge.api.BuildEvent.Severity.ERROR,
                majuscule.severity(),
                "« Error: » en majuscule est une erreur (avant : ignoré, la casse)");

        Diagnostic localisée = Aapt2Tool.parserLigne(
                "src/Main.kt:12:5: Error: unresolved reference: foo");
        assertEquals(jo.forge.api.BuildEvent.Severity.ERROR,
                localisée.severity(),
                "la ligne localisée à majuscule est reconnue aussi");
        assertEquals("src/Main.kt", localisée.file());
        assertEquals(12, localisée.line());
        assertEquals(5, localisée.column());
    }

    @Test
    void autotestBinaireAbsent() {
        Aapt2Tool outil = new Aapt2Tool(java.nio.file.Path.of(
                "/chemin/inexistant/aapt2"));
        List<String> lignes = outil.autotest();
        assertEquals(1, lignes.size());
        List<String> tampon = new ArrayList<>();
        assertTrue(lignes.get(0).contains("[diagnostic]"));
    }

    @Test
    void binaireSansBitExécutableEstRéparé() throws Exception {
        // Le composant installé reçoit +x de l'installateur, mais un binaire
        // copié à la main ou pointé par forge.aapt2 peut perdre le droit : la
        // première exécution doit le poser plutôt qu'échouer d'un Permission
        // denied nu. Vrai binaire (Maven) : la réparation se prouve en exécutant.
        java.nio.file.Path binaire = jo.forge.engine.testutil.OutilsAndroidDeTest
                .extraireAapt2();
        org.junit.jupiter.api.Assumptions.assumeTrue(binaire != null,
                "binaire aapt2 de test absent du classpath");
        assertTrue(binaire.toFile().setExecutable(false, false),
                "le test sait retirer le droit d'exécution");
        Aapt2Tool outil = new Aapt2Tool(binaire);
        List<String> lignes = outil.autotest();
        assertTrue(java.nio.file.Files.isExecutable(binaire),
                "le droit est réparé par la première exécution");
        assertTrue(lignes.get(0).contains("aapt2 version répond"),
                "le binaire s'exécute après réparation : " + lignes);
    }
}
