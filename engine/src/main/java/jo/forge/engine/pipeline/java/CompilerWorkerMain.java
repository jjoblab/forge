package jo.forge.engine.pipeline.java;

import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.DiagnosticSink;
import jo.forge.engine.text.Texts;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Le point d'entrée du TRAVAILLEUR CHAUD (chantier 1 de la feuille de route) :
 * un processus persistant qui héberge les compilateurs, lancé par le moteur
 * ({@code app_process} à tas dédié sur l'appareil, {@code java} sur la JVM de
 * développement et de CI) et qui GARDE ses compilateurs et ses caches entre
 * les builds.
 *
 * <p><b>Pourquoi un travailleur</b> : le fourche
 * ({@link HeadlessCompilerFork}) lance un enfant NEUF par compilation —
 * chaque build repart à froid : pas de JIT chaud, pas de classes lues
 * conservées, une à trois secondes de démarrage à chaque fois (constat du
 * chantier 1). Ici, le processus VIT : le cache des
 * {@link JarCache} (lecteurs ECJ des jars immuables) traverse les
 * builds, le JIT reste chaud.</p>
 *
 * <p><b>Le protocole</b> : le canal privé du travailleur
 * ({@link WorkerChannel}) sur ses flux standards. Les charges sont les
 * documents texte du fourche (arguments, résultats) — éprouvés, testés
 * aller-retour. Une requête à la fois : le moteur sérialise, le travailleur
 * traite dans l'ordre.</p>
 *
 * <p><b>Le canal est stdout</b> : le {@code main} capture stdout AVANT tout,
 * puis détourne {@code System.out} vers stderr — le bavardage éventuel d'un
 * compilateur ou d'un processeur embarqué rejoint les diagnostics, jamais le
 * canal (motif {@code EngineMain}, constat d8 du chantier 0).</p>
 *
 * <p><b>Cycle de vie</b> : le travailleur meurt de lui-même après
 * {@code args[0]} secondes d'inactivité (10 minutes par défaut) ou quand son
 * canal se ferme (le moteur est mort : pas d'orphelin). Le moteur le
 * relance paresseusement à la demande.</p>
 *
 * <p><b>Budget mémoire</b> : la garde des 75 % — si le tas reste occupé
 * au-delà de 75 % APRÈS un {@code System.gc()}, les caches se vident
 * (repli honnête : le build suivant relira, plus lentement, jamais
 * faux).</p>
 */
public final class CompilerWorkerMain {

    /** La marque de l'enfant : ce processus ne relance JAMAIS de travailleur. */
    static final String CHILD_MARK = "forge.worker.child";

    /** L'inactivité par défaut avant arrêt volontaire (secondes). */
    static final long DEFAULT_IDLE_TIMEOUT_S = 600;

    /** Le seuil d'occupation (après GC) qui vide les caches. */
    static final double OCCUPANCY_THRESHOLD = 0.75;

    private final WorkerChannel channel;
    private final JarCache cache = JarCache.SHARED;
    private final long idleTimeoutS;
    private volatile long lastActivity = System.currentTimeMillis();

    private CompilerWorkerMain(WorkerChannel channel, long idleTimeoutS) {
        this.channel = channel;
        this.idleTimeoutS = idleTimeoutS;
    }

    /**
     * L'entrée du processus.
     *
     * @param args {@code args[0]} : l'inactivité en secondes avant arrêt
     *             volontaire (défaut 600).
     */
    public static void main(String[] args) {
        // La marque AVANT tout : ce processus compile, il ne re-fourche ni ne
        // re-travaille.
        System.setProperty(CHILD_MARK, "1");
        System.setProperty(HeadlessCompilerFork.MARK_CHILD, "1");
        long idleTimeoutS = DEFAULT_IDLE_TIMEOUT_S;
        if (args.length > 0) {
            try {
                idleTimeoutS = Long.parseLong(args[0]);
            } catch (NumberFormatException ignored) {
                // Le défaut reste.
            }
        }
        // Le CANAL capturé AVANT tout, puis stdout détourné vers stderr : un
        // compilateur bavard ne corrompra jamais les trames.
        PrintStream channel = System.out;
        System.setOut(System.err);
        CompilerWorkerMain worker = new CompilerWorkerMain(
                new WorkerChannel(System.in, channel), idleTimeoutS);
        try {
            worker.servir();
        } catch (IOException deadChannel) {
            // Le moteur est parti (canal fermé) ou le canal a cassé : sortir
            // proprement, sans pile bruyante — c'est une fin NORMALE.
            System.exit(0);
        }
    }

    /**
     * La boucle de service : une trame, un traitement, jusqu'à l'inactivité,
     * l'arrêt demandé ou la mort du canal.
     */
    private void servir() throws IOException {
        Thread watchdog = new Thread(this::watchIdle,
                "forge-worker-idle");
        watchdog.setDaemon(true);
        watchdog.start();
        while (true) {
            WorkerChannel.Frame frame = channel.read();
            if (frame == null) {
                // Fermeture propre du canal : le moteur est parti.
                return;
            }
            lastActivity = System.currentTimeMillis();
            switch (frame.kind()) {
                case WorkerChannel.JAVA_REQ -> handleCompilation(frame.payload());
                case WorkerChannel.KOTLIN_REQ -> handleKotlin(frame.payload());
                case WorkerChannel.KSP_REQ -> handleKsp(frame.payload());
                case WorkerChannel.PING -> channel.write(WorkerChannel.PONG,
                        stats());
                case WorkerChannel.FLUSH_CACHES -> {
                    cache.clear();
                    System.gc();
                    channel.write(WorkerChannel.PONG, stats());
                }
                case WorkerChannel.STOP -> {
                    return;
                }
                default -> {
                    // Genre inconnu (un moteur de demain) : le dire et
                    // continuer — jamais mourir d'un message inattendu.
                    System.err.println("travailleur : genre de trame ignoré : "
                            + frame.kind());
                }
            }
        }
    }

    /**
     * Une requête de compilation Java : document d'arguments du fourche en
     * entrée, document de résultat + ligne de statistiques W en sortie.
     */
    private void handleCompilation(String document) throws IOException {
        try {
            HeadlessCompilerFork.ForkArgs args =
                    HeadlessCompilerFork.parseArgsDocument(document);
            memoryGuard();
            List<Diagnostic> diagnostics = new ArrayList<>();
            List<String> console = new ArrayList<>();
            long start = System.nanoTime();
            EcjCompiler.CompileResult result = warmCompile(args,
                    diagnostics::add, console);
            long compileMs = (System.nanoTime() - start) / 1_000_000;
            String body = HeadlessCompilerFork.documentResult(
                    result.success(), result.consoleLines(),
                    result.errorCount(), diagnostics);
            StringBuilder payload = new StringBuilder(body);
            for (java.util.Map.Entry<String, java.util.List<String>> entry
                    : new java.util.TreeMap<>(result.classesBySource())
                    .entrySet()) {
                for (String className : entry.getValue()) {
                    payload.append("E ").append(
                            HeadlessCompilerFork.escape(entry.getKey()))
                            .append("\t")
                            .append(HeadlessCompilerFork.escape(className))
                            .append("\n");
                }
            }
            payload.append("W\t").append(compileMs).append("\t")
                    .append(cache.jarCount()).append("\t")
                    .append(cache.readerCount()).append("\n");
            channel.write(WorkerChannel.JAVA_RES, payload.toString());
        } catch (OutOfMemoryError memory) {
            // Le tas du travailleur est épuisé : le DIRE au moteur (il
            // redescendra son échelle) puis mourir — un tas OOM ne se soigne
            // pas sur place.
            try {
                channel.write(WorkerChannel.DECLINED,
                        WorkerChannel.REASON_MEMORY);
            } catch (IOException ignored) {
                // Le canal aussi est mort : le moteur verra la mort.
            }
            System.exit(3);
        } catch (Throwable severe) {
            // Une panne franche : la pile part sur stderr (le moteur la
            // collecte), un déclin explicite répond à la requête — le moteur
            // retombera sur son chemin historique, jamais un build pendu.
            severe.printStackTrace(System.err);
            try {
                channel.write(WorkerChannel.DECLINED,
                        severe.getClass().getSimpleName());
            } catch (IOException ignored) {
                // Le canal est mort avec le reste.
            }
        }
    }

    /**
     * Une requête de compilation KOTLIN (chantier 1) : le document
     * d'arguments Kotlin en entrée, le document de résultat + ligne W en
     * sortie. Le compilateur chargé UNE fois pour toutes dans CE processus —
     * c'est le cœur du travailleur chaud (le keepalive d'environnement y
     * reste actif, le JIT traverse les builds).
     */
    private void handleKotlin(String document) throws IOException {
        try {
            KotlinCompiler.KotlinArgs args = KotlinCompiler.parseArgsKotlin(document);
            memoryGuard();
            List<Diagnostic> diagnostics = new ArrayList<>();
            long start = System.nanoTime();
            // Chantier 2.B : la forme INCRÉMENTALE quand un répertoire de
            // caches est fourni — le runner officiel vit dans CE processus
            // (même chargé, caches traversant les builds). Un repli franc y
            // est géré : caches VIDÉS, compilation complète servie, ligne K à
            // -1 (le moteur saura le dire).
            KotlinIncremental.Result compiled;
            int recompiled;
            if (args.cachesDir() != null) {
                try {
                    compiled = KotlinCompiler.compileIncremental(
                            args.sources(), args.sourcesJava(), args.classpath(),
                            args.platform(), args.jarCompiler(), args.plugins(),
                            args.outputDir(), args.jvmTarget(), args.cachesDir(),
                            args.modified(), args.removed(), args.rootProject(),
                            args.buildDir(), args.moduleName(),
                            diagnostics::add, args.texts());
                    recompiled = compiled.recompiledFiles();
                } catch (ReflectiveOperationException unavailable) {
                    // Le chemin incrémental ne tient pas dans CE travailleur
                    // (composant plus ancien, API changée) : repli honnête —
                    // caches vidés, sortie nettoyée, compilation complète,
                    // pile sur stderr, ligne K à -1.
                    unavailable.printStackTrace(System.err);
                    KotlinIncremental.wipe(args.cachesDir());
                    clearOutput(args.outputDir());
                    compiled = new KotlinIncremental.Result(KotlinCompiler.compiler(
                            args.sources(), args.sourcesJava(), args.classpath(),
                            args.platform(), args.jarCompiler(), args.plugins(),
                            args.outputDir(), args.jvmTarget(), args.moduleName(),
                            diagnostics::add, args.texts()), -1);
                    recompiled = -1;
                }
            } else {
                compiled = new KotlinIncremental.Result(KotlinCompiler.compiler(
                        args.sources(), args.sourcesJava(), args.classpath(),
                        args.platform(), args.jarCompiler(), args.plugins(),
                        args.outputDir(), args.jvmTarget(), args.moduleName(),
                        diagnostics::add, args.texts()), args.sources().size());
                recompiled = compiled.recompiledFiles();
            }
            KotlinCompiler.CompileResult result = compiled.result();
            long compileMs = (System.nanoTime() - start) / 1_000_000;
            String payload = HeadlessCompilerFork.documentResult(
                    result.success(), result.consoleLines(),
                    result.errorCount(), diagnostics)
                    + statsLineW(compileMs)
                    + "K\t" + recompiled + "\n";
            channel.write(WorkerChannel.KOTLIN_RES, payload);
        } catch (OutOfMemoryError memory) {
            reportMemoryAndDie();
        } catch (Throwable severe) {
            decliner(severe);
        }
    }

    /**
     * Vide un répertoire de sortie (le repli complet du chemin incrémental :
     * les classes orphelines d'une suppression ne survivent pas au repli —
     * même règle que la compilation Java complète du chantier 2.A).
     */
    private static void clearOutput(Path outputDir) {
        if (!Files.isDirectory(outputDir)) {
            return;
        }
        try (var walk = Files.walk(outputDir)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                    .filter(path -> !path.equals(outputDir))
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException ignored) {
                            // Déjà mort : le vidage continue au mieux.
                        }
                    });
        } catch (IOException unreadable) {
            // Répertoire illisible : la compilation suivante le dira.
        }
    }

    /**
     * Un passage KSP (chantier 1) : le frontal tourne dans le travailleur —
     * tas dédié, hors du moteur. Un MUR HONNÊTE de {@link KspRunner}
     * (frontal absent, aucun fournisseur, écrasement) n'est PAS une panne du
     * travailleur : il devient un résultat d'échec FRANC — le moteur rend
     * l'échec tel quel, sans rejouer localement un mur qui se dresserait
     * identique.
     */
    private void handleKsp(String document) throws IOException {
        try {
            KspRunner.KspArgs args = KspRunner.parseArgsKsp(document);
            memoryGuard();
            List<Diagnostic> diagnostics = new ArrayList<>();
            long start = System.nanoTime();
            KspRunner.Result result;
            try {
                result = KspRunner.run(args.module(), args.texts(),
                        args.sourcesKotlin(), args.sourcesJava(),
                        args.sourcesRoots(), args.libraries(),
                        args.jarsProcessors(), args.outputDir(), args.stateDir(),
                        diagnostics::add, args.projectDir(), args.options(),
                        args.engineHome(), args.increment());
            } catch (IllegalStateException wall) {
                diagnostics.add(Diagnostic.error(KspRunner.TOOL, wall.getMessage()));
                channel.write(WorkerChannel.KSP_RES,
                        KspRunner.documentResultKsp(new KspRunner.Result(
                                false, 1, 0, 0, 0, 0, List.of()), diagnostics)
                                + statsLineW(elapsed(start)));
                return;
            }
            long compileMs = (System.nanoTime() - start) / 1_000_000;
            channel.write(WorkerChannel.KSP_RES,
                    KspRunner.documentResultKsp(result, diagnostics)
                            + statsLineW(compileMs));
        } catch (OutOfMemoryError memory) {
            reportMemoryAndDie();
        } catch (Throwable severe) {
            decliner(severe);
        }
    }

    /** La ligne de statistiques W (compilation seule — pas de caches ECJ). */
    private static String statsLineW(long compileMs) {
        return "W\t" + compileMs + "\t0\t0\n";
    }

    /** Les millisecondes écoulées depuis un départ en nanos. */
    private static long elapsed(long debutNanos) {
        return (System.nanoTime() - debutNanos) / 1_000_000;
    }

    /**
     * Le tas du travailleur est épuisé : le DIRE au moteur (il redescendra
     * son échelle) puis mourir — un tas OOM ne se soigne pas sur place.
     */
    private void reportMemoryAndDie() throws IOException {
        try {
            channel.write(WorkerChannel.DECLINED,
                    WorkerChannel.REASON_MEMORY);
        } catch (IOException ignored) {
            // Le canal aussi est mort : le moteur verra la mort.
        }
        System.exit(3);
    }

    /**
     * Une panne franche : la pile part sur stderr (le moteur la collecte),
     * un déclin explicite répond à la requête — le moteur retombera sur son
     * chemin historique, jamais un build pendu.
     */
    private void decliner(Throwable severe) throws IOException {
        severe.printStackTrace(System.err);
        try {
            channel.write(WorkerChannel.DECLINED,
                    severe.getClass().getSimpleName());
        } catch (IOException ignored) {
            // Le canal est mort avec le reste.
        }
    }

    /**
     * La compilation par le passage INTERNE d'ECJ sur l'environnement chaud :
     * répertoires relus (ils changent), jars servis par le cache (empreinte
     * vérifiée), processeurs d'annotations compris.
     */
    private EcjCompiler.CompileResult warmCompile(
            HeadlessCompilerFork.ForkArgs args, DiagnosticSink sink,
            List<String> console) throws IOException {
        Files.createDirectories(args.exited());
        List<Path> directories = new ArrayList<>();
        List<JarCache.CachedJar> jars = new ArrayList<>();
        for (Path library : args.libraries()) {
            if (Files.isDirectory(library)) {
                directories.add(library);
            } else if (Files.isRegularFile(library)) {
                jars.add(cache.acquire(library));
            }
        }
        WarmEnvironment environment = new WarmEnvironment(
                directories, jars);
        // Chantier 2 : l'association source→classes vient du compilateur —
        // le travailleur la rapporte au moteur dans le document de résultat.
        java.util.Map<String, java.util.List<String>> classesBySource =
                new java.util.LinkedHashMap<>();
        int errors = HeadlessCompiler.compileInternal(args.sources(),
                environment, args.release(), args.exited(), sink, console,
                args.texts(), args.processorPath(), args.generatedDir(),
                classesBySource);
        return new EcjCompiler.CompileResult(errors == 0, console, errors,
                classesBySource);
    }

    /**
     * La garde mémoire (budget du chantier 1) : au-delà de 75 % d'occupation
     * APRÈS un {@code System.gc()}, les caches se vident — le travailleur
     * préfère recharger des jars que de mourir.
     */
    private void memoryGuard() {
        Runtime runtime = Runtime.getRuntime();
        if (occupation(runtime) <= OCCUPANCY_THRESHOLD) {
            return;
        }
        System.gc();
        if (occupation(runtime) > OCCUPANCY_THRESHOLD) {
            cache.clear();
            System.err.println("travailleur : caches vidés (occupation "
                    + Math.round(occupation(runtime) * 100) + " % après GC)");
        }
    }

    private static double occupation(Runtime runtime) {
        long total = runtime.totalMemory();
        if (total <= 0) {
            return 0;
        }
        return (double) (total - runtime.freeMemory()) / runtime.maxMemory();
    }

    /** Les statistiques de la sonde : tas et caches. */
    private String stats() {
        Runtime runtime = Runtime.getRuntime();
        return "tas " + ((runtime.totalMemory() - runtime.freeMemory())
                / (1024 * 1024)) + "/" + (runtime.maxMemory() / (1024 * 1024))
                + " Mo, jars " + cache.jarCount()
                + ", lecteurs " + cache.readerCount();
    }

    /**
     * Le chien de garde d'inactivité : le travailleur meurt de lui-même après
     * le délai convenu — le moteur le relancera paresseusement, et un
     * travailleur oublié ne squatte jamais la mémoire de l'appareil.
     */
    private void watchIdle() {
        while (true) {
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException interrupted) {
                return;
            }
            if (System.currentTimeMillis() - lastActivity
                    > idleTimeoutS * 1000) {
                System.exit(0);
            }
        }
    }
}
