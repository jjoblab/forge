package jo.forge.engine.exec;

import jo.forge.api.BuildEvent;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.tasks.CancellationFlag;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskCancelledException;
import jo.forge.engine.tasks.TaskContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests de l'exécuteur : plafond de parallélisme mesuré, file de prêtes, échec qui
 * bloque transitivement mais laisse finir les branches indépendantes, annulation
 * rapide, up-to-date, progression.
 */
class TaskExecutorTest {

    /** Collecteur d'événements mémoire. */
    private static final class Log implements TaskExecutor.BuildEvents {

        final String buildId;
        final List<BuildEvent.TaskStateEvent> states =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> logs = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<jo.forge.engine.diag.Diagnostic> diagnosticsReceived =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final AtomicInteger total = new AtomicInteger();
        final AtomicInteger done = new AtomicInteger();
        final AtomicInteger maxDone = new AtomicInteger();
        final List<String> heartbeats = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile BuildEvent.BuildFinished end;
        volatile String firstFailure;

        Log(String buildId) {
            this.buildId = buildId;
        }

        @Override
        public String buildId() {
            return buildId;
        }

        @Override
        public void taskState(BuildEvent.TaskStateEvent event) {
            states.add(event);
        }

        @Override
        public void log(BuildEvent.LogEvent.LogLevel level, String message) {
            logs.add(level + " " + message);
        }

        @Override
        public void progress(int totalTasks, int doneTasks) {
            total.set(totalTasks);
            done.set(doneTasks);
            maxDone.accumulateAndGet(doneTasks, Math::max);
        }

        @Override
        public void buildFinished(BuildEvent.BuildFinished finished) {
            this.end = finished;
        }

        @Override
        public String lastFailure() {
            return firstFailure;
        }

        @Override
        public void taskFailed(String taskName) {
            if (firstFailure == null) {
                firstFailure = taskName;
            }
        }

        final java.util.Map<String, List<String>> stacks =
                new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public void failureStack(String taskName, List<String> stack) {
            stacks.put(taskName, List.copyOf(stack));
        }

        @Override
        public void heartbeat(String taskName, String message, long elapsedMs) {
            heartbeats.add(taskName + "|" + message + "|" + elapsedMs);
        }

        /** Chantier 0 : compteurs par tâche (vidés vers la trace JSON). */
        final java.util.Map<String, java.util.Map<String, Long>> counters =
                new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public void taskCounters(String taskName, java.util.Map<String, Long> taskCounters) {
            counters.put(taskName, java.util.Map.copyOf(taskCounters));
        }

        @Override
        public void diagnostic(jo.forge.engine.diag.Diagnostic diagnostic) {
            diagnosticsReceived.add(diagnostic);
        }

        BuildEvent.TaskStateEvent stateOf(String task) {
            return states.stream()
                    .filter(e -> e.taskName().equals(task))
                    .reduce((first, last) -> last)
                    .orElseThrow();
        }
    }

    /** Tâche configurable. */
    private static final class TaskTest implements Task {

        private final String name;
        private final List<String> dependencies;
        private final Runnable work;

        TaskTest(String name, List<String> dependencies, Runnable work) {
            this.name = name;
            this.dependencies = dependencies;
            this.work = work;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public List<String> dependencies() {
            return dependencies;
        }

        @Override
        public void execute(TaskContext context) throws Exception {
            work.run();
        }
    }

    /**
     * D-17 : une tâche longue n'est jamais muette — l'exécuteur la PULSE (nom,
     * dernier message de progression posé par la tâche, temps écoulé), et cesse
     * à sa fin ; une tâche à jour n'est jamais pulsée (elle ne s'exécute pas).
     */
    @Test
    @Timeout(30)
    void heartbeatOfTasksLong() throws Exception {
        Log log = new Log("b-pulse");
        TaskTest longue = new TaskTest("app:dex", List.of(), () -> {
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        // La tâche pose un message de progression AU MILIEU de son exécution : la
        // pulsation suivante doit le porter (dernier appel gagnant).
        Task verbose = new Task() {
            @Override
            public String name() {
                return "app:compileKotlin";
            }

            @Override
            public List<String> dependencies() {
                return List.of("app:dex");
            }

            @Override
            public void execute(TaskContext context) {
                context.progress("dexage : 1/2");
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                context.progress("dexage : 2/2");
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        TaskExecutor executor = new TaskExecutor(TaskGraph.of(List.of(longue, verbose)),
                log, new CancellationFlag(), UpToDateOracle.ALWAYS_RUN, 1,
                java.nio.file.Path.of("."), 60);
        TaskExecutor.BuildResult result = executor.execute();
        assertTrue(result.success());
        assertTrue(log.heartbeats.stream().anyMatch(p -> p.startsWith("app:dex|")),
                "la tâche silencieuse doit être pulsée : " + log.heartbeats);
        assertTrue(log.heartbeats.stream().anyMatch(
                        p -> p.startsWith("app:compileKotlin|dexage : ")),
                "le message de progression doit voyager : " + log.heartbeats);
        // Chaque pulsation porte un temps écoulé croissant (ou égal) pour sa tâche.
        for (String heartbeat : log.heartbeats) {
            String[] parts = heartbeat.split("\\|");
            assertTrue(Long.parseLong(parts[2]) >= 0, "temps écoulé lisible");
        }
    }

    @Test
    @Timeout(30)
    void capOfParallelRespects() throws Exception {
        int parallelisme = 2;
        AtomicInteger simultaneous = new AtomicInteger();
        AtomicInteger maxSimultaneous = new AtomicInteger();
        CountDownLatch twoDemarrees = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);

        List<Task> tasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            tasks.add(new TaskTest("t" + i, List.of(), () -> {
                int current = simultaneous.incrementAndGet();
                simultaneous.accumulateAndGet(current, Math::max);
                maxSimultaneous.accumulateAndGet(current, Math::max);
                twoDemarrees.countDown();
                try {
                    // Bloque jusqu'à ce que le test ait vérifié qu'il n'y en a que 2.
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    simultaneous.decrementAndGet();
                }
            }));
        }

        Log log = new Log("b-parallele");
        TaskExecutor executor = new TaskExecutor(TaskGraph.of(tasks), log,
                new CancellationFlag(), UpToDateOracle.ALWAYS_RUN, parallelisme);

        Thread build = new Thread(executor::execute);
        build.start();
        assertTrue(twoDemarrees.await(10, TimeUnit.SECONDS),
                "deux tâches doivent démarrer");
        // Un délai court pour prouver qu'aucune troisième ne démarre.
        Thread.sleep(300);
        assertEquals(2, simultaneous.get(),
                "le plafond de parallélisme doit être respecté");
        release.countDown();
        build.join(20000);

        assertTrue(log.end.success());
        assertTrue(maxSimultaneous.get() <= parallelisme,
                "jamais plus que le plafond (max vu : " + maxSimultaneous.get() + ")");
        assertEquals(4, log.done.get(), "les 4 tâches sont terminées");
    }

    @Test
    @Timeout(30)
    void fileOfPretesWithoutBarriereOfLevel() {
        // Sans file de prêtes, d attendrait la fin de TOUT le niveau 0 (dont b, 600 ms) ;
        // avec elle, d démarre dès la fin de a (300 ms).
        Log log = new Log("b-file");
        Map<String, Long> ends = new ConcurrentHashMap<>();
        long start = System.currentTimeMillis();
        List<Task> tasks = List.of(
                new TaskTest("a", List.of(), () -> sleep(300, "a", ends, start)),
                new TaskTest("b", List.of(), () -> sleep(600, "b", ends, start)),
                new TaskTest("c", List.of(), () -> sleep(10, "c", ends, start)),
                new TaskTest("d", List.of("a"), () -> sleep(1, "d", ends, start)));

        TaskExecutor.BuildResult result = new TaskExecutor(TaskGraph.of(tasks),
                log, new CancellationFlag(), UpToDateOracle.ALWAYS_RUN, 3).execute();

        assertTrue(result.success());
        assertTrue(ends.get("d") < ends.get("b"),
                "d (dépend de a seule) doit finir avant b : " + ends);
    }

    private void sleep(long ms, String name, Map<String, Long> ends, long start) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        ends.put(name, System.currentTimeMillis() - start);
    }

    @Test
    @Timeout(30)
    void failureStopsEverythingLikeGradleByDefault() {
        // D-44 (protocole 17) : le DÉFAUT de Gradle s'applique — sans
        // --continue, la première tâche fautive ARRÊTE le build : plus
        // AUCUNE tâche ne démarre (les jamais-lancées ne s'affichent pas,
        // Gradle n'affiche que ce qui a tourné). Une seule travailleuse :
        // « a » (la première racine) échoue avant le tour d'« independante ».
        Log log = new Log("b-echec");
        List<Task> tasks = List.of(
                new TaskTest("a", List.of(), () -> {
                    throw new IllegalStateException("boom");
                }),
                new TaskTest("depend-a", List.of("a"), () -> { }),
                new TaskTest("depend-depend-a", List.of("depend-a"), () -> { }),
                new TaskTest("independante", List.of(), () -> { }));

        TaskExecutor.BuildResult result = new TaskExecutor(TaskGraph.of(tasks),
                log, new CancellationFlag(), UpToDateOracle.ALWAYS_RUN, 1)
                .execute();

        assertFalse(result.success());
        assertEquals("a", result.failedTask());

        assertEquals(BuildEvent.TaskState.FAILED, log.stateOf("a").state());
        assertTrue(log.states.stream().noneMatch(e -> e.taskName().equals("independante")),
                "sans --continue, la branche indépendante ne démarre pas — "
                        + "sans état, sans ligne (Gradle n'affiche que ce qui"
                        + " a tourné)");
        assertTrue(log.states.stream().noneMatch(e -> e.taskName().equals("depend-a")),
                "les dépendantes sont bloquées, sans état");
        assertTrue(log.states.stream().noneMatch(e -> e.taskName().equals("depend-depend-a")),
                "le blocage est transitif, sans état");
        assertEquals(4, log.done.get(),
                "la comptabilité interne ferme tout le graphe");
        assertTrue(log.logs.stream().anyMatch(l -> l.contains("boom")),
                "la cause de l'échec doit être journalisée");
        // R2 (constat L-2) : la pile de l'exception part avec l'échec —
        // l'équivalent du --stacktrace, plus une cause réduite à son message.
        List<String> stack = log.stacks.get("a");
        assertTrue(stack != null && !stack.isEmpty(),
                "la pile de la tâche échouée est émise : " + log.stacks);
        assertTrue(stack.get(0).contains("IllegalStateException"),
                "la première ligne cite l'exception : " + stack.get(0));
        assertTrue(stack.stream().anyMatch(l -> l.startsWith("    at ")),
                "les cadres sont dans la pile : " + stack);
    }

    @Test
    @Timeout(30)
    void failureWithContinueFinishesIndependentBranches() {
        // --continue (protocole 17, D-44) : les branches indépendantes
        // FINISSENT — les dépendantes de la fautive restent muettes (jamais
        // lancées, sans état : Gradle n'affiche que ce qui a tourné).
        Log log = new Log("b-continue");
        List<Task> tasks = List.of(
                new TaskTest("a", List.of(), () -> {
                    throw new IllegalStateException("boom");
                }),
                new TaskTest("depend-a", List.of("a"), () -> { }),
                new TaskTest("independante", List.of(), () -> { }));

        TaskExecutor.BuildResult result = new TaskExecutor(TaskGraph.of(tasks),
                log, new CancellationFlag(), UpToDateOracle.ALWAYS_RUN, 2)
                .withOptions(new jo.forge.api.BuildOptions(2, false, false,
                        false, 0, "arm64-v8a", null, null, null,
                        false, true,
                        false, true, false, java.util.List.of(), null,
                        "plain", false))
                .execute();

        assertFalse(result.success());
        assertEquals("a", result.failedTask());
        assertEquals(BuildEvent.TaskState.SUCCEEDED,
                log.stateOf("independante").state(),
                "--continue laisse finir la branche indépendante");
        assertEquals(BuildEvent.TaskState.FAILED, log.stateOf("a").state());
        assertTrue(log.states.stream().noneMatch(e -> e.taskName().equals("depend-a")),
                "les dépendantes de la fautive ne démarrent jamais — sans "
                        + "état (Gradle n'affiche que ce qui a tourné)");
    }

    @Test
    @Timeout(30)
    void errorSevereClassifiedWithoutFalseDiagnosticOfMemory() {
        // Constat v0.2.6 : le crash ECJ sur ART (NoClassDefFoundError) s'affichait
        // « probablement un manque de mémoire » — un LinkageError n'est PAS un
        // manque de mémoire, et la trace ne portait aucun diagnostic structuré.
        Log log = new Log("b-linkage");
        Task whichDies = new TaskTest("core:compileJava", List.of(), () -> {
            throw new NoClassDefFoundError(
                    "Failed resolution of: Ljavax/lang/model/SourceVersion;");
        });

        TaskExecutor.BuildResult result = new TaskExecutor(
                TaskGraph.of(List.of(whichDies)), log, new CancellationFlag(),
                UpToDateOracle.ALWAYS_RUN, 1).execute();

        assertFalse(result.success());
        assertEquals("core:compileJava", result.failedTask());
        assertEquals(BuildEvent.TaskState.FAILED, log.stateOf("core:compileJava").state());
        String message = String.join(" | ", log.logs);
        assertTrue(message.contains("classe ou membre manquant"),
                "la vraie cause doit être nommée : " + message);
        assertFalse(message.contains("manque de mémoire"),
                "un LinkageError n'est pas un manque de mémoire : " + message);
        assertEquals(1, log.diagnosticsReceived.size(),
                "l'erreur grave doit aussi partir en diagnostic structuré (trace)");
        jo.forge.engine.diag.Diagnostic diagnostic = log.diagnosticsReceived.get(0);
        assertEquals(BuildEvent.Severity.ERROR, diagnostic.severity());
        assertEquals("core:compileJava", diagnostic.tool());
        assertTrue(diagnostic.message().contains("SourceVersion"));
    }

    @Test
    @Timeout(30)
    void missingOfMemoryTrueKeptAdviceAndDiagnoses() {
        Log log = new Log("b-oom");
        Task whichSature = new TaskTest("app:dex", List.of(), () -> {
            throw new OutOfMemoryError("Java heap space");
        });

        TaskExecutor.BuildResult result = new TaskExecutor(
                TaskGraph.of(List.of(whichSature)), log, new CancellationFlag(),
                UpToDateOracle.ALWAYS_RUN, 1).execute();

        assertFalse(result.success());
        String message = String.join(" | ", log.logs);
        assertTrue(message.contains("mode basse mémoire"),
                "un vrai manque de mémoire garde son conseil : " + message);
        assertEquals(1, log.diagnosticsReceived.size());
    }

    @Test
    @Timeout(30)
    void cancellationFastAndClean() {
        CancellationFlag token = new CancellationFlag();
        AtomicInteger cancelled = new AtomicInteger();
        Log log = new Log("b-annul");
        List<Task> tasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            tasks.add(new TaskTest("lente" + i, List.of(), () -> {
                try {
                    Thread.sleep(10000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new TaskCancelledException("interrompue");
                }
            }));
        }

        new Thread(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            token.cancel();
        }).start();

        long start = System.currentTimeMillis();
        TaskExecutor.BuildResult result = new TaskExecutor(TaskGraph.of(tasks),
                log, token, UpToDateOracle.ALWAYS_RUN, 2).execute();
        long duration = System.currentTimeMillis() - start;

        assertFalse(result.success());
        assertTrue(result.cancelled(), "le résultat doit porter l'annulation");
        assertTrue(duration < 5000, "l'annulation ne doit pas attendre les 10 s (durée : "
                + duration + " ms)");
        assertTrue(log.end != null && !log.end.success());
    }

    @Test
    @Timeout(30)
    void taskADaySkippedPerOracle() {
        // Oracle : tout est à jour.
        UpToDateOracle allADay = new UpToDateOracle() {
            @Override
            public boolean isUpToDate(Task task) {
                return true;
            }

            @Override
            public void recordSuccess(Task task) {
                // Pas appelé : rien ne s'exécute.
            }
        };
        AtomicInteger executions = new AtomicInteger();
        Log log = new Log("b-ajour");
        List<Task> tasks = List.of(
                new TaskTest("x", List.of(), executions::incrementAndGet),
                new TaskTest("y", List.of("x"), executions::incrementAndGet));

        TaskExecutor.BuildResult result = new TaskExecutor(TaskGraph.of(tasks),
                log, new CancellationFlag(), allADay, 2).execute();

        assertTrue(result.success());
        assertEquals(0, executions.get(), "aucune tâche ne doit s'exécuter");
        assertEquals(BuildEvent.TaskState.UP_TO_DATE, log.stateOf("x").state());
        assertEquals(BuildEvent.TaskState.UP_TO_DATE, log.stateOf("y").state());
        assertTrue(log.logs.stream().noneMatch(l -> l.contains("ERROR")));
    }

    @Test
    @Timeout(30)
    void taskMarkedSinceCacheReportedFromCacheAndSummaryCount() {
        // Oracle : SEULE la tâche « à-jour » est à jour.
        UpToDateOracle selective = new UpToDateOracle() {
            @Override
            public boolean isUpToDate(Task task) {
                return "à-jour".equals(task.name());
            }

            @Override
            public void recordSuccess(Task task) {
            }
        };
        Log log = new Log("b-cache");
        TaskExecutor executor = new TaskExecutor(TaskGraph.of(List.of(
                new TaskSinceCache("du-cache"),
                new TaskTest("exécutée", List.of(), () -> { }),
                new TaskTest("à-jour", List.of(), () -> { }))),
                log, new CancellationFlag(), selective, 2);
        TaskExecutor.BuildResult trueResult = executor.execute();

        assertTrue(trueResult.success());
        assertEquals(BuildEvent.TaskState.FROM_CACHE, log.stateOf("du-cache").state(),
                "une tâche qui marque son contexte « depuis cache » est FROM_CACHE");
        assertEquals(BuildEvent.TaskState.SUCCEEDED, log.stateOf("exécutée").state());
        assertEquals(BuildEvent.TaskState.UP_TO_DATE, log.stateOf("à-jour").state());
        assertTrue(log.end.message().contains("1 exécutée"),
                "le résumé compte les exécutées : " + log.end.message());
        assertTrue(log.end.message().contains("1 à jour"),
                "le résumé compte les à jour : " + log.end.message());
        assertTrue(log.end.message().contains("1 du cache"),
                "le résumé compte les relues du cache : " + log.end.message());
        assertTrue(log.end.message().startsWith("3 tâches actionnables : ")
                        && !log.end.message().contains("sautée"),
                "les sautées n'entrent pas dans les actionnables, le message est le"
                        + " décompte seul (R3, sans préfixe de verdict) : "
                        + log.end.message());
    }

    @Test
    @Timeout(30)
    void summaryCountSkippedAsNoActionnables() {
        Log log = new Log("b-sautées");
        List<Task> tasks = List.of(
                new TaskTest("fautive", List.of(),
                        () -> {
                            throw new IllegalStateException("échec volontaire");
                        }),
                new TaskTest("bloquée", List.of("fautive"), () -> { }));

        TaskExecutor.BuildResult result = new TaskExecutor(TaskGraph.of(tasks),
                log, new CancellationFlag(), UpToDateOracle.ALWAYS_RUN, 2).execute();

        assertFalse(result.success());
        assertEquals(BuildEvent.TaskState.FAILED, log.stateOf("fautive").state());
        assertTrue(log.states.stream().noneMatch(e -> e.taskName().equals("bloquée")),
                "la bloquée est muette (Gradle n'affiche que ce qui a tourné)");
        assertTrue(log.end.message().contains("1 échouée"),
                "le résumé compte les échouées : " + log.end.message());
        assertFalse(log.end.message().contains("sautée"),
                "les jamais-lancées ne comptent plus comme sautées : "
                        + log.end.message());
    }

    /**
     * Constat B-1 : un losange dont les DEUX branches échouent ne doit compter et
     * notifier chaque tâche bloquée qu'UNE seule fois — avant la garde, « c » (et sa
     * descendance « d ») recevait un événement SKIPPED PAR branche échouée : le
     * décompte final doublait les sautées et la progression dépassait le total.
     */
    @Test
    @Timeout(30)
    void losangeInFailureEachTaskBlockedSingleFois() {
        Log log = new Log("b-losange");
        List<Task> tasks = List.of(
                new TaskTest("a", List.of(), () -> {
                    throw new IllegalStateException("boom a");
                }),
                new TaskTest("b", List.of(), () -> {
                    throw new IllegalStateException("boom b");
                }),
                new TaskTest("c", List.of("a", "b"), () -> { }),
                new TaskTest("d", List.of("c"), () -> { }));

        // --continue (protocole 17) : les deux branches racines échouent
        // DÉTERMINISTEMENT (sans lui, l'arrêt à la première fautive — le
        // défaut de Gradle, D-44 — rendrait la seconde dépendante de la
        // course des fils ; la garde B-1, elle, est orthogonale à l'arrêt).
        TaskExecutor.BuildResult result = new TaskExecutor(TaskGraph.of(tasks),
                log, new CancellationFlag(), UpToDateOracle.ALWAYS_RUN, 2)
                .withOptions(new jo.forge.api.BuildOptions(2, false, false,
                        false, 0, "arm64-v8a", null, null, null,
                        false, true,
                        false, true, false, java.util.List.of(), null,
                        "plain", false))
                .execute();

        assertFalse(result.success());
        assertEquals(BuildEvent.TaskState.FAILED, log.stateOf("a").state());
        assertEquals(BuildEvent.TaskState.FAILED, log.stateOf("b").state());
        assertTrue(log.states.stream().noneMatch(e -> e.taskName().equals("c")),
                "la convergente du losange est bloquée, MUIETTE (une seule"
                        + " fois dans la comptabilité, jamais à l'écran)");
        assertTrue(log.states.stream().noneMatch(e -> e.taskName().equals("d")), "le blocage est transitif, muet");
        assertEquals(0, log.states.stream()
                        .filter(e -> e.taskName().equals("c")).count(),
                "« c » notifiée ZÉRO fois à l'écran — la garde B-1 vit dans "
                        + "la comptabilité interne");
        assertEquals(4, log.done.get(),
                "le décompte final couvre le graphe sans le dépasser");
        assertTrue(log.maxDone.get() <= 4,
                "la progression ne dépasse jamais le total (max vu : "
                        + log.maxDone.get() + ")");
        assertFalse(log.end.message().contains("sautée"),
                "les jamais-lancées ne comptent plus : " + log.end.message());
    }

    /**
     * Constat B-2 : une tâche devenue prête APRÈS l'annulation n'était ni soumise
     * ni notifiée — l'interface la gardait « en attente » à jamais. Ici « racine »
     * est déclarée à jour par un oracle qui conclut APRÈS l'annulation : « prête »
     * doit recevoir SAUTÉE, pas le silence.
     */
    @Test
    @Timeout(30)
    void cancellationTaskReadyStatedSkippedStepMuette() throws Exception {
        CancellationFlag token = new CancellationFlag();
        CountDownLatch oracleBusy = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        UpToDateOracle oraclePatient = new UpToDateOracle() {
            @Override
            public boolean isUpToDate(Task task) {
                if ("racine".equals(task.name())) {
                    oracleBusy.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return true;
            }

            @Override
            public void recordSuccess(Task task) {
                // Rien n'est exécuté : tout est déclaré à jour.
            }
        };
        Log log = new Log("b-annul-prête");
        List<Task> tasks = List.of(
                new TaskTest("racine", List.of(), () -> { }),
                new TaskTest("prête", List.of("racine"), () -> { }));

        Thread build = new Thread(() -> new TaskExecutor(TaskGraph.of(tasks),
                log, token, oraclePatient, 1).execute());
        build.start();
        assertTrue(oracleBusy.await(10, TimeUnit.SECONDS),
                "l'oracle de « racine » doit être entré");
        token.cancel();
        release.countDown();
        build.join(20000);

        assertTrue(log.end != null && !log.end.success(),
                "un build annulé échoue");
        assertEquals(BuildEvent.TaskState.UP_TO_DATE, log.stateOf("racine").state());
        assertTrue(log.states.stream().noneMatch(e -> e.taskName().equals("prête")),
                "la tâche prête après annulation reste MUIETTE (réforme D-44 :"
                        + " Gradle n'affiche que ce qui a tourné) — la "
                        + "COMPTABILITÉ la ferme");
        assertEquals(2, log.done.get(),
                "tout le graphe a une issue dans la comptabilité");
    }

    /** Une tâche qui marque son contexte « relu du cache ». */
    private static final class TaskSinceCache implements Task {

        private final String name;

        TaskSinceCache(String name) {
            this.name = name;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public List<String> dependencies() {
            return List.of();
        }

        @Override
        public void execute(TaskContext context) {
            context.markSinceCache();
        }
    }

    /**
     * Chantier 0 (banc de performances) : les compteurs posés par une tâche
     * ({@code TaskContext.counter}) partent vers le puits d'événements
     * AVANT l'état final — additionnés par nom, vidés quel que soit l'état
     * (réussite comme échec : une compilation qui échoue a quand même compilé).
     * Une tâche À JOUR n'en émet AUCUN (elle n'a rien fait).
     */
    @Test
    @Timeout(30)
    void countersOfTaskEmittedBeforeFinalStateWhateverTheOutcome() throws Exception {
        Log log = new Log("b-compteurs");
        Task comptable = new Task() {
            @Override
            public String name() {
                return "app:compileJava";
            }

            @Override
            public List<String> dependencies() {
                return List.of();
            }

            @Override
            public void execute(TaskContext context) {
                context.counter("recompiledFiles", 3);
                context.counter("recompiledFiles", 4); // addition, pas remplacement
                context.counter("classesRedexees", 12);
                context.counter("sansNom", 0); // valeur nulle : ignorée
            }
        };
        Task comptableEchouee = new Task() {
            @Override
            public String name() {
                return "app:dex";
            }

            @Override
            public List<String> dependencies() {
                return List.of("app:compileJava");
            }

            @Override
            public void execute(TaskContext context) {
                context.counter("seauxReconstruits", 2);
                throw new IllegalStateException("dexage cassé");
            }
        };
        TaskGraph graph = TaskGraph.of(List.of(comptable, comptableEchouee),
                jo.forge.engine.text.Texts.FRENCH);
        new TaskExecutor(graph, log, new jo.forge.engine.tasks.CancellationFlag(),
                jo.forge.engine.exec.UpToDateOracle.ALWAYS_RUN, 1).execute();

        assertEquals(java.util.Map.of("recompiledFiles", 7L,
                        "classesRedexees", 12L),
                log.counters.get("app:compileJava"),
                "les compteurs s'additionnent par nom, les valeurs nulles s'ignorent");
        assertEquals(java.util.Map.of("seauxReconstruits", 2L),
                log.counters.get("app:dex"),
                "une tâche échouée vide aussi ses compteurs — elle a quand même travaillé");
    }
}
