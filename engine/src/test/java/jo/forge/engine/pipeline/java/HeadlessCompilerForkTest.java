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
     * Le tas de l'enfant (v0.4.8) : au moins 512 Mo (le cas du mode basse
     * mémoire, parent à 256 Mo), PLAFONNÉ — un enfant de compilation
     * n'a pas besoin du tas dimensionné pour le dexage du moteur, et chaque
     * gigaoctet demandé en plus est un gigaoctet que l'appareil, qui porte
     * déjà l'atelier et le moteur, doit pouvoir prêter. Le plafond monte à
     * 1024 (v0.4.18, rapport JoIDE du 2026-12-10 : projet Kt2, 46 sources et
     * 63 entrées de classpath — l'app_process historique vivait à 1024, le
     * projet y mourait à l'étroit à 768).
     */
    @Test
    void heapOfChildFlooredAndCapped() {
        assertEquals(512, HeadlessCompilerFork.heapMbChild(256L * 1024 * 1024));
        assertEquals(512, HeadlessCompilerFork.heapMbChild(64L * 1024 * 1024));
        assertEquals(512, HeadlessCompilerFork.heapMbChild(512L * 1024 * 1024));
        // Un parent SOUS le plafond donne sa propre taille (768 → 768) : le
        // plafond borne, il n'agrandit pas.
        assertEquals(768, HeadlessCompilerFork.heapMbChild(768L * 1024 * 1024));
        assertEquals(1024, HeadlessCompilerFork.heapMbChild(1024L * 1024 * 1024));
        assertEquals(1024, HeadlessCompilerFork.heapMbChild(2048L * 1024 * 1024));
    }

    /**
     * L'échelle des tas (v0.4.8) : le souhaité puis les marches
     * descendantes, sans doublon, jamais au-dessus du souhaité.
     */
    @Test
    void ladderDescendsWithoutDuplicate() {
        assertEquals(List.of(768, 512, 384, 256),
                HeadlessCompilerFork.ladder(768));
        assertEquals(List.of(512, 384, 256),
                HeadlessCompilerFork.ladder(512));
        assertEquals(List.of(600, 512, 384, 256),
                HeadlessCompilerFork.ladder(600));
        // v0.4.18 : le souhaité à 1024 descend pareil — le souhaité d'abord,
        // les marches sous lui ensuite.
        assertEquals(List.of(1024, 512, 384, 256),
                HeadlessCompilerFork.ladder(1024));
    }

    /**
     * La classification d'une mort de mémoire (rapport JoIDE du 2026-12-09) :
     * un TAS épuisé (« until OOM », « Java heap space », « GC overhead »)
     * appelle un tas PLUS GRAND ; une allocation NATIVE refusée
     * (« pthread_create », « Could not allocate a Thread ») dit la mémoire du
     * SYSTÈME et appelle un tas plus petit. Un {@code OutOfMemoryError} nu est
     * traité comme un tas épuisé — l'hypothèse qui peut encore réussir.
     */
    @Test
    void heapExhaustionDistinguishedFromSystemMemory() {
        assertTrue(HeadlessCompilerFork.heapExhausted(List.of(
                "java.lang.OutOfMemoryError: Failed to allocate a 16777224 byte"
                        + " allocation with 16777216 free bytes and 16MB until OOM.")));
        assertTrue(HeadlessCompilerFork.heapExhausted(List.of(
                "java.lang.OutOfMemoryError: Java heap space")));
        assertTrue(HeadlessCompilerFork.heapExhausted(List.of(
                "java.lang.OutOfMemoryError: GC overhead limit exceeded")));
        assertTrue(HeadlessCompilerFork.heapExhausted(List.of(
                "java.lang.OutOfMemoryError")));
        assertTrue(!HeadlessCompilerFork.heapExhausted(List.of(
                "java.lang.OutOfMemoryError: pthread_create (1040KB stack)"
                        + " failed: Try again")));
        assertTrue(!HeadlessCompilerFork.heapExhausted(List.of(
                "java.lang.OutOfMemoryError: Could not allocate a Thread")));
    }

    /**
     * Les deux directions de l'échelle (tas épuisé : monter ; système :
     * descendre). v0.4.18 : la marche du plafond (1024) reste AU-DESSUS de
     * 768 — monter depuis 768 est désormais possible (rapport JoIDE du
     * 2026-12-10 : mourir à 768 ne doit plus être une impasse).
     */
    @Test
    void rungsAscendOnHeapAndDescendOnSystem() {
        assertEquals(1024, HeadlessCompilerFork.higherRung(512));
        assertEquals(1024, HeadlessCompilerFork.higherRung(600));
        assertEquals(1024, HeadlessCompilerFork.higherRung(768));
        assertEquals(0, HeadlessCompilerFork.higherRung(1024));
        assertEquals(384, HeadlessCompilerFork.lowerRung(512));
        assertEquals(256, HeadlessCompilerFork.lowerRung(384));
        assertEquals(0, HeadlessCompilerFork.lowerRung(256));
        assertEquals(512, HeadlessCompilerFork.lowerRung(768));
        assertEquals(512, HeadlessCompilerFork.lowerRung(1024));
    }

    /**
     * L'abordabilité (v0.4.9, rapport appareil) : le TAS de l'enfant — la
     * mémoire vive qu'il peut commiter au plus haut — doit tenir dans la
     * MOITIÉ de la mémoire vive disponible ; la réservation d'ADRESSE (~2× le
     * tas) est virtuelle sur arm64, la SONDE en arbitre l'obtention et une
     * exhaustion réelle en cours de route est une mort de mémoire détectée.
     * (L'ancienne règle — la réservation ENTIÈRE dans la moitié — écartait
     * 384 ET 512 sur un appareil à 799 Mo disponibles : le projet de 47
     * sources mourait à l'étroit au plancher de 256.)
     */
    @Test
    void affordableNeedsHalfOfAvailable() {
        // Le tas dans la moitié de la disponible : 512 tient dans 1024.
        assertTrue(HeadlessCompilerFork.affordable(512, 2100));
        assertTrue(HeadlessCompilerFork.affordable(512, 2000));
        assertTrue(!HeadlessCompilerFork.affordable(512, 999));
        // Le plafond 768 exige 1536 Mo disponibles.
        assertTrue(!HeadlessCompilerFork.affordable(768, 1500));
        assertTrue(HeadlessCompilerFork.affordable(768, 3072));
        // Le plafond 1024 (v0.4.18) exige 2048 Mo disponibles — l'estimation
        // peut le refuser ; la MARCHE reste tentée quand même (le fourche y
        // fait confiance à la sonde, pas à l'estimation).
        assertTrue(!HeadlessCompilerFork.affordable(1024, 2000));
        assertTrue(HeadlessCompilerFork.affordable(1024, 4096));
        // LE CAS DU RAPPORT APPAREIL v0.4.9 : 799 Mo disponibles portent 384
        // (l'ancienne règle l'écartait — le build mourait au plancher).
        assertTrue(HeadlessCompilerFork.affordable(384, 799));
        assertTrue(!HeadlessCompilerFork.affordable(512, 799));
        // Un appareil à l'étroit (600 Mo disponibles) porte le plancher…
        assertTrue(HeadlessCompilerFork.affordable(256, 600));
        // …mais pas la marche au-dessus.
        assertTrue(!HeadlessCompilerFork.affordable(384, 600));
        assertTrue(HeadlessCompilerFork.affordable(256, 1100));
        // Mémoire disponible inconnue : rien n'est écarté d'avance.
        assertTrue(HeadlessCompilerFork.affordable(1024, 0));
    }

    /**
     * Le parse de {@code MemAvailable} (v0.4.8) : la ligne du noyau, en kio.
     */
    @Test
    void memAvailableParsedFromProc() {
        String meminfo = "MemTotal:       5795004 kB\n"
                + "MemFree:         140312 kB\n"
                + "MemAvailable:   1403212 kB\n"
                + "Buffers:          52140 kB\n";
        assertEquals(1370, HeadlessCompilerFork.memAvailableMb(
                meminfo.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        // Sans la ligne, ou illisible : information absente, jamais fausse.
        assertEquals(0, HeadlessCompilerFork.memAvailableMb(
                "MemTotal: 1 kB\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertEquals(0, HeadlessCompilerFork.memAvailableMb(new byte[0]));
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
    void resultOfUnknownMarkerIsRejected() throws IOException {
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
