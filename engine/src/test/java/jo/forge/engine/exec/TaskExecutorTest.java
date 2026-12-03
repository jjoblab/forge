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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests de l'exécuteur : plafond de parallélisme mesuré, file de prêtes, échec qui
 * bloque transitivement mais laisse finir les branches indépendantes, annulation
 * rapide, up-to-date, progression.
 */
class TaskExecutorTest {

    /** Collecteur d'événements mémoire. */
    private static final class Journal implements TaskExecutor.BuildEvents {

        final String buildId;
        final List<BuildEvent.TaskStateEvent> etats =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> journaux = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<jo.forge.engine.diag.Diagnostic> diagnosticsReçus =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final AtomicInteger total = new AtomicInteger();
        final AtomicInteger done = new AtomicInteger();
        final AtomicInteger maxDone = new AtomicInteger();
        final List<String> pulsations = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile BuildEvent.BuildFinished fin;
        volatile String premierEchec;

        Journal(String buildId) {
            this.buildId = buildId;
        }

        @Override
        public String buildId() {
            return buildId;
        }

        @Override
        public void taskState(BuildEvent.TaskStateEvent event) {
            etats.add(event);
        }

        @Override
        public void log(BuildEvent.LogEvent.LogLevel level, String message) {
            journaux.add(level + " " + message);
        }

        @Override
        public void progress(int totalTasks, int doneTasks) {
            total.set(totalTasks);
            done.set(doneTasks);
            maxDone.accumulateAndGet(doneTasks, Math::max);
        }

        @Override
        public void buildFinished(BuildEvent.BuildFinished finished) {
            this.fin = finished;
        }

        @Override
        public String dernierEchec() {
            return premierEchec;
        }

        @Override
        public void tacheEchouee(String taskName) {
            if (premierEchec == null) {
                premierEchec = taskName;
            }
        }

        final java.util.Map<String, List<String>> piles =
                new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public void failureStack(String taskName, List<String> stack) {
            piles.put(taskName, List.copyOf(stack));
        }

        @Override
        public void pulsation(String taskName, String message, long elapsedMs) {
            pulsations.add(taskName + "|" + message + "|" + elapsedMs);
        }

        @Override
        public void diagnostic(jo.forge.engine.diag.Diagnostic diagnostic) {
            diagnosticsReçus.add(diagnostic);
        }

        BuildEvent.TaskStateEvent etatDe(String tache) {
            return etats.stream()
                    .filter(e -> e.taskName().equals(tache))
                    .reduce((premier, dernier) -> dernier)
                    .orElseThrow();
        }
    }

    /** Tâche configurable. */
    private static final class TacheTest implements Task {

        private final String nom;
        private final List<String> dependances;
        private final Runnable travail;

        TacheTest(String nom, List<String> dependances, Runnable travail) {
            this.nom = nom;
            this.dependances = dependances;
            this.travail = travail;
        }

        @Override
        public String name() {
            return nom;
        }

        @Override
        public List<String> dependencies() {
            return dependances;
        }

        @Override
        public void execute(TaskContext context) throws Exception {
            travail.run();
        }
    }

    /**
     * D-17 : une tâche longue n'est jamais muette — l'exécuteur la PULSE (nom,
     * dernier message de progression posé par la tâche, temps écoulé), et cesse
     * à sa fin ; une tâche à jour n'est jamais pulsée (elle ne s'exécute pas).
     */
    @Test
    @Timeout(30)
    void pulsationDesTâchesLongues() throws Exception {
        Journal journal = new Journal("b-pulse");
        TacheTest longue = new TacheTest("app:dex", List.of(), () -> {
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        // La tâche pose un message de progression AU MILIEU de son exécution : la
        // pulsation suivante doit le porter (dernier appel gagnant).
        Task bavarde = new Task() {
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
                context.progression("dexage : 1/2");
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                context.progression("dexage : 2/2");
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        TaskExecutor executeur = new TaskExecutor(TaskGraph.of(List.of(longue, bavarde)),
                journal, new CancellationFlag(), UpToDateOracle.ALWAYS_RUN, 1,
                java.nio.file.Path.of("."), 60);
        TaskExecutor.BuildResult resultat = executeur.execute();
        assertTrue(resultat.success());
        assertTrue(journal.pulsations.stream().anyMatch(p -> p.startsWith("app:dex|")),
                "la tâche silencieuse doit être pulsée : " + journal.pulsations);
        assertTrue(journal.pulsations.stream().anyMatch(
                        p -> p.startsWith("app:compileKotlin|dexage : ")),
                "le message de progression doit voyager : " + journal.pulsations);
        // Chaque pulsation porte un temps écoulé croissant (ou égal) pour sa tâche.
        for (String pulsation : journal.pulsations) {
            String[] parties = pulsation.split("\\|");
            assertTrue(Long.parseLong(parties[2]) >= 0, "temps écoulé lisible");
        }
    }

    @Test
    @Timeout(30)
    void plafondDeParalleleRespecte() throws Exception {
        int parallelisme = 2;
        AtomicInteger simultanees = new AtomicInteger();
        AtomicInteger maxSimultane = new AtomicInteger();
        CountDownLatch deuxDemarrees = new CountDownLatch(2);
        CountDownLatch liberer = new CountDownLatch(1);

        List<Task> taches = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            taches.add(new TacheTest("t" + i, List.of(), () -> {
                int courantes = simultanees.incrementAndGet();
                simultanees.accumulateAndGet(courantes, Math::max);
                maxSimultane.accumulateAndGet(courantes, Math::max);
                deuxDemarrees.countDown();
                try {
                    // Bloque jusqu'à ce que le test ait vérifié qu'il n'y en a que 2.
                    liberer.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    simultanees.decrementAndGet();
                }
            }));
        }

        Journal journal = new Journal("b-parallele");
        TaskExecutor executeur = new TaskExecutor(TaskGraph.of(taches), journal,
                new CancellationFlag(), UpToDateOracle.ALWAYS_RUN, parallelisme);

        Thread build = new Thread(executeur::execute);
        build.start();
        assertTrue(deuxDemarrees.await(10, TimeUnit.SECONDS),
                "deux tâches doivent démarrer");
        // Un délai court pour prouver qu'aucune troisième ne démarre.
        Thread.sleep(300);
        assertEquals(2, simultanees.get(),
                "le plafond de parallélisme doit être respecté");
        liberer.countDown();
        build.join(20_000);

        assertTrue(journal.fin.success());
        assertTrue(maxSimultane.get() <= parallelisme,
                "jamais plus que le plafond (max vu : " + maxSimultane.get() + ")");
        assertEquals(4, journal.done.get(), "les 4 tâches sont terminées");
    }

    @Test
    @Timeout(30)
    void fileDePretesSansBarriereDeNiveau() {
        // Sans file de prêtes, d attendrait la fin de TOUT le niveau 0 (dont b, 600 ms) ;
        // avec elle, d démarre dès la fin de a (300 ms).
        Journal journal = new Journal("b-file");
        Map<String, Long> fins = new ConcurrentHashMap<>();
        long debut = System.currentTimeMillis();
        List<Task> taches = List.of(
                new TacheTest("a", List.of(), () -> dormir(300, "a", fins, debut)),
                new TacheTest("b", List.of(), () -> dormir(600, "b", fins, debut)),
                new TacheTest("c", List.of(), () -> dormir(10, "c", fins, debut)),
                new TacheTest("d", List.of("a"), () -> dormir(1, "d", fins, debut)));

        TaskExecutor.BuildResult resultat = new TaskExecutor(TaskGraph.of(taches),
                journal, new CancellationFlag(), UpToDateOracle.ALWAYS_RUN, 3).execute();

        assertTrue(resultat.success());
        assertTrue(fins.get("d") < fins.get("b"),
                "d (dépend de a seule) doit finir avant b : " + fins);
    }

    private void dormir(long ms, String nom, Map<String, Long> fins, long debut) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        fins.put(nom, System.currentTimeMillis() - debut);
    }

    @Test
    @Timeout(30)
    void echecBloquantMaisBrancheIndependante() {
        Journal journal = new Journal("b-echec");
        List<Task> taches = List.of(
                new TacheTest("a", List.of(), () -> {
                    throw new IllegalStateException("boom");
                }),
                new TacheTest("depend-a", List.of("a"), () -> { }),
                new TacheTest("depend-depend-a", List.of("depend-a"), () -> { }),
                new TacheTest("independante", List.of(), () -> { }));

        TaskExecutor.BuildResult resultat = new TaskExecutor(TaskGraph.of(taches),
                journal, new CancellationFlag(), UpToDateOracle.ALWAYS_RUN, 2).execute();

        assertFalse(resultat.success());
        assertEquals("a", resultat.failedTask());

        assertEquals(BuildEvent.TaskState.SUCCEEDED, journal.etatDe("independante").state(),
                "la branche indépendante doit finir");
        assertEquals(BuildEvent.TaskState.FAILED, journal.etatDe("a").state());
        assertEquals(BuildEvent.TaskState.SKIPPED, journal.etatDe("depend-a").state(),
                "les dépendantes directes sont bloquées");
        assertEquals(BuildEvent.TaskState.SKIPPED,
                journal.etatDe("depend-depend-a").state(),
                "le blocage est transitif");
        assertTrue(journal.journaux.stream().anyMatch(l -> l.contains("boom")),
                "la cause de l'échec doit être journalisée");
        // R2 (constat L-2) : la pile de l'exception part avec l'échec —
        // l'équivalent du --stacktrace, plus une cause réduite à son message.
        List<String> pile = journal.piles.get("a");
        assertTrue(pile != null && !pile.isEmpty(),
                "la pile de la tâche échouée est émise : " + journal.piles);
        assertTrue(pile.get(0).contains("IllegalStateException"),
                "la première ligne cite l'exception : " + pile.get(0));
        assertTrue(pile.stream().anyMatch(l -> l.startsWith("    à ")),
                "les cadres sont dans la pile : " + pile);
    }

    @Test
    @Timeout(30)
    void erreurGraveClasséeSansFauxDiagnosticDeMémoire() {
        // Constat v0.2.6 : le crash ECJ sur ART (NoClassDefFoundError) s'affichait
        // « probablement un manque de mémoire » — un LinkageError n'est PAS un
        // manque de mémoire, et la trace ne portait aucun diagnostic structuré.
        Journal journal = new Journal("b-linkage");
        Task quiMeurt = new TacheTest("core:compileJava", List.of(), () -> {
            throw new NoClassDefFoundError(
                    "Failed resolution of: Ljavax/lang/model/SourceVersion;");
        });

        TaskExecutor.BuildResult resultat = new TaskExecutor(
                TaskGraph.of(List.of(quiMeurt)), journal, new CancellationFlag(),
                UpToDateOracle.ALWAYS_RUN, 1).execute();

        assertFalse(resultat.success());
        assertEquals("core:compileJava", resultat.failedTask());
        assertEquals(BuildEvent.TaskState.FAILED, journal.etatDe("core:compileJava").state());
        String message = String.join(" | ", journal.journaux);
        assertTrue(message.contains("classe ou membre manquant"),
                "la vraie cause doit être nommée : " + message);
        assertFalse(message.contains("manque de mémoire"),
                "un LinkageError n'est pas un manque de mémoire : " + message);
        assertEquals(1, journal.diagnosticsReçus.size(),
                "l'erreur grave doit aussi partir en diagnostic structuré (trace)");
        jo.forge.engine.diag.Diagnostic diagnostic = journal.diagnosticsReçus.get(0);
        assertEquals(BuildEvent.Severity.ERROR, diagnostic.severity());
        assertEquals("core:compileJava", diagnostic.tool());
        assertTrue(diagnostic.message().contains("SourceVersion"));
    }

    @Test
    @Timeout(30)
    void manqueDeMémoireVraiConserveLeConseilEtSeDiagnostique() {
        Journal journal = new Journal("b-oom");
        Task quiSature = new TacheTest("app:dex", List.of(), () -> {
            throw new OutOfMemoryError("Java heap space");
        });

        TaskExecutor.BuildResult resultat = new TaskExecutor(
                TaskGraph.of(List.of(quiSature)), journal, new CancellationFlag(),
                UpToDateOracle.ALWAYS_RUN, 1).execute();

        assertFalse(resultat.success());
        String message = String.join(" | ", journal.journaux);
        assertTrue(message.contains("mode basse mémoire"),
                "un vrai manque de mémoire garde son conseil : " + message);
        assertEquals(1, journal.diagnosticsReçus.size());
    }

    @Test
    @Timeout(30)
    void annulationRapideEtPropre() {
        CancellationFlag jeton = new CancellationFlag();
        AtomicInteger annulees = new AtomicInteger();
        Journal journal = new Journal("b-annul");
        List<Task> taches = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            taches.add(new TacheTest("lente" + i, List.of(), () -> {
                try {
                    Thread.sleep(10_000);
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
            jeton.cancel();
        }).start();

        long debut = System.currentTimeMillis();
        TaskExecutor.BuildResult resultat = new TaskExecutor(TaskGraph.of(taches),
                journal, jeton, UpToDateOracle.ALWAYS_RUN, 2).execute();
        long duree = System.currentTimeMillis() - debut;

        assertFalse(resultat.success());
        assertTrue(resultat.cancelled(), "le résultat doit porter l'annulation");
        assertTrue(duree < 5_000, "l'annulation ne doit pas attendre les 10 s (durée : "
                + duree + " ms)");
        assertTrue(journal.fin != null && !journal.fin.success());
    }

    @Test
    @Timeout(30)
    void tacheAJourSauteeParLOracle() {
        // Oracle : tout est à jour.
        UpToDateOracle toutAJour = new UpToDateOracle() {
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
        Journal journal = new Journal("b-ajour");
        List<Task> taches = List.of(
                new TacheTest("x", List.of(), executions::incrementAndGet),
                new TacheTest("y", List.of("x"), executions::incrementAndGet));

        TaskExecutor.BuildResult resultat = new TaskExecutor(TaskGraph.of(taches),
                journal, new CancellationFlag(), toutAJour, 2).execute();

        assertTrue(resultat.success());
        assertEquals(0, executions.get(), "aucune tâche ne doit s'exécuter");
        assertEquals(BuildEvent.TaskState.UP_TO_DATE, journal.etatDe("x").state());
        assertEquals(BuildEvent.TaskState.UP_TO_DATE, journal.etatDe("y").state());
        assertTrue(journal.journaux.stream().noneMatch(l -> l.contains("ERROR")));
    }

    @Test
    @Timeout(30)
    void tacheMarquéeDepuisCacheRapporteFromCacheEtLeRésuméCompte() {
        // Oracle : SEULE la tâche « à-jour » est à jour.
        UpToDateOracle sélectif = new UpToDateOracle() {
            @Override
            public boolean isUpToDate(Task task) {
                return "à-jour".equals(task.name());
            }

            @Override
            public void recordSuccess(Task task) {
            }
        };
        Journal journal = new Journal("b-cache");
        TaskExecutor executeur = new TaskExecutor(TaskGraph.of(List.of(
                new TacheDepuisCache("du-cache"),
                new TacheTest("exécutée", List.of(), () -> { }),
                new TacheTest("à-jour", List.of(), () -> { }))),
                journal, new CancellationFlag(), sélectif, 2);
        TaskExecutor.BuildResult vraiRésultat = executeur.execute();

        assertTrue(vraiRésultat.success());
        assertEquals(BuildEvent.TaskState.FROM_CACHE, journal.etatDe("du-cache").state(),
                "une tâche qui marque son contexte « depuis cache » est FROM_CACHE");
        assertEquals(BuildEvent.TaskState.SUCCEEDED, journal.etatDe("exécutée").state());
        assertEquals(BuildEvent.TaskState.UP_TO_DATE, journal.etatDe("à-jour").state());
        assertTrue(journal.fin.message().contains("1 exécutée"),
                "le résumé compte les exécutées : " + journal.fin.message());
        assertTrue(journal.fin.message().contains("1 à jour"),
                "le résumé compte les à jour : " + journal.fin.message());
        assertTrue(journal.fin.message().contains("1 du cache"),
                "le résumé compte les relues du cache : " + journal.fin.message());
        assertTrue(journal.fin.message().startsWith("3 tâches : ")
                        && !journal.fin.message().contains("sautée"),
                "les sautées n'entrent pas dans les actionnables, le message est le"
                        + " décompte seul (R3, sans préfixe de verdict) : "
                        + journal.fin.message());
    }

    @Test
    @Timeout(30)
    void résuméCompteLesSautéesCommeNonActionnables() {
        Journal journal = new Journal("b-sautées");
        List<Task> taches = List.of(
                new TacheTest("fautive", List.of(),
                        () -> {
                            throw new IllegalStateException("échec volontaire");
                        }),
                new TacheTest("bloquée", List.of("fautive"), () -> { }));

        TaskExecutor.BuildResult résultat = new TaskExecutor(TaskGraph.of(taches),
                journal, new CancellationFlag(), UpToDateOracle.ALWAYS_RUN, 2).execute();

        assertFalse(résultat.success());
        assertEquals(BuildEvent.TaskState.FAILED, journal.etatDe("fautive").state());
        assertEquals(BuildEvent.TaskState.SKIPPED, journal.etatDe("bloquée").state());
        assertTrue(journal.fin.message().contains("1 échouée"),
                "le résumé compte les échouées : " + journal.fin.message());
        assertTrue(journal.fin.message().contains("1 sautée"),
                "les bloquées sont dites sautées : " + journal.fin.message());
    }

    /**
     * Constat B-1 : un losange dont les DEUX branches échouent ne doit compter et
     * notifier chaque tâche bloquée qu'UNE seule fois — avant la garde, « c » (et sa
     * descendance « d ») recevait un événement SKIPPED PAR branche échouée : le
     * décompte final doublait les sautées et la progression dépassait le total.
     */
    @Test
    @Timeout(30)
    void losangeEnÉchecChaqueTâcheBloquéeUneSeuleFois() {
        Journal journal = new Journal("b-losange");
        List<Task> taches = List.of(
                new TacheTest("a", List.of(), () -> {
                    throw new IllegalStateException("boom a");
                }),
                new TacheTest("b", List.of(), () -> {
                    throw new IllegalStateException("boom b");
                }),
                new TacheTest("c", List.of("a", "b"), () -> { }),
                new TacheTest("d", List.of("c"), () -> { }));

        TaskExecutor.BuildResult résultat = new TaskExecutor(TaskGraph.of(taches),
                journal, new CancellationFlag(), UpToDateOracle.ALWAYS_RUN, 2).execute();

        assertFalse(résultat.success());
        assertEquals(BuildEvent.TaskState.FAILED, journal.etatDe("a").state());
        assertEquals(BuildEvent.TaskState.FAILED, journal.etatDe("b").state());
        assertEquals(BuildEvent.TaskState.SKIPPED, journal.etatDe("c").state(),
                "la convergente du losange est bloquée");
        assertEquals(BuildEvent.TaskState.SKIPPED, journal.etatDe("d").state(),
                "le blocage est transitif");
        assertEquals(1, journal.etats.stream()
                        .filter(e -> e.taskName().equals("c")).count(),
                "« c » notifiée une seule fois, pas une fois par branche échouée");
        assertEquals(1, journal.etats.stream()
                        .filter(e -> e.taskName().equals("d")).count(),
                "« d » notifiée une seule fois");
        assertEquals(4, journal.done.get(),
                "le décompte final couvre le graphe sans le dépasser");
        assertTrue(journal.maxDone.get() <= 4,
                "la progression ne dépasse jamais le total (max vu : "
                        + journal.maxDone.get() + ")");
        assertTrue(journal.fin.message().contains("2 sautées"),
                "le résumé compte les sautées une fois chacune : "
                        + journal.fin.message());
    }

    /**
     * Constat B-2 : une tâche devenue prête APRÈS l'annulation n'était ni soumise
     * ni notifiée — l'interface la gardait « en attente » à jamais. Ici « racine »
     * est déclarée à jour par un oracle qui conclut APRÈS l'annulation : « prête »
     * doit recevoir SAUTÉE, pas le silence.
     */
    @Test
    @Timeout(30)
    void annulationTâchePrêteDiteSautéePasMuette() throws Exception {
        CancellationFlag jeton = new CancellationFlag();
        CountDownLatch oracleOccupé = new CountDownLatch(1);
        CountDownLatch libérer = new CountDownLatch(1);
        UpToDateOracle oraclePatient = new UpToDateOracle() {
            @Override
            public boolean isUpToDate(Task task) {
                if ("racine".equals(task.name())) {
                    oracleOccupé.countDown();
                    try {
                        libérer.await(10, TimeUnit.SECONDS);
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
        Journal journal = new Journal("b-annul-prête");
        List<Task> taches = List.of(
                new TacheTest("racine", List.of(), () -> { }),
                new TacheTest("prête", List.of("racine"), () -> { }));

        Thread build = new Thread(() -> new TaskExecutor(TaskGraph.of(taches),
                journal, jeton, oraclePatient, 1).execute());
        build.start();
        assertTrue(oracleOccupé.await(10, TimeUnit.SECONDS),
                "l'oracle de « racine » doit être entré");
        jeton.cancel();
        libérer.countDown();
        build.join(20_000);

        assertTrue(journal.fin != null && !journal.fin.success(),
                "un build annulé échoue");
        assertEquals(BuildEvent.TaskState.UP_TO_DATE, journal.etatDe("racine").state());
        assertEquals(BuildEvent.TaskState.SKIPPED, journal.etatDe("prête").state(),
                "la tâche prête après annulation reçoit une issue, pas le silence");
        assertEquals(2, journal.done.get(), "tout le graphe a une issue");
    }

    /** Une tâche qui marque son contexte « relu du cache ». */
    private static final class TacheDepuisCache implements Task {

        private final String nom;

        TacheDepuisCache(String nom) {
            this.nom = nom;
        }

        @Override
        public String name() {
            return nom;
        }

        @Override
        public List<String> dependencies() {
            return List.of();
        }

        @Override
        public void execute(TaskContext context) {
            context.marquerDepuisCache();
        }
    }
}
