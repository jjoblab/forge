package jo.forge.engine.pipeline.java;

import jo.forge.api.BuildEvent;
import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.DiagnosticSink;
import jo.forge.engine.text.Texts;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * La compilation interne d'ECJ dans un PROCESSUS ENFANT {@code app_process} à
 * tas dédié (v0.4.7, rapport appareil v0.4.6 : OOM au parsing dans un tas de
 * 256 Mo, 47 sources et 62 bibliothèques).
 *
 * <p><b>Pourquoi un enfant</b> : le compilateur interne retient chaque
 * {@code ClassFileReader} consulté dans son {@code LookupEnvironment} — un
 * module réel ne tient pas dans le tas réduit du mode basse mémoire (256 Mo),
 * et le moteur NE PEUT PAS agrandir son propre tas après son lancement. La
 * compilation part donc dans un {@code app_process} frais, même CLASSPATH, tas
 * entier qui meurt avec elle : le motif du composant aapt2 (processus dédié,
 * mémoire isolée), appliqué au compilateur hôte. L'atelier garde son tas pour
 * le reste (résolution, dexage borné par bibliothèque).</p>
 *
 * <p><b>L'échelle des tas (v0.4.8, rapport atelier v0.4.7)</b> : l'enfant
 * d'origine demandait le tas du PARENT ({@code max(512, parent)}) — sur un
 * appareil qui porte déjà l'atelier ET le moteur (1024 Mo), ART réservait
 * alors DEUX gigaoctets d'espace d'adressage pour un deuxième tas de cette
 * taille : la compilation mourait de « mémoire vive épuisée au niveau du
 * système » après avoir tourné. Le comportement désormais :</p>
 * <ul>
 *   <li>le tas demandé est PLAFONNÉ (un enfant de compilation n'a pas besoin
 *       du tas dimensionné pour le dexage du moteur) ;</li>
 *   <li>chaque tas est SONDÉ avant emploi : un enfant jetable
 *       ({@code --probe}) démarre, écrit sa marque et meurt — une VM qui ne
 *       peut pas obtenir son tas meurt là, en une seconde, et non au bout de
 *       trente secondes de compilation ;</li>
 *   <li>les tas que la mémoire vive DISPONIBLE ne peut pas porter sont écartés
 *       d'avance : le TAS de l'enfant — la mémoire vive qu'il peut commiter
 *       au plus haut — doit tenir dans la moitié de la mémoire disponible,
 *       le reste du système doit vivre avec l'autre. (La réservation
 *       d'ADRESSE — environ deux fois le {@code -Xmx} — est VIRTUELLE sur
 *       arm64 : c'est la SONDE qui arbitre si la VM démarre, pas le budget
 *       de mémoire vive.) ;</li>
 *   <li>un enfant mort de mémoire à un tas est RELANCÉ au tas inférieur —
 *       moins de réservation demandée au système ;</li>
 *   <li>à l'épuisement de l'échelle, si le tas DU MOTEUR (déjà réservé) est
 *       plus grand que le dernier enfant mort, la compilation retombe DANS le
 *       moteur : zéro réservation nouvelle. La garde
 *       {@link HeadlessCompiler} attrape alors un éventuel épuisement et le
 *       rapporte proprement.</li>
 * </ul>
 *
 * <p><b>Le protocole est un fichier, pas des arguments</b> : un module réel
 * dépasse la ligne de commande (47 sources + 62 bibliothèques). Le parent
 * écrit un fichier d'arguments à côté des classes, lance l'enfant, l'enfant
 * écrit un fichier de résultat (succès, erreurs, console, diagnostics) et
 * meurt. Repli honnête : hors ART (JVM de bureau, CI) ou lancement impossible,
 * {@link #compiler} rend {@code null} et l'appelant compile dans SON
 * processus.</p>
 *
 * <p><b>Sûr sur ART (API 28)</b> : lecture par {@code BufferedReader} (jamais
 * {@code Files.readString}, API 33+) ; le parent draine les sorties de
 * l'enfant en arrière-plan (un tampon plein bloquerait l'enfant — motif
 * aapt2) ; l'annulation du build détruit l'orphelin.</p>
 */
public final class HeadlessCompilerFork {

    private static final String APP_PROCESS = "/system/bin/app_process";
    private static final String MARKER_ARGS = "forge-ecj-args 1";
    private static final String MARKER_RESULT = "forge-ecj-result 1";
    private static final String FILE_ARGS = "forge-ecj-fork-args.txt";
    private static final String FILE_RESULT = "forge-ecj-fork-result.txt";
    private static final String FILE_PROBE = "forge-ecj-fork-probe.txt";

    /** Le plancher du tas enfant (v0.4.7 : 47 sources + 62 bibliothèques ne
     * tiennent pas dans 256 Mo — le plancher de l'échelle reste le dernier
     * recours, pas une norme). */
    static final int HEAP_MIN_MB = 256;

    /** Le standard du tas enfant (v0.4.7 : le minimum historique). */
    static final int HEAP_STD_MB = 512;

    /** Le plafond du tas enfant (v0.4.18) : un enfant de compilation n'a pas
     * besoin du tas dimensionné pour le DEXAGE du moteur (D-02) — et chaque
     * gigaoctet demandé en plus est un gigaoctet que l'appareil, qui porte
     * déjà l'atelier et le moteur, doit pouvoir prêter. Le plafond monte à
     * 1024 (rapport JoIDE du 2026-12-10, moteur 0.4.17, projet Kt2 : 46
     * sources et 63 entrées de classpath mouraient à l'étroit à 768 — l'app
     * process historique vivait avec 1024) ; la SONDE et l'arbitrage de la
     * mémoire DISPONIBLE restent l'autorité, la marche du plafond est TOUJOURS
     * tentée : une ESTIMATION (la moitié du disponible) ne doit pas tuer le
     * dernier espoir d'un appareil qui porte bien la mémoire réelle. */
    static final int HEAP_CAP_MB = 1024;

    /**
     * La part de la mémoire vive DISPONIBLE que le tas de l'enfant peut
     * revendiquer : la moitié — le moteur, l'atelier hôte et le reste du
     * système doivent vivre avec l'autre. Le tas est le PLAFOND de mémoire
     * vive que la VM enfant peut commiter ; la réservation d'adresse
     * (~2× le tas) est virtuelle sur arm64, la SONDE arbitrera son
     * obtention, et une exhaustion réelle en cours de route est une mort de
     * mémoire détectée (descente d'échelle).
     */
    static final double BUDGET_FRACTION = 0.5;

    /** Le délai de la sonde de lancement (une VM froide charge ses classes). */
    private static final long PROBE_TIMEOUT_S = 20;

    /**
     * La marque de l'enfant : posée par {@link #main}, lue par
     * {@link #compiler} — l'enfant ne REfourche JAMAIS (sinon la chaîne
     * de processus ne finirait pas).
     */
    static final String MARK_CHILD = "forge.ecj.fork.child";

    private HeadlessCompilerFork() {
    }

    /**
     * Compile dans un processus enfant si possible.
     *
     * @return le résultat de l'enfant, ou {@code null} pour dire à l'appelant
     *         de compiler dans son propre processus (repli).
     */
    static EcjCompiler.CompileResult compiler(List<Path> sources, List<Path> libraries,
                                               Path exited, int release,
                                               DiagnosticSink sink, Texts texts,
                                               List<Path> processorPath,
                                               Path generatedDir) throws IOException {
        if (!EcjCompiler.onArt()) {
            // JVM de bureau ou CI : le passage interne suffit (et reste
            // testable).
            return null;
        }
        if (System.getProperty(MARK_CHILD) != null) {
            // L'enfant lui-même : il compile en interne, jamais de chaîne.
            return null;
        }
        String classpath = jo.forge.engine.server.EngineClasspath.classpath();
        if (classpath == null || classpath.isBlank()) {
            // CLASSPATH inconnu : impossible de relancer les mêmes classes.
            return null;
        }
        Path fileArgs = exited.resolve(FILE_ARGS);
        Path fileResult = exited.resolve(FILE_RESULT);
        Files.deleteIfExists(fileArgs);
        Files.deleteIfExists(fileResult);
        writeArgs(fileArgs, sources, libraries, exited, release, texts,
                processorPath, generatedDir);

        int heapEngine = (int) (Runtime.getRuntime().maxMemory() / (1024 * 1024));
        int desired = heapMbChild(Runtime.getRuntime().maxMemory());
        long available = memAvailableMb();
        int diedOfMemoryAt = 0;
        String detailOfDeath = "";
        boolean heapDeath = false;
        java.util.Set<Integer> tried = new java.util.LinkedHashSet<>();
        int rung = desired;
        while (rung > 0 && tried.add(rung)) {
            Files.deleteIfExists(fileResult);
            if (rung != HEAP_MIN_MB && !affordable(rung, available)) {
                // v0.4.8 : demander un tas que la mémoire vive ne peut pas
                // porter, c'est offrir à la VM un démarrage avorté — écarté.
                sink.report(new Diagnostic(BuildEvent.Severity.WARNING, "", 0, 0,
                        null, texts.ecjForkHeapSkipped(rung, available),
                        EcjCompiler.TOOL));
                rung = lowerRung(rung);
                continue;
            }
            if (!probe(rung, fileArgs, classpath)) {
                // La sonde : une seconde pour apprendre que la VM ne peut pas
                // avoir CE tas, plutôt que trente secondes de compilation
                // vouée.
                sink.report(new Diagnostic(BuildEvent.Severity.WARNING, "", 0, 0,
                        null, texts.ecjForkHeapRefused(rung), EcjCompiler.TOOL));
                rung = lowerRung(rung);
                continue;
            }
            ChildOutcome outcome = launch(rung, fileArgs, fileResult, classpath,
                    sink, texts);
            if (outcome.result() != null) {
                Files.deleteIfExists(fileArgs);
                return outcome.result();
            }
            if (!outcome.diedOfMemory()) {
                // Lancement ou exécution impossible (pas un manque de
                // mémoire) : avertissement franc, puis repli dans le
                // processus du moteur (v0.4.7).
                Files.deleteIfExists(fileArgs);
                sink.report(new Diagnostic(BuildEvent.Severity.WARNING, "", 0, 0,
                        null, texts.ecjForkFallback(outcome.detail()),
                        EcjCompiler.TOOL));
                return null;
            }
            // L'enfant a TOURNÉ puis planté par manque de mémoire à CE tas.
            // Deux maladies, deux remèdes (rapport JoIDE du 2026-12-09) :
            //  - le TAS est épuisé (« Java heap space », « until OOM ») :
            //    un tas PLUS PETIT ne peut que mourir pareil — on MONTE d'une
            //    marche, si la mémoire disponible la porte ;
            //  - le SYSTÈME a manqué de mémoire (mort sans mot dire, ou
            //    allocation native refusée) : un tas plus petit demande
            //    moins de réservation au système — on DESCEND (v0.4.8).
            diedOfMemoryAt = rung;
            detailOfDeath = outcome.detail();
            heapDeath = outcome.heapExhausted();
            if (heapDeath) {
                int higher = higherRung(rung);
                if (higher > 0 && !tried.contains(higher)
                        && (higher == HEAP_CAP_MB
                        || higher == HEAP_MIN_MB
                        || affordable(higher, available))) {
                    // v0.4.18 : la marche du PLAFOND est toujours tentée — la
                    // sonde décide si la VM l'obtient, une mort réelle en
                    // cours de route reste une mort DÉTECTÉE (descente). Une
                    // estimation (la moitié du disponible) ne doit pas tuer le
                    // dernier espoir d'un appareil à la mémoire réelle plus
                    // large (rapport JoIDE du 2026-12-10 : 46 sources, 63
                    // entrées, l'app_process historique vivait à 1024).
                    sink.report(new Diagnostic(BuildEvent.Severity.WARNING,
                            "", 0, 0, null,
                            texts.ecjForkHeapSteppedUp(higher),
                            EcjCompiler.TOOL));
                    rung = higher;
                    continue;
                }
                break;
            }
            int lower = lowerRung(rung);
            if (lower > 0 && !tried.contains(lower)) {
                sink.report(new Diagnostic(BuildEvent.Severity.WARNING, "", 0, 0,
                        null, texts.ecjForkHeapSteppedDown(rung),
                        EcjCompiler.TOOL));
                rung = lower;
                continue;
            }
            break;
        }
        Files.deleteIfExists(fileArgs);
        Files.deleteIfExists(fileResult);
        if (diedOfMemoryAt == 0) {
            // Aucun tas n'a même pu être sondé (app_process injoignable) :
            // repli honnête, comme v0.4.7 pour un lancement impossible.
            sink.report(new Diagnostic(BuildEvent.Severity.WARNING, "", 0, 0,
                    null, texts.ecjForkFallback("no heap"), EcjCompiler.TOOL));
            return null;
        }
        if (heapEngine > diedOfMemoryAt || !heapDeath) {
            // v0.4.8 : plus AUCUN tas enfant n'a tenu. Le tas du moteur est
            // déjà réservé — s'il est PLUS GRAND que le dernier enfant mort,
            // recompiler dedans ne demande RIEN de plus au système ; s'il est
            // plus petit mais que l'enfant est mort d'une allocation NATIVE
            // (mémoire système, pas tas), le passage interne reste la bonne
            // idée : il ne réserve RIEN de nouveau, contrairement à l'enfant.
            sink.report(new Diagnostic(BuildEvent.Severity.WARNING, "", 0, 0,
                    null, texts.ecjForkInProcessFallback(diedOfMemoryAt,
                            heapEngine), EcjCompiler.TOOL));
            return null;
        }
        // Le tas du moteur n'est pas plus grand que le dernier enfant mort :
        // recompiler en interne ne ferait que brûler des minutes pour
        // échouer pareil. Rapport franc (v0.4.7) — et la cause dit sa
        // maladie : un tas trop petit n'est pas une mémoire vive épuisée.
        String message = heapDeath
                ? texts.ecjForkHeapTooSmall(detailOfDeath)
                : texts.ecjForkCrashed(detailOfDeath);
        sink.report(Diagnostic.error(EcjCompiler.TOOL, message));
        return new EcjCompiler.CompileResult(false,
                List.of(texts.ecjError() + message), 1);
    }

    /**
     * La marche INFÉRIEURE de l'échelle sous une marche donnée : 512, 384,
     * 256, puis plus rien (zéro).
     */
    static int lowerRung(int rung) {
        for (int candidate : new int[]{HEAP_STD_MB, 384, HEAP_MIN_MB}) {
            if (candidate < rung) {
                return candidate;
            }
        }
        return 0;
    }

    /**
     * La marche SUPÉRIEURE de l'échelle au-dessus d'une marche donnée : le
     * plafond du fourche (1024 depuis v0.4.18), sinon rien (zéro).
     */
    static int higherRung(int rung) {
        return rung < HEAP_CAP_MB ? HEAP_CAP_MB : 0;
    }

    /**
     * Le tas de l'enfant : le tas du parent, PLAFONNÉ (v0.4.8) — un enfant de
     * compilation n'a pas besoin du tas dimensionné pour le dexage du moteur,
     * et son plancher reste le standard de v0.4.7 (le constat « 47 sources +
     * 62 bibliothèques ne tiennent pas dans 256 Mo »).
     */
    static int heapMbChild(long maxMemoryBytes) {
        long mb = maxMemoryBytes / (1024 * 1024);
        return (int) Math.max(HEAP_STD_MB, Math.min(HEAP_CAP_MB, mb));
    }

    /**
     * L'échelle des tas candidats, décroissante, sans doublon : le souhaité,
     * puis les marches descendantes jusqu'au plancher.
     */
    static List<Integer> ladder(int desired) {
        LinkedHashSet<Integer> rungs = new LinkedHashSet<>();
        rungs.add(Math.max(HEAP_MIN_MB, desired));
        for (int rung : new int[]{HEAP_STD_MB, 384, HEAP_MIN_MB}) {
            if (rung < desired) {
                rungs.add(rung);
            }
        }
        return new ArrayList<>(rungs);
    }

    /**
     * Un tas est-il abordable ? Le TAS de l'enfant — la mémoire vive qu'il
     * peut commiter au plus haut — doit tenir dans la MOITIÉ de la mémoire
     * vive disponible. La réservation d'ADRESSE (environ deux fois le
     * {@code -Xmx} sur ART) est virtuelle sur arm64 : la SONDE décide si la
     * VM l'obtient, et une exhaustion réelle en cours de compilation est une
     * mort de mémoire DÉTECTÉE, qui descend l'échelle (v0.4.9, rapport
     * appareil : 799 Mo disponibles écartaient 384 ET 512 — un projet de 47
     * sources et 62 bibliothèques mourrait à l'étroit au plancher de 256).
     * Information absente (0) : l'appareil reste l'autorité — le tas n'est
     * pas écarté, la sonde décidera.
     */
    static boolean affordable(int heapMb, long availableMb) {
        if (availableMb <= 0) {
            return true;
        }
        return (long) heapMb <= (long) (availableMb * BUDGET_FRACTION);
    }

    /**
     * La mémoire vive disponible du système, en Mo — {@code MemAvailable} de
     * {@code /proc/meminfo} (la seule source lisible depuis un processus
     * {@code app_process} sans API Android). {@code 0} si illisible :
     * information absente, jamais une réponse fausse.
     */
    static long memAvailableMb() {
        try {
            return memAvailableMb(Files.readAllBytes(Path.of("/proc/meminfo")));
        } catch (Exception unreadable) {
            // Lecture impossible : 0, l'appareil reste l'autorité.
            return 0;
        }
    }

    /** Le parse de {@code MemAvailable} (testable sur une chaîne). */
    static long memAvailableMb(byte[] meminfo) {
        try {
            for (String line : new String(meminfo, StandardCharsets.UTF_8)
                    .split("\n")) {
                if (!line.startsWith("MemAvailable:")) {
                    continue;
                }
                // « MemAvailable:  1403212 kB »
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 2) {
                    return Long.parseLong(parts[1]) / 1024;
                }
            }
        } catch (Exception malformed) {
            // Valeur absente ou non numérique : information absente.
        }
        return 0;
    }

    /**
     * La SONDE de lancement (v0.4.8) : un enfant jetable démarre avec CE tas,
     * écrit sa marque et meurt. Succès = la VM a obtenu son tas, chargé les
     * classes du compilateur et écrit — le tout pour une seconde, au lieu de
     * découvrir au bout de trente secondes de compilation que le tas ne
     * pouvait pas être accordé.
     */
    private static boolean probe(int rung, Path fileArgs, String classpath) {
        Path marker = fileArgs.resolveSibling(FILE_PROBE);
        try {
            Files.deleteIfExists(marker);
        } catch (IOException unreadable) {
            return false;
        }
        Process child;
        try {
            ProcessBuilder builder = new ProcessBuilder(APP_PROCESS,
                    "-Xmx" + rung + "m", "/",
                    HeadlessCompilerFork.class.getName(), fileArgs.toString(),
                    "--probe");
            builder.environment().put("CLASSPATH", classpath);
            builder.redirectErrorStream(false);
            child = builder.start();
        } catch (IOException impossibleToLaunch) {
            return false;
        }
        List<String> errors = new ArrayList<>();
        List<String> ignored = new ArrayList<>();
        Thread readErrors = read(child.getErrorStream(), errors);
        Thread readExited = read(child.getInputStream(), ignored);
        readErrors.start();
        readExited.start();
        try {
            if (!child.waitFor(PROBE_TIMEOUT_S, TimeUnit.SECONDS)) {
                child.destroyForcibly();
                return false;
            }
            return child.exitValue() == 0 && Files.isRegularFile(marker);
        } catch (InterruptedException cancellation) {
            // Pas d'orphelin : la sonde meurt avec le build.
            child.destroyForcibly();
            Thread.currentThread().interrupt();
            return false;
        } finally {
            try {
                Files.deleteIfExists(marker);
            } catch (IOException ignoredCleanup) {
                // La marque partira avec le répertoire des classes.
            }
            waitQuietly(readErrors);
            waitQuietly(readExited);
        }
    }

    /**
     * Le lancement RÉEL de l'enfant à un tas donné : rend son verdict s'il a
     * tourné, ou la cause de son absence de verdict.
     */
    private static ChildOutcome launch(int rung, Path fileArgs, Path fileResult,
                                       String classpath, DiagnosticSink sink,
                                       Texts texts) throws IOException {
        Process child;
        try {
            ProcessBuilder builder = new ProcessBuilder(APP_PROCESS,
                    "-Xmx" + rung + "m", "/",
                    HeadlessCompilerFork.class.getName(), fileArgs.toString());
            // Le CLASSPATH explicite (miroir du lancement de la coquille) :
            // l'enfant doit voir EXACTEMENT les classes du parent.
            builder.environment().put("CLASSPATH", classpath);
            builder.redirectErrorStream(false);
            child = builder.start();
        } catch (IOException impossibleToLaunch) {
            return new ChildOutcome(null, false, "launch", false);
        }
        List<String> errors = new ArrayList<>();
        List<String> ignored = new ArrayList<>();
        // Lecteurs en arrière-plan : sans eux, un tampon plein bloquerait
        // l'enfant (motif aapt2). La sortie standard est ignorée mais drainée.
        Thread readErrors = read(child.getErrorStream(), errors);
        Thread readExited = read(child.getInputStream(), ignored);
        readErrors.start();
        readExited.start();
        int exit;
        try {
            exit = child.waitFor();
        } catch (InterruptedException cancellation) {
            // Pas d'orphelin (D-08) : l'enfant meurt avec le build ; le
            // fanion restauré, le passage interne verra l'annulation comme
            // il la voit aujourd'hui.
            child.destroyForcibly();
            Thread.currentThread().interrupt();
            return new ChildOutcome(null, false, "cancelled", false);
        }
        waitQuietly(readErrors);
        waitQuietly(readExited);
        // NB : le fichier d'arguments n'est PAS supprimé ici — l'échelle peut
        // relancer un tas plus petit avec les MÊMES arguments (v0.4.8) ; le
        // fichier d'ARGUMENTS vit aussi longtemps que la boucle du fourche,
        // c'est l'appelant qui le supprime sur chaque issue.
        if (exit == 0 && Files.isRegularFile(fileResult)) {
            ForkResult result = readResult(fileResult);
            if (result != null) {
                for (Diagnostic diagnostic : result.diagnostics) {
                    sink.report(diagnostic);
                }
                Map<String, List<String>> classes = readClasses(fileResult);
                return new ChildOutcome(new EcjCompiler.CompileResult(
                        result.success, result.consoleLines, result.errors,
                        classes), false, "", false);
            }
        }
        Files.deleteIfExists(fileResult);
        if (exit != 0 && saysOutOfMemory(errors)) {
            return new ChildOutcome(null, true, tail(errors, 4),
                    heapExhausted(errors));
        }
        return new ChildOutcome(null, false,
                exit == 0 ? "no result" : "exit " + exit, false);
    }

    /** Ce que le lancement d'un enfant a donné : son verdict, ou sa mort. */
    private record ChildOutcome(EcjCompiler.CompileResult result,
                                boolean diedOfMemory, String detail,
                                boolean heapExhausted) {
    }

    /**
     * L'enfant : lit le fichier d'arguments, compile par le passage interne,
     * écrit le fichier de résultat, meurt. Toute sortie non nulle est une
     * panne franche (la pile part sur la sortie d'erreurs, le parent la
     * rapporte).
     *
     * <p>La SONDE ({@code --probe}, v0.4.8) : l'enfant écrit sa marque et
     * meurt — il prouve que CE tas démarre une VM, charge les classes et
     * écrit, sans compiler.</p>
     */
    public static void main(String[] args) {
        // La marque d'enfant AVANT tout : ce processus compile en interne,
        // il ne re-fourche pas.
        System.setProperty(MARK_CHILD, "1");
        try {
            if (args.length > 1 && "--probe".equals(args[1])) {
                Files.write(Path.of(args[0]).resolveSibling(FILE_PROBE),
                        new byte[]{'1'});
                System.exit(0);
            }
            ForkArgs parsed = readArgs(Path.of(args[0]));
            List<Diagnostic> diagnostics = new ArrayList<>();
            // L'enfant compile par le passage INTERNE DIRECT (rapport appareil
            // v0.4.9 : la garde OutOfMemoryError de HeadlessCompiler.compiler
            // convertissait l'épuisement du tas enfant en ÉCHEC DE COMPILATION
            // franc — le parent rendait la panne à l'utilisateur au lieu de
            // descendre l'échelle puis de retomber dans le tas plus grand du
            // moteur). L'enfant est JETABLE : une exhaustion de mémoire doit
            // monter jusqu'ici, partir sur stderr et tuer le processus — le
            // parent la reconnaît (saysOutOfMemory) comme une mort de mémoire
            // à CETTE marche de l'échelle.
            EcjCompiler.CompileResult result = HeadlessCompiler.compileInProcess(
                    parsed.sources, parsed.libraries, parsed.exited, parsed.release,
                    diagnostics::add, parsed.texts,
                    parsed.processorPath, parsed.generatedDir);
            writeResult(Path.of(args[0]).resolveSibling(FILE_RESULT),
                    result.success(), result.consoleLines(), result.errorCount(),
                    diagnostics, result.classesBySource());
            System.exit(0);
        } catch (Throwable severe) {
            severe.printStackTrace(System.err);
            System.exit(2);
        }
    }

    // ---- Le fichier d'arguments --------------------------------------------

    /** Les arguments sérialisés pour l'enfant. */
    record ForkArgs(List<Path> sources, List<Path> libraries, Path exited,
                    int release, Texts texts, List<Path> processorPath,
                    Path generatedDir) {
    }

    static void writeArgs(Path file, List<Path> sources, List<Path> libraries,
                                  Path exited, int release, Texts texts,
                                  List<Path> processorPath, Path generatedDir)
            throws IOException {
        try (BufferedWriter writer = Files.newBufferedWriter(file,
                StandardCharsets.UTF_8)) {
            writer.write(documentArgs(sources, libraries, exited, release,
                    texts, processorPath, generatedDir));
        }
    }

    static ForkArgs readArgs(Path file) throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(file,
                StandardCharsets.UTF_8)) {
            StringBuilder text = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                text.append(line).append('\n');
            }
            return parseArgsDocument(text.toString());
        }
    }

    /**
     * Le document d'arguments EN TEXTE (chantier 1) : le travailleur chaud
     * réutilise EXACTEMENT ce format sur son canal — les deux bouts vivent
     * dans le même paquet, le format n'a pas besoin de version.
     */
    static String documentArgs(List<Path> sources, List<Path> libraries,
                               Path exited, int release, Texts texts,
                               List<Path> processorPath, Path generatedDir) {
        StringBuilder writer = new StringBuilder();
        writer.append(MARKER_ARGS).append('\n');
        writer.append("release ").append(release).append('\n');
        writer.append("texts ").append(texts.name()).append('\n');
        writer.append("out ").append(absolute(exited)).append('\n');
        writer.append("generated ").append(generatedDir == null ? "-" : absolute(generatedDir)).append('\n');
        for (Path source : sources) {
            writer.append("src ").append(absolute(source)).append('\n');
        }
        for (Path library : libraries) {
            writer.append("lib ").append(absolute(library)).append('\n');
        }
        for (Path processor : processorPath) {
            writer.append("processor ").append(absolute(processor)).append('\n');
        }
        return writer.toString();
    }

    /**
     * Le document d'arguments DEPUIS un texte : le parse historique, extrait
     * pour le travailleur chaud (même format, autre transport).
     */
    static ForkArgs parseArgsDocument(String document) throws IOException {
        List<Path> sources = new ArrayList<>();
        List<Path> libraries = new ArrayList<>();
        List<Path> processorPath = new ArrayList<>();
        int release = 17;
        Texts texts = Texts.FRENCH;
        Path exited = null;
        Path generatedDir = null;
        String[] lines = document.split("\n", -1);
        if (lines.length == 0 || !MARKER_ARGS.equals(lines[0])) {
            throw new IOException("marqueur inattendu : "
                    + (lines.length == 0 ? "(vide)" : lines[0]));
        }
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                continue;
            }
            int space = line.indexOf(' ');
            if (space < 0) {
                continue;
            }
            String key = line.substring(0, space);
            String value = unescape(line.substring(space + 1));
            switch (key) {
                case "release" -> release = Integer.parseInt(value);
                case "texts" -> texts = Texts.valueOf(value);
                case "out" -> exited = Path.of(value);
                case "generated" -> generatedDir =
                        "-".equals(value) ? null : Path.of(value);
                case "src" -> sources.add(Path.of(value));
                case "lib" -> libraries.add(Path.of(value));
                case "processor" -> processorPath.add(Path.of(value));
                default -> {
                    // Clé inconnue : ignorée (l'enfant d'aujourd'hui lit
                    // les fichiers d'un parent de demain).
                }
            }
        }
        if (exited == null || sources.isEmpty()) {
            throw new IOException("arguments incomplets : exited=" + exited
                    + ", sources=" + sources.size());
        }
        return new ForkArgs(sources, libraries, exited, release, texts,
                processorPath, generatedDir);
    }

    // ---- Le fichier de résultat --------------------------------------------

    /** Le résultat sérialisé de l'enfant. */
    record ForkResult(boolean success, List<String> consoleLines, int errors,
                      List<Diagnostic> diagnostics) {
    }

    static void writeResult(Path file, boolean success, List<String> consoleLines,
                                    int errors, List<Diagnostic> diagnostics)
            throws IOException {
        writeResult(file, success, consoleLines, errors, diagnostics, Map.of());
    }

    /**
     * Écrit le résultat AVEC l'association source→classes du compilateur
     * (chantier 2) : les lignes {@code E} — la compilation incrémentale
     * s'appuie dessus, l'ancien lecteur les ignore.
     */
    static void writeResult(Path file, boolean success, List<String> consoleLines,
                                    int errors, List<Diagnostic> diagnostics,
                                    Map<String, List<String>> classesBySource)
            throws IOException {
        try (BufferedWriter writer = Files.newBufferedWriter(file,
                StandardCharsets.UTF_8)) {
            writer.write(documentResult(success, consoleLines, errors,
                    diagnostics));
            for (Map.Entry<String, List<String>> in
                    : new TreeMap<>(classesBySource).entrySet()) {
                for (String className : in.getValue()) {
                    writer.write("E " + escape(in.getKey()) + "\t"
                            + escape(className) + "\n");
                }
            }
        }
    }

    /**
     * Le document de résultat EN TEXTE (chantier 1) : le travailleur chaud
     * répond sur son canal dans CE format — le parse historique, extrait
     * pour lui. Les lignes inconnues (la statistique W du travailleur) y
     * sont ignorées : la compatibilité d'un parent de demain.
     */
    static String documentResult(boolean success, List<String> consoleLines,
                                 int errors, List<Diagnostic> diagnostics) {
        StringBuilder writer = new StringBuilder();
        writer.append(MARKER_RESULT).append('\n');
        writer.append("success ").append(success).append('\n');
        writer.append("errors ").append(errors).append('\n');
        for (String line : consoleLines) {
            writer.append("C ").append(escape(line)).append('\n');
        }
        for (Diagnostic diagnostic : diagnostics) {
            writer.append("D ").append(escape(diagnostic.severity().name())).append('\t')
                    .append(diagnostic.line()).append('\t').append(diagnostic.column()).append('\t')
                    .append(escape(diagnostic.file())).append('\t')
                    .append(escape(diagnostic.code() == null ? "-" : diagnostic.code()))
                    .append('\t')
                    .append(escape(diagnostic.message())).append('\t')
                    .append(escape(diagnostic.tool())).append('\n');
        }
        return writer.toString();
    }

    /** L'association source→classes du fichier de résultat (lignes E). */
    static Map<String, List<String>> readClasses(Path file) throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(file,
                StandardCharsets.UTF_8)) {
            StringBuilder text = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                text.append(line).append('\n');
            }
            return parseClassesDocument(text.toString());
        }
    }

    static ForkResult readResult(Path file) throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(file,
                StandardCharsets.UTF_8)) {
            StringBuilder text = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                text.append(line).append('\n');
            }
            return parseResultDocument(text.toString());
        }
    }

    /**
     * L'association source→classes d'un document de résultat (lignes
     * {@code E <source>\t<classe>}) — vide si le document n'en porte pas
     * (un fourche ancien) : l'appelant repliera honnêtement sur la
     * compilation complète.
     */
    static Map<String, List<String>> parseClassesDocument(String document) {
        Map<String, List<String>> classes = new LinkedHashMap<>();
        for (String line : document.split("\n", -1)) {
            if (!line.startsWith("E ")) {
                continue;
            }
            String[] parts = line.substring(2).split("\t", -1);
            if (parts.length == 2) {
                classes.computeIfAbsent(unescape(parts[0]),
                        key -> new ArrayList<>()).add(unescape(parts[1]));
            }
        }
        return classes;
    }

    /** Le document de résultat DEPUIS un texte (le parse historique extrait). */
    static ForkResult parseResultDocument(String document) {
        boolean success = false;
        int errors = 0;
        List<String> consoleLines = new ArrayList<>();
        List<Diagnostic> diagnostics = new ArrayList<>();
        String[] lines = document.split("\n", -1);
        if (lines.length == 0 || !MARKER_RESULT.equals(lines[0])) {
            return null;
        }
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.startsWith("C ")) {
                consoleLines.add(unescape(line.substring(2)));
            } else if (line.startsWith("D ")) {
                String[] parts = line.substring(2).split("\t", -1);
                if (parts.length != 7) {
                    return null;
                }
                diagnostics.add(new Diagnostic(
                        BuildEvent.Severity.valueOf(unescape(parts[0])),
                        unescape(parts[3]), Integer.parseInt(parts[1]),
                        Integer.parseInt(parts[2]),
                        "-".equals(unescape(parts[4])) ? null : unescape(parts[4]),
                        unescape(parts[5]), unescape(parts[6])));
            } else if (line.startsWith("success ")) {
                success = Boolean.parseBoolean(line.substring(8));
            } else if (line.startsWith("errors ")) {
                errors = Integer.parseInt(line.substring(7));
            }
        }
        return new ForkResult(success, consoleLines, errors, diagnostics);
    }

    // ---- Petites aides ------------------------------------------------------

    private static String absolute(Path path) {
        return escape(path.toAbsolutePath().normalize().toString());
    }

    /** Échappe tabulations et sauts de ligne : une valeur par ligne, toujours. */
    static String escape(String value) {
        return value.replace("\\", "\\\\")
                .replace("\t", "\\t")
                .replace("\r", "\\r")
                .replace("\n", "\\n");
    }

    /** L'inverse exact d'{@link #escape}. */
    static String unescape(String value) {
        StringBuilder text = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (character != '\\' || i + 1 >= value.length()) {
                text.append(character);
                continue;
            }
            char next = value.charAt(++i);
            switch (next) {
                case '\\' -> text.append('\\');
                case 't' -> text.append('\t');
                case 'r' -> text.append('\r');
                case 'n' -> text.append('\n');
                default -> text.append(next);
            }
        }
        return text.toString();
    }

    private static boolean saysOutOfMemory(List<String> errors) {
        for (String line : errors) {
            if (line.contains("OutOfMemoryError") || line.contains("out of memory")
                    || line.contains("Failed to allocate")) {
                return true;
            }
        }
        return false;
    }

    /**
     * La mort de mémoire d'un enfant est-elle celle de SON TAS, ou celle du
     * SYSTÈME ? Le stderr d'ART distingue les deux familles : « Java heap
     * space », « GC overhead limit exceeded » ou « … until OOM » disent le tas
     * épuisé (un tas PLUS GRAND est la seule issue) ; « pthread_create …
     * failed », « Could not allocate a Thread » disent une allocation NATIVE
     * refusée, donc la mémoire vive du système (un tas plus petit aide). Un
     * {@code OutOfMemoryError} sans détail est traité comme un tas épuisé —
     * l'hypothèse la moins coûteuse : monter d'une marche, puis retomber dans
     * le tas du moteur s'il est plus grand.
     */
    static boolean heapExhausted(List<String> errors) {
        boolean heap = false;
        for (String line : errors) {
            String lower = line.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("pthread_create")
                    || lower.contains("could not allocate a thread")
                    || lower.contains("unable to create native thread")
                    || lower.contains("out of memory: kill")) {
                return false;
            }
            if (lower.contains("java heap space")
                    || lower.contains("gc overhead limit exceeded")
                    || lower.contains("until oom")
                    || lower.contains("outofmemoryerror")) {
                heap = true;
            }
        }
        return heap;
    }

    private static String tail(List<String> lines, int count) {
        StringBuilder text = new StringBuilder();
        for (int i = Math.max(0, lines.size() - count); i < lines.size(); i++) {
            if (text.length() > 0) {
                text.append(" | ");
            }
            text.append(lines.get(i).trim());
        }
        return text.toString();
    }

    private static Thread read(InputStream stream, List<String> target) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    target.add(line);
                }
            } catch (IOException ignored) {
                // Le processus est mort : la lecture s'arrête.
            }
        });
        thread.setDaemon(true);
        return thread;
    }

    private static void waitQuietly(Thread thread) {
        try {
            thread.join(10_000);
        } catch (InterruptedException ignored) {
            // Le lecteur est démon : le build n'attend pas ses restes.
        }
    }
}
