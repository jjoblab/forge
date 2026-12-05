package jo.forge.engine.pipeline.java;

import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.DiagnosticSink;
import jo.forge.engine.testutil.AndroidTestTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tests du compilateur ECJ embarqué : succès, diagnostics structurés localisés
 * (fichier, ligne, colonne, code machine), cas vide — et l'aiguillage
 * plate-forme (correctif v0.2.7) : {@code android.jar} réel, chemin sans image
 * au niveau 17, frontal avec amorçage au niveau 8, échec actionnable sur ART
 * sans plate-forme.
 */
class EcjCompilerTest {

    @TempDir
    Path temporary;

    @Test
    void compileClazzSimple() throws IOException {
        Path source = Files.writeString(temporary.resolve("Demo.java"), """
                public class Demo {
                    public static int doubler(int v) { return v * 2; }
                }
                """);
        Path exited = temporary.resolve("classes");
        EcjCompiler.CompileResult result = EcjCompiler.compile(List.of(source),
                List.of(), exited, 17, DiagnosticSink.NOOP);

        assertTrue(result.success(), "la compilation doit réussir");
        assertTrue(Files.isRegularFile(exited.resolve("Demo.class")),
                "le .class doit être écrit");
    }

    @Test
    void reportedErrorLocalized() throws IOException {
        Path source = Files.writeString(temporary.resolve("Fautif.java"), """
                public class Fautif {
                    public int calcule() {
                        return variableInconnue;
                    }
                }
                """);
        List<Diagnostic> diagnostics = new ArrayList<>();
        EcjCompiler.CompileResult result = EcjCompiler.compile(List.of(source),
                List.of(), temporary.resolve("classes"), 17, diagnostics::add);

        assertFalse(result.success(), "la compilation doit échouer");
        assertTrue(diagnostics.stream().anyMatch(of ->
                        of.severity() == jo.forge.api.BuildEvent.Severity.ERROR),
                "au moins une erreur attendue");
        Diagnostic error = diagnostics.stream()
                .filter(of -> of.severity() == jo.forge.api.BuildEvent.Severity.ERROR)
                .findFirst().orElseThrow();
        assertEquals("Fautif.java", Path.of(error.file()).getFileName().toString(),
                "le fichier fautif doit être nommé");
        assertEquals(3, error.line(), "l'erreur est ligne 3");
        assertTrue(error.column() > 0, "la colonne doit être calculée (> 0)");
        assertTrue(error.code() != null && error.code().startsWith("ecj:"),
                "le code machine doit être préfixé ecj: : " + error.code());
        assertEquals(EcjCompiler.TOOL, error.tool());
    }

    @Test
    void respectsLevelOfRelease() throws IOException {
        // ``String.repeat`` n'existe qu'à partir de Java 11 : compiler en release 10
        // doit échouer, en release 17 réussir.
        Path source = Files.writeString(temporary.resolve("Repete.java"), """
                public class Repete {
                    public String repete(String s) { return s.repeat(2); }
                }
                """);
        assertFalse(EcjCompiler.compile(List.of(source), List.of(),
                temporary.resolve("v10"), 10, DiagnosticSink.NOOP).success(),
                "release 10 doit refuser String.repeat");
        assertTrue(EcjCompiler.compile(List.of(source), List.of(),
                temporary.resolve("v17"), 17, DiagnosticSink.NOOP).success(),
                "release 17 doit accepter String.repeat");
    }

    @Test
    void noneSourceSucceedsWithoutEffet() throws IOException {
        EcjCompiler.CompileResult result = EcjCompiler.compile(List.of(), List.of(),
                temporary.resolve("classes"), 17, DiagnosticSink.NOOP);
        assertTrue(result.success());
    }

    @Test
    void versionAvailable() {
        // Constat §7 : la version absente ne s'affiche plus — « ECJ inconnue »
        // ne disait rien. Le jar dexé de l'appareil n'a PLUS de manifeste :
        // la version y est légitimement VIDE, l'empreinte reste déterministe.
        assertNotNull(EcjCompiler.compilerVersion(),
                "la version est une chaîne, jamais nulle");
    }

    @Test
    void detectsArtPerNameOfVmAndEditor() {
        assertTrue(EcjCompiler.onArt("Dalvik", "The Android Project"),
                "ART se présente encore comme Dalvik");
        assertTrue(EcjCompiler.onArt("OpenJDK 64-Bit Server VM", "The Android Project"),
                "l'éditeur suffit");
        assertFalse(EcjCompiler.onArt("OpenJDK 64-Bit Server VM", "Temurin"),
                "une JVM de bureau n'est pas ART");
        assertFalse(EcjCompiler.onArt(null, null),
                "un environnement muet n'est pas déclaré ART");
    }

    /**
     * La compilation d'un module sur ART avec android.jar au niveau 17 passe
     * par le chemin sans image : concaténation et lambda (invokedynamic vers
     * des fabriques absentes d'android.jar, servies par les tranches
     * embarquées) comme String.join et var — le exact du projet exemple de
     * l'appareil.
     */
    @Test
    void platformAndroidCompileJava17WithoutImage() throws IOException {
        Path androidJar = AndroidTestTools.androidJar();
        assumeTrue(androidJar != null,
                "android.jar réel indisponible — test ignoré");
        Path source = Files.writeString(temporary.resolve("Salutations.java"), """
                package demo.core;

                import java.util.function.IntSupplier;

                public final class Salutations {
                    private Salutations() { }

                    public static String saluer(String nom) {
                        return "Salut, " + nom + " !";
                    }

                    public static String joindre(String sep, String... mots) {
                        return String.join(sep, mots);
                    }

                    public static int taille(String s) {
                        IntSupplier taille = () -> s.length();
                        var texte = "total: " + taille.getAsInt();
                        return texte.length();
                    }
                }
                """);
        Path exited = temporary.resolve("classes");
        EcjCompiler.CompileResult result = EcjCompiler.compile(List.of(source),
                List.of(), List.of(androidJar), exited, 17, DiagnosticSink.NOOP);

        assertTrue(result.success(), "la compilation niveau 17 contre android.jar "
                + "doit réussir : " + result.consoleLines());
        assertTrue(result.errorCount() == 0, "aucune erreur attendue");
        assertTrue(Files.isRegularFile(exited.resolve("demo/core/Salutations.class")),
                "le .class doit être écrit à son paquet");
    }

    /**
     * Sur ART sans plate-forme, l'échec est immédiat et actionnable — pas onze
     * « cannot be resolved » qui noient la cause (le constat appareil v0.2.6).
     */
    @Test
    void withoutPlatformOnArtFailsActionnable() throws IOException {
        Path source = Files.writeString(temporary.resolve("Demo.java"), """
                public class Demo { }
                """);
        List<Diagnostic> diagnostics = new ArrayList<>();
        EcjCompiler.CompileResult result = EcjCompiler.compile(List.of(source),
                List.of(), List.of(), temporary.resolve("classes"), 17,
                diagnostics::add, true, jo.forge.engine.text.Texts.FRENCH);

        assertFalse(result.success(), "sans plate-forme sur ART, échec");
        assertEquals(1, result.errorCount(), "un seul diagnostic, qui nomme la cause");
        assertTrue(diagnostics.get(0).message().contains("platform"),
                "le message doit orienter vers le composant platform : "
                        + diagnostics.get(0).message());
    }

    /**
     * Au niveau 8, le frontal par lots accepte android.jar sur
     * {@code -bootclasspath} : ce chemin reste le sien (jar dexable partout,
     * aucune fabrique requise — la concaténation passe par StringBuilder).
     */
    @Test
    void platformAndroidLevel8PassesPerFrontend() throws IOException {
        Path androidJar = AndroidTestTools.androidJar();
        assumeTrue(androidJar != null,
                "android.jar réel indisponible — test ignoré");
        Path source = Files.writeString(temporary.resolve("Textes.java"), """
                package demo.core;

                public final class Textes {
                    private Textes() { }

                    public static String joindre(String sep, String... mots) {
                        return String.join(sep, mots);
                    }

                    public static String crier(String s) {
                        return s.toUpperCase() + " !";
                    }
                }
                """);
        EcjCompiler.CompileResult result = EcjCompiler.compile(List.of(source),
                List.of(), List.of(androidJar), temporary.resolve("classes"), 8,
                DiagnosticSink.NOOP);

        assertTrue(result.success(), "la compilation niveau 8 contre android.jar "
                + "doit réussir : " + result.consoleLines());
    }
}
