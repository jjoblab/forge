package jo.forge.engine.server;

import jo.forge.api.BuildEvent;
import jo.forge.api.BuildOptions;
import jo.forge.api.BuildRequest;
import jo.forge.api.BuildStarted;
import jo.forge.api.CancelRequest;
import jo.forge.api.ClientHello;
import jo.forge.api.Frame;
import jo.forge.api.FrameReader;
import jo.forge.api.FrameType;
import jo.forge.api.FrameWriter;
import jo.forge.api.MessageIO;
import jo.forge.api.ProtocolVersions;
import jo.forge.engine.testutil.Projects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static jo.forge.api.BuildEvent.LogLevel.DEBUG;
import static jo.forge.api.BuildEvent.LogLevel.ERROR;
import static jo.forge.api.BuildEvent.LogLevel.INFO;
import static jo.forge.api.BuildEvent.LogLevel.LIFECYCLE;
import static jo.forge.api.BuildEvent.LogLevel.WARN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Tests d'or de la console du moteur (R8, rapport §7.4) : des builds RÉELS sur le
 * vrai serveur, transcriptions COMPLÈTES comparées à des fichiers de référence.
 *
 * <p>Là où les tests unitaires verrouillent chaque format ligne à ligne
 * ({@code BuildConsoleTest}), ces transcriptions verrouillent la SÉQUENCE
 * ENTIÈRE : ce qu'un utilisateur voit de la première à la dernière ligne, dans
 * l'ordre exact, pour les scénarios du rapport — réussite, échec de
 * compilation, annulation, build à jour — et pour chaque niveau de console
 * (ERROR, WARN, LIFECYCLE, INFO, DEBUG). Le bloc d'échec (R4), les piles à
 * DEBUG (R2) et le tri par niveau s'y lisent d'un coup d'œil.</p>
 *
 * <p><b>Déterminisme</b> : parallélisme 1 (les lignes suivent la file FIFO d'un
 * seul exécuteur), projet jetable par scénario (aucune empreinte parasite), et
 * trois normalisations appliquées à la transcription AVANT comparaison :</p>
 * <ul>
 *   <li>le chemin absolu du projet devient {@code <projet>} ;</li>
 *   <li>la durée du verdict devient {@code en <durée>} (elle varie d'un run à
 *       l'autre) ;</li>
 *   <li>une pile d'exception (R2, visible à DEBUG) voit ses cadres réduits à
 *       une seule ligne {@code à <cadres>} — le texte des cadres bouge à chaque
 *       refactor du moteur, leur PRÉSENCE et l'exception restent verrouillées.</li>
 * </ul>
 *
 * <p><b>Fichiers de référence</b> : {@code engine/src/test/resources/console/},
 * un fichier par scénario, une ligne de console par ligne de fichier, chaque
 * ligne préfixée de son niveau ({@code [LIFECYCLE] …}) — le tri par argument
 * ({@code consoleLevel}) se LIT dans le fichier : ce qu'un niveau tait y est
 * absent.</p>
 *
 * <p><b>Régénération</b> : quand un changement de console est délibéré,
 * régénérer puis RELIRE le diff avant de committer :</p>
 * <pre>  ./gradlew :engine:test --tests 'jo.forge.engine.server.ConsoleGoldenTest' \
 *    -Dforge.golden.regenerate=true</pre>
 * <p>(la propriété est relayée au banc par {@code engine/build.gradle}). Un
 * fichier d'or modifié sans intention est une régression : le test est là
 * pour l'exiger.</p>
 */
class ConsoleGoldenTest {

    /** Régénération des fichiers d'or (relais : {@code engine/build.gradle}). */
    private static final boolean REGENERATE =
            Boolean.getBoolean("forge.golden.regenerate");

    /** Répertoire des fichiers d'or, relatif au répertoire du module. */
    private static final Path GOLDEN_DIR = Path.of("src", "test", "resources", "console");

    /** La durée lisible des verdicts : elle varie d'un run à l'autre (« en » français, « in » anglais). */
    // La durée COMPACTE de Gradle (D-44 : 240ms, 45s, 1m 13s) et les formes
    // historiques (44 ms, 1 s, 1 min 05 s) se normalisent pareil.
    private static final java.util.regex.Pattern DURATION = java.util.regex.Pattern.compile(
            "(?:en|in) \\d+ms|(?:en|in) \\d+s|(?:en|in) \\d+m \\d+s"
            + "|(?:en|in) \\d+ ms|(?:en|in) \\d+ s|(?:en|in) \\d+ min \\d\\d s");

    /**
     * Le substitut d'une suite de cadres de pile (R2, normalisation) — le
     * préfixe du cadre est le format STANDARD de la JVM (« at », §7), toutes
     * langues.
     */
    private static final String CADRES = "    at <frames>";

    @TempDir
    Path tempDir;

    /** Réussite au niveau par défaut : l'avertissement de dépréciation, les lignes de tâches, le verdict. */
    @Test
    @Timeout(60)
    void successfulBuildAtDefaultLevel() throws Exception {
        Projects.projectTwoModules(tempDir);
        try (EngineClient engine = EngineClient.start()) {
            engine.handshake();
            List<BuildEvent> events = engine.build(tempDir, LIFECYCLE);
            assertTrue(finished(events).success());
            assertGolden("build-successful-lifecycle", events, tempDir);
        }
    }

    /**
     * Échec de tâche SANS AUCUN diagnostic (rapport appareil v0.4.12 — la
     * panne KSP de kotlin-hilt) : le bloc d'échec dit la CAUSE — la première
     * ligne ERROR du journal (le message de l'échec de tâche) — au lieu de
     * compter muettement « 0 erreur, 2 avertissements ».
     */
    @Test
    @Timeout(60)
    void taskFailureWithoutDiagnosticSaysTheCause() throws Exception {
        // Un dépôt refusé par la politique HTTPS : échec DÉTERMINISTE, sans
        // diagnostic de compilateur — exactement la forme du mur KSP.
        Projects.file(tempDir, "forge.json", """
                { "modelVersion": 1,
                  "repositories": ["http://depot-refuse.invalid/"],
                  "modules": [ { "name": "app", "type": "java-library",
                    "dependencies": [ { "maven": "demo:absente:1.0" } ] } ] }
                """);
        Projects.file(tempDir, "app/src/main/java/demo/app/Vide.java", """
                package demo.app;

                public final class Vide {
                }
                """);
        try (EngineClient engine = EngineClient.start()) {
            engine.handshake();
            List<BuildEvent> events = engine.build(tempDir, LIFECYCLE);
            BuildEvent.BuildFinished end = finished(events);
            assertFalse(end.success());
            assertEquals("app:resolveDependencies", end.failedTask());
            assertGolden("task-failed-no-diagnostic-lifecycle", events, tempDir);
        }
    }

    /** Build à jour au niveau par défaut : que l'issue compte — dix « À JOUR ». */
    @Test
    @Timeout(60)
    void upToDateBuildAtDefaultLevel() throws Exception {
        Projects.projectTwoModules(tempDir);
        try (EngineClient engine = EngineClient.start()) {
            engine.handshake();
            assertTrue(finished(engine.build(tempDir, LIFECYCLE)).success());
            List<BuildEvent> second = engine.build(tempDir, LIFECYCLE);
            assertTrue(finished(second).success());
            assertGolden("up-to-date-lifecycle", second, tempDir);
        }
    }

    /** Échec de compilation au niveau par défaut : diagnostic, tâche dite ÉCHOUÉE, bloc d'échec (R4), verdict. */
    @Test
    @Timeout(60)
    void compileFailureAtDefaultLevel() throws Exception {
        faultyProject();
        try (EngineClient engine = EngineClient.start()) {
            engine.handshake();
            List<BuildEvent> events = engine.build(tempDir, LIFECYCLE);
            BuildEvent.BuildFinished end = finished(events);
            assertFalse(end.success());
            assertEquals("core:compileJava", end.failedTask());
            assertGolden("compile-failed-lifecycle", events, tempDir);
        }
    }

    /** Échec au niveau ERROR : les erreurs passent, le reste se tait (l'équivalent du niveau le plus silencieux). */
    @Test
    @Timeout(60)
    void compileFailureAtErrorLevel() throws Exception {
        faultyProject();
        try (EngineClient engine = EngineClient.start()) {
            engine.handshake();
            List<BuildEvent> events = engine.build(tempDir, ERROR);
            assertFalse(finished(events).success());
            assertGolden("compile-failed-error", events, tempDir);
        }
    }

    /**
     * Échec au niveau DEBUG : tout ce qui précède, PLUS la pile de la tâche
     * échouée (R2, l'équivalent du {@code --stacktrace}) et le texte de secours
     * d'ECJ — l'exception reste verrouillée, les cadres sont normalisés.
     */
    @Test
    @Timeout(60)
    void compileFailureAtDebugLevel() throws Exception {
        faultyProject();
        try (EngineClient engine = EngineClient.start()) {
            engine.handshake();
            List<BuildEvent> events = engine.build(tempDir, DEBUG);
            assertFalse(finished(events).success());
            assertGolden("compile-failed-debug", events, tempDir);
        }
    }

    /** Réussite au niveau INFO : l'annonce, les lignes de démarrage (R4) et les récits des tâches. */
    @Test
    @Timeout(60)
    void successfulBuildAtInfoLevel() throws Exception {
        Projects.projectTwoModules(tempDir);
        try (EngineClient engine = EngineClient.start()) {
            engine.handshake();
            List<BuildEvent> events = engine.build(tempDir, INFO);
            assertTrue(finished(events).success());
            assertGolden("build-successful-info", events, tempDir);
        }
    }

    /** Réussite au niveau DEBUG : tout, jusqu'au compte des fichiers compilés. */
    @Test
    @Timeout(60)
    void successfulBuildAtDebugLevel() throws Exception {
        Projects.projectTwoModules(tempDir);
        try (EngineClient engine = EngineClient.start()) {
            engine.handshake();
            List<BuildEvent> events = engine.build(tempDir, DEBUG);
            assertTrue(finished(events).success());
            assertGolden("build-successful-debug", events, tempDir);
        }
    }

    /**
     * Niveau WARN : l'avertissement de dépréciation seul — les lignes de tâches
     * et le verdict (LIFECYCLE) se taisent, rien d'important ne passe inaperçu.
     */
    @Test
    @Timeout(60)
    void deprecationWarningAtWarnLevel() throws Exception {
        Projects.projectTwoModules(tempDir);
        try (EngineClient engine = EngineClient.start()) {
            engine.handshake();
            List<BuildEvent> events = engine.build(tempDir, WARN);
            assertTrue(finished(events).success());
            assertGolden("warning-warn", events, tempDir);
        }
    }

    /**
     * Annulation au niveau par défaut : la tâche {@code alpha:test} ATTEND — un
     * test dort une minute, l'annulation l'INTERROMPT. Le drapeau et
     * l'interruption sont posés d'un SEUL geste (décision D-08) : le sommeil
     * levé prouve le drapeau posé — jamais une course réseau, jamais une
     * erreur de transport dans la transcription. Le test interrompu se termine
     * proprement, l'issue vient du champ TYPÉ : la transcription verrouille la
     * tâche interrompue dite ANNULÉE (constat §5, protocole 11 — le badge
     * honnête : une annulation n'est pas un échec), la tâche PRÊTE après
     * l'annulation dite SAUTÉE (constat B-2), le verdict BUILD ANNULÉ — émis
     * en ERROR (constat §2 : aucune fin non réussie ne se tait au niveau
     * « Silencieux ») — et l'ABSENCE de bloc d'échec : une annulation n'est
     * pas un échec, elle n'a pas de cause à expliquer.
     */
    @Test
    @Timeout(120)
    void cancelledDuringTestAtDefaultLevel() throws Exception {
        Projects.file(tempDir, "forge.json", """
                { "modelVersion": 1,
                  "repositories": ["https://repo.maven.apache.org/maven2"],
                  "modules": [
                    { "name": "alpha", "type": "java-library",
                      "testDependencies": [ { "maven": "junit:junit:4.13.2" } ] },
                    { "name": "beta", "type": "java-library" }
                  ] }
                """);
        Projects.file(tempDir, "alpha/src/test/java/demo/alpha/PatientTest.java", """
                package demo.alpha;

                import org.junit.Test;

                public final class PatientTest {
                    @Test
                    public void attendre() throws InterruptedException {
                        try {
                            Thread.sleep(60_000);
                        } catch (InterruptedException interruption) {
                            // L'interruption EST le signal d'annulation (D-08) :
                            // le test se termine proprement — l'issue annulée du
                            // build n'est pas un échec du test.
                        }
                    }
                }
                """);
        Projects.file(tempDir, "beta/src/main/java/demo/beta/Suite.java", """
                package demo.beta;

                public final class Suite {
                    private Suite() { }

                    public static String texte() { return "beta"; }
                }
                """);
        try (EngineClient engine = EngineClient.start()) {
            engine.handshake();
            String buildId = engine.startBuild(tempDir, LIFECYCLE);
            // Transcription complète : les événements lus en attendant le point
            // d'arrêt font PARTIE du fichier d'or. La tâche :test dort une
            // minute : l'annulation l'interrompt TOUJOURS pendant le sommeil
            // (le banc réagit en bien moins d'une seconde).
            List<BuildEvent> events = new ArrayList<>();
            while (true) {
                BuildEvent event = engine.nextEvent();
                events.add(event);
                if (event instanceof BuildEvent.TaskStateEvent task
                        && task.state() == BuildEvent.TaskState.STARTED
                        && task.taskName().equals("alpha:test")) {
                    break;
                }
            }
            engine.cancel(buildId);
            events.addAll(engine.drainBuildEvents());
            BuildEvent.BuildFinished end = finished(events);
            assertTrue(end.cancelled(), "la fin doit être une annulation typée");
            // L'accusé suit la fin du build annulé (D-08 : aucun worker ne survit
            // à l'accusé) — le build ÉTAIT en cours, son test attendait.
            Frame cancelled = engine.nextFrame();
            assertEquals(FrameType.CANCELLED, cancelled.type(),
                    "l'accusé d'annulation suit la fin du build");
            assertTrue(MessageIO.readCancelled(new DataInputStream(
                    new ByteArrayInputStream(cancelled.payload()))).wasRunning(),
                    "le build annulé était en cours (son test attendait)");
            assertGolden("cancelled-lifecycle", events, tempDir);
        }
    }

    // -----------------------------------------------------------------------
    // Fabrication des projets et transcription.
    // -----------------------------------------------------------------------

    /**
     * Réussite en ANGLAIS au niveau par défaut (protocole 8) : la langue des
     * sorties est un ARGUMENT ({@code BuildOptions.language}) — le moteur
     * compose sa console en anglais, la coquille n'y change RIEN. La
     * transcription verrouille la SÉQUENCE entière : les lignes de tâches
     * ({@code > Task}), le décompte ({@code N tasks:}) et le verdict
     * ({@code BUILD SUCCESSFUL in …}).
     */
    @Test
    @Timeout(60)
    void successfulBuildInEnglishAtDefaultLevel() throws Exception {
        Projects.projectTwoModules(tempDir);
        try (EngineClient engine = EngineClient.start()) {
            engine.handshake();
            List<BuildEvent> events = engine.build(tempDir, LIFECYCLE, "en");
            assertTrue(finished(events).success());
            assertGolden("build-successful-lifecycle-en", events, tempDir);
        }
    }

    /**
     * Aucune fuite de français en mode anglais (constat §6 du rapport
     * d'analyse) : un build DEBUG — le plus bavard, résolveur compris — ne
     * laisse passer NI accent NI mot structural français. Avant le chantier,
     * le golden anglais contenait lui-même « forge.json est déprécié… ».
     */
    @Test
    @Timeout(120)
    void englishBuildLeaksNoFrench() throws Exception {
        Projects.projectTwoModules(tempDir);
        try (EngineClient engine = EngineClient.start()) {
            engine.handshake();
            List<BuildEvent> events = engine.build(tempDir, DEBUG, "en");
            assertTrue(finished(events).success());
            java.util.List<String> lines = new java.util.ArrayList<>();
            for (BuildEvent event : events) {
                if (event instanceof BuildEvent.LogEvent log) {
                    lines.add(log.message());
                }
            }
            assertFalse(lines.isEmpty(), "le build DEBUG a parlé : " + events);
            java.util.regex.Pattern french = java.util.regex.Pattern.compile(
                    "[éèêëàâäùûüôîïçÉÈÊËÀÂÄÙÛÜÔÎÏÇœŒ«»]"
                            + "|\b(Tâche|tâche|exécuté|RÉUSSI|ÉCHEC|Échec"
                            + "|avertissement|erreur|dépendance|dépôt|somme)\b");
            for (String line : lines) {
                assertFalse(french.matcher(line).find(),
                        "fuite de français en mode anglais : « " + line + " »");
            }
        }
    }

    /**
     * Échec de compilation en ANGLAIS au niveau par défaut (protocole 8) :
     * le bloc d'échec ({@code FAILURE:}, {@code * What went wrong:},
     * {@code * Try:}) et le verdict ({@code BUILD FAILED at task …}) suivent
     * la langue demandée, la tâche dite FAILED comprise.
     */
    @Test
    @Timeout(60)
    void compileFailureInEnglishAtDefaultLevel() throws Exception {
        faultyProject();
        try (EngineClient engine = EngineClient.start()) {
            engine.handshake();
            List<BuildEvent> events = engine.build(tempDir, LIFECYCLE, "en");
            BuildEvent.BuildFinished end = finished(events);
            assertFalse(end.success());
            assertEquals("core:compileJava", end.failedTask());
            assertGolden("compile-failed-lifecycle-en", events, tempDir);
        }
    }

    /** Le projet de référence avec UNE source fautive : la compilation échoue. */
    private void faultyProject() throws IOException {
        Projects.projectTwoModules(tempDir);
        Projects.file(tempDir, "core/src/main/java/demo/core/Fautif.java", """
                package demo.core;

                public class Fautif {
                    int calcul() { return inconnu; }
                }
                """);
    }

    /** Le verdict du build (toujours le dernier événement reçu). */
    private static BuildEvent.BuildFinished finished(List<BuildEvent> events) {
        for (BuildEvent event : events) {
            if (event instanceof BuildEvent.BuildFinished end) {
                return end;
            }
        }
        return fail("aucun BuildFinished reçu");
    }

    /**
     * Transcrit les événements en lignes de console : une ligne par
     * {@code LogEvent}, préfixée de son niveau, avec les trois normalisations
     * du fichier d'or (voir la javadoc de la classe).
     *
     * @param events      les événements du build, dans l'ordre du canal.
     * @param projectRoot la racine du projet (remplacée par {@code <projet>}).
     * @return les lignes normalisées.
     */
    private static List<String> transcribe(List<BuildEvent> events, Path projectRoot) {
        String root = projectRoot.toAbsolutePath().toString();
        List<String> lines = new ArrayList<>();
        String previous = null;
        for (BuildEvent event : events) {
            if (!(event instanceof BuildEvent.LogEvent log)) {
                continue;
            }
            String message = log.message().replace(root, "<projet>");
            if (message.startsWith("BUILD ")) {
                // La durée varie d'un run à l'autre ; le mot qui la porte
                // (« en », « in ») suit la langue de la console — il est gardé.
                message = DURATION.matcher(message).replaceAll(match ->
                        match.group().substring(0, match.group().indexOf(' '))
                                + " <durée>");
            }
            if (message.startsWith("    at ") || message.startsWith("    à ")) {
                // Pile (R2) : une suite de cadres devient UNE ligne — le texte
                // des cadres bouge à chaque refactor, pas leur présence.
                if (CADRES.equals(previous)) {
                    continue;
                }
                message = CADRES;
            }
            lines.add("[" + log.level() + "] " + message);
            previous = message;
        }
        return lines;
    }

    /**
     * Compare la transcription au fichier d'or — ou le régénère sur demande
     * ({@code -Dforge.golden.regenerate=true}). Le diff complet accompagne
     * l'échec : un fichier d'or ne se réécrit jamais par accident.
     *
     * @param scenario    le nom du scénario (fichier {@code console/<scénario>.txt}).
     * @param events      les événements du build.
     * @param projectRoot la racine du projet transcrit.
     * @throws IOException si le fichier d'or ne se lit ni ne s'écrit.
     */
    private static void assertGolden(String scenario, List<BuildEvent> events,
                                      Path projectRoot) throws IOException {
        List<String> actual = transcribe(events, projectRoot);
        Path goldenFile = GOLDEN_DIR.resolve(scenario + ".txt");
        if (REGENERATE) {
            Files.createDirectories(goldenFile.getParent());
            Files.write(goldenFile,
                    (String.join("\n", actual) + "\n").getBytes(StandardCharsets.UTF_8));
            assertTrue(Files.isRegularFile(goldenFile),
                    "le fichier d'or doit exister après régénération : " + goldenFile);
            return;
        }
        List<String> expected = readGolden(scenario);
        if (!expected.equals(actual)) {
            fail("la transcription console diverge du fichier d'or « console/"
                    + scenario + ".txt »\n--- attendu ---\n"
                    + String.join("\n", expected)
                    + "\n--- reçu ---\n" + String.join("\n", actual)
                    + "\n--- fin (régénération délibérée : ./gradlew :engine:test --tests"
                    + " 'jo.forge.engine.server.ConsoleGoldenTest'"
                    + " -Dforge.golden.regenerate=true, puis RELIRE le diff) ---");
        }
    }

    /** Lit un fichier d'or depuis le banc (classpath), ligne vide de fin exclue. */
    private static List<String> readGolden(String scenario) throws IOException {
        String resource = "/console/" + scenario + ".txt";
        try (var in = ConsoleGoldenTest.class.getResourceAsStream(resource)) {
            if (in == null) {
                return fail("fichier d'or absent du banc : " + resource
                        + " (régénérer : -Dforge.golden.regenerate=true, puis relire le diff)");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8)
                    .replaceFirst("\n$", "").lines().toList();
        }
    }

    // -----------------------------------------------------------------------
    // Banc client : le serveur réel sur des tuyaux en mémoire.
    // -----------------------------------------------------------------------

    /**
     * Banc client : le serveur réel sur des tuyaux en mémoire, le test joue la
     * coquille (poignée de main, build, annulation) — les mêmes canaux que sur
     * appareil, sans processus séparé. Poignée de main au protocole maximal :
     * c'est la console la plus récente qui est sous test.
     */
    private static final class EngineClient implements AutoCloseable {

        private final BuildEngineServer server;
        private final Thread thread;
        private final FrameWriter writer;
        private final FrameReader reader;
        private final PipedOutputStream engineInput;
        private long correlation;

        private EngineClient(BuildEngineServer server, Thread thread, FrameWriter writer,
                             FrameReader reader, PipedOutputStream engineInput) {
            this.server = server;
            this.thread = thread;
            this.writer = writer;
            this.reader = reader;
            this.engineInput = engineInput;
        }

        /** Démarre le serveur sur des tuyaux et lit son annonce {@code HELLO}. */
        static EngineClient start() throws IOException {
            PipedOutputStream toEngine = new PipedOutputStream();
            PipedInputStream engineIn = new PipedInputStream(toEngine, 1 << 16);
            PipedOutputStream engineOut = new PipedOutputStream();
            PipedInputStream fromEngine = new PipedInputStream(engineOut, 1 << 16);
            BuildEngineServer server = new BuildEngineServer(engineOut, System.err);
            Thread thread = new Thread(() -> {
                try {
                    server.serve(engineIn);
                } catch (IOException expectedOnClose) {
                    // Fermeture du tuyau en fin de banc : normale.
                }
            }, "golden-engine");
            thread.setDaemon(true);
            thread.start();
            EngineClient client = new EngineClient(server, thread,
                    new FrameWriter(toEngine), new FrameReader(fromEngine), toEngine);
            assertEquals(FrameType.HELLO, client.nextFrame().type(),
                    "le moteur s'annonce d'abord");
            return client;
        }

        /** Poignée de main complète au protocole maximal. */
        void handshake() throws IOException {
            write(FrameType.CLIENT_HELLO, out -> MessageIO.writeClientHello(out,
                    new ClientHello("golden-test", ProtocolVersions.PROTOCOL_MAX)));
            assertEquals(FrameType.CLIENT_HELLO, nextFrame().type());
        }

        /** Lance un build complet et lit tous ses événements jusqu'à la fin. */
        List<BuildEvent> build(Path root,
                               BuildEvent.LogEvent.LogLevel consoleLevel) throws IOException {
            return build(root, consoleLevel, null);
        }

        /**
         * Lance un build complet, éventuellement dans une LANGUE donnée
         * (protocole 8 — {@code null} : la requête ne porte pas la langue, le
         * moteur suit son défaut de processus, français).
         */
        List<BuildEvent> build(Path root, BuildEvent.LogEvent.LogLevel consoleLevel,
                               String language) throws IOException {
            startBuild(root, consoleLevel, language);
            return drainBuildEvents();
        }

        /**
         * Écrit {@code START_BUILD} (parallélisme 1 : l'ordre des lignes est la
         * file d'un seul exécuteur) et lit l'accusé.
         *
         * @param root         la racine du projet à construire.
         * @param consoleLevel le niveau de console demandé (l'argument de tri).
         * @return l'identifiant du build (pour l'annulation).
         */
        String startBuild(Path root, BuildEvent.LogEvent.LogLevel consoleLevel)
                throws IOException {
            return startBuild(root, consoleLevel, null);
        }

        /**
         * Écrit {@code START_BUILD} avec la LANGUE demandée (protocole 8 —
         * {@code null} : la charge ne porte pas le champ, un moteur plus ancien
         * la lit absente).
         */
        String startBuild(Path root, BuildEvent.LogEvent.LogLevel consoleLevel,
                          String language) throws IOException {
            String buildId = "or-" + (++correlation);
            BuildRequest request = new BuildRequest(buildId, root.toString(),
                    new BuildOptions(1, false, false, false, 4096, "x86_64",
                            consoleLevel, List.of(), language));
            write(FrameType.START_BUILD, out ->
                    MessageIO.writeBuildRequest(out, request));
            Frame ack = nextFrame();
            assertEquals(FrameType.BUILD_STARTED, ack.type());
            BuildStarted started = MessageIO.readBuildStarted(new DataInputStream(
                    new ByteArrayInputStream(ack.payload())));
            assertEquals(buildId, started.buildId());
            return buildId;
        }

        /** Demande l'annulation — l'accusé suivra la fin du build annulé. */
        void cancel(String buildId) throws IOException {
            write(FrameType.CANCEL_BUILD, out ->
                    MessageIO.writeCancelRequest(out, new CancelRequest(buildId)));
        }

        /** Lit le prochain événement de build sur le canal. */
        BuildEvent nextEvent() throws IOException {
            Frame frame = nextFrame();
            assertEquals(FrameType.BUILD_EVENT, frame.type(),
                    "seuls des événements de build sont attendus ici : " + frame.type());
            return MessageIO.readBuildEvent(new DataInputStream(
                    new ByteArrayInputStream(frame.payload())));
        }

        /** Lit les événements jusqu'à la fin du build (incluse). */
        List<BuildEvent> drainBuildEvents() throws IOException {
            List<BuildEvent> events = new ArrayList<>();
            while (true) {
                BuildEvent event = nextEvent();
                events.add(event);
                if (event instanceof BuildEvent.BuildFinished) {
                    return events;
                }
            }
        }

        /** Arrêt propre du moteur. */
        void shutdown() throws IOException, InterruptedException {
            write(FrameType.SHUTDOWN, out -> { });
            assertEquals(FrameType.SHUTDOWN, nextFrame().type());
            engineInput.close();
            thread.join(TimeUnit.SECONDS.toMillis(10));
        }

        /** Lit la prochaine trame du canal (jamais nulle : le banc attend). */
        Frame nextFrame() throws IOException {
            Frame frame = reader.readFrame();
            Objects.requireNonNull(frame, "canal fermé avant la trame attendue");
            // Les notifications de l'espace de travail (protocole 15, chantier
            // 8) suivent la trame de fin de CHAQUE build — ce test consomme
            // le contrat de la CONSOLE, pas celui du pont : elles sont
            // sautées (la coquille réelle les route vers ses écoutes).
            while (frame.type() == FrameType.WORKSPACE_CHANGED
                    || frame.type() == FrameType.WORKSPACE_DIAGNOSTICS) {
                frame = reader.readFrame();
                Objects.requireNonNull(frame,
                        "canal fermé avant la trame attendue");
            }
            return frame;
        }

        /** Écrit une trame sur le canal. */
        private void write(FrameType type, FrameWriter.PayloadWriter payload)
                throws IOException {
            writer.write(type, ++correlation, payload);
            writer.flush();
        }

        @Override
        public void close() {
            try {
                engineInput.close();
            } catch (IOException alreadyClosed) {
                // Déjà fermé.
            }
            try {
                thread.join(TimeUnit.SECONDS.toMillis(10));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
