package jo.forge.engine.pipeline.java;

import jo.forge.api.BuildEvent;
import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.DiagnosticSink;
import jo.forge.engine.text.Texts;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Le client du TRAVAILLEUR CHAUD côté moteur (chantier 1 de la feuille de
 * route) : un processus persistant qui héberge les compilateurs et leurs
 * caches, lancé paresseusement à la première compilation.
 *
 * <p><b>Ce que le travailleur garde entre les builds</b> : ses compilateurs
 * chargés (JIT chaud) et le cache des lecteurs de classes des jars
 * IMMUABLES ({@link JarCache}, empreinte par chemin, taille et
 * date). Les répertoires de classes des modules frères — qui changent à
 * chaque build — ne sont JAMAIS cachés.</p>
 *
 * <p><b>Cycle de vie</b> : démarrage paresseux ; arrêt volontaire du
 * travailleur après le délai d'inactivité convenu (le travailleur se
 * surveille lui-même — un travailleur oublié ne squatte pas la mémoire de
 * l'appareil) ; le canal qui se ferme (moteur mort) le tue aussi ; une
 * PANNE en pleine requête donne UNE reprise dans un travailleur neuf —
 * puis repli franc sur le chemin historique (fourche jetable sur ART,
 * passage interne sinon), DIT en avertissement : jamais un résultat faux,
 * jamais un échec silencieux (règle 0.3 de la feuille de route).</p>
 *
 * <p><b>L'échelle des tas</b> reprend celle du fourche (v0.4.8) : le tas
 * souhaité plafonné, chaque marche sondée par la poignée PING/PONG du
 * démarrage, les tas que la mémoire vive disponible ne peut pas porter
 * écartés d'avance, la marche descendante prise si le travailleur meurt de
 * mémoire.</p>
 *
 * <p><b>Une seule voie</b> : les requêtes se sérialisent — deux modules qui
 * compilent en parallèle passent l'un après l'autre (l'attente est mesurée
 * et dite). C'est la sémantique d'un appareil : la mémoire est le goulot,
 * pas la parallélisation des compilateurs.</p>
 *
 * <p><b>Échappatoire de diagnostic</b> : la propriété système
 * {@code forge.worker=off} coupe le travailleur — le chemin historique
 * sert tout (règle de l'annexe B : l'optimisation reste désactivable).</p>
 */
final class CompilerWorker {

    /** La propriété qui COUPE le travailleur (diagnostic) : {@code off}. */
    static final String PROPERTY_OFF = "forge.worker";

    /** La propriété du délai d'inactivité du travailleur (secondes). */
    static final String PROPERTY_IDLE_TIMEOUT_S = "forge.worker.idle-timeout-s";

    /**
     * Le refroidissement après une double panne : le travailleur est laissé
     * tranquille cinq minutes — le chemin historique sert tout, sans spam
     * d'avertissement à chaque requête.
     */
    static final long COOLDOWN_MS = 5 * 60_000L;

    /** L'inactivité par défaut (secondes) — la feuille de route : 10 min. */
    static final long DEFAULT_IDLE_TIMEOUT_S = 600;

    /** Le chemin du rapport : servi par le travailleur chaud. */
    static final String WARM_PATH = "warm";

    /** Le chemin du rapport : le chemin historique a servi (repli). */
    static final String COLD_PATH = "cold";

    /** Le plafond des lignes de stderr du travailleur gardées pour preuve. */
    private static final int MAX_STDERR_LINES = 50;

    /**
     * Le rapport du DERNIER passage sur CE fil (opération TOOL de la trace,
     * chantier 1) : le chemin pris (chaud ou froid), l'attente dans la voie
     * unique, la compilation côté travailleur, la taille des caches. Les
     * tâches s'exécutent chacune sur SON fil de l'exécuteur et leurs appels
     * de compilateur sont synchrones : ce que le passage écrit ici, la tâche
     * le lit juste après sur le même fil — jamais de bavure entre tâches.
     */
    record Report(String path, long waitMs, long compileMs,
                   int jars, int readers) {
    }

    private static final ThreadLocal<Report> LAST_REPORT =
            new ThreadLocal<>();

    /**
     * Le rapport du dernier passage du travailleur sur le fil APPELANT — la
     * tâche le lit après sa compilation pour l'opération TOOL de la trace
     * ({@code worker=warm|froid}, attente, compilation, caches).
     *
     * @return le rapport, ou {@code null} si aucun passage n'a eu lieu sur ce
     *         fil (compilations sans travailleur du tout).
     */
    static Report lastReport() {
        return LAST_REPORT.get();
    }

    /** Oublie le rapport du fil appelant (les tests repartent propres). */
    static void forgetReport() {
        LAST_REPORT.remove();
    }

    private static final Object LOCK = new Object();
    private static volatile CompilerWorker instance;
    private static volatile long cooledUntil;
    private static volatile boolean warmAnnounced;

    private final int baseRung;
    private volatile Process process;
    private WorkerChannel channel;
    private final List<String> stderr = new ArrayList<>();
    private volatile int rung;

    private CompilerWorker() {
        this.baseRung = HeadlessCompilerFork.heapMbChild(
                Runtime.getRuntime().maxMemory());
        this.rung = baseRung;
    }

    // ---- L'entrée du chemin de compilation Java -----------------------------

    /**
     * Compile par le travailleur chaud si possible.
     *
     * @return le résultat du travailleur, ou {@code null} pour dire à
     *         l'appelant ({@link HeadlessCompiler}) de suivre son chemin
     *         historique (fourche sur ART, passage interne sinon).
     */
    static EcjCompiler.CompileResult compilerJava(List<Path> sources,
                                                  List<Path> libraries,
                                                  Path exited, int release,
                                                  DiagnosticSink sink,
                                                  Texts texts,
                                                  List<Path> processorPath,
                                                  Path generatedDir) {
        if (coupe()) {
            // Échappatoire explicite, enfant, ou refroidissement après une
            // double panne : repli silencieux sur le chemin historique.
            return null;
        }
        return worker().compileJavaPass(sources, libraries, exited, release,
                sink, texts, processorPath, generatedDir);
    }

    /** L'instance unique du moteur (création paresseuse, jamais avant besoin). */
    private static CompilerWorker worker() {
        CompilerWorker actuel = instance;
        if (actuel == null) {
            synchronized (LOCK) {
                if (instance == null) {
                    instance = new CompilerWorker();
                }
                actuel = instance;
            }
        }
        return actuel;
    }

    // ---- Une requête, une voie ----------------------------------------------

    /**
     * La requête de compilation : UNE reprise en cas de panne, puis le repli
     * franc. La voie est unique (méthode synchronisée) — l'attente des
     * requêtes qui font la queue se mesure et se dit.
     */
    private synchronized EcjCompiler.CompileResult compileJavaPass(
            List<Path> sources, List<Path> libraries, Path exited, int release,
            DiagnosticSink sink, Texts texts, List<Path> processorPath,
            Path generatedDir) {
        String document = HeadlessCompilerFork.documentArgs(sources, libraries,
                exited, release, texts, processorPath, generatedDir);
        String payload = exchange(WorkerChannel.JAVA_REQ,
                WorkerChannel.JAVA_RES, document, sink, texts);
        if (payload == null) {
            return null;
        }
        Report report = LAST_REPORT.get();
        return consume(payload, sink, texts,
                report == null ? 0 : report.waitMs());
    }

    // ---- Kotlin et KSP dans le travailleur ----------------------------------

    /**
     * Compile du Kotlin par le travailleur chaud si possible — forme
     * INCRÉMENTALE (chantier 2.B) quand un répertoire de caches est fourni :
     * le diff calcule le MOTEUR, le runner officiel vit dans le travailleur
     * (tas dédié, JIT chaud).
     *
     * @param cachesDir le répertoire des caches du runner, ou null pour la
     *                  compilation complète.
     * @param modified  les sources modifiées ou nouvelles (le diff).
     * @param removed   les sources disparues.
     * @return le résultat et le nombre de fichiers recompilés ({@code -1} :
     *         repli à l'intérieur du travailleur, compilation complète
     *         servie), ou {@code null} pour dire à l'appelant de suivre son
     *         chemin historique.
     */
    static KotlinIncremental.Result compilerKotlin(List<Path> sources,
                                                    List<Path> sourcesJava,
                                                    List<Path> classpath,
                                                    List<Path> platform,
                                                    Path jarCompiler,
                                                    List<Path> plugins,
                                                    Path outputDir,
                                                    int jvmTarget, Path cachesDir,
                                                    List<Path> modified,
                                                    List<Path> removed,
                                                    Path rootProject,
                                                    Path buildDir,
                                                    String moduleName,
                                                    DiagnosticSink sink,
                                                    Texts texts) {
        if (coupe()) {
            return null;
        }
        String document = KotlinCompiler.documentArgsKotlin(sources, sourcesJava,
                classpath, platform, jarCompiler, plugins, outputDir, jvmTarget,
                texts, cachesDir, modified, removed, rootProject, buildDir,
                moduleName);
        String payload = worker().exchange(WorkerChannel.KOTLIN_REQ,
                WorkerChannel.KOTLIN_RES, document, sink, texts);
        if (payload == null) {
            return null;
        }
        HeadlessCompilerFork.ForkResult result =
                HeadlessCompilerFork.parseResultDocument(payload);
        if (result == null) {
            // Document illisible : une panne de protocole, pas un résultat —
            // le repli local suit (l'avertissement a déjà été dit par exchange).
            return null;
        }
        for (Diagnostic diagnostic : result.diagnostics()) {
            sink.report(diagnostic);
        }
        return new KotlinIncremental.Result(
                new KotlinCompiler.CompileResult(result.success(),
                        result.consoleLines(), result.errors()),
                countK(payload));
    }

    /**
     * La ligne {@code K\t<n>} de la réponse du travailleur : le nombre de
     * fichiers recompilés par le runner incrémental ({@code -1} : repli
     * interne du travailleur, compilation complète servie).
     */
    private static int countK(String payload) {
        for (String line : payload.split("\n", -1)) {
            if (line.startsWith("K\t")) {
                try {
                    return Integer.parseInt(line.substring(2).trim());
                } catch (NumberFormatException ignored) {
                    return -1;
                }
            }
        }
        return -1;
    }

    /**
     * Exécute un passage KSP par le travailleur chaud si possible.
     *
     * @param increment le plan incrémental du passage (chantier 2.C) — le
     *                  diff calculé par le moteur voyage dans le document.
     * @return le résultat du travailleur, ou {@code null} pour dire à
     *         l'appelant (la tâche) de suivre le chemin historique
     *         ({@link KspRunner#run} dans le processus du moteur).
     */
    static KspRunner.Result ksp(String module, Texts texts,
                                List<Path> sourcesKotlin, List<Path> sourcesJava,
                                List<Path> sourcesRoots, List<Path> libraries,
                                List<Path> jarsProcessors, Path outputDir,
                                Path stateDir, DiagnosticSink sink,
                                Path projectDir, Map<String, String> options,
                                Path engineHome, KspRunner.Increment increment) {
        if (coupe()) {
            return null;
        }
        String document = KspRunner.documentArgsKsp(module, texts, sourcesKotlin,
                sourcesJava, sourcesRoots, libraries, jarsProcessors, outputDir,
                stateDir, projectDir, options, engineHome, increment);
        String payload = worker().exchange(WorkerChannel.KSP_REQ,
                WorkerChannel.KSP_RES, document, sink, texts);
        if (payload == null) {
            return null;
        }
        KspRunner.KspPass pass = KspRunner.parseResultKsp(payload);
        if (pass == null) {
            // Document illisible : repli local, l'avertissement est déjà dit.
            return null;
        }
        for (Diagnostic diagnostic : pass.base().diagnostics()) {
            sink.report(diagnostic);
        }
        return new KspRunner.Result(pass.base().success(),
                pass.base().errors(), pass.warnings(), pass.generatedKotlin(),
                pass.generatedJava(), pass.generatedResources(),
                pass.base().consoleLines(), pass.incrementalUsed(),
                pass.fallbackDetail());
    }

    // ---- Une requête, une voie ----------------------------------------------

    /**
     * Les gardes communes : l'échappatoire explicite
     * ({@code forge.worker=off}), l'interdiction d'emboîter les
     * travailleurs (ce processus est un enfant), le refroidissement après
     * une double panne. Une coupe dit le rapport froid — le chemin
     * historique servira la requête.
     */
    private static boolean coupe() {
        boolean coupee = "off".equalsIgnoreCase(
                System.getProperty(PROPERTY_OFF, "").trim())
                || System.getProperty(CompilerWorkerMain.CHILD_MARK) != null
                || System.getProperty(HeadlessCompilerFork.MARK_CHILD) != null
                || System.currentTimeMillis() < cooledUntil;
        if (coupee) {
            LAST_REPORT.set(new Report(COLD_PATH, 0, 0, 0, 0));
        }
        return coupee;
    }

    /**
     * La requête GÉNÉRIQUE au travailleur : UNE reprise en cas de panne,
     * puis le repli franc. La voie est unique (méthode synchronisée) —
     * l'attente des requêtes qui font la queue se mesure et se dit.
     *
     * @return la charge de la réponse du travailleur, ou {@code null} pour
     *         dire à l'appelant de suivre son chemin historique.
     */
    private synchronized String exchange(byte genreRequete, byte responseKind,
                                        String document, DiagnosticSink sink,
                                        Texts texts) {
        for (int attempt = 0; attempt < 2; attempt++) {
            WorkerChannel open = channel(sink, texts);
            if (open == null) {
                // Lancement impossible (échelle épuisée, classpath inconnu) :
                // repli franc — le canal() a déjà dit l'avertissement.
                startCooldown();
                LAST_REPORT.set(new Report(COLD_PATH, 0, 0, 0, 0));
                return null;
            }
            long before = System.nanoTime();
            try {
                open.write(genreRequete, document);
                WorkerChannel.Frame response = open.read();
                if (response == null) {
                    throw new IOException("canal fermé en pleine requête");
                }
                long durationMs = (System.nanoTime() - before) / 1_000_000;
                if (response.kind() == responseKind) {
                    long[] stats = statsLineW(response.payload());
                    LAST_REPORT.set(new Report(WARM_PATH,
                            Math.max(0, durationMs - stats[0]),
                            stats[0], (int) stats[1],
                            (int) stats[2]));
                    return response.payload();
                }
                if (response.kind() == WorkerChannel.DECLINED) {
                    throw new IOException("le travailleur décline : "
                            + response.payload().trim());
                }
                throw new IOException("trame inattendue : " + response.kind());
            } catch (IOException failure) {
                destroy();
                boolean memory = mentionsMemory()
                        || (failure.getMessage() != null
                        && failure.getMessage()
                                .contains(WorkerChannel.REASON_MEMORY));
                if (attempt == 0) {
                    if (memory) {
                        boolean heap = mentionsHeapExhaustion();
                        int next = heap ? higherRung() : lowerRung();
                        if (next <= 0) {
                            break;
                        }
                        rung = next;
                        sink.report(new Diagnostic(
                                BuildEvent.Severity.WARNING, "", 0, 0, null,
                                heap ? texts.warmWorkerHeapRaised(next)
                                        : texts.warmWorkerHeapReduced(next),
                                EcjCompiler.TOOL));
                    } else {
                        sink.report(new Diagnostic(
                                BuildEvent.Severity.WARNING, "", 0, 0, null,
                                texts.warmWorkerRestarted(stderrTail()),
                                EcjCompiler.TOOL));
                    }
                }
            }
        }
        startCooldown();
        sink.report(new Diagnostic(BuildEvent.Severity.WARNING, "", 0, 0,
                null, texts.warmWorkerFallback(stderrTail()), EcjCompiler.TOOL));
        LAST_REPORT.set(new Report(COLD_PATH, 0, 0, 0, 0));
        return null;
    }

    /**
     * Consomme la réponse : le document de résultat du fourche (diagnostics
     * rapportés au puits), la ligne de statistiques W (attente, compilation,
     * caches) — l'INFO du travailleur chaud se dit UNE fois par moteur.
     */
    private EcjCompiler.CompileResult consume(String payload,
                                                DiagnosticSink sink,
                                                Texts texts, long waitMs) {
        HeadlessCompilerFork.ForkResult result =
                HeadlessCompilerFork.parseResultDocument(payload);
        if (result == null) {
            // Document illisible : c'est une panne de protocole, pas un
            // résultat — le prochain passage traitera cela (ici, repli).
            return null;
        }
        for (Diagnostic diagnostic : result.diagnostics()) {
            sink.report(diagnostic);
        }
        long[] stats = statsLineW(payload);
        if (!warmAnnounced) {
            warmAnnounced = true;
            sink.report(new Diagnostic(BuildEvent.Severity.INFO, "", 0, 0,
                    null, texts.warmWorkerStats(
                            (int) stats[2], stats[0],
                            stats[1]), EcjCompiler.TOOL));
        }
        return new EcjCompiler.CompileResult(result.success(),
                result.consoleLines(), result.errors(),
                HeadlessCompilerFork.parseClassesDocument(payload));
    }

    /** La ligne {@code W\tcompilationMs\tjars\tlecteurs} de la réponse. */
    private static long[] statsLineW(String payload) {
        for (String line : payload.split("\n", -1)) {
            if (line.startsWith("W\t")) {
                String[] parts = line.split("\t");
                if (parts.length == 4) {
                    try {
                        return new long[] {Long.parseLong(parts[1].trim()),
                                Long.parseLong(parts[2].trim()),
                                Long.parseLong(parts[3].trim())};
                    } catch (NumberFormatException ignored) {
                        // Statistiques illisibles : zéros, la compilation
                        // reste la vérité.
                    }
                }
            }
        }
        return new long[] {0, 0, 0};
    }

    // ---- Le processus -------------------------------------------------------

    /**
     * Le canal du travailleur vivant — démarre ou redémarre le processus si
     * besoin. La poignée PING/PONG du démarrage joue la SONDE du fourche :
     * une VM qui n'obtient pas son tas meurt là, en une seconde, et non au
     * bout de trente secondes de compilation.
     *
     * @return le canal prêt, ou {@code null} si le lancement est impossible.
     */
    private WorkerChannel channel(DiagnosticSink sink, Texts texts) {
        if (channel != null) {
            return channel;
        }
        int target = affordableRung();
        if (target <= 0) {
            sink.report(new Diagnostic(BuildEvent.Severity.WARNING, "", 0, 0,
                    null, texts.warmWorkerFallback("aucun tas abordable ("
                            + HeadlessCompilerFork.memAvailableMb() + " Mo libres)"),
                    EcjCompiler.TOOL));
            return null;
        }
        try {
            launch(target);
            channel.write(WorkerChannel.PING, "");
            WorkerChannel.Frame pong = channel.read();
            if (pong == null || pong.kind() != WorkerChannel.PONG) {
                throw new IOException("pas de poignée PING/PONG");
            }
            rung = target;
        } catch (IOException | RuntimeException lancementImpossible) {
            destroy();
            sink.report(new Diagnostic(BuildEvent.Severity.WARNING, "", 0, 0,
                    null, texts.warmWorkerFallback(lancementImpossible.getMessage()
                            == null ? "lancement impossible"
                            : lancementImpossible.getMessage()),
                    EcjCompiler.TOOL));
            return null;
        }
        return channel;
    }

    /**
     * La marche d'échelle abordable pour ce démarrage : la préférée
     * ({@link #rung}), sinon la première marche inférieure que la mémoire
     * vive disponible peut porter (une VM ART réserve environ DEUX fois son
     * {@code -Xmx} — reprend la sémantique du fourche, v0.4.8). Le plancher
     * reste toujours tenté : mieux vaut un travailleur à l'étroit qu'aucun.
     */
    private int affordableRung() {
        List<Integer> ladder = HeadlessCompilerFork.ladder(Math.max(rung,
                HeadlessCompilerFork.HEAP_MIN_MB));
        long available = HeadlessCompilerFork.memAvailableMb();
        if (available <= 0) {
            // Information absente : l'appareil reste l'autorité — tenter la
            // marche voulue.
            return ladder.get(0);
        }
        for (int rung : ladder) {
            if (HeadlessCompilerFork.affordable(rung, available)) {
                return rung;
            }
        }
        return HeadlessCompilerFork.HEAP_MIN_MB;
    }

    /**
     * Lance le processus travailleur à la marche donnée :
     * {@code app_process} sur l'ART de l'appareil (CLASSPATH explicite,
     * miroir du lancement du moteur par la coquille), {@code java} du
     * {@code java.home} sur la JVM de développement, de test et de CI — même
     * classpath que le moteur, les deux bouts vivent et sont livrés ensemble.
     */
    private void launch(int rung) throws IOException {
        String classpath = jo.forge.engine.server.EngineClasspath.classpath();
        if (classpath == null || classpath.isBlank()) {
            throw new IOException("classpath du moteur inconnu");
        }
        long idleTimeoutS = DEFAULT_IDLE_TIMEOUT_S;
        try {
            idleTimeoutS = Long.parseLong(System.getProperty(
                    PROPERTY_IDLE_TIMEOUT_S,
                    Long.toString(DEFAULT_IDLE_TIMEOUT_S)).trim());
        } catch (NumberFormatException ignored) {
            // Le défaut reste.
        }
        String inactivite = Long.toString(Math.max(30, idleTimeoutS));
        List<String> command = new ArrayList<>();
        ProcessBuilder builder;
        if (EcjCompiler.onArt()) {
            command.add("/system/bin/app_process");
            command.add("-Xmx" + rung + "m");
            command.add("/");
            command.add(CompilerWorkerMain.class.getName());
            command.add(inactivite);
            builder = new ProcessBuilder(command);
            builder.environment().put("CLASSPATH", classpath);
        } else {
            String javaBin = javaBin();
            command.add(javaBin);
            command.add("-Xmx" + rung + "m");
            command.add("-cp");
            command.add(classpath);
            command.add(CompilerWorkerMain.class.getName());
            command.add(inactivite);
            builder = new ProcessBuilder(command);
        }
        builder.redirectErrorStream(false);
        process = builder.start();
        stderr.clear();
        Thread reader = read(process.getErrorStream(), stderr);
        reader.start();
        channel = new WorkerChannel(process.getInputStream(),
                process.getOutputStream());
    }

    /**
     * Le binaire {@code java} du moteur : {@code java.home/bin/java} (le même
     * JDK), repli {@code java} du PATH.
     */
    private static String javaBin() {
        String home = System.getProperty("java.home");
        if (home != null) {
            Path binary = Path.of(home, "bin",
                    System.getProperty("os.name", "").toLowerCase()
                            .contains("win") ? "java.exe" : "java");
            if (java.nio.file.Files.isRegularFile(binary)) {
                return binary.toString();
            }
        }
        return "java";
    }

    /**
     * Tue le processus et oublie le canal. Les dernières lignes de stderr
     * restent gardées : elles disent la cause d'une mort de mémoire.
     */
    private void destroy() {
        if (channel != null) {
            channel.close();
            channel = null;
        }
        if (process != null) {
            process.destroyForcibly();
            try {
                process.waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            process = null;
        }
    }

    /**
     * La marche INFÉRIEURE de l'échelle sous la marche actuelle : la reprise
     * après une mort de mémoire en demande moins au système. Zéro si
     * l'échelle est épuisée.
     */
    private int lowerRung() {
        List<Integer> ladder = HeadlessCompilerFork.ladder(baseRung);
        for (int i = 0; i < ladder.size(); i++) {
            if (ladder.get(i) == rung && i + 1 < ladder.size()) {
                return ladder.get(i + 1);
            }
        }
        return 0;
    }

    /**
     * La marche SUPÉRIEURE de l'échelle au-dessus de la marche actuelle : le
     * plafond du fourche (1024 depuis v0.4.18), sinon zéro — un tas PLUS
     * GRAND est la reprise d'un TAS épuisé, l'inverse d'une mémoire système
     * manquante.
     */
    private int higherRung() {
        return rung < HeadlessCompilerFork.HEAP_CAP_MB
                ? HeadlessCompilerFork.HEAP_CAP_MB : 0;
    }

    /**
     * Le stderr du travailleur dit-il un TAS épuisé (et non une mémoire
     * système) ? Même classification que le fourche.
     */
    private boolean mentionsHeapExhaustion() {
        synchronized (stderr) {
            return HeadlessCompilerFork.heapExhausted(stderr);
        }
    }

    /**
     * Le stderr collecté dit-il une mort de mémoire ? (La réponse DECLINED
     * « memoire » du travailleur est déjà passée par une IOException portant
     * la raison — le stderr complète les morts SANS réponse.)
     */
    private boolean mentionsMemory() {
        synchronized (stderr) {
            for (String line : stderr) {
                if (line.contains("OutOfMemoryError")
                        || line.contains("out of memory")
                        || line.contains("Failed to allocate")) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Les dernières lignes de stderr du travailleur (preuve d'une panne). */
    private String stderrTail() {
        synchronized (stderr) {
            if (stderr.isEmpty()) {
                return "le travailleur est mort sans mot dire";
            }
            StringBuilder text = new StringBuilder();
            int start = Math.max(0, stderr.size() - 4);
            for (int i = start; i < stderr.size(); i++) {
                if (text.length() > 0) {
                    text.append(" | ");
                }
                text.append(stderr.get(i).trim());
            }
            return text.toString();
        }
    }

    /** Entre en refroidissement : le chemin historique servira cinq minutes. */
    private static void startCooldown() {
        cooledUntil = System.currentTimeMillis() + COOLDOWN_MS;
    }

    // ---- La pression mémoire (relais de la coquille) ------------------------

    /**
     * Signale la pression mémoire au travailleur : vidage des caches (le
     * travailleur garde ses compilateurs, il relira les jars) — ou arrêt
     * FRANC si la pression est critique ({@code true}) : un travailleur mort
     * redémarre paresseusement, la mémoire de l'appareil ne se négocie pas.
     *
     * <p>Best effort : si une compilation est en cours, le signal fait la
     * queue (la voie est unique) — la garde interne des 75 % du travailleur
     * couvre ce cas entre deux signaux.</p>
     */
    static void memoryPressure(boolean critical) {
        CompilerWorker actuel = instance;
        if (actuel == null) {
            return;
        }
        actuel.internalMemoryPressure(critical);
    }

    private synchronized void internalMemoryPressure(boolean critical) {
        if (channel == null) {
            return;
        }
        try {
            if (critical) {
                channel.write(WorkerChannel.STOP, "");
                destroy();
            } else {
                channel.write(WorkerChannel.FLUSH_CACHES, "");
                channel.read();
            }
        } catch (IOException dead) {
            destroy();
        }
    }

    /**
     * Arrête le travailleur (arrêt propre demandé) : appelé à la fin des
     * tests pour ne pas laisser d'orphelin.
     */
    static void stop() {
        CompilerWorker actuel = instance;
        if (actuel != null) {
            actuel.internalMemoryPressure(true);
        }
    }

    /**
     * (Tests) Repart de zéro : tue le travailleur, oublie l'instance, le
     * refroidissement et la ligne d'INFO déjà dite — chaque test doit voir
     * un travailleur neuf.
     */
    static void reset() {
        CompilerWorker actuel = instance;
        if (actuel != null) {
            actuel.destroy();
        }
        instance = null;
        cooledUntil = 0;
        warmAnnounced = false;
    }

    // ---- Petites aides ------------------------------------------------------

    /**
     * Le processus vivant (les tests tuent le travailleur en pleine compile).
     * Lecture SANS verrou : la voie peut être occupée par une compilation —
     * c'est justement le moment que les tests veulent observer.
     */
    static Process liveProcess() {
        CompilerWorker actuel = instance;
        return actuel == null ? null : actuel.process;
    }

    private static Thread read(InputStream stream, List<String> target) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    synchronized (target) {
                        target.add(line);
                        if (target.size() > MAX_STDERR_LINES) {
                            target.remove(0);
                        }
                    }
                }
            } catch (IOException ignored) {
                // Le processus est mort : la lecture s'arrête.
            }
        });
        thread.setDaemon(true);
        return thread;
    }
}
