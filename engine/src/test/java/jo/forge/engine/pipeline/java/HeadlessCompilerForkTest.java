package jo.forge.engine.pipeline.java;

import jo.forge.api.BuildEvent;
import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.DiagnosticSink;
import jo.forge.engine.text.Texts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du fourche de compilation (v0.4.7, rapport appareil : OOM au parsing
 * ECJ dans un tas de 256 Mo) : le fichier d'arguments et le fichier de
 * résultat font UN aller-retour exact — une valeur déformée serait un
 * diagnostic déplacé ou une classe perdue, invisibles jusqu'au prochain
 * build appareil. Le lancement réel ({@code app_process}) ne se joue que
 * sur ART : sur la JVM des tests, le fourche rend null (repli interne).
 */
class HeadlessCompilerForkTest {

    @TempDir
    Path temporary;

    /**
     * Sur la JVM (CI, bureau), le fourche ne se lance pas : l'appelant doit
     * recevoir null pour compiler dans son propre processus.
     */
    @Test
    void onJvmCompilerRendsNullForInternalPass() throws IOException {
        assertNull(HeadlessCompilerFork.compiler(List.of(), List.of(),
                temporary, 17, DiagnosticSink.NOOP, Texts.FRENCH, List.of(), null),
                "hors ART, le passage interne reste la voie");
    }

    /**
     * Le tas de l'enfant : au moins 512 Mo (le cas du mode basse mémoire,
     * parent à 256 Mo), sinon le tas du parent — jamais moins que ce que
     * le parent aurait offert.
     */
    @Test
    void heapOfChildAtLeast512OrParent() {
        assertEquals(512, HeadlessCompilerFork.heapMbChild(256L * 1024 * 1024));
        assertEquals(512, HeadlessCompilerFork.heapMbChild(64L * 1024 * 1024));
        assertEquals(1024, HeadlessCompilerFork.heapMbChild(1024L * 1024 * 1024));
    }

    /**
     * L'aller-retour du fichier d'arguments : sources, bibliothèques,
     * répertoire de sortie, release, langue, processeurs, répertoire des
     * générées (nul compris) — tout survit à l'écriture puis à la lecture.
     */
    @Test
    void argsRoundTrip() throws IOException {
        Path file = temporary.resolve("args.txt");
        List<Path> sources = List.of(temporary.resolve("src/App.java"),
                temporary.resolve("src/deep/Other.java"));
        List<Path> libraries = List.of(temporary.resolve("libs/android.jar"),
                temporary.resolve("libs/material-1.11.0.aar"));
        List<Path> processors = List.of(temporary.resolve("proc/room.jar"));
        HeadlessCompilerFork.writeArgs(file, sources, libraries,
                temporary.resolve("out"), 17, Texts.ENGLISH, processors, null);

        HeadlessCompilerFork.ForkArgs read = HeadlessCompilerFork.readArgs(file);
        assertEquals(sources, read.sources());
        assertEquals(libraries, read.libraries());
        assertEquals(temporary.resolve("out"), read.exited());
        assertEquals(17, read.release());
        assertEquals(Texts.ENGLISH, read.texts());
        assertEquals(processors, read.processorPath());
        assertNull(read.generatedDir());
    }

    /**
     * L'aller-retour du fichier de résultat : lignes de console et
     * diagnostics entiers (sévérité, position, code, message, outil) — avec
     * les chaînes hostiles : tabulations, sauts de ligne, antislashs,
     * accents. Un diagnostic déformé pointerait l'éditeur au mauvais endroit.
     */
    @Test
    void resultRoundTrip() throws IOException {
        Path file = temporary.resolve("result.txt");
        List<String> console = List.of("App.java:12: erreur de compilation",
                "ligne avec \\ antislash et \t tabulation");
        List<Diagnostic> diagnostics = List.of(
                new Diagnostic(BuildEvent.Severity.ERROR, "src/App.java", 12, 34,
                        "ecj:16777218", "Le type JavaApp n'est pas\nrésolu", "java-compiler"),
                Diagnostic.error("java-compiler", "échec franc sans position"));
        HeadlessCompilerFork.writeResult(file, false, console, 2, diagnostics);

        HeadlessCompilerFork.ForkResult read = HeadlessCompilerFork.readResult(file);
        assertEquals(false, read.success());
        assertEquals(2, read.errors());
        assertEquals(console, read.consoleLines());
        assertEquals(diagnostics, read.diagnostics());
    }

    /**
     * Un fichier de résultat au marqueur inconnu (un enfant d'une autre
     * version) : le parent ne doit JAMAIS le croire — il rend null pour
     * dire repli, pas un résultat inventé.
     */
    @Test
    void resultOfUnknownMarkerEstRefuse() throws IOException {
        Path file = temporary.resolve("result.txt");
        Files.writeString(file, "forge-ecj-result 999\nsuccess true\n");
        assertNull(HeadlessCompilerFork.readResult(file),
                "un résultat inconnu n'est pas un résultat");
    }

    /**
     * L'échappement : tabulations, retours, sauts de ligne et antislashs
     * restent UNE valeur sur UNE ligne — l'inverse exact rétablit tout.
     */
    @Test
    void escapingPreservesValues() {
        String hostile = "a\\b\tc\rd\ne — accents éàü et \\t littéral";
        assertEquals(hostile, HeadlessCompilerFork.unescape(
                HeadlessCompilerFork.escape(hostile)));
        assertTrue(HeadlessCompilerFork.escape(hostile).indexOf('\n') < 0,
                "aucun saut de ligne ne fuit dans le fichier");
        assertTrue(HeadlessCompilerFork.escape(hostile).indexOf('\t') < 0,
                "aucune tabulation ne fuit dans le fichier");
    }
}
