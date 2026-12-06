package jo.forge.bench;

import jo.forge.api.BuildEvent;
import jo.forge.api.BuildOptions;
import jo.forge.api.BuildRequest;
import jo.forge.api.BuildStarted;
import jo.forge.client.EngineClient;
import jo.forge.client.JavaVmLauncher;
import jo.forge.client.VmSpec;
import jo.forge.json.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Le moteur vu par le banc (chantier 0) : lancé dans une VM SÉPARÉE — comme la
 * coquille lance le moteur sur l'appareil — et piloté par le contrat du module
 * client. Le même moteur vit TOUS les scénarios d'un projet (S2 mesure le
 * « sans modification » d'un moteur CHAUD) ; S1 lance un moteur fraîchement
 * démarré sur des caches vidés.
 *
 * <p>Le classpath de la VM moteur est celui du banc ({@code java.class.path}) :
 * l'équivalent JVM du {@code CLASSPATH} engine.jar + lib/*.jar que la coquille
 * assemble sur l'appareil — c'est pourquoi le module bench consomme les
 * configurations {@code kotlinCompiler}/{@code composeCompiler}/{@code kspFrontend}
 * du moteur, jamais des versions redéclarées.</p>
 */
final class BenchEngine implements AutoCloseable {

    /** La classe principale du moteur (même main que la coquille lance). */
    private static final String ENGINE_MAIN = "jo.forge.engine.bootstrap.EngineMain";

    private final EngineClient client;
    private final Collector collecteur;
    private final List<String> engineLog;

    private BenchEngine(EngineClient client, Collector collecteur,
                       List<String> engineLog) {
        this.client = client;
        this.collecteur = collecteur;
        this.engineLog = engineLog;
    }

    /** Le résultat mesuré d'un build. */
    record BuildResult(boolean success, long durationMs, Map<String, TaskView> tasks,
                         long downloadedBytes, String failureDetail) {
    }

    /** Une tâche vue dans la trace : état, durée, compteurs. */
    record TaskView(String state, long durationMs, Map<String, Long> counters) {
    }

    /**
     * Lance un moteur frais.
     *
     * @param forgeHome  le répertoire moteur INSTALLÉ (layout de l'installateur :
     *                   {@code engines/<version>} y vit, le cache partagé
     *                   {@code cache/} en dérive — D-18).
     * @param engineHeapMb le tas de la VM moteur en Mo.
     * @return le moteur lancé, protocole négocié.
     * @throws IOException si le lancement ou la poignée de main échoue.
     */
    static BenchEngine launch(Path forgeHome, int engineHeapMb) throws IOException {
        Collector collecteur = new Collector();
        List<String> log = new ArrayList<>();
        // Layout de l'installateur (décision D-18) : FORGE_ENGINE_DIR pointe
        // engines/<version>, et le cache partagé en dérive (parent du parent
        // + « cache »). Pointé ailleurs, le moteur écrirait son cache à un
        // endroit que le banc ne vide pas — S1 n'aurait pas été froid.
        Path engineDir = forgeHome.resolve("engines")
                .resolve(jo.forge.engine.EngineVersion.CURRENT);
        VmSpec spec = new VmSpec(List.of(System.getProperty("java.class.path")),
                ENGINE_MAIN, engineHeapMb, List.of("--lang=fr"),
                Map.of("FORGE_ENGINE_DIR", engineDir.toString()));
        EngineClient client = EngineClient.launch(new JavaVmLauncher(), spec,
                "banc", collecteur, collecteur::engineDead,
                line -> {
                    synchronized (log) {
                        if (log.size() < 500) {
                            log.add(line);
                        }
                    }
                });
        return new BenchEngine(client, collecteur, log);
    }

    /** Le PID du processus moteur (mesure mémoire). */
    long pid() {
        return client.process().pid();
    }

    /**
     * Les dernières lignes du journal de diagnostics du moteur : son stderr ET
     * les événements de canal côté client (raison d'une coupure) — le journal
     * borné du client ({@link EngineClient#logErrors()}).
     */
    List<String> engineLog() {
        return client.logErrors();
    }

    /** Le code de sortie du moteur (null s'il vit encore) — diagnostic de mort. */
    Integer engineExitCode() {
        return client.codeExited();
    }

    /** Demande l'arrêt propre puis détruit (le banc ne laisse rien tourner). */
    @Override
    public void close() {
        try {
            client.shutdown().get(5, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // Moteur muet : destruction immédiate ci-dessous.
        }
        client.kill();
    }

    /**
     * Exécute UN build de bout en bout et collecte ses mesures : durées par
     * tâche depuis les événements, compteurs depuis la TRACE JSON (écrite par
     * le moteur avant la fin), octets téléchargés depuis les événements.
     *
     * @param buildId     l'identifiant du build (doit être unique par session).
     * @param racine      la racine du projet (copie de travail).
     * @param memoire     la surveillance mémoire (démarrée avant l'appel).
     * @param maxDurationS   le délai maximal du build, en secondes.
     * @return le résultat (réussite ou échec honnête, jamais d'exception pour
     *         un build qui échoue — le banc consigne).
     */
    BuildResult build(String buildId, Path root, Memory memory, long maxDurationS) {
        BuildRequest request = new BuildRequest(buildId, root.toString(),
                new BuildOptions(2, false, false, false, 4096, "x86_64",
                        BuildEvent.LogEvent.LogLevel.LIFECYCLE, List.of("assemble"),
                        "fr"));
        Collector.BuildView seen = collecteur.register(buildId);
        try {
            BuildStarted receipt = client.startBuild(request).get(120, TimeUnit.SECONDS);
            if (!buildId.equals(receipt.buildId())) {
                return new BuildResult(false, 0, Map.of(), 0,
                        "accusé de démarrage inattendu : " + receipt.buildId());
            }
            BuildEvent.BuildFinished end = seen.end.get(maxDurationS, TimeUnit.SECONDS);
            Map<String, TaskView> tasks = tasksFromTrace(root, buildId);
            if (tasks.isEmpty()) {
                // Trace absente (échec précoce) : les événements disent au moins
                // les durées et les états.
                tasks = seen.tasks();
            }
            return new BuildResult(end.success(), end.durationMs(), tasks,
                    seen.downloadedBytes(),
                    end.success() ? "" : failureMessage(end));
        } catch (TimeoutException timeout) {
            client.cancel(buildId);
            return new BuildResult(false, 0, Map.of(), 0,
                    "délai dépassé (" + maxDurationS + " s) — build annulé");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new BuildResult(false, 0, Map.of(), 0, "banc interrompu");
        } catch (Exception failure) {
            return new BuildResult(false, 0, Map.of(), 0,
                    "échec de build : " + messageRoot(failure));
        }
    }

    /** La valeur TEXTE d'une carte JSON (vide si absente). */
    private static String textOf(Map<?, ?> map, String key) {
        Object value = map.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    private static String failureMessage(BuildEvent.BuildFinished end) {
        return end.message() == null || end.message().isBlank()
                ? "échec (voir la trace du build)" : end.message();
    }

    /**
     * Les tâches de la TRACE JSON du build (version 2 du format, chantier 0) :
     * états, durées et COMPTEURS — la source de vérité des mesures, écrite par
     * le moteur avant même la trame de fin.
     */
    private static Map<String, TaskView> tasksFromTrace(Path root, String buildId) {
        Path trace = root.resolve(".forge").resolve("traces").resolve(buildId + ".json");
        if (!Files.isRegularFile(trace)) {
            return Map.of();
        }
        try {
            Object jsonRoot = Json.parse(Files.readString(trace));
            if (!(jsonRoot instanceof Map<?, ?> map)) {
                return Map.of();
            }
            Object tasks = map.get("tâches");
            if (!(tasks instanceof List<?> list)) {
                return Map.of();
            }
            Map<String, TaskView> views = new LinkedHashMap<>();
            for (Object entry : list) {
                if (!(entry instanceof Map<?, ?> task)) {
                    continue;
                }
                Object name = task.get("nom");
                if (name == null) {
                    continue;
                }
                Map<String, Long> counters = new LinkedHashMap<>();
                if (task.get("compteurs") instanceof Map<?, ?> countersMap) {
                    for (Map.Entry<?, ?> counter : countersMap.entrySet()) {
                        if (counter.getKey() != null && counter.getValue() instanceof Number count) {
                            counters.put(String.valueOf(counter.getKey()),
                                    count.longValue());
                        }
                    }
                }
                views.put(String.valueOf(name), new TaskView(
                        textOf(task, "état"),
                        task.get("duréeMs") instanceof Number count
                                ? count.longValue() : 0L,
                        counters));
            }
            return views;
        } catch (IOException | RuntimeException unreadable) {
            return Map.of(); // Trace illisible : les événements prennent le relais.
        }
    }

    private static String messageRoot(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause != cause.getCause()) {
            cause = cause.getCause();
        }
        return cause.getMessage() == null
                ? cause.getClass().getSimpleName() : cause.getMessage();
    }

    /**
     * Le consommateur d'événements du banc : une file par buildId, les durées
     * et les octets y accumulent, la fin y complète un futur.
     */
    private static final class Collector implements Consumer<BuildEvent> {

        private final Map<String, BuildView> builds = new ConcurrentHashMap<>();

        static final class BuildView {
            final CompletableFuture<BuildEvent.BuildFinished> end =
                    new CompletableFuture<>();
            final Map<String, TaskView> tasks = new ConcurrentHashMap<>();
            final java.util.concurrent.atomic.AtomicLong bytes =
                    new java.util.concurrent.atomic.AtomicLong();

            void accumulate(BuildEvent event) {
                if (event instanceof BuildEvent.TaskStateEvent state
                        && state.state() != BuildEvent.TaskState.STARTED) {
                    tasks.put(state.taskName(), new TaskView(
                            state.state().name(), state.durationMs(), Map.of()));
                } else if (event instanceof BuildEvent.DownloadEvent download
                        && download.done() && !download.failed()) {
                    bytes.addAndGet(Math.max(0, download.bytesDownloaded()));
                } else if (event instanceof BuildEvent.BuildFinished finished) {
                    end.complete(finished);
                }
            }

            Map<String, TaskView> tasks() {
                return Map.copyOf(tasks);
            }

            long downloadedBytes() {
                return bytes.get();
            }
        }

        BuildView register(String buildId) {
            return builds.computeIfAbsent(buildId, id -> new BuildView());
        }

        void engineDead() {
            // Le moteur meurt : les builds en attente reçoivent une fin honnête.
            for (BuildView seen : builds.values()) {
                seen.end.complete(new BuildEvent.BuildFinished("", 0, false, "", 0,
                        "le moteur est mort en cours de build", false));
            }
        }

        @Override
        public void accept(BuildEvent event) {
            if (event == null) {
                return;
            }
            if (event instanceof BuildEvent.LogEvent line) {
                BuildView seen = builds.get(line.buildId());
                if (seen != null) {
                    seen.accumulate(event);
                }
                return;
            }
            String buildId = buildIdOf(event);
            if (buildId == null) {
                return;
            }
            BuildView seen = register(buildId);
            seen.accumulate(event);
        }

        private static String buildIdOf(BuildEvent event) {
            if (event instanceof BuildEvent.LogEvent line) {
                return line.buildId();
            }
            if (event instanceof BuildEvent.DiagnosticEvent diagnostic) {
                return diagnostic.buildId();
            }
            if (event instanceof BuildEvent.TaskStateEvent state) {
                return state.buildId();
            }
            if (event instanceof BuildEvent.ProgressEvent progress) {
                return progress.buildId();
            }
            if (event instanceof BuildEvent.DownloadEvent download) {
                return download.buildId();
            }
            if (event instanceof BuildEvent.HeartbeatEvent heartbeat) {
                return heartbeat.buildId();
            }
            if (event instanceof BuildEvent.BuildFinished finished) {
                return finished.buildId();
            }
            return null;
        }
    }
}
