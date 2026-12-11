package jo.forge.engine.exec;

import jo.forge.api.BuildEvent;
import jo.forge.api.FrameType;
import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.SevereErrorMessages;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.tasks.CancellationFlag;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskCancelledException;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskLogger;
import jo.forge.engine.text.Texts;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Exécuteur du graphe de tâches : file de prêtes, parallélisme borné, annulation de
 * bout en bout, statuts et journaux en événements.
 *
 * <p>Différences assumées avec le moteur de référence (revue §3-4) :</p>
 * <ul>
 *   <li>pas de barrière par niveaux : une tâche démarre dès que ses dépendances sont
 *       terminées (constat P-3) ;</li>
 *   <li>parallélisme <em>calculé</em>, plafonné par l'appelant (le moteur de
 *       référence le codait en dur à 2, REF-022) ;</li>
 *   <li>annulation : interruption des threads de tâches + destruction des processus
 *       enfants enregistrés, et l'orchestrateur n'attend que la fin effective de tout
 *       (constat C-1 : chez le moteur de référence, les VM forkées orphelines
 *       continuaient seules) ;</li>
 *   <li>l'échec d'une tâche bloque transitivement ses dépendantes mais laisse finir
 *       les branches indépendantes (parité avec le comportement constaté).</li>
 * </ul>
 */
public final class TaskExecutor {

    /** Au plus 4 tâches en parallèle, même sur machine très dotée (sobriété mémoire). */
    public static final int MAX_HARD_PARALLELISM = 4;

    private final TaskGraph graph;
    private final BuildEvents events;
    private final CancellationFlag cancellation;
    private final UpToDateOracle oracle;
    private final int parallelism;
    private final java.nio.file.Path projectRoot;
    private final Texts texts;

    // Options à la Gradle (protocole 17, D-44) — posées par le serveur AVANT
    // l'exécution (withOptions) : les bancs et les anciens appelants gardent
    // les défauts de Gradle sans rien savoir d'elles.
    /** {@code --rerun-tasks} : ignorer l'oracle d'up-to-date, tout re-exécuter. */
    private volatile boolean rerunTasks;
    /** {@code --continue} : laisser finir les branches indépendantes après
     *  un échec — SANS lui, le défaut de Gradle s'applique : arrêt à la
     *  première tâche fautive. */
    private volatile boolean continueOnFailure;
    /** {@code --dry-run}/{@code -m} : construire le graphe, n'exécuter RIEN. */
    private volatile boolean dryRun;
    /** {@code --tests <filtre>} : ne lancer que les tests correspondants. */
    private volatile String testFilter;
    /** Posé à la première tâche fautive quand {@code --continue} est absent :
     *  plus AUCUNE tâche ne démarre (celles qui courent finissent — Gradle). */
    private final java.util.concurrent.atomic.AtomicBoolean halted =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Crée l'exécuteur (racine de projet : répertoire courant).
     *
     * @param graph         graphe validé à exécuter.
     * @param events        puits d'événements du build (journal, états, progression).
     * @param cancellation  jeton d'annulation partagé (posé à la réception d'un
     *                      CANCEL_BUILD).
     * @param oracle        oracle d'up-to-date (empreintes).
     * @param parallelism   parallélisme demandé (plafonné, minimum 1).
     */
    public TaskExecutor(TaskGraph graph, BuildEvents events, CancellationFlag cancellation,
                        UpToDateOracle oracle, int parallelism) {
        this(graph, events, cancellation, oracle, parallelism, java.nio.file.Path.of("."));
    }

    /**
     * Crée l'exécuteur avec la racine du projet construit (résolution des chemins des
     * tâches).
     *
     * @param graph         graphe validé à exécuter.
     * @param events        puits d'événements du build (journal, états, progression).
     * @param cancellation  jeton d'annulation partagé (posé à la réception d'un
     *                      CANCEL_BUILD).
     * @param oracle        oracle d'up-to-date (empreintes).
     * @param parallelism   parallélisme demandé (plafonné, minimum 1).
     * @param projectRoot   racine du projet, fournie aux tâches par leur contexte.
     */
    public TaskExecutor(TaskGraph graph, BuildEvents events, CancellationFlag cancellation,
                        UpToDateOracle oracle, int parallelism,
                        java.nio.file.Path projectRoot) {
        this(graph, events, cancellation, oracle, parallelism, projectRoot,
                PERIOD_HEARTBEAT_MS);
    }

    /**
     * Crée l'exécuteur dans la LANGUE du build (protocole 8) — la période de
     * pulsation est celle de production (30 s).
     *
     * @param graph        graphe validé à exécuter.
     * @param events       puits d'événements du build.
     * @param cancellation jeton d'annulation partagé.
     * @param oracle       oracle d'up-to-date (empreintes).
     * @param parallelism  parallélisme demandé (plafonné, minimum 1).
     * @param projectRoot  racine du projet construit.
     * @param texts        le catalogue des messages de la langue du build.
     */
    public TaskExecutor(TaskGraph graph, BuildEvents events, CancellationFlag cancellation,
                        UpToDateOracle oracle, int parallelism,
                        java.nio.file.Path projectRoot, Texts texts) {
        this(graph, events, cancellation, oracle, parallelism, projectRoot,
                PERIOD_HEARTBEAT_MS, texts, 0L);
    }

    /**
     * Crée l'exécuteur avec PARENT d'arbre (protocole 12, §10) : les opérations
     * de TÂCHE référencent l'opération de BUILD qui les contient — le serveur,
     * qui émet cette opération racine, lui passe son identifiant ici. La période
     * de pulsation reste celle de production (30 s).
     *
     * @param graph         graphe validé à exécuter.
     * @param events        puits d'événements du build.
     * @param cancellation  jeton d'annulation partagé.
     * @param oracle        oracle d'up-to-date (empreintes).
     * @param parallelism   parallélisme demandé (plafonné, minimum 1).
     * @param projectRoot   racine du projet construit.
     * @param texts         le catalogue des messages de la langue du build.
     * @param idParentBuild identifiant de l'opération de BUILD parente (0 : aucune).
     */
    public TaskExecutor(TaskGraph graph, BuildEvents events, CancellationFlag cancellation,
                        UpToDateOracle oracle, int parallelism,
                        java.nio.file.Path projectRoot, Texts texts,
                        long idParentBuild) {
        this(graph, events, cancellation, oracle, parallelism, projectRoot,
                PERIOD_HEARTBEAT_MS, texts, idParentBuild);
    }

    /**
     * Pose les OPTIONS à la Gradle du build (protocole 17, D-44) — la forme
     * fluide épargne aux bancs et aux appelants historiques la signature
     * complète : sans appel, les DÉFAUTS de Gradle s'appliquent (tout
     * exécuter selon l'oracle, arrêter à la première tâche fautive, pas de
     * simulation, rien d'exclu, tous les tests).
     *
     * @param options les options du build ({@code BuildOptions} de l'api —
     *                jamais nul : le serveur les reçoit de la coquille).
     * @return l'exécuteur lui-même (chaînage).
     */
    public TaskExecutor withOptions(jo.forge.api.BuildOptions options) {
        this.rerunTasks = options.rerunTasks();
        this.continueOnFailure = options.continueOnFailure();
        this.dryRun = options.dryRun();
        this.testFilter = options.testFilter();
        return this;
    }

    /**
     * Crée l'exécuteur avec période de pulsation explicite (tests : une période
     * courte rend la pulsation observable sans attendre 30 s).
     *
     * @param graph             graphe validé à exécuter.
     * @param events            puits d'événements du build.
     * @param cancellation      jeton d'annulation partagé.
     * @param oracle            oracle d'up-to-date (empreintes).
     * @param parallelism       parallélisme demandé (plafonné, minimum 1).
     * @param projectRoot       racine du projet construit.
     * @param périodePulsationMs période de la pulsation des tâches longues (D-17).
     */
    TaskExecutor(TaskGraph graph, BuildEvents events, CancellationFlag cancellation,
                 UpToDateOracle oracle, int parallelism,
                 java.nio.file.Path projectRoot, long periodHeartbeatMs) {
        this(graph, events, cancellation, oracle, parallelism, projectRoot,
                periodHeartbeatMs, Texts.FRENCH);
    }

    /**
     * Crée l'exécuteur complet : période de pulsation explicite (tests) et
     * catalogue des messages de la langue du build (protocole 8).
     *
     * @param graph             graphe validé à exécuter.
     * @param events            puits d'événements du build.
     * @param cancellation      jeton d'annulation partagé.
     * @param oracle            oracle d'up-to-date (empreintes).
     * @param parallelism       parallélisme demandé (plafonné, minimum 1).
     * @param projectRoot       racine du projet construit.
     * @param periodHeartbeatMs période de la pulsation des tâches longues (D-17).
     * @param texts             le catalogue des messages de la langue du build.
     */
    TaskExecutor(TaskGraph graph, BuildEvents events, CancellationFlag cancellation,
                 UpToDateOracle oracle, int parallelism,
                 java.nio.file.Path projectRoot, long periodHeartbeatMs, Texts texts) {
        this(graph, events, cancellation, oracle, parallelism, projectRoot,
                periodHeartbeatMs, texts, 0L);
    }

    /**
     * Crée l'exécuteur complet avec PARENT d'arbre (protocole 12, §10) : les
     * opérations de TÂCHE référencent l'opération de BUILD qui les contient —
     * une coquille récente affiche « Build › tâche › … » ; le serveur, qui
     * émet l'opération de build, lui passe son identifiant ici. 0 : sans
     * parent (exécutions hors serveur — les tâches sont alors des racines).
     *
     * @param graph             graphe validé à exécuter.
     * @param events            puits d'événements du build.
     * @param cancellation      jeton d'annulation partagé.
     * @param oracle            oracle d'up-to-date (empreintes).
     * @param parallelism       parallélisme demandé (plafonné, minimum 1).
     * @param projectRoot       racine du projet construit.
     * @param periodHeartbeatMs période de la pulsation des tâches longues (D-17).
     * @param texts             le catalogue des messages de la langue du build.
     * @param idParentBuild     identifiant de l'opération de BUILD parente (0 : aucune).
     */
    TaskExecutor(TaskGraph graph, BuildEvents events, CancellationFlag cancellation,
                 UpToDateOracle oracle, int parallelism,
                 java.nio.file.Path projectRoot, long periodHeartbeatMs, Texts texts,
                 long idParentBuild) {
        this.graph = graph;
        this.events = events;
        this.cancellation = cancellation;
        this.oracle = oracle == null ? UpToDateOracle.ALWAYS_RUN : oracle;
        this.parallelism = Math.max(1, Math.min(parallelism, MAX_HARD_PARALLELISM));
        this.projectRoot = java.util.Objects.requireNonNull(projectRoot, "projectRoot");
        this.periodHeartbeatMs = Math.max(1, periodHeartbeatMs);
        this.texts = java.util.Objects.requireNonNull(texts, "texts");
        this.idParentBuild = idParentBuild;
    }

    /** Période de la pulsation des tâches longues (décision D-17), en millisecondes. */
    static final long PERIOD_HEARTBEAT_MS = 30000;

    /** Le moniteur de l'émission de progression (voir {@link #emitProgress}). */
    private final Object progressLock = new Object();

    /**
     * Période de la PROGRESSION continue des tâches (constat B8, §10) : le
     * message posé par {@code context.progress()} part sur le canal au plus
     * toutes les 250 ms — la pulsation de 30 s reste le SIGNE DE VIE, la
     * progression devient CONTINUE. Un message qui arrive plus vite est
     * retardé au prochain battement ; le DERNIER part toujours avant l'issue.
     */
    static final long PERIOD_PROGRESS_MS = 250;

    /** Période effective de la pulsation (30 s, raccourcie par les tests). */
    private final long periodHeartbeatMs;

    /**
     * L'opération de BUILD parente de toutes les opérations de tâche (protocole
     * 12) : 0 quand l'exécuteur tourne hors serveur (les tâches sont racines).
     */
    private final long idParentBuild;

    /**
     * Opérations de tâche OUVERTES (protocole 12) : nom → identifiant. Ferme
     * proprement (règle 1 : tout début a une issue) l'opération d'une tâche
     * écroulée HORS zone protégée — le contexte y est perdu, le nom reste.
     */
    private final Map<String, Long> operationsOpen =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Exécute le graphe entier et produit le résultat du build.
     *
     * <p>Ne retourne jamais en exception : tout échec (tâche, annulation, échéance)
     * est reflété dans le {@link BuildResult} avec la tâche fautive et un message
     * lisible — le canal d'événements a déjà tout raconté.</p>
     *
     * @return le résultat du build.
     */
    public BuildResult execute() {
        return execute(null);
    }

    /**
     * L'exécution avec CROCHET D'AVANT-FIN (chantier 8, D-43) : [avantLaFin]
     * tourne APRÈS les tâches (réussies, échouées ou annulées — le graphe a
     * vécu) mais AVANT que la trame de fin ne soit mise en file. C'est là que
     * la ré-émission du modèle d'espace de travail se pose : le client qui
     * voit le verdict relit un fichier DÉJÀ écrit — jamais une écriture en
     * course (la course cassait le nettoyage des projets de test sur la CI,
     * run v0.4.11 du 2026-12-08 : « Failed to delete temp directory … .forge »).
     *
     * <p>Le crochet ne doit JAMAIS jeter (l'appelant l'enferme lui-même) : la
     * trame de fin reste la dernière parole du build.</p>
     *
     * @param avantLaFin le crochet post-tâches, pré-fin (null : aucun).
     * @return le résultat du build.
     */
    public BuildResult execute(Runnable avantLaFin) {
        String buildId = events.buildId();
        long start = System.currentTimeMillis();
        // ConcurrentHashMap OBLIGATOIRE : les terminaisons de tâches (et donc les
        // décréments) se produisent en parallèle sur le pool — un HashMap simple se
        // corromprait (double soumission ou tâche jamais soumise, selon la course).
        Map<String, Integer> remaining = new java.util.concurrent.ConcurrentHashMap<>();
        // dependants : construit ici, uniquement LU ensuite (publication sûre par la
        // création des threads du pool).
        Map<String, List<String>> dependents = new HashMap<>();
        // Noms des tâches déjà terminées (idempotence de terminer, filet de sécurité).
        Set<String> finished = java.util.concurrent.ConcurrentHashMap.newKeySet();
        for (Task task : graph.allTasks()) {
            remaining.put(task.name(), task.dependencies().size());
            for (String dependency : task.dependencies()) {
                dependents.computeIfAbsent(dependency, k -> new ArrayList<>())
                        .add(task.name());
            }
        }

        ExecutorService pool = Executors.newFixedThreadPool(parallelism,
                runnable -> {
                    Thread thread = new Thread(runnable, "forge-tache");
                    thread.setDaemon(true);
                    return thread;
                });
        Phaser inProgress = new Phaser(1); // Le thread orchestrateur compte pour un.
        AtomicInteger finishedCount = new AtomicInteger();
        AtomicInteger blockable = new AtomicInteger(); // Sautées par blocage transitif.
        // Constat B-1 : les tâches bloquées transitivement peuvent être atteintes par
        // PLUSIEURS chemins d'échec (un losange dont les deux branches échouent) — sans
        // garde, elles étaient comptées et notifiées une fois PAR chemin : événements
        // SKIPPED en double, décompte final faux, progression au-delà du total et coût
        // potentiellement exponentiel de la cascade sur les graphes denses.
        Set<String> blocked = java.util.concurrent.ConcurrentHashMap.newKeySet();
        CounterIssues issues = new CounterIssues();

        // Pulsation (D-17) : les tâches EN COURS d'exécution sont inscrites ici
        // (nom → contexte + début) ; le chien de garde ci-dessous émet, au plus toutes
        // les 30 s, une pulsation par tâche inscrite — une tâche longue n'est jamais
        // muette, et son dernier message de progression voyage avec.
        Map<String, TaskPulsed> tasksInProgress =
                new java.util.concurrent.ConcurrentHashMap<>();
        java.util.concurrent.ScheduledExecutorService heartbeat =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                        runnable -> {
                            Thread thread = new Thread(runnable, "forge-pulsation");
                            thread.setDaemon(true);
                            return thread;
                        });
        java.util.concurrent.ScheduledFuture<?> heartbeatHandle = heartbeat.scheduleAtFixedRate(
                () -> {
                    long now = System.currentTimeMillis();
                    for (Map.Entry<String, TaskPulsed> registration
                            : tasksInProgress.entrySet()) {
                        TaskPulsed pulsed = registration.getValue();
                        try {
                            events.heartbeat(registration.getKey(),
                                    pulsed.context().messageProgress(),
                                    now - pulsed.start());
                        } catch (Throwable sinkInFailure) {
                            // Le puits d'événements est en panne : la pulsation est un
                            // confort, jamais une obligation — le build continue.
                        }
                    }
                },
                periodHeartbeatMs, periodHeartbeatMs,
                java.util.concurrent.TimeUnit.MILLISECONDS);

        // Racines : déterminées AVANT tout démarrage du pool, depuis les dépendances
        // STATIQUES — jamais depuis la carte « restantes » (mutée en parallèle par les
        // terminaisons) : une racine rapide pourrait décrémenter une tâche à zéro
        // pendant le balayage et provoquer une double soumission (course réelle,
        // corrigée à l'étape 9).
        List<Task> roots = graph.allTasks().stream()
                .filter(task -> task.dependencies().isEmpty()).toList();
        try {
            for (Task task : roots) {
                submit(task, pool, inProgress, remaining, dependents, finishedCount,
                        blockable, finished, blocked, issues, tasksInProgress);
            }
            // Attendre la fin de toutes les soumissions (et des cascades).
            inProgress.arriveAndAwaitAdvance();
            // Filet final (constat B-2) : toute tâche restée sans issue — la course
            // « annulation posée entre le succès d'une dépendance et la soumission du
            // dépendant » est la seule fenêtre connue — est dite NON LANCÉE : aucune
            // tâche ne reste « en attente » à jamais dans la comptabilité, et le
            // décompte final couvre tout le graphe.
            // Réforme D-44 (sémantique Gradle, constatée sur builds réels) : les
            // tâches JAMAIS LANCÉES ne s'affichent pas et ne comptent pas —
            // Gradle ne montre que ce qui a tourné ; l'écroulement du canal et
            // la trace restent complets par ailleurs.
            for (Task task : graph.allTasks()) {
                if (finished.contains(task.name())
                        || !blocked.add(task.name())) {
                    continue;
                }
                blockable.incrementAndGet();
            }
            if (blockable.get() > 0) {
                emitProgress(graph.size(), finishedCount, blockable);
            }
        } finally {
            heartbeatHandle.cancel(false);
            heartbeat.shutdownNow();
            pool.shutdownNow();
        }

        // Le crochet d'avant-fin : les faits post-tâches (la ré-émission du
        // modèle d'espace de travail) sont posés AVANT la trame de fin — le
        // client qui voit le verdict relit un fichier déjà écrit, jamais une
        // écriture en course.
        if (avantLaFin != null) {
            avantLaFin.run();
        }

        boolean cancelled = cancellation.isCancelled();
        boolean success = !cancelled
                && finishedCount.get() + blockable.get() == graph.size()
                && events.lastFailure() == null;
        String taskFaulty = events.lastFailure();
        // R3 (constat L-4) : le message de synthèse ne RÉPÈTE plus le verdict —
        // la nature de la fin (réussite, échec, annulation) vit dans les champs
        // TYPÉS (success, failedTask, cancelled), la ligne de verdict la compose
        // une seule fois, le message porte le décompte seul.
        String message = issues.summary(texts);
        events.buildFinished(new BuildEvent.BuildFinished(buildId,
                System.currentTimeMillis(), success, taskFaulty,
                System.currentTimeMillis() - start, message, cancelled));
        return new BuildResult(successBuild(cancelled, success), taskFaulty,
                System.currentTimeMillis() - start, cancelled);
    }

    private boolean successBuild(boolean cancelled, boolean success) {
        return success && !cancelled;
    }

    /**
     * Soumet une tâche au pool ; à sa fin, décrémente ses dépendants et soumet les
     * prêts (ou les marque bloqués si elle a échoué/été annulée).
     *
     * <p>Filet de sécurité : tout throwable sorti de l'exécution d'une tâche (erreur
     * grave avant le corps protégé, puits d'événements en panne…) est converti en
     * échec PROPRE de la tâche — jamais en mort silencieuse dans le {@link Future}.
     * Sans ce filet, le comptage se rompt et un sous-graphe entier disparaît sans
     * diagnostic (flocons constatés en CI : tâches « jamais soumises », build
     * prématurément terminé sans tâche fautive).</p>
     */
    private void submit(Task task, ExecutorService pool, Phaser inProgress,
                           Map<String, Integer> remaining,
                           Map<String, List<String>> dependents,
                           AtomicInteger finishedCount, AtomicInteger blockable,
                           Set<String> finished, Set<String> blocked,
                           CounterIssues issues,
                           Map<String, TaskPulsed> tasksInProgress) {
        inProgress.register();
        pool.submit(() -> {
            try {
                execute(task, remaining, dependents, pool, inProgress, finishedCount,
                        blockable, finished, blocked, issues, tasksInProgress);
            } catch (Throwable leak) {
                failureUnexpected(task, leak, remaining, dependents, pool, inProgress,
                        finishedCount, blockable, finished, blocked, issues, tasksInProgress);
            } finally {
                inProgress.arriveAndDeregister();
            }
        });
    }

    /**
     * Dernier recours : une tâche dont l'exécution s'est écroulée hors des zones
     * protégées échoue PROPREMENT — état FAILED, tâche fautive enregistrée,
     * dépendants bloqués, comptage exact.
     */
    private void failureUnexpected(Task task, Throwable leak, Map<String, Integer> remaining,
                              Map<String, List<String>> dependents, ExecutorService pool,
                              Phaser inProgress, AtomicInteger finishedCount,
                              AtomicInteger blockable, Set<String> finished,
                              Set<String> blocked, CounterIssues issues,
                              Map<String, TaskPulsed> tasksInProgress) {
        String cause = leak.getMessage() == null
                ? leak.getClass().getSimpleName() : leak.getMessage();
        List<String> stack = stackOf(texts, leak);
        issues.count(BuildEvent.TaskState.FAILED);
        try {
            events.taskFailed(task.name());
            events.failureStack(task.name(), stack);
            events.taskState(new BuildEvent.TaskStateEvent(events.buildId(),
                    System.currentTimeMillis(), task.name(),
                    BuildEvent.TaskState.FAILED, 0));
            events.log(BuildEvent.LogEvent.LogLevel.ERROR,
                    texts.uncaughtError(task.name(), leak.getClass().getSimpleName(),
                            cause));
        } catch (Throwable sinkInFailure) {
            // Le puits d'événements est lui-même écroulé : la comptabilité ci-dessous
            // reste notre seule obligation.
        }
        // Protocole 12 : l'opération de tâche ouverte au moment de l'écroulement
        // est close (règle 1 — tout début a une issue, même ici) ; le contexte est
        // perdu hors zone protégée, la table des opérations ouvertes tient le nom.
        Long operationOrphan = operationsOpen.remove(task.name());
        if (operationOrphan != null) {
            try {
                events.operation(new BuildEvent.OperationFinished(events.buildId(),
                        System.currentTimeMillis(), operationOrphan,
                        BuildEvent.OperationOutcome.FAILED, 0, cause));
            } catch (Throwable sinkInFailure) {
                // L'arbre est un confort : jamais une obligation.
            }
        }
        finish(task, remaining, dependents, pool, inProgress, finishedCount, blockable,
                finished, blocked, issues, tasksInProgress, false);
    }

    /**
     * Exécute une tâche puis propage l'effet à ses dépendants.
     */
    private void execute(Task task, Map<String, Integer> remaining,
                             Map<String, List<String>> dependents, ExecutorService pool,
                             Phaser inProgress, AtomicInteger finishedCount,
                             AtomicInteger blockable, Set<String> finished,
                             Set<String> blocked, CounterIssues issues,
                             Map<String, TaskPulsed> tasksInProgress) {
        String buildId = events.buildId();
        // Annulation posée avant le tour de cette tâche — ou ARRÊT à la
        // première tâche fautive (le défaut de Gradle, D-44 : sans
        // --continue, plus AUCUNE tâche ne démarre) : non lancée, sans
        // événement ni compte (réforme D-44 : Gradle n'affiche que ce qui a
        // tourné ; la comptabilité interne suit son cours).
        if (cancellation.isCancelled() || halted.get()) {
            finish(task, remaining, dependents, pool, inProgress, finishedCount, blockable,
                    finished, blocked, issues, tasksInProgress, false);
            return;
        }

        // --dry-run (protocole 17, D-44) : le graphe est construit, RIEN ne
        // s'exécute — chaque tâche est dite SAUTÉE (l'oracle lui-même ne
        // s'exécute pas : Gradle ne le consulte pas en simulation), le
        // verdict est la réussite.
        if (dryRun) {
            issues.count(BuildEvent.TaskState.SKIPPED);
            events.taskState(new BuildEvent.TaskStateEvent(buildId,
                    System.currentTimeMillis(), task.name(),
                    BuildEvent.TaskState.SKIPPED, 0));
            finish(task, remaining, dependents, pool, inProgress, finishedCount, blockable,
                    finished, blocked, issues, tasksInProgress, true);
            return;
        }

        // Oracle d'up-to-date (constat §5) : rien à faire si les entrées n'ont
        // pas changé — et la RAISON de la décision se dit en INFO, comme
        // Gradle (« Task ':x' is not up-to-date because: … »). --rerun-tasks
        // (protocole 17, D-44) ignore l'oracle : tout re-exécute.
        UpToDateOracle.Decision decision = rerunTasks ? null
                : oracle.decisionOf(task);
        if (decision != null && decision.upToDate()) {
            issues.count(BuildEvent.TaskState.UP_TO_DATE);
            events.taskState(new BuildEvent.TaskStateEvent(buildId,
                    System.currentTimeMillis(), task.name(),
                    BuildEvent.TaskState.UP_TO_DATE, 0));
            // La raison d'être À JOUR aussi se dit (E.5 : la ligne suit
            // l'en-tête, indentée — tamponnée puis vidée, comme une tâche qui
            // tourne).
            ContextTask contextUpToDate = new ContextTask(task, events,
                    cancellation, projectRoot);
            contextUpToDate.logger().info(texts.reasonUpToDate());
            contextUpToDate.flush();
            finish(task, remaining, dependents, pool, inProgress, finishedCount, blockable,
                    finished, blocked, issues, tasksInProgress, true);
            return;
        }

        long start = System.currentTimeMillis();
        // L'émission STARTED et l'inscription au jeton vivent DANS la zone protégée :
        // une erreur grave (mémoire saturée au moment de la construction de
        // l'événement, puits en panne) est convertie en échec propre, pas en perte
        // silencieuse de la tâche.
        ContextTask context = new ContextTask(task, events, cancellation, projectRoot);
        tasksInProgress.put(task.name(), new TaskPulsed(context, start));
        try {
            events.taskState(new BuildEvent.TaskStateEvent(buildId,
                    System.currentTimeMillis(), task.name(),
                    BuildEvent.TaskState.STARTED, 0));
            // Constat §5 : la raison de l'exécution, PREMIÈRE ligne de la tâche —
            // tamponnée, elle paraîtra sous l'en-tête unique (E.5).
            context.logger().info(rerunTasks ? texts.reasonRerun()
                    : texts.reasonRun(decision.cause(), decision.detail()));
            // Inscription pour l'interruption immédiate à l'annulation (décision D-08).
            cancellation.registerCurrent();
            // Protocole 12 (§10) : la tâche rejoint l'ARBRE D'OPÉRATIONS — son
            // identifiant devient le parent des sous-opérations qu'elle émet
            // (résolution, téléchargements) ; l'issue est garantie sur CHAQUE
            // chemin de sortie ci-dessous.
            context.startOperation();
            task.execute(context);
            if (cancellation.isCancelled()) {
                // Réussie mais annulation demandée pendant l'exécution : annulée.
                throw new TaskCancelledException("annulation pendant l'exécution");
            }
            oracle.recordSuccess(task);
            BuildEvent.TaskState stateFinal = context.sinceCache()
                    ? BuildEvent.TaskState.FROM_CACHE
                    : context.noSource()
                            ? BuildEvent.TaskState.NO_SOURCE
                            : BuildEvent.TaskState.SUCCEEDED;
            issues.count(stateFinal);
            events.taskCounters(task.name(), context.counters());
            events.taskState(new BuildEvent.TaskStateEvent(buildId,
                    System.currentTimeMillis(), task.name(), stateFinal,
                    System.currentTimeMillis() - start));
            context.finishOperation(context.sinceCache()
                    ? BuildEvent.OperationOutcome.FROM_CACHE
                    : BuildEvent.OperationOutcome.SUCCESS,
                    System.currentTimeMillis() - start, "");
            // Constat §3 : les lignes de la tâche suivent son en-tête unique.
            context.flush();
            finish(task, remaining, dependents, pool, inProgress, finishedCount, blockable,
                    finished, blocked, issues, tasksInProgress, true);
        } catch (TaskCancelledException cancellation) {
            issues.count(BuildEvent.TaskState.FAILED);
            events.taskCounters(task.name(), context.counters());
            events.taskState(new BuildEvent.TaskStateEvent(buildId,
                    System.currentTimeMillis(), task.name(),
                    BuildEvent.TaskState.FAILED, System.currentTimeMillis() - start, true));
            events.log(BuildEvent.LogEvent.LogLevel.INFO,
                    texts.taskCancelled(task.name()));
            context.finishOperation(BuildEvent.OperationOutcome.CANCELLED,
                    System.currentTimeMillis() - start, "");
            context.flush();
            finish(task, remaining, dependents, pool, inProgress, finishedCount, blockable,
                    finished, blocked, issues, tasksInProgress, false);
        } catch (Exception failure) {
            String cause = failure.getMessage() == null
                    ? failure.getClass().getSimpleName() : failure.getMessage();
            List<String> stack = stackOf(texts, failure);
            issues.count(BuildEvent.TaskState.FAILED);
            events.taskCounters(task.name(), context.counters());
            events.taskFailed(task.name());
            events.failureStack(task.name(), stack);
            events.taskState(new BuildEvent.TaskStateEvent(buildId,
                    System.currentTimeMillis(), task.name(),
                    BuildEvent.TaskState.FAILED, System.currentTimeMillis() - start));
            events.log(BuildEvent.LogEvent.LogLevel.ERROR,
                    texts.taskFailed(task.name(), cause));
            context.finishOperation(BuildEvent.OperationOutcome.FAILED,
                    System.currentTimeMillis() - start, cause);
            context.flush();
            finish(task, remaining, dependents, pool, inProgress, finishedCount, blockable,
                    finished, blocked, issues, tasksInProgress, false);
        } catch (java.lang.Error errorSevere) {
            // Un Error ne doit JAMAIS rompre le comptage silencieusement : la tâche
            // échoue proprement, la cause est journalisée ET diagnostiquée, le build
            // se termine avec un message honnête — la mémoire n'est qu'UNE cause
            // possible (correctif v0.2.6 : un LinkageError n'est pas un manque de
            // mémoire ; le crash ECJ sur ART s'affichait sous un faux diagnostic et
            // le rapport n'avait aucun diagnostic structuré).
            String message = SevereErrorMessages.messageFor(texts, errorSevere, task.name());
            List<String> stack = stackOf(texts, errorSevere);
            issues.count(BuildEvent.TaskState.FAILED);
            events.taskCounters(task.name(), context.counters());
            events.taskFailed(task.name());
            events.failureStack(task.name(), stack);
            events.taskState(new BuildEvent.TaskStateEvent(buildId,
                    System.currentTimeMillis(), task.name(),
                    BuildEvent.TaskState.FAILED, System.currentTimeMillis() - start));
            context.finishOperation(BuildEvent.OperationOutcome.FAILED,
                    System.currentTimeMillis() - start, message);
            events.log(BuildEvent.LogEvent.LogLevel.ERROR, message);
            events.diagnostic(Diagnostic.error(task.name(), message));
            finish(task, remaining, dependents, pool, inProgress, finishedCount, blockable,
                    finished, blocked, issues, tasksInProgress, false);
        } finally {
            tasksInProgress.remove(task.name());
            cancellation.unregisterCurrent();
        }
    }

    /**
     * Marque une tâche terminée et débloque (ou bloque transitivement) ses dépendants.
     *
     * <p>Idempotente : un même nom de tâche n'est compté et ne décrémente ses
     * dépendants qu'une seule fois, quels que soient les chemins d'erreur
     * parcourus (filet de sécurité compris).</p>
     */
    private void finish(Task task, Map<String, Integer> remaining,
                          Map<String, List<String>> dependents, ExecutorService pool,
                          Phaser inProgress, AtomicInteger finishedCount,
                          AtomicInteger blockable, Set<String> finished,
                          Set<String> blocked, CounterIssues issues,
                          Map<String, TaskPulsed> tasksInProgress,
                          boolean succeeded) {
        if (!finished.add(task.name())) {
            return; // Déjà terminée (double passage d'un chemin d'erreur) : ignorer.
        }
        // Arrêt à la première tâche fautive (le DÉFAUT de Gradle, D-44) :
        // --continue seul relève l'arrêt. Les tâches qui COURENT finissent —
        // c'est l'exécuteur qui refuse d'en démarrer une nouvelle.
        if (!succeeded && !continueOnFailure) {
            halted.set(true);
        }
        finishedCount.incrementAndGet();
        emitProgress(graph.size(), finishedCount, blockable);
        for (String dependent : dependents.getOrDefault(task.name(), List.of())) {
            if (!succeeded) {
                // Échec ou annulation : les dépendants sont bloqués transitivement —
                // UNE seule fois chacun, quel que soit le nombre de chemins d'échec
                // qui les atteignent (garde du constat B-1). Réforme D-44 : non
                // LANCÉES — sans événement ni compte (Gradle n'affiche que ce
                // qui a tourné) ; la comptabilité interne (progression,
                // terminaison) suit son cours.
                if (blocked.add(dependent)) {
                    blockable.incrementAndGet();
                    // Cascade : les dépendants du dépendant sont bloqués aussi.
                    finishBlocked(dependent, dependents, blockable, issues, blocked);
                }
                continue;
            }
            int left = remaining.merge(dependent, -1, Integer::sum);
            if (left == 0) {
                if (cancellation.isCancelled()) {
                    // Constat B-2 : la tâche est prête mais l'annulation est
                    // posée — ni soumise (correct) ni laissée muette : la
                    // COMPTABILITÉ la ferme (le graphe se termine), sans
                    // événement ni compte (réforme D-44).
                    if (blocked.add(dependent)) {
                        blockable.incrementAndGet();
                        emitProgress(graph.size(), finishedCount, blockable);
                    }
                } else if (halted.get()) {
                    // Arrêt posé : la tâche prête ne démarre pas — la
                    // COMPTABILITÉ la ferme (comme l'annulation, B-2).
                    if (blocked.add(dependent)) {
                        blockable.incrementAndGet();
                        emitProgress(graph.size(), finishedCount, blockable);
                    }
                } else {
                    submit(graph.task(dependent), pool, inProgress, remaining,
                            dependents, finishedCount, blockable, finished, blocked,
                            issues, tasksInProgress);
                }
            }
        }
    }

    /**
     * Marque bloquées (transitivement) les tâches qui dépendent d'une tâche bloquée.
     */
    /**
     * L'émission de progression sous VERREU : le compte (terminé + bloqué)
     * se lit d'un seul geste ET part sur le canal DANS l'ordre. Le compte ne
     * fait que croître (deux atomiques monotones), mais sa LECTURE en deux
     * temps et son ENVOI depuis des fils concurrents pouvaient s'entrelacer
     * À L'ENVERS — la course de la CI du 2026-12-11 (course 232) : un
     * événement done=1 rendu APRÈS un done ≥ 2, l'audit client « la
     * progression ne recule jamais » est tombé.
     *
     * @param total    le nombre total de tâches du graphe.
     * @param finishedCount le compte des tâches terminées (croissant).
     * @param blockable     le compte des tâches fermées sans tourner (croissant).
     */
    private void emitProgress(int total, AtomicInteger finishedCount,
            AtomicInteger blockable) {
        synchronized (progressLock) {
            events.progress(total, finishedCount.get() + blockable.get());
        }
    }

    private static void finishBlocked(String name, Map<String, List<String>> dependents,
                                 AtomicInteger blockable, CounterIssues issues,
                                 Set<String> blocked) {
        for (String dependent : dependents.getOrDefault(name, List.of())) {
            // Garde B-1 : chaque tâche bloquée est comptée une seule fois,
            // même si plusieurs branches échouées y convergent.
            if (!blocked.add(dependent)) {
                continue;
            }
            blockable.incrementAndGet();
            finishBlocked(dependent, dependents, blockable, issues, blocked);
        }
    }

    /** Résultat d'un build exécuté. */
    public record BuildResult(boolean success, String failedTask, long durationMs,
                              boolean cancelled) {
    }

    /**
     * Lignes de pile d'une défaillance (R2) : l'exception, ses cadres, puis ses
     * causes chaînées — l'équivalent textuel du {@code --stacktrace}. La boucle
     * des causes est bornée par un garde d'identité (une cause circulaire ne
     * boucle pas). Les préfixes suivent la LANGUE du build (protocole 8).
     *
     * @param texts  le catalogue de la langue du build.
     * @param failure l'exception échappée.
     * @return les lignes, de la première à la cause racine.
     */
    private static List<String> stackOf(Texts texts, Throwable failure) {
        List<String> lines = new ArrayList<>();
        java.util.Set<Throwable> views = java.util.Collections.newSetFromMap(
                new java.util.IdentityHashMap<>());
        boolean first = true;
        for (Throwable current = failure; current != null && views.add(current);
                current = current.getCause()) {
            lines.add((first ? "" : texts.stackCausedBy())
                    + current.getClass().getName()
                    + (current.getMessage() == null ? "" : " : " + current.getMessage()));
            first = false;
            for (StackTraceElement frame : current.getStackTrace()) {
                lines.add(texts.stackFrameAt(String.valueOf(frame)));
            }
        }
        return lines;
    }

    /** Puits des événements d'un build (tamponnés au nom de la tâche courante). */
    public interface BuildEvents {

        /**
         * Identifiant du build en cours.
         *
         * @return l'identifiant.
         */
        String buildId();

        /**
         * Émet un état de tâche.
         *
         * @param event l'état.
         */
        void taskState(BuildEvent.TaskStateEvent event);

        /**
         * Émet une entrée de journal.
         *
         * @param level   niveau.
         * @param message texte.
         */
        void log(BuildEvent.LogEvent.LogLevel level, String message);

        /**
         * Émet une progression globale.
         *
         * @param total tâches du graphe.
         * @param done  tâches terminées.
         */
        void progress(int total, int done);

        /**
         * Émet la fin du build.
         *
         * @param finished l'événement de fin.
         */
        void buildFinished(BuildEvent.BuildFinished finished);

        /**
         * Nom de la première tâche échouée du build (null si aucune).
         *
         * @return le nom, ou null.
         */
        String lastFailure();

        /**
         * Enregistre une tâche échouée (première seulement).
         *
         * @param taskName nom de la tâche.
         */
        void taskFailed(String taskName);

        /**
         * Émet un diagnostic structuré (erreur localisée, avertissement) — distinct du
         * journal texte. Implémentation par défaut : ignore (tests sans diagnostics).
         *
         * @param diagnostic le diagnostic.
         */
        default void diagnostic(jo.forge.engine.diag.Diagnostic diagnostic) {
        }

        /**
         * Émet un événement de téléchargement (progression d'une dépendance).
         * Implémentation par défaut : ignore (tests sans réseau).
         *
         * @param événement la progression du téléchargement.
         */
        default void download(BuildEvent.DownloadEvent event) {
        }

        /**
         * Émet une pulsation de tâche longue (D-17) : la tâche nommée est EN COURS
         * d'exécution depuis {@code elapsedMs}, avec son dernier message de
         * progression. Implémentation par défaut : ignore (tests sans exécuteur).
         *
         * @param taskName  nom de la tâche en cours.
         * @param message   dernier message de progression (peut être vide).
         * @param elapsedMs temps écoulé depuis le début de la tâche.
         */
        default void heartbeat(String taskName, String message, long elapsedMs) {
        }

        /**
         * Émet un événement de l'ARBRE D'OPÉRATIONS (protocole 12, §10 — constats
         * B7-B8) : début, progression cadencée ou issue d'une opération (tâche,
         * résolution, téléchargement). Le serveur ne les fait passer sur le canal
         * qu'après négociation du protocole 12 ; une coquille plus ancienne n'en
         * reçoit AUCUN. Implémentation par défaut : ignore (tests sans canal).
         *
         * @param operation l'événement d'opération.
         */
        default void operation(BuildEvent.OperationEvent operation) {
        }

        /**
         * Pile d'exception d'une tâche échouée (R2, constat L-2) : l'équivalent du
         * {@code --stacktrace} de Gradle — chaque ligne part au niveau DEBUG
         * (console détaillée) et la pile entière rejoint la trace JSON (post-mortem
         * complet, même sur une console silencieuse). Implémentation par défaut :
         * ignore (tests sans canal de pile).
         *
         * @param taskName nom de la tâche échouée.
         * @param stack    les lignes de la pile (exception, cadres, causes chaînées).
         */
        default void failureStack(String taskName, List<String> stack) {
        }

        /**
         * Compteurs d'une tâche terminée (chantier 0, banc de performances) : les
         * mesures posées par la tâche via {@link TaskContext#counter} rejoignent
         * la TRACE JSON — ils ne traversent pas le protocole. Émis AVANT l'état
         * final, sur chaque chemin de sortie de l'exécution (réussite, annulation,
         * échec) ; une tâche À JOUR n'en émet aucun (elle n'a rien fait).
         * Implémentation par défaut : ignore (tests sans trace).
         *
         * @param taskName nom de la tâche.
         * @param counters les compteurs posés (copie, jamais nulle).
         */
        default void taskCounters(String taskName, Map<String, Long> counters) {
        }
    }

    /** Une tâche inscrite à la pulsation : son contexte et son début. */
    private record TaskPulsed(ContextTask context, long start) {
    }

    /**
     * Comptage des issues par état terminal — le décompte final du build, à la
     * manière du « N actionable tasks : X executed, Y up-to-date » du moteur de
     * référence : les sautées et les SANS SOURCE ne sont pas actionnables, elles
     * n'entrent pas dans le compte des tâches utiles.
     */
    static final class CounterIssues {

        private final java.util.Map<BuildEvent.TaskState, Integer> issues =
                new java.util.concurrent.ConcurrentHashMap<>();

        /** Compte une issue (thread-safe). */
        void count(BuildEvent.TaskState state) {
            issues.merge(state, 1, Integer::sum);
        }

        /**
         * Le résumé lisible du décompte (ex. {@code 24 tâches : 5 exécutées,
         * 12 à jour, 2 du cache, 5 sautées}) — composé dans la LANGUE du build
         * (protocole 8 : le texte vit dans le catalogue, le compte ici).
         */
        String summary(Texts texts) {
            return texts.summaryCounts(
                    issues.getOrDefault(BuildEvent.TaskState.SUCCEEDED, 0),
                    issues.getOrDefault(BuildEvent.TaskState.UP_TO_DATE, 0),
                    issues.getOrDefault(BuildEvent.TaskState.FROM_CACHE, 0),
                    issues.getOrDefault(BuildEvent.TaskState.FAILED, 0),
                    issues.getOrDefault(BuildEvent.TaskState.SKIPPED, 0),
                    issues.getOrDefault(BuildEvent.TaskState.NO_SOURCE, 0));
        }
    }

    /** Contexte d'exécution donné aux tâches (journal tamponné au nom de la tâche). */
    private final class ContextTask implements TaskContext {

        private final Task task;
        private final BuildEvents events;
        private final CancellationFlag cancellation;
        private final java.nio.file.Path projectRoot;

        /** La langue du build (protocole 8) — le catalogue des messages. */
        private final Texts texts;

        /**
         * {@code --tests <filtre>} (protocole 17, D-44) : le filtre du build,
         * lu de l'exécuteur — nul = tous les tests.
         */
        @Override
        public String testFilter() {
            return TaskExecutor.this.testFilter;
        }

        /** Posé par {@link #markSinceCache()} pendant l'exécution de la tâche. */
        private volatile boolean sinceCache;

        /** Posé par {@link #markNoSource()} pendant l'exécution de la tâche. */
        private volatile boolean noSource;

        /**
         * Identifiant de l'opération de TÂCHE dans l'arbre (protocole 12) : 0
         * avant le démarrage, jamais après — les sous-opérations de la tâche
         * (résolution, téléchargements) s'y rattachent comme parent.
         */
        private volatile long idOperation;

        /** Dernière émission de progression continue (constat B8 : 250 ms). */
        private volatile long lastEmissionProgress;

        /**
         * Le tampon des lignes de console de la tâche (constat §3 du rapport
         * d'analyse) : elles partent SOUS l'en-tête unique de la tâche, à sa
         * FIN — jamais orphelines sous la tâche précédente. La trace les
         * garde préfixées ; le canal les reçoit indentées. File concurrente :
         * une tâche peut journaliser depuis ses workers.
         */
        private final java.util.Queue<BuildEvent.LogEvent.LogLevel> levelsBuffered =
                new java.util.concurrent.ConcurrentLinkedQueue<>();
        private final java.util.Queue<String> messagesBuffered =
                new java.util.concurrent.ConcurrentLinkedQueue<>();

        /** Dernier message de progression posé par la tâche (D-17). */
        private volatile String messageProgress = "";

        /**
         * Compteurs de la tâche (chantier 0) : posés par {@link #counter},
         * additionnés par nom — vidés vers la TRACE par l'exécuteur au terme
         * de la tâche, quel que soit son état final.
         */
        private final java.util.Map<String, Long> taskCounters =
                new java.util.concurrent.ConcurrentHashMap<>();

        ContextTask(Task task, BuildEvents events, CancellationFlag cancellation,
                      java.nio.file.Path projectRoot) {
            this.task = task;
            this.events = events;
            this.cancellation = cancellation;
            this.projectRoot = projectRoot;
            this.texts = TaskExecutor.this.texts;
        }

        /** Le catalogue de la langue du build (protocole 8). */
        @Override
        public Texts texts() {
            return texts;
        }

        /** La tâche a-t-elle marqué qu'elle relisait un cache ? */
        boolean sinceCache() {
            return sinceCache;
        }

        /** La tâche a-t-elle marqué qu'elle n'avait AUCUNE SOURCE ? */
        boolean noSource() {
            return noSource;
        }

        @Override
        public java.nio.file.Path projectRoot() {
            return projectRoot;
        }

        @Override
        public jo.forge.engine.diag.DiagnosticSink diagnostics() {
            return events::diagnostic;
        }

        @Override
        public java.util.function.Consumer<BuildEvent.DownloadEvent> downloads() {
            return events::download;
        }

        @Override
        public java.util.function.Consumer<BuildEvent.OperationEvent> operations() {
            return events::operation;
        }

        @Override
        public String buildId() {
            return events.buildId();
        }

        @Override
        public void markSinceCache() {
            sinceCache = true;
        }

        @Override
        public void markNoSource() {
            noSource = true;
        }

        /**
         * Compteur de tâche (chantier 0) : additionné par nom, vidée vers la
         * trace au terme de l'exécution — voir {@link TaskContext#counter}.
         */
        @Override
        public void counter(String name, long value) {
            if (name == null || name.isBlank() || value == 0) {
                return; // Compteur sans nom ou nul : rien à compter.
            }
            taskCounters.merge(name, value, Long::sum);
        }

        /** Les compteurs posés jusqu'ici (copie défensive, jamais nulle). */
        java.util.Map<String, Long> counters() {
            return java.util.Map.copyOf(taskCounters);
        }

        /**
         * Ouvre l'opération de la tâche dans l'arbre (protocole 12, §10) —
         * appelé par l'exécuteur juste avant {@link Task#execute}.
         */
        void startOperation() {
            idOperation = OperationIds.next();
            operationsOpen.put(task.name(), idOperation);
            try {
                events.operation(new BuildEvent.OperationStarted(events.buildId(),
                        System.currentTimeMillis(), idOperation, idParentBuild,
                        BuildEvent.OperationKind.TASK, task.name(), task.name(), ""));
            } catch (Throwable sinkInFailure) {
                // Le puits est en panne : l'arbre est un confort, jamais une
                // obligation — le build continue.
            }
        }

        /**
         * Clos l'opération de la tâche : la DERNIÈRE progression part avant
         * l'issue (règle 2 : close par une valeur finale), l'issue est typée —
         * réussite, du cache, annulation ou échec avec sa cause (règle 1).
         */
        void finishOperation(BuildEvent.OperationOutcome outcome, long durationMs,
                             String failure) {
            long opened = idOperation;
            idOperation = 0;
            operationsOpen.remove(task.name(), opened);
            if (opened == 0) {
                return;
            }
            try {
                String last = messageProgress;
                if (!last.isEmpty()) {
                    events.operation(new BuildEvent.OperationProgress(events.buildId(),
                            System.currentTimeMillis(), opened, -1, -1,
                            BuildEvent.ProgressUnit.ITEMS, last));
                }
                events.operation(new BuildEvent.OperationFinished(events.buildId(),
                        System.currentTimeMillis(), opened, outcome, durationMs,
                        failure == null ? "" : failure));
            } catch (Throwable sinkInFailure) {
                // idem : l'arbre ne doit jamais faire échouer une tâche.
            }
        }

        /** L'identifiant de l'opération de la tâche (0 : pas encore ouverte). */
        @Override
        public long operationId() {
            return idOperation;
        }

        @Override
        public void progress(String message) {
            messageProgress = message == null ? "" : message;
            // Constat B8 (§10) : la progression de la tâche part EN CONTINU — au
            // plus toutes les 250 ms, sans attendre la pulsation de 30 s (qui
            // reste le signe de vie). La grandeur est inconnue (-1) : le message
            // porte le détail (« dexage : 12/41 bibliothèques »).
            long opened = idOperation;
            if (opened == 0 || messageProgress.isEmpty()) {
                return;
            }
            long now = System.currentTimeMillis();
            if (now - lastEmissionProgress < PERIOD_PROGRESS_MS) {
                return;
            }
            lastEmissionProgress = now;
            try {
                events.operation(new BuildEvent.OperationProgress(events.buildId(),
                        System.currentTimeMillis(), opened, -1, -1,
                        BuildEvent.ProgressUnit.ITEMS, messageProgress));
            } catch (Throwable sinkInFailure) {
                // idem : jamais une obligation.
            }
        }

        @Override
        public String messageProgress() {
            return messageProgress;
        }

        @Override
        public TaskLogger logger() {
            return new TaskLogger() {
                @Override
                public void debug(String message) {
                    buffer(BuildEvent.LogEvent.LogLevel.DEBUG, message);
                }

                @Override
                public void info(String message) {
                    buffer(BuildEvent.LogEvent.LogLevel.INFO, message);
                }

                @Override
                public void warn(String message) {
                    buffer(BuildEvent.LogEvent.LogLevel.WARN, message);
                }

                @Override
                public void error(String message) {
                    buffer(BuildEvent.LogEvent.LogLevel.ERROR, message);
                }

                @Override
                public void lifecycle(String message) {
                    buffer(BuildEvent.LogEvent.LogLevel.LIFECYCLE, message);
                }

                private void buffer(BuildEvent.LogEvent.LogLevel level, String message) {
                    // Constat §3 : la ligne attend la FIN de la tâche — elle
                    // paraîtra SOUS son en-tête unique, jamais orpheline.
                    levelsBuffered.add(level);
                    messagesBuffered.add("[" + task.name() + "] " + message);
                }
            };
        }

        /**
         * Vide le tampon de la tâche : à appeler APRÈS l'événement d'état final
         * — l'en-tête (composé par le serveur) précède, les lignes suivent,
         * l'ordre du canal reste celui de la tâche.
         */
        void flush() {
            while (!messagesBuffered.isEmpty()) {
                events.log(levelsBuffered.poll(), messagesBuffered.poll());
            }
        }

        @Override
        public CancellationFlag cancellation() {
            return cancellation;
        }
    }
}
