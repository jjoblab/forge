package jo.forge.engine.pipeline.android;

import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.DiagnosticSink;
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

    /**
     * Correctif v0.4.6 (échec appareil MyApp2) : appcompat et material
     * déclarent TOUTES DEUX le styleable {@code SearchView} avec des attrs
     * {@code android:} différents. En bases positionnelles, aapt2 refuse
     * (« resource 'styleable/SearchView' has a conflicting value ») ; en
     * surcouches {@code -R}, la dernière recouvre et tout lie. Reproduit avec
     * les vraies valeurs de material-1.12.0/values.xml:8295 et
     * appcompat-1.7.0/values.xml:2615 (réduit aux styleables en cause).
     */
    @Test
    void surcouchesBibliothequesResolventLeConflitDeStyleable() throws Exception {
        java.nio.file.Path binary = jo.forge.engine.testutil.AndroidTestTools
                .extractAapt2();
        org.junit.jupiter.api.Assumptions.assumeTrue(binary != null,
                "binaire aapt2 de test absent du classpath");
        java.nio.file.Path androidJar = jo.forge.engine.testutil.AndroidTestTools
                .androidJar();
        org.junit.jupiter.api.Assumptions.assumeTrue(androidJar != null,
                "android.jar de test introuvable (SDK absent)");

        java.nio.file.Path racine = java.nio.file.Files.createTempDirectory(
                "forge-aapt2-styleable");
        Aapt2Tool outil = new Aapt2Tool(binary);
        // La bibliothèque BASSE priorité (appcompat) : SearchView référence
        // android:inputType et un attr à elle.
        java.nio.file.Path resAppcompat = racine.resolve("appcompat/res/values");
        java.nio.file.Files.createDirectories(resAppcompat);
        java.nio.file.Files.writeString(resAppcompat.resolve("values.xml"), """
                <?xml version="1.0" encoding="utf-8"?>
                <resources xmlns:android="http://schemas.android.com/apk/res/android">
                    <declare-styleable name="SearchView">
                        <attr name="android:inputType"/>
                        <attr name="iconifiedByDefault" format="boolean"/>
                    </declare-styleable>
                </resources>
                """);
        // La bibliothèque HAUTE priorité (material) : le MÊME styleable avec
        // d'autres attrs android: (la vraie ligne 8295 de material-1.12.0) et
        // une RÉFÉRENCE INTER-BIBLIOTHÈQUES (attr déclaré par appcompat).
        java.nio.file.Path resMaterial = racine.resolve("material/res/values");
        java.nio.file.Files.createDirectories(resMaterial);
        java.nio.file.Files.writeString(resMaterial.resolve("values.xml"), """
                <?xml version="1.0" encoding="utf-8"?>
                <resources xmlns:android="http://schemas.android.com/apk/res/android">
                    <declare-styleable name="SearchView">
                        <attr name="android:textAppearance"/>
                        <attr name="android:text"/>
                        <attr name="iconifiedByDefault"/>
                    </declare-styleable>
                </resources>
                """);
        java.nio.file.Path resModule = racine.resolve("module/res/values");
        java.nio.file.Files.createDirectories(resModule);
        java.nio.file.Files.writeString(resModule.resolve("values.xml"), """
                <?xml version="1.0" encoding="utf-8"?>
                <resources>
                    <string name="app_name">Essai</string>
                </resources>
                """);
        java.nio.file.Files.writeString(racine.resolve("AndroidManifest.xml"), """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="com.example.essai">
                    <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="34"/>
                </manifest>
                """);
        java.nio.file.Path archiveAppcompat = racine.resolve("appcompat.zip");
        java.nio.file.Path archiveMaterial = racine.resolve("material.zip");
        java.nio.file.Path archiveModule = racine.resolve("module.zip");
        outil.compiler(resAppcompat.getParent(), archiveAppcompat,
                DiagnosticSink.NOOP);
        outil.compiler(resMaterial.getParent(), archiveMaterial,
                DiagnosticSink.NOOP);
        outil.compiler(resModule.getParent(), archiveModule, DiagnosticSink.NOOP);

        // La voie des surcouches (v0.4.6) : la BIBLIOTHÈQUE haute priorité en
        // DERNIER (elle recouvre et voit les attrs de la première), le module
        // en base positionnelle — le lien PASSE.
        List<java.nio.file.Path> surcouches = List.of(archiveAppcompat,
                archiveMaterial);
        List<java.nio.file.Path> bases = List.of(archiveModule);
        outil.link(surcouches, bases, racine.resolve("AndroidManifest.xml"),
                androidJar, "com.example.essai", List.of(), 26, 34, 1, "1.0",
                racine.resolve("essai.apk"), racine.resolve("gen"),
                List.of(), DiagnosticSink.NOOP);
        assertTrue(java.nio.file.Files.isRegularFile(racine.resolve("essai.apk")),
                "l'APK de base est produit malgré le styleable commun");
    }
}
