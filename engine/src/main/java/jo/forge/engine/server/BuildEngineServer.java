package jo.forge.engine.server;

import jo.forge.api.BuildEvent;
import jo.forge.api.BuildRequest;
import jo.forge.api.BuildStarted;
import jo.forge.api.CancelRequest;
import jo.forge.api.Cancelled;
import jo.forge.api.ClientHello;
import jo.forge.api.EngineState;
import jo.forge.api.Frame;
import jo.forge.api.FrameReader;
import jo.forge.api.FrameType;
import jo.forge.api.FrameWriter;
import jo.forge.api.Hello;
import jo.forge.api.MessageIO;
import jo.forge.api.Pong;
import jo.forge.api.ProtocolVersions;
import jo.forge.api.Status;
import jo.forge.api.TaskDescription;
import jo.forge.api.TasksRequest;
import jo.forge.api.TasksResponse;
import jo.forge.api.WorkspaceAnalyzeKotlin;
import jo.forge.api.WorkspaceAndroidRequest;
import jo.forge.api.WorkspaceChanged;
import jo.forge.api.WorkspaceClasspathRequest;
import jo.forge.api.WorkspaceDiagnostic;
import jo.forge.api.WorkspaceDiagnosticsBuild;
import jo.forge.api.WorkspaceKotlinAnalysis;
import jo.forge.api.WorkspaceOpen;
import jo.forge.api.WorkspacePrepareRequest;
import jo.forge.engine.EngineVersion;
import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.SevereErrorMessages;
import jo.forge.engine.exec.OperationIds;
import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.graph.GraphException;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ProjectModelLoader;
import jo.forge.engine.model.ModelException;
import jo.forge.engine.pipeline.LifecycleTasks;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.pipeline.java.WarmWorker;
import jo.forge.engine.pipeline.java.JavaPipeline;
import jo.forge.engine.state.FingerprintStore;
import jo.forge.engine.tasks.CancellationFlag;
import jo.forge.engine.text.Texts;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Serveur du vrai moteur de build : remplace le moteur factice de l'étape 2 au même
 * point d'entrée, sans changer une ligne du protocole.
 *
 * <p>Un {@code START_BUILD} déclenche sur un exécuteur dédié : lecture du modèle à
 * la racine reçue (scripts Gradle s'ils existent, sinon {@code forge.json} — lot
 * L0), construction des tâches par le pipeline,
 * graphe validé, exécuteur borné avec empreintes persistantes, événements et
 * diagnostics convertis en trames au fil de l'eau. Les erreurs de modèle (fichier
 * absent, module exigeant une étape non livrée, cycle) sont des échecs de build
 * propres avec message — jamais un écroulement du canal.</p>
 *
 * <p>Annulation (D-08) : {@code CANCEL_BUILD} pose le drapeau, interrompt les tâches,
 * attend l'arrêt effectif, puis accuse — aucun worker ne survit à l'accusé.</p>
 *
 * <p>Thread-sûreté : lecteur du canal dans le thread appelant, builds sur l'exécuteur
 * dédié, et <em>toutes</em> les écritures de trames passent par un fil rédacteur
 * unique (file d'attente vidée par un seul thread, qui vit aussi longtemps que le
 * serveur). C'est une exigence du protocole ET des tubes : un canal à écriture
 * multi-fils fait mourir le lecteur sitôt qu'un écrivain éphémère se termine
 * ({@code Write end dead} sur {@code PipedInputStream} — les files de tâches sont
 * précisément éphémères). Le fil rédacteur préserve l'ordre d'émission : chaque
 * trame est mise en file au point d'émission, et la file est un FIFO.</p>
 */
public final class BuildEngineServer {

    /** Capacités annoncées dans la poignée de main. */
    public static final List<String> CAPABILITIES = List.of("ping", "status", "build",
            "sync", "tasks", "workspace");

    private static final long START_TIME = System.nanoTime();

    private final FrameWriter writer;
    private final PrintStream diagnostics;
    private final ExecutorService buildExecutor;
    private final Map<String, BuildInProgress> runningBuilds = new ConcurrentHashMap<>();
    private final WriterChannel channel;

    /** Version de protocole négociée à la poignée de main (1 avant négociation). */
    private volatile int protocolNegotiated = ProtocolVersions.PROTOCOL_MIN;

    /** Répertoire du moteur installé (composants aapt2, plate-forme), ou null.
     * Transmit par la coquille via la variable d'environnement FORGE_ENGINE_DIR. */
    private final java.nio.file.Path engineHome;

    /** Le service de l'espace de travail (chantier 8, protocole 15). */
    private final WorkspaceService workspace;

    /** Empreinte du dernier modèle lu PAR RACINE (protocole 15 : le changement
     * de modèle se NOTIFIE — workspace/changed quoi=model — après un build qui
     * l'a fait changer). */
    private final ConcurrentHashMap<java.nio.file.Path, Integer> modelFingerprints =
            new ConcurrentHashMap<>();

    /** Un build en cours : son exécution et son jeton d'annulation. */
    private record BuildInProgress(Future<?> future, CancellationFlag cancellation) {
    }

    /**
     * Crée le serveur sur les flux donnés.
     *
     * @param out         flux de sortie du canal de contrôle (stdout du processus).
     * @param diagnostics flux d'écroulement (stderr du processus), jamais pour les
     *                    trames.
     */
    public BuildEngineServer(OutputStream out, PrintStream diagnostics) {
        this(out, diagnostics, engineHomeSinceEnvironment());
    }

    /**
     * Crée le serveur sur les flux donnés, avec le répertoire du moteur POSÉ
     * par l'hôte (lancement EN PROCESSUS — {@code InProcessEngine}) : la
     * variable d'environnement {@code FORGE_ENGINE_DIR} n'existe pas dans
     * l'application hôte, le répertoire doit donc voyager en argument.
     *
     * @param out         flux de sortie du canal de contrôle.
     * @param diagnostics flux d'écroulement, jamais pour les trames.
     * @param engineHome  répertoire du moteur installé, ou {@code null}.
     */
    public BuildEngineServer(OutputStream out, PrintStream diagnostics,
                              java.nio.file.Path engineHome) {
        this.writer = new FrameWriter(out);
        this.diagnostics = diagnostics;
        this.buildExecutor = Executors.newCachedThreadPool();
        this.channel = new WriterChannel();
        this.engineHome = engineHome;
        this.workspace = new WorkspaceService(engineHome, cachesShared());
    }

    /**
     * Répertoire du moteur installé depuis l'environnement (coquille → moteur) ;
     * absent en développement : les outils viennent alors de la machine.
     */
    private static java.nio.file.Path engineHomeSinceEnvironment() {
        String value = System.getenv("FORGE_ENGINE_DIR");
        return value == null || value.isBlank() ? null : java.nio.file.Path.of(value);
    }

    /**
     * Boucle principale : poignée de main puis traitement des trames jusqu'à la
     * fermeture du canal ou l'arrêt demandé.
     *
     * @param in flux d'entrée du canal (stdin du processus).
     * @throws IOException en cas d'erreur d'E/S sur le canal.
     */
    public void serve(InputStream in) throws IOException {
        FrameReader reader = new FrameReader(in);
        channel.write(FrameType.HELLO, 0, out -> MessageIO.writeHello(out,
                new Hello(EngineVersion.CURRENT, ProtocolVersions.PROTOCOL_MIN,
                        ProtocolVersions.PROTOCOL_MAX, CAPABILITIES)));
        try {
            boolean running = true;
            while (running) {
                Frame frame = reader.readFrame();
                if (frame == null) {
                    running = false;
                    continue;
                }
                running = handle(frame);
            }
        } finally {
            // Couper d'abord les producteurs (builds en cours), puis vider la file :
            // l'accusé SHUTDOWN en attente doit atteindre le client avant l'arrêt.
            buildExecutor.shutdownNow();
            channel.close();
        }
    }

    /**
     * Traite une trame ; retourne {@code false} pour arrêter la boucle.
     */
    private boolean handle(Frame frame) throws IOException {
        switch (frame.type()) {
            case CLIENT_HELLO -> {
                ClientHello hello = decode(frame, MessageIO::readClientHello);
                if (hello.protocolVersion() < ProtocolVersions.PROTOCOL_MIN
                        || hello.protocolVersion() > ProtocolVersions.PROTOCOL_MAX) {
                    reply(frame, FrameType.PROTOCOL_ERROR, out ->
                            MessageIO.writeErrorMessage(out,
                                    "Version de protocole refusée : "
                                            + hello.protocolVersion()));
                    return false;
                }
                protocolNegotiated = hello.protocolVersion();
                reply(frame, FrameType.CLIENT_HELLO, out -> MessageIO.writeClientHello(out,
                        new ClientHello(EngineVersion.CURRENT, hello.protocolVersion())));
            }
            case PING -> reply(frame, FrameType.PONG,
                    out -> MessageIO.writePong(out, new Pong(System.currentTimeMillis())));
            case STATUS_REQUEST -> reply(frame, FrameType.STATUS, out ->
                    MessageIO.writeStatus(out, new Status(EngineVersion.CURRENT,
                            runningBuilds.isEmpty() ? EngineState.IDLE
                                    : EngineState.BUILDING,
                            uptimeMillis(), CAPABILITIES)));
            case START_BUILD -> {
                BuildRequest request = decode(frame, MessageIO::readBuildRequest);
                reply(frame, FrameType.BUILD_STARTED, out ->
                        MessageIO.writeBuildStarted(out,
                                new BuildStarted(request.buildId())));
                startBuild(request, false);
            }
            case SYNC_BUILD -> {
                // Sync : le sous-ensemble du graphe qui prépare tout SAUF la
                // compilation — aujourd'hui la résolution des dépendances de chaque
                // module (l'équivalent du sync du moteur de référence : résoudre,
                // télécharger, poser le modèle — jamais compiler).
                BuildRequest request = decode(frame, MessageIO::readBuildRequest);
                reply(frame, FrameType.BUILD_STARTED, out ->
                        MessageIO.writeBuildStarted(out,
                                new BuildStarted(request.buildId())));
                startBuild(request, true);
            }
            case TASKS_REQUEST -> {
                // Répertoire des tâches (protocole 5, D-22) : une LECTURE, jamais un
                // build — le modèle est lu, le pipeline assemblé pour ses noms, rien
                // ne s'exécute. Une coquille qui n'a pas négocié le protocole 5 ne
                // peut pas envoyer cette trame ; si elle le fait quand même, le canal
                // est réputé désordonné et coupé (contrat PROTOCOL_ERROR).
                if (protocolNegotiated < 5) {
                    reply(frame, FrameType.PROTOCOL_ERROR, out ->
                            MessageIO.writeErrorMessage(out,
                                    "TASKS_REQUEST refusée : protocole négocié "
                                            + protocolNegotiated + " < 5"));
                    return false;
                }
                replyTasks(frame, decode(frame, MessageIO::readTasksRequest));
            }
            case CANCEL_BUILD -> {
                CancelRequest cancel = decode(frame, MessageIO::readCancelRequest);
                cancelBuild(frame, cancel.buildId());
            }
            case MEMORY_PRESSURE -> {
                // Protocole 13 (chantier 1) : la coquille traduit
                // onTrimMemory d'Android — elle est la composante VISIBLE du
                // processus, elle seule reçoit le signal. Une trame d'un canal
                // qui n'a pas négocié 13 dénonce un canal désordonné (motif
                // TASKS_REQUEST) : refus, le canal se ferme.
                if (protocolNegotiated < 13) {
                    reply(frame, FrameType.PROTOCOL_ERROR, out ->
                            MessageIO.writeErrorMessage(out,
                                    "MEMORY_PRESSURE refusée : protocole négocié "
                                            + protocolNegotiated + " < 13"));
                    return false;
                }
                // Le relais se joue sur SON fil : si une compilation tient la
                // voie unique du travailleur, le fil lecteur ne doit PAS
                // attendre derrière elle — les trames suivantes (dont
                // CANCEL_BUILD) doivent rester lisibles. Une notification sans
                // réponse : la coquille n'attend rien, le moteur n'accuse rien.
                boolean critical = decode(frame, MessageIO::readMemoryPressure);
                final boolean finalCritical = critical;
                Thread relay = new Thread(() ->
                        WarmWorker.memoryPressure(finalCritical),
                        "forge-pression-memoire");
                relay.setDaemon(true);
                relay.start();
            }
            case WORKSPACE_OPEN, WORKSPACE_CLASSPATH, WORKSPACE_ANDROID,
                 WORKSPACE_PREPARE, WORKSPACE_ANALYZE_KOTLIN -> {
                // Protocole 15 (chantier 8) : le protocole « espace de
                // travail » — les lectures et générations que le pont
                // du consommateur d'espace de travail (pont :forge-bridge, code-lsp historique). Une coquille qui n'a pas
                // négocié 15 ne peut pas envoyer ces trames ; si elle le fait
                // quand même, le canal est réputé désordonné (motif
                // TASKS_REQUEST) : refus, le canal se ferme.
                if (protocolNegotiated < 15) {
                    reply(frame, FrameType.PROTOCOL_ERROR, out ->
                            MessageIO.writeErrorMessage(out,
                                    frame.type() + " refusée : protocole négocié "
                                            + protocolNegotiated + " < 15"));
                    return false;
                }
                handleWorkspace(frame);
            }
            case SHUTDOWN -> {
                reply(frame, FrameType.SHUTDOWN, out -> { });
                return false;
            }
            default -> reply(frame, FrameType.PROTOCOL_ERROR, out ->
                    MessageIO.writeErrorMessage(out,
                            "Trame inattendue : " + frame.type()));
        }
        return true;
    }

    /**
     * Répond à une demande de répertoire de tâches (protocole 5-6) : lecture du
     * modèle, assemblage du pipeline pour ses NOMS, réponse en une trame
     * {@code TASKS}. Une erreur de modèle est une erreur de la DEMANDE (racine
     * illisible) : trame {@code INTERNAL_ERROR}, le moteur reste vivant — jamais
     * un écroulement du canal pour une question.
     *
     * <p>Courant appelant : le fil lecteur (comme STATUS) — l'assemblage est une
     * lecture de fichiers et des constructions d'objets, sans exécution ni
     * réseau : assez court pour ne pas retarder les builds qui suivraient.</p>
     */
    private void replyTasks(Frame frame, TasksRequest request) {
        java.nio.file.Path root = Path.of(request.projectRoot());
        try {
            ProjectModelLoader.LoadedModel loaded = ProjectModelLoader.load(
                    root, Texts.engineDefault());
            // Avertissements d'import (constructions Gradle non comprises) : le
            // répertoire de tâches n'a pas de journal de build — le journal du
            // moteur les garde (diagnostics, stderr côté client). Les entrées
            // INFO suivent (constat F1 : rien du rapport n'est jeté).
            loaded.warnings().forEach(warning ->
                    diagnostics.println(Texts.engineDefault().modelImport(warning)));
            loaded.infos().forEach(info ->
                    diagnostics.println(Texts.engineDefault().modelImport(info)));
            ForgeModel model = loaded.model();
            // L'ABI ne change PAS les noms de tâches : la valeur dominante sert
            // d'instance pour l'assemblage (les descripteurs sont indifférents).
            List<jo.forge.engine.tasks.Task> tasks = JavaPipeline.tasksFor(model,
                    root, false, "arm64-v8a", engineHome, cachesShared());
            // Protocole 6 (D-23) : le répertoire peut se demander PAR SOUS-ENSEMBLE
            // de modules (l'équivalent de gradlew :core:tasks) ; un module
            // inconnu est une erreur de la DEMANDE — refus honnête, moteur vivant.
            List<TaskDescription> descriptors = LifecycleTasks.descriptors(tasks,
                    request.modules(), Texts.engineDefault());
            reply(frame, FrameType.TASKS, out -> MessageIO.writeTasksResponse(out,
                    new TasksResponse(request.projectRoot(), descriptors)));
        } catch (ModelException model) {
            reply(frame, FrameType.INTERNAL_ERROR, out ->
                    MessageIO.writeErrorMessage(out,
                            Texts.engineDefault().projectUnreadable(model.getMessage())));
        } catch (GraphException graph) {
            reply(frame, FrameType.INTERNAL_ERROR, out ->
                    MessageIO.writeErrorMessage(out, graph.getMessage()));
        } catch (Exception inattendu) {
            diagnostics.println("Échec du répertoire de tâches pour "
                    + request.projectRoot() + " : " + inattendu);
            inattendu.printStackTrace(diagnostics);
            reply(frame, FrameType.INTERNAL_ERROR, out ->
                    MessageIO.writeErrorMessage(out,
                            Texts.engineDefault().tasksListingImpossible(
                                    inattendu.getClass().getSimpleName(),
                                    inattendu.getMessage())));
        }
    }

    /**
     * Traite une trame du protocole « espace de travail » (protocole 15,
     * chantier 8) : les LECTURES (open, classpath, android) répondent sur le
     * fil lecteur — assez courtes pour ne pas retarder les builds ; les
     * OPÉRATIONS (prepare, analyzeKotlin) partent sur l'exécuteur dédié et
     * répondent DEPUIS leur fil (le fil rédacteur du canal sérialise tout —
     * une préparation peut télécharger des dépendances, le lecteur reste
     * vivant).
     *
     * <p>Une erreur de modèle est une erreur de la DEMANDE (racine illisible,
     * module inconnu) : trame {@code INTERNAL_ERROR}, le moteur reste vivant —
     * le motif de {@code replyTasks}.</p>
     */
    private void handleWorkspace(Frame frame) throws IOException {
        switch (frame.type()) {
            case WORKSPACE_OPEN -> {
                WorkspaceOpen request = decode(frame, MessageIO::readWorkspaceOpen);
                try {
                    jo.forge.api.WorkspaceModel model = workspace.open(
                            Path.of(request.projectRoot()), Texts.engineDefault());
                    reply(frame, FrameType.WORKSPACE_MODEL, out ->
                            MessageIO.writeWorkspaceModel(out, model));
                } catch (Exception failure) {
                    replyInternalError(frame, failure,
                            Texts.engineDefault().projectUnreadable(
                                    failure.getMessage()));
                }
            }
            case WORKSPACE_CLASSPATH -> {
                WorkspaceClasspathRequest request = decode(frame,
                        MessageIO::readWorkspaceClasspathRequest);
                try {
                    jo.forge.api.WorkspaceClasspaths classpaths = workspace.classpath(
                            Path.of(request.projectRoot()), request.module(),
                            request.scope(), Texts.engineDefault());
                    reply(frame, FrameType.WORKSPACE_CLASSPATHS, out ->
                            MessageIO.writeWorkspaceClasspaths(out, classpaths));
                } catch (Exception failure) {
                    replyInternalError(frame, failure, failure.getMessage());
                }
            }
            case WORKSPACE_ANDROID -> {
                WorkspaceAndroidRequest request = decode(frame,
                        MessageIO::readWorkspaceAndroidRequest);
                try {
                    jo.forge.api.WorkspaceAndroidData data = workspace.android(
                            Path.of(request.projectRoot()), request.module(),
                            Texts.engineDefault());
                    reply(frame, FrameType.WORKSPACE_ANDROID_DATA, out ->
                            MessageIO.writeWorkspaceAndroidData(out, data));
                } catch (Exception failure) {
                    replyInternalError(frame, failure, failure.getMessage());
                }
            }
            case WORKSPACE_PREPARE -> {
                WorkspacePrepareRequest request = decode(frame,
                        MessageIO::readWorkspacePrepareRequest);
                // La préparation est une OPÉRATION (résolution, générations) :
                // elle part sur l'exécuteur dédié, la réponse suit DEPUIS ce
                // fil — le fil lecteur reste libre (le motif de
                // MEMORY_PRESSURE : jamais d'attente derrière la voie unique).
                buildExecutor.submit(() -> {
                    try {
                        jo.forge.api.WorkspacePrepared prepared = workspace.prepare(
                                Path.of(request.projectRoot()), request.module(),
                                Texts.engineDefault(), diagnostics);
                        reply(frame, FrameType.WORKSPACE_PREPARED, out ->
                                MessageIO.writeWorkspacePrepared(out, prepared));
                    } catch (Exception failure) {
                        diagnostics.println("Échec de la préparation de "
                                + request.projectRoot() + " : " + failure);
                        failure.printStackTrace(diagnostics);
                        replyInternalError(frame, failure, failure.getMessage());
                    }
                });
            }
            case WORKSPACE_ANALYZE_KOTLIN -> {
                WorkspaceAnalyzeKotlin request = decode(frame,
                        MessageIO::readWorkspaceAnalyzeKotlin);
                // L'analyse K2 est une OPÉRATION (le travailleur chaud tient
                // la voie unique) : même motif que la préparation.
                buildExecutor.submit(() -> {
                    try {
                        ProjectModelLoader.LoadedModel loaded = ProjectModelLoader.load(
                                Path.of(request.projectRoot()),
                                Texts.engineDefault());
                        WorkspaceKotlinAnalysis analysis =
                                jo.forge.engine.pipeline.java.KotlinAnalysis.analyze(
                                        loaded.model(), Path.of(request.projectRoot()),
                                        engineHome, cachesShared(), request,
                                        Texts.engineDefault());
                        reply(frame, FrameType.WORKSPACE_KOTLIN_ANALYSIS, out ->
                                MessageIO.writeWorkspaceKotlinAnalysis(out, analysis));
                    } catch (Exception failure) {
                        diagnostics.println("Échec de l'analyse Kotlin de "
                                + request.module() + " : " + failure);
                        failure.printStackTrace(diagnostics);
                        replyInternalError(frame, failure, failure.getMessage());
                    }
                });
            }
            default -> reply(frame, FrameType.PROTOCOL_ERROR, out ->
                    MessageIO.writeErrorMessage(out,
                            "Trame workspace inattendue : " + frame.type()));
        }
    }

    /** La réponse d'erreur d'une demande workspace : le moteur reste vivant. */
    private void replyInternalError(Frame frame, Exception failure, String message) {
        diagnostics.println("Demande workspace échouée : " + failure);
        diagnostics.println("  message : " + message);
        reply(frame, FrameType.INTERNAL_ERROR, out ->
                MessageIO.writeErrorMessage(out, message));
    }

    /**
     * Lance le build demandé (un seul build actif par identifiant).
     */
    private void startBuild(BuildRequest request, boolean sync) {
        runningBuilds.computeIfAbsent(request.buildId(), id -> {
            CancellationFlag cancellation = new CancellationFlag();
            Future<?> future = buildExecutor.submit(() -> runBuild(request, cancellation, sync));
            return new BuildInProgress(future, cancellation);
        });
    }

    /**
     * Racine des caches de build partagés entre projets et entre versions du moteur
     * (décision D-18) : {@code <forgeHome>/cache}, dérivée du répertoire moteur
     * ({@code <forgeHome>/engines/<version>} → parent du parent → {@code cache}) —
     * la réplique Maven, les résultats de résolution et les seaux de dex y vivent,
     * une réimportation de projet ne les perd plus (le modèle du {@code ~/.gradle/caches}
     * et du cache partagé du moteur de référence). Nulle en développement (pas de
     * moteur installé) : chaque projet retombe sur son propre {@code .forge/}.
     */
    private java.nio.file.Path cachesShared() {
        if (engineHome == null || engineHome.getParent() == null
                || engineHome.getParent().getParent() == null) {
            return null;
        }
        return engineHome.getParent().getParent().resolve("cache");
    }

    /**
     * Déroule un build complet : modèle, tâches, graphe, exécution — tout échec
     * devient un {@code BuildFinished} propre.
     */
    private void runBuild(BuildRequest request, CancellationFlag cancellation, boolean sync) {
        String buildId = request.buildId();
        long start = System.currentTimeMillis();
        Path root = Path.of(request.projectRoot());
        // Protocole 8 : la LANGUE des sorties du build — l'argument de la requête
        // prime (une coquille récente l'envoie depuis les préférences de
        // l'utilisateur), le défaut du processus suit (--lang, FORGE_LANG), le
        // français historique sinon. Une seule instance de catalogue par build :
        // le serveur, l'exécuteur, les tâches et la console y composent tout.
        Texts texts = request.options().language() != null
                ? Texts.of(request.options().language()) : Texts.engineDefault();
        EventsToFrames events = new EventsToFrames(buildId, root,
                protocolNegotiated, request.options().consoleLevel(), texts);
        try {
            events.log(BuildEvent.LogEvent.LogLevel.INFO,
                    sync ? texts.syncing(request.projectRoot())
                            : texts.building(request.projectRoot()));

            ProjectModelLoader.LoadedModel loaded = ProjectModelLoader.load(root, texts);
            // Mission « parler Gradle » (D-44) : le nom du projet lu de
            // rootProject.name se DIT — il ne retourne plus « hors périmètre,
            // ignorée » (rapport appareil v0.4.13, §2.4.5).
            if (loaded.projectName() != null) {
                events.log(BuildEvent.LogEvent.LogLevel.INFO,
                        texts.projectNamed(loaded.projectName()));
            }
            // Avertissements d'import (lot L0) : journalisés en WARN — une
            // construction Gradle non comprise n'est JAMAIS une disparition
            // silencieuse ; le rédacteur de secrets (R1) passe avant le canal.
            // Entrées INFO (constat F1 du rapport d'analyse) : au niveau INFO
            // du canal — invisibles par défaut, TOUJOURS dans la trace (le
            // journal reçoit la ligne avant le tri par niveau).
            for (String warning : loaded.warnings()) {
                events.log(BuildEvent.LogEvent.LogLevel.WARN,
                        texts.modelImport(warning));
            }
            for (String info : loaded.infos()) {
                events.log(BuildEvent.LogEvent.LogLevel.INFO,
                        texts.modelImport(info));
            }
            // E.8 (constats F2/F4) : tout écart avec Gradle apparaît AU MOINS
            // comme un compte au niveau PAR DÉFAUT — le build ne peut plus
            // réussir en silence avec des tâches personnalisées non exécutées.
            // Les avis du CHARGEUR (dépréciation de forge.json) ne sont pas des
            // écarts d'import : ils ne comptent pas.
            long deviations = loaded.warnings().stream()
                    .filter(w -> !w.startsWith("forge.json"))
                    .count();
            if (deviations > 0) {
                events.log(BuildEvent.LogEvent.LogLevel.LIFECYCLE,
                        texts.importDeviations((int) deviations));
            }
            ForgeModel model = loaded.model();
            // Partie I-B (forge-lsp) : l'ÉMISSION du modèle d'espace de
            // travail — à l'IMPORT, le fait publié pour les serveurs LSP
            // (.forge/workspace.json, contrat workspace-model 1.0.0,
            // écriture atomique). Une émission IDENTIQUE ne dit rien : le
            // silence honnête d'un état stable.
            try {
                if (WorkspaceModelFile.emitIfChanged(root, model,
                        java.time.Clock.systemDefaultZone())) {
                    events.log(BuildEvent.LogEvent.LogLevel.INFO,
                            texts.workspaceModelEmitted());
                }
            } catch (Exception emission) {
                // Le modèle d'espace de travail est un FAIT PUBLIÉ, pas une
                // étape du build : son échec n'échoue JAMAIS le build.
                events.log(BuildEvent.LogEvent.LogLevel.WARN,
                        texts.modelImport(emission.getMessage()));
            }
            // Protocole 15 : le changement de MODÈLE se notifie — l'empreinte
            // canonique du modèle lu (le toString d'un record porte TOUT son
            // état) se compare à celle du build précédent ; un changement dit
            // au pont de REPLIER l'espace de travail (workspace/changed
            // quoi=model — la sémantique « remplacer tout » est idempotente,
            // un faux positif ne coûte qu'une relecture).
            int fingerprintModel = model.toString().hashCode();
            Integer fingerprintPrevious = modelFingerprints.put(root, fingerprintModel);
            boolean modelChanged = fingerprintPrevious == null
                    || fingerprintPrevious != fingerprintModel;
            // Chantier 6 (D-36) : le cache distant de bibliothèques précompilées —
            // résolu UNE fois par build (options + hors ligne coupent tout).
            jo.forge.engine.deps.RemoteDerivedCache distant =
                    jo.forge.engine.deps.RemoteDerivedCache.of(
                            request.options().remoteCache(),
                            request.options().offline());
            List<jo.forge.engine.tasks.Task> tasks = JavaPipeline.tasksFor(model, root,
                    request.options().offline(), request.options().abi(), engineHome,
                    cachesShared(), jo.forge.engine.pipeline.java.EcjCompiler.onArt(),
                    request.options().refreshDependencies(), distant);
            if (sync) {
                tasks = tasks.stream()
                        .filter(task -> task.name().endsWith(":resolveDependencies"))
                        .toList();
                if (tasks.isEmpty()) {
                    throw new ModelException(texts.noDependenciesToSync());
                }
                events.log(BuildEvent.LogEvent.LogLevel.INFO,
                        texts.syncModules(tasks.size()));
            }
            // Les OPTIONS à la Gradle du build (protocole 17, D-44) :
            // simulation, console riche, profil, cible d'installation —
            // posées aux événements AVANT l'exécution (l'exécuteur reçoit
            // les siennes plus bas).
            String apkInstall = null;
            for (String asked : request.options().tasks()) {
                String bare = asked.startsWith(":") ? asked.substring(1)
                        : asked;
                if ("installDebug".equals(bare) || "install".equals(bare)) {
                    apkInstall = model.modules().stream()
                            .filter(m -> m.type()
                                    == jo.forge.engine.model.ModuleType.APPLICATION)
                            .findFirst()
                            .map(m -> new ProjectLayout(root).outputsDir(m.name())
                                    .resolve("apk").resolve("debug")
                                    .resolve(ProjectLayout.flatModuleName(
                                            m.name()) + "-debug.apk"))
                            .map(root::relativize).map(Path::toString)
                            .orElse(null);
                    break;
                }
            }
            events.withOptions(request.options(), apkInstall);
            // Les TÂCHES D'AIDE (D-44, protocole 17) : help, tasks, projects,
            // properties, dependencies — comme Gradle, elles s'exécutent
            // SEULES (aucune tâche du projet ne court : gradlew tasks ne
            // construit rien). La première demandée gagne.
            java.util.Optional<String> helpAsked = request.options().tasks()
                    .stream().map(name -> name.startsWith(":")
                            ? name.substring(1) : name)
                    .filter(jo.forge.engine.pipeline.HelpTasks::isHelpTask)
                    .findFirst();
            if (helpAsked.isPresent()) {
                tasks = new ArrayList<>(List.of(
                        jo.forge.engine.pipeline.HelpTasks.of(helpAsked.get(),
                                model, tasks, texts)));
            } else {
            // Protocole 5 : la cible du build est un argument (les arguments de
            // gradlew) — clôture des dépendances et injection des tâches de cycle
            // de vie CÔTÉ MOTEUR ; demande vide : tout le graphe, la forme d'alors.
            // -x <tâche> (protocole 17, D-44) : les exclusions suivent.
            tasks = new ArrayList<>(LifecycleTasks.target(root, tasks,
                    request.options().tasks(), texts,
                    request.options().excludedTasks()));
            }
            if (!request.options().tasks().isEmpty()) {
                events.log(BuildEvent.LogEvent.LogLevel.INFO,
                        texts.requestedTargets(request.options().tasks(), tasks.size()));
            }
            TaskGraph graph = TaskGraph.of(tasks, texts);
            ProjectLayout layout = new ProjectLayout(root);
            FingerprintStore store = new FingerprintStore(layout.stateDir(), root,
                    warning -> events.log(BuildEvent.LogEvent.LogLevel.WARN,
                            texts.fingerprintStore(warning)));
            // v0.4.7 (rapport appareil v0.4.6 : OOM au parsing ECJ dans un tas de
            // 256 Mo, deux travailleuses) : le mode basse mémoire tient enfin sa
            // promesse documentée (BuildOptions.lowMemory — « tas et budgets
            // réduits, une seule travailleuse ») : le moteur ne le lisait JAMAIS,
            // deux compilations ECJ pouvaient cohabiter dans un tas réduit.
            int parallelism = request.options().lowMemory()
                    ? 1 : request.options().parallelism();
            TaskExecutor executor = new TaskExecutor(graph, events, cancellation, store,
                    parallelism, root, texts, events.idOperationBuild())
                    .withOptions(request.options());
            // Remarque de contrat : le BuildFinished émis par l'exécuteur est TOUJOURS
            // le dernier événement du build — rien ne doit être journalisé après.
            // Partie I-B, la RÉ-ÉMISSION d'après-build (chantier 8, D-43) : la
            // résolution et les tâches qui changent les racines générées ont
            // écrit — le fichier est rafraîchi SANS événement, dans le CROCHET
            // D'AVANT-FIN de l'exécuteur : l'écriture est TERMINÉE avant que
            // la trame de fin ne soit mise en file. Le client qui voit le
            // verdict relit un fichier DÉJÀ écrit, jamais une écriture en
            // course (la course cassait le nettoyage des projets de test sur
            // la CI — « Failed to delete temp directory … .forge », run
            // v0.4.11 du 2026-12-08 — et laissait un modèle périmé au
            // lecteur qui relisait au verdict).
            executor.execute(() -> {
                try {
                    WorkspaceModelFile.emitIfChanged(root, model,
                            java.time.Clock.systemDefaultZone());
                } catch (Exception emission) {
                    // Jamais l'échec du build (miroir de l'émission d'import)
                    // — et jamais un jet : la trame de fin reste la dernière
                    // parole du build.
                }
            });
            // Protocole 15 : les notifications de l'espace de travail suivent la
            // trame de fin (elles ne sont pas des ÉVÉNEMENTS de build — le
            // contrat « fin = dernier événement » tient) : ce qui a changé par
            // module, et les diagnostics groupés par fichier. Une coquille
            // (ou un pont) qui n'a pas négocié 15 n'en reçoit AUCUN.
            emitWorkspaceNotifications(events, root, modelChanged);
        } catch (ModelException model) {
            failureClean(events, buildId, start, model.getMessage());
        } catch (GraphException graph) {
            failureClean(events, buildId, start, graph.getMessage());
        } catch (Exception inattendu) {
            diagnostics.println("Écroulement du build " + buildId + " : " + inattendu);
            inattendu.printStackTrace(diagnostics);
            failureClean(events, buildId, start,
                    texts.engineInternalError(inattendu.getClass().getSimpleName(),
                            inattendu.getMessage()));
        } catch (Error errorSevere) {
            // Filet de sécurité, miroir de celui de l'exécuteur : un Error avant les
            // tâches doit terminer le build par un échec PROPRE — pas un fil qui
            // meurt en silence et un client qui attend une fin qui ne viendra
            // jamais. La trace part sur stderr : le client la capture (journal du
            // moteur). Message classé honnêtement depuis v0.2.6 : la mémoire n'est
            // qu'UNE cause possible, et le diagnostic structuré part aussi sur le
            // canal (la trace n'est plus muette sur l'origine).
            diagnostics.println("Erreur grave dans le build " + buildId + " : "
                    + errorSevere);
            errorSevere.printStackTrace(diagnostics);
            try {
                String message = SevereErrorMessages.messageForBuild(texts, errorSevere,
                        buildId);
                events.diagnostic(Diagnostic.error("moteur", message));
                failureClean(events, buildId, start, message);
            } catch (Throwable plusNothing) {
                // Le canal lui-même est épuisé : la trace stderr reste au client.
            }
        } finally {
            runningBuilds.remove(buildId);
        }
    }

    /**
     * Les notifications de l'espace de travail à l'issue d'un build (protocole
     * 15, chantier 8) : ce qui a CHANGÉ par module — dérivé des tâches qui ont
     * RÉELLEMENT tourné (état autre qu'À JOUR : la résolution → classpath,
     * les générations → sources générées, la chaîne android → android ; un
     * modèle changé → model pour TOUS les modules) — et les diagnostics du
     * build GROUPÉS PAR FICHIER.
     *
     * <p>Émises APRÈS la trame de fin (elles ne sont pas des événements de
     * build — le contrat « fin = dernier événement » tient), uniquement vers
     * un canal qui a négocié le protocole 15 (le silence d'avant reste la
     * norme des coquilles plus anciennes).</p>
     */
    private void emitWorkspaceNotifications(EventsToFrames events, Path root,
                                            boolean modelChanged) {
        if (protocolNegotiated < 15) {
            return;
        }
        if (modelChanged) {
            // Le modèle a changé : TOUS les modules qui ont tourné le voient
            // (le pont ré-ouvre l'espace de travail — lecture, jamais un
            // build). UN SEUL avis par module, quel que soit son nombre de
            // tâches.
            java.util.Set<String> modules = new java.util.LinkedHashSet<>();
            for (String taskName : events.statesTasksView().keySet()) {
                modules.add(taskName.contains(":")
                        ? taskName.substring(0, taskName.indexOf(':')) : taskName);
            }
            for (String module : modules) {
                channel.write(FrameType.WORKSPACE_CHANGED, 0, out ->
                        MessageIO.writeWorkspaceChanged(out, new WorkspaceChanged(
                                root.toString(), module,
                                WorkspaceChanged.WHAT_MODEL)));
            }
        }
        Map<String, WorkspaceChanged> changes = new java.util.LinkedHashMap<>();
        for (BuildEvent.TaskStateEvent state : events.statesTasksView().values()) {
            // Seules les tâches qui ont TOURNÉ notifient (À JOUR = rien
            // n'a changé pour l'éditeur).
            if (state.state() != BuildEvent.TaskState.SUCCEEDED
                    && state.state() != BuildEvent.TaskState.FROM_CACHE
                    && state.state() != BuildEvent.TaskState.NO_SOURCE
                    && state.state() != BuildEvent.TaskState.FAILED) {
                continue;
            }
            String taskName = state.taskName();
            String module = taskName.contains(":")
                    ? taskName.substring(0, taskName.indexOf(':')) : taskName;
            String what = null;
            // Les suffixes D-44 : les deux vocabulaires (JVM et AGP) vivent
            // côte à côte dans un même graphe.
            if (taskName.endsWith(":resolveDependencies")) {
                what = WorkspaceChanged.WHAT_CLASSPATH;
            } else if (taskName.endsWith(":generateDebugBuildConfig")
                    || taskName.endsWith(":generateDebugViewBinding")
                    || taskName.endsWith(":kspDebugKotlin")
                    || taskName.endsWith(":hiltJavaCompileDebug")
                    // Les anciens noms (module JVM) restent du même métal.
                    || taskName.endsWith(":generateBuildConfig")
                    || taskName.endsWith(":generateViewBinding")
                    || taskName.endsWith(":kspKotlin")
                    || taskName.endsWith(":rewriteHilt")) {
                what = WorkspaceChanged.WHAT_GENERATED_SOURCES;
            } else if (taskName.endsWith(":processDebugResources")
                    || taskName.endsWith(":processReleaseResources")
                    || taskName.endsWith(":bundleReleaseResources")
                    || taskName.endsWith(":processResources")
                    || taskName.endsWith(":linkResources")) {
                what = WorkspaceChanged.WHAT_ANDROID;
            }
            if (what != null) {
                changes.putIfAbsent(module + '\n' + what, new WorkspaceChanged(
                        root.toString(), module, what));
            }
        }
        for (WorkspaceChanged change : changes.values()) {
            channel.write(FrameType.WORKSPACE_CHANGED, 0, out ->
                    MessageIO.writeWorkspaceChanged(out, change));
        }
        // Les diagnostics du build, groupés par fichier — le pont les relaie
        // aux serveurs LSP (l'éditeur les affiche dans ses problèmes).
        Map<String, List<WorkspaceDiagnostic>> perFile =
                new java.util.LinkedHashMap<>();
        for (Diagnostic diagnostic : events.diagnosticsCollected()) {
            perFile.computeIfAbsent(diagnostic.file(), f -> new ArrayList<>())
                    .add(new WorkspaceDiagnostic(diagnostic.severity().name(),
                            diagnostic.file(), diagnostic.line(), diagnostic.column(),
                            diagnostic.code(),
                            jo.forge.engine.diag.SecretRedactor.write(
                                    diagnostic.message()),
                            diagnostic.tool()));
        }
        for (Map.Entry<String, List<WorkspaceDiagnostic>> entry
                : perFile.entrySet()) {
            channel.write(FrameType.WORKSPACE_DIAGNOSTICS, 0, out ->
                    MessageIO.writeWorkspaceDiagnosticsBuild(out,
                            new WorkspaceDiagnosticsBuild(root.toString(),
                                    entry.getKey(), List.copyOf(entry.getValue()))));
        }
    }

    /**
     * Termine un build en échec avant toute tâche (modèle invalide, cycle…) : un
     * {@code BuildFinished} propre avec le message, jamais d'exception sur le canal.
     */
    private void failureClean(EventsToFrames events, String buildId, long start,
                             String message) {
        events.log(BuildEvent.LogEvent.LogLevel.ERROR, message);
        events.buildFinished(new BuildEvent.BuildFinished(buildId,
                System.currentTimeMillis(), false, null,
                System.currentTimeMillis() - start, message));
    }

    /**
     * Annule un build : drapeau + interruption, attente de l'arrêt effectif, puis
     * accusé (D-08). L'accusé passe par le fil rédacteur : il suit donc, dans la
     * file, la trame de fin du build annulé (émise avant la fin du futur).
     */
    private void cancelBuild(Frame requestFrame, String buildId) {
        BuildInProgress build = runningBuilds.remove(buildId);
        boolean wasRunning = build != null;
        if (wasRunning) {
            build.cancellation().cancel();
            try {
                build.future().get(30, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Borné : l'exécuteur interrompt tout, l'attente est une ceinture.
            }
        }
        reply(requestFrame, FrameType.CANCELLED, out -> MessageIO.writeCancelled(out,
                new Cancelled(buildId, wasRunning)));
    }

    /**
     * Adaptateur événements d'exécuteur → trames du canal : conversion des
     * diagnostics internes, rédaction des secrets (D-09), journal borné (P-7),
     * trace exportable (A-13) — et, depuis le protocole 4, COMPOSITION des lignes
     * de la console par le moteur (D-21 : la coquille affiche, le moteur décide du
     * format) et application du tri demandé ({@code consoleLevel}, l'argument
     * l'équivalent des {@code -q/-i/-d} de Gradle).
     */
    private final class EventsToFrames implements TaskExecutor.BuildEvents {

        private final String buildId;
        private final Path rootProject;
        private final int protocol;
        private final BuildConsole console;
        private final Texts texts;
        private final AtomicReference<String> firstFailure = new AtomicReference<>();
        private final BoundedLog log = new BoundedLog(BoundedLog.DEFAULT_CAPACITY);
        private final Map<String, BuildEvent.TaskStateEvent> statesTasks =
                new java.util.concurrent.ConcurrentHashMap<>();
        private final Map<String, List<String>> stacksPerTask =
                new java.util.concurrent.ConcurrentHashMap<>();
        /**
         * Compteurs de mesure par tâche (chantier 0) : posés par la tâche via
         * {@code TaskContext.counter}, vidés ici vers la TRACE — jamais sur le
         * canal (aucun bump de protocole).
         */
        private final Map<String, Map<String, Long>> countersPerTask =
                new java.util.concurrent.ConcurrentHashMap<>();
        private final Map<String, Long> diagnosticsPerSeverity =
                new java.util.concurrent.ConcurrentHashMap<>();
        /** La première erreur structurée du build (la CAUSE du bloc d'échec, §7). */
        private volatile String firstErrorDiagnostic;

        /**
         * La PREMIÈRE ligne de journal ERROR du build (rapport appareil
         * v0.4.12 — kotlin-hilt) : un échec de tâche SANS diagnostic (le mur
         * des processeurs KSP, une IllegalStateException du pipeline) laissait
         * le bloc d'échec muet sur la cause — « tâche di:kspKotlin, 0 erreur,
         * 2 avertissements » ne dit rien. La ligne ERROR « Échec de la tâche :
         * message » existe déjà dans le journal : elle devient la cause de
         * repli quand aucun diagnostic structuré n'est arrivé.
         */
        private volatile String firstErrorLog;

        /**
         * Les diagnostics du build, DANS L'ORDRE (protocole 15) : ils
         * deviennent les notifications workspace/diagnostics GROUPÉES PAR
         * FICHIER à l'issue du build — le pont les relaie aux serveurs LSP.
         */
        private final List<Diagnostic> diagnosticsCollected =
                java.util.Collections.synchronizedList(new ArrayList<>());

        /**
         * L'opération de BUILD racine de l'arbre (protocole 12, §10) : ouverte
         * au premier événement, close JUSTE AVANT la trame de fin — les tâches
         * s'y rattachent comme enfants (leur parent à elles).
         */
        private final long idOperationBuild;

        EventsToFrames(String buildId, Path rootProject, int protocol,
                             BuildEvent.LogEvent.LogLevel consoleLevel, Texts texts) {
            this.buildId = buildId;
            this.rootProject = rootProject;
            this.protocol = protocol;
            this.texts = java.util.Objects.requireNonNull(texts, "texts");
            this.console = new BuildConsole(consoleLevel, texts);
            this.idOperationBuild = OperationIds.next();
            // Protocole 12 : la RACINE de l'arbre — le build lui-même. Émise
            // ICI, avant toute tâche : les opérations qui suivent (tâches,
            // résolutions, téléchargements) s'y rattachent de proche en proche.
            operation(new BuildEvent.OperationStarted(buildId,
                    System.currentTimeMillis(), idOperationBuild, 0,
                    BuildEvent.OperationKind.BUILD,
                    rootProject.getFileName().toString(), "", ""));
        }

        /**
         * Options à la Gradle du build (protocole 17, D-44) — posées par le
         * serveur AVANT l'exécution : simulation, console riche, profil,
         * cible d'installation.
         */
        private volatile boolean dryRun;
        /** {@code --console=rich} : l'en-tête de tâche AU DÉMARRAGE aussi. */
        private volatile boolean consoleRich;
        /** {@code --profile} : le rapport de performance à l'issue. */
        private volatile boolean profile;
        /** Le chemin de l'APK ciblé par installDebug (trame INSTALL_REQUEST). */
        private volatile String apkInstall;

        /** Pose les options à la Gradle du build (protocole 17, D-44). */
        EventsToFrames withOptions(jo.forge.api.BuildOptions options,
                                    String apkCible) {
            this.dryRun = options.dryRun();
            this.consoleRich = "rich".equalsIgnoreCase(options.consoleMode());
            this.profile = options.profile();
            this.apkInstall = apkCible;
            return this;
        }

        /** L'identifiant de l'opération de BUILD racine (parent des tâches). */
        long idOperationBuild() {
            return idOperationBuild;
        }

        @Override
        public String buildId() {
            return buildId;
        }

        @Override
        public void taskState(BuildEvent.TaskStateEvent event) {
            // Dégradations : FROM_CACHE (protocole 1) puis NO_SOURCE
            // (protocole 15) n'existent pas pour une coquille ancienne —
            // SUCCEEDED dit la même chose à son vocabulaire, et l'ancien
            // décodage refuserait le code filaire inconnu.
            BuildEvent.TaskState stateEmitted = event.state();
            if (stateEmitted == BuildEvent.TaskState.FROM_CACHE && protocol < 2) {
                stateEmitted = BuildEvent.TaskState.SUCCEEDED;
            } else if (stateEmitted == BuildEvent.TaskState.NO_SOURCE
                    && protocol < jo.forge.api.ProtocolVersions.PROTOCOL_NO_SOURCE) {
                stateEmitted = BuildEvent.TaskState.SUCCEEDED;
            }
            BuildEvent.TaskStateEvent emitted = stateEmitted == event.state()
                    ? event
                    : new BuildEvent.TaskStateEvent(event.buildId(), event.timestamp(),
                            event.taskName(), stateEmitted,
                            event.durationMs());
            statesTasks.put(event.taskName(), emitted);
            event(BuildEvent.TaskStateEvent.class, emitted);
            // Console du moteur (protocole 4, D-21 ; réforme D-44) : UNE
            // LIGNE PAR TÂCHE, à son ISSUE — la console PLAIN de Gradle,
            // constatée sur builds réels. Le démarrage ne paraît PAS au canal
            // (le journal de trace le garde : ce qui tournait au moment d'un
            // échec reste dit) ; les lignes de la tâche suivent sa ligne
            // (le tampon de l'exécuteur se vide APRÈS l'événement d'état).
            // Les issues à badge — UP-TO-DATE, FROM-CACHE, NO-SOURCE,
            // SKIPPED, FAILED — le port AU BOUT de la ligne, comme Gradle :
            // plus d'en-tête dupliqué, plus de NO-SOURCE invisible.
            if (emitted.state() == BuildEvent.TaskState.STARTED) {
                if (protocol >= 4) {
                    log.add(BuildEvent.LogEvent.LogLevel.INFO + " "
                            + console.lineStartupTask(emitted));
                    // --console=rich (protocole 17, D-44) : l'en-tête AU
                    // DÉMARRAGE AUSSI sur le canal — la console animée de
                    // Gradle (plain l'omet : une ligne par tâche, à l'issue).
                    if (consoleRich) {
                        consoleLine(BuildEvent.LogEvent.LogLevel.LIFECYCLE,
                                console.lineStartupTask(emitted));
                    }
                }
                return;
            }
            // --dry-run (protocole 17, D-44) : la ligne TERSE de Gradle
            // (app:x SKIPPED — sans préfixe ni tiret, la forme constatée
            // sur la simulation réelle).
            String line = dryRun
                    && emitted.state() == BuildEvent.TaskState.SKIPPED
                            ? texts.dryRunLine(":" + emitted.taskName())
                            : console.lineTask(emitted);
            if (line != null && protocol >= 4) {
                consoleLine(BuildEvent.LogEvent.LogLevel.LIFECYCLE, line);
            }
        }

        @Override
        public void log(BuildEvent.LogEvent.LogLevel level, String message) {
            String cleaned = jo.forge.engine.diag.SecretRedactor.write(message);
            if (level == BuildEvent.LogEvent.LogLevel.ERROR && firstErrorLog == null) {
                firstErrorLog = cleaned;
            }
            log.add(level + " " + cleaned);
            // L'argument de tri (consoleLevel) s'applique au canal — jamais au journal
            // de trace, qui reste complet pour le post-mortem (scan Gradle). Avant le
            // protocole 4, la coquille filtrait elle-même : son comportement d'alors
            // reste le sien (le moteur n'a jamais filtré pour elle).
            BuildEvent.LogEvent.LogLevel emitted = level;
            if (level == BuildEvent.LogEvent.LogLevel.LIFECYCLE && protocol < 4) {
                // Filet : LIFECYCLE n'existe pas dans le vocabulaire d'une coquille
                // ancienne — INFO est sa plus proche parente.
                emitted = BuildEvent.LogEvent.LogLevel.INFO;
            }
            if (protocol >= 4 && !console.visible(emitted)) {
                return;
            }
            // Constat §3.3 (E.5) : les lignes d'une tâche partent INDENTÉES sur
            // le canal, sous leur en-tête unique — le préfixe [tâche] reste
            // dans la trace (post-mortem, chaque ligne reste nommée).
            String shown = cleaned;
            if (cleaned.startsWith("[") && cleaned.contains("] ")) {
                shown = "  " + cleaned.substring(cleaned.indexOf("] ") + 2);
            }
            event(BuildEvent.LogEvent.class, new BuildEvent.LogEvent(buildId,
                    System.currentTimeMillis(), emitted, shown));
        }

        @Override
        public void progress(int total, int done) {
            event(BuildEvent.ProgressEvent.class, new BuildEvent.ProgressEvent(buildId,
                    System.currentTimeMillis(), total, done));
        }

        @Override
        public void download(BuildEvent.DownloadEvent event) {
            if (protocol >= 2) {
                event(BuildEvent.DownloadEvent.class, event);
                // Console du moteur (protocole 4) : la ligne « ↓ fichier (taille) »
                // est composée par le moteur, la coquille affiche.
                if (protocol >= 4 && event.done()) {
                    consoleLine(BuildEvent.LogEvent.LogLevel.INFO,
                            console.lineDownload(event));
                }
                return;
            }
            // Dégradation protocole 1 : pas d'événement structuré de téléchargement —
            // le journal porte le début et la fin de chaque fichier (le moteur de
            // référence affiche « Downloading … » en INFO, jamais plus finement).
            if (event.done()) {
                logAndFrame(BuildEvent.LogEvent.LogLevel.INFO,
                        texts.downloadLine(event.resource(),
                                texts.sizeReadable(event.bytesDownloaded())));
            }
        }

        @Override
        public void heartbeat(String taskName, String message, long elapsedMs) {
            if (protocol >= 3) {
                event(BuildEvent.HeartbeatEvent.class, new BuildEvent.HeartbeatEvent(
                        buildId, System.currentTimeMillis(), taskName, message,
                        elapsedMs));
            }
            // Dégradation protocole < 3 : RIEN — la pulsation n'existait pas pour
            // ces coquilles, un journal récurrent serait du bruit nouveau (le
            // silence d'avant restait leur norme ; les coquilles 3+ ont la ligne
            // vivante).
        }

        /**
         * Protocole 12 (§10) : les événements de l'arbre d'opérations ne
         * partent qu'aux coquilles qui les connaissent — une coquille plus
         * ancienne n'en reçoit AUCUN (elle a le {@code DownloadEvent} et la
         * pulsation, qui continuent d'être dérivés des mêmes opérations).
         */
        @Override
        public void operation(BuildEvent.OperationEvent operation) {
            if (protocol >= 12) {
                event(BuildEvent.OperationEvent.class, operation);
            }
        }

        /** Journalise ET émet une entrée de journal (réduction des secrets appliquée). */
        private void logAndFrame(BuildEvent.LogEvent.LogLevel level, String message) {
            String cleaned = jo.forge.engine.diag.SecretRedactor.write(message);
            log.add(level + " " + cleaned);
            event(BuildEvent.LogEvent.class, new BuildEvent.LogEvent(buildId,
                    System.currentTimeMillis(), level, cleaned));
        }

        @Override
        public void diagnostic(Diagnostic diagnostic) {
            diagnosticsPerSeverity.merge(diagnostic.severity().name(), 1L, Long::sum);
            diagnosticsCollected.add(diagnostic);
            if (diagnostic.severity() == BuildEvent.Severity.ERROR
                    && firstErrorDiagnostic == null) {
                firstErrorDiagnostic = diagnostic.message();
            }
            BuildEvent.DiagnosticEvent emitted = new BuildEvent.DiagnosticEvent(buildId,
                    System.currentTimeMillis(), diagnostic.severity(), diagnostic.file(),
                    diagnostic.line(), diagnostic.column(), diagnostic.code(),
                    jo.forge.engine.diag.SecretRedactor.write(diagnostic.message()),
                    diagnostic.tool());
            event(BuildEvent.DiagnosticEvent.class, emitted);
            // Console du moteur (protocole 4) : la ligne humaine part du moteur ;
            // l'événement structuré reste le canal de l'éditeur (saut à l'erreur).
            if (protocol >= 4) {
                consoleLine(BuildConsole.levelDiagnostic(diagnostic.severity()),
                        console.lineDiagnostic(emitted));
            }
        }

        @Override
        public void buildFinished(BuildEvent.BuildFinished finished) {
            // Bloc d'échec (R4) puis verdict : composés AVANT l'écriture de la trace
            // — le journal exporté contient la transcription console complète du
            // build (bloc et verdict inclus), et l'ordre du canal reste : lignes de
            // console, puis la trame de fin = DERNIER événement émis.
            if (protocol >= 4) {
                // Niveau du verdict (constat §2 du rapport d'analyse) : le bloc
                // d'échec et le verdict de NON-réussite partent en ERROR — comme
                // Gradle, où le « FAILURE: … » est émis au niveau le plus sévère :
                // une coquille « Silencieux » (ERROR) ne peut plus terminer un
                // build rompu sans verdict. Le verdict de réussite reste LIFECYCLE.
                if (!finished.success() && !finished.cancelled()) {
                    // Rapport appareil v0.4.12 : la cause de repli — un échec
                    // sans diagnostic structuré (KSP, IllegalStateException)
                    // prend la première ligne ERROR du journal, le message de
                    // l'échec de tâche — le bloc ne reste jamais muet.
                    String cause = firstErrorDiagnostic != null
                            ? firstErrorDiagnostic : firstErrorLog;
                    for (String line : console.blockFailure(finished,
                            diagnosticsPerSeverity, cause)) {
                        consoleLine(BuildEvent.LogEvent.LogLevel.ERROR, line);
                    }
                }
                consoleLine(finished.success()
                                ? BuildEvent.LogEvent.LogLevel.LIFECYCLE
                                : BuildEvent.LogEvent.LogLevel.ERROR,
                        console.verdict(finished));
                // Réforme D-44 : le DÉCOMPTE est une LIGNE SÉPARÉE après le
                // verdict — et comme Gradle (constaté sur builds réels), elle
                // ne paraît QUE si au moins une tâche n'a pas été exécutée.
                if (console.showsSummary(finished.message())) {
                    consoleLine(BuildEvent.LogEvent.LogLevel.LIFECYCLE,
                            finished.message());
                }
                // --profile (protocole 17, D-44) : le rapport de performance
                // du build — la table des tâches par durée, écrite sous
                // .forge/profiles/ (le genre du rapport de Gradle, en texte
                // lisible sur l'appareil).
                if (profile) {
                    writeProfile(finished);
                }
                // installDebug (protocole 17, D-44) : la demande
                // d'installation part APRÈS le verdict — la coquille seule a
                // le contexte de l'activité (PackageInstaller) ; une coquille
                // qui n'a pas négocié 17 ne la reçoit jamais.
                if (apkInstall != null && finished.success()
                        && statesTasks.containsKey(
                                jo.forge.engine.pipeline.LifecycleTasks.INSTALL_DEBUG)
                        && protocol >= 17) {
                    channel.write(jo.forge.api.FrameType.INSTALL_REQUEST, 0,
                            out -> jo.forge.api.MessageIO.writeInstallRequest(
                                    out, new jo.forge.api.InstallRequest(
                                            buildId, apkInstall)));
                }
            }
            // La trace est écrite AVANT l'émission de la fin : le client qui voit la
            // trame BuildFinished peut affirmer immédiatement que la trace existe
            // (l'ordre du canal reste : fin = dernier événement émis).
            try {
                List<BuildTrace.Task> tasks = new ArrayList<>();
                statesTasks.values().stream()
                        .sorted(java.util.Comparator.comparing(
                                BuildEvent.TaskStateEvent::taskName))
                        .forEach(state -> tasks.add(new BuildTrace.Task(
                                state.taskName(), state.state().name(), state.durationMs(),
                                stacksPerTask.getOrDefault(state.taskName(), List.of()),
                                countersPerTask.getOrDefault(state.taskName(), Map.of()))));
                new BuildTrace(buildId, rootProject.toString(), EngineVersion.CURRENT,
                        tasks, new java.util.LinkedHashMap<>(diagnosticsPerSeverity),
                        log.copy())
                        .write(rootProject.resolve(".forge").resolve("traces"),
                                finished.durationMs(), finished.success());
            } catch (IOException e) {
                diagnostics.println("Trace de build non écrite (" + buildId + ") : "
                        + e.getMessage());
            }
            // Console du moteur (protocole 4) : le bloc d'échec et le verdict ont
            // déjà été composés ci-dessus, AVANT l'écriture de la trace (journal
            // complet) — le contrat « BuildFinished toujours dernier » tient : le
            // verdict précède, il n'a pas de successeur.
            //
            // Protocole 12 : la RACINE de l'arbre se ferme ici — l'opération de
            // build reçoit son issue AVANT la trame de fin (règle 1 : tout début
            // a exactement une issue ; la trame de fin reste le DERNIER événement).
            operation(new BuildEvent.OperationFinished(buildId,
                    System.currentTimeMillis(), idOperationBuild,
                    finished.cancelled()
                            ? BuildEvent.OperationOutcome.CANCELLED
                            : finished.success()
                                    ? BuildEvent.OperationOutcome.SUCCESS
                                    : BuildEvent.OperationOutcome.FAILED,
                    finished.durationMs(), ""));
            event(BuildEvent.BuildFinished.class, finished);
        }

        /**
         * Journalise puis émet une ligne composée par la console du moteur : le
         * journal de trace reçoit TOUT (transcription complète, post-mortem) et le
         * canal reçoit la ligne SEULEMENT si elle passe le tri demandé — le point
         * unique où l'argument de console s'applique aux lignes composées.
         */
        private void consoleLine(BuildEvent.LogEvent.LogLevel level, String line) {
            log.add(level + " " + line);
            if (!console.visible(level)) {
                return; // Tri par argument (consoleLevel) : la ligne ne part pas.
            }
            event(BuildEvent.LogEvent.class, new BuildEvent.LogEvent(buildId,
                    System.currentTimeMillis(), level, line));
        }

        @Override
        public String lastFailure() {
            return firstFailure.get();
        }

        @Override
        public void taskFailed(String taskName) {
            firstFailure.compareAndSet(null, taskName);
        }

        /**
         * Pile d'exception d'une tâche échouée (R2, constat L-2) : chaque ligne
         * part au niveau DEBUG sur le canal (l'équivalent du {@code --stacktrace},
         * invisible au niveau par défaut) et rejoint TOUJOURS le journal — donc
         * la trace JSON — pour le post-mortem.
         */
        @Override
        public void failureStack(String taskName, List<String> stack) {
            stacksPerTask.put(taskName, List.copyOf(stack));
            for (String line : stack) {
                consoleLine(BuildEvent.LogEvent.LogLevel.DEBUG, line);
            }
        }

        /**
         * Compteurs d'une tâche terminée (chantier 0) : conservés pour la TRACE
         * JSON — le banc de performances et le post-mortem les lisent là, le
         * canal n'en parle jamais (aucun changement de protocole).
         */
        @Override
        public void taskCounters(String taskName, Map<String, Long> counters) {
            if (counters != null && !counters.isEmpty()) {
                countersPerTask.put(taskName, Map.copyOf(counters));
            }
        }

        /** Les états finaux des tâches du build (la vue du protocole 15). */
        Map<String, BuildEvent.TaskStateEvent> statesTasksView() {
            return statesTasks;
        }

        /** Les diagnostics du build dans l'ordre (la vue du protocole 15). */
        List<Diagnostic> diagnosticsCollected() {
            synchronized (diagnosticsCollected) {
                return List.copyOf(diagnosticsCollected);
            }
        }

        /**
         * Écrit le rapport de performance ({@code --profile}, protocole 17,
         * D-44) : la table des tâches par durée —
         * {@code .forge/profiles/<buildId>.txt}. Un confort : son échec ne
         * casse jamais le build.
         */
        private void writeProfile(BuildEvent.BuildFinished finished) {
            try {
                java.nio.file.Path directory = rootProject.resolve(".forge")
                        .resolve("profiles");
                java.nio.file.Files.createDirectories(directory);
                java.nio.file.Path file = directory.resolve(buildId + ".txt");
                StringBuilder report = new StringBuilder();
                report.append("--profile — build ").append(buildId).append('\n');
                report.append(texts.buildSuccess(
                        texts.durationReadable(finished.durationMs())))
                        .append('\n').append('\n');
                statesTasks.values().stream()
                        .filter(state -> state.durationMs() > 0)
                        .sorted((a, b) -> Long.compare(b.durationMs(),
                                a.durationMs()))
                        .forEach(state -> report.append(String.format(
                                java.util.Locale.ROOT, "  %8s  :%s%n",
                                texts.durationReadable(state.durationMs()),
                                state.taskName())));
                java.nio.file.Files.writeString(file, report.toString());
            } catch (java.io.IOException reportImpossible) {
                // Un confort, jamais le build.
            }
        }

        /** Émet un événement sur le canal (toujours dans l'ordre d'appel). */
        private void event(Class<?> type, BuildEvent event) {
            channel.write(FrameType.BUILD_EVENT, 0,
                    out -> MessageIO.writeBuildEvent(out, event));
        }
    }

    /**
     * Fil rédacteur du canal : TOUTES les trames du serveur (poignée de main,
     * accusés, événements de build) passent par cette file FIFO vidée par un seul
     * thread, qui vit aussi longtemps que le serveur.
     *
     * <p>Pourquoi : les événements sont émis par les threads de tâches du build,
     * qui sont éphémères (le pool est arrêté à chaque fin de build). Un canal
     * multi-écrivains rend le lecteur fragile au premier écrivain mort —
     * {@code PipedInputStream} lève {@code Write end dead} dès que le dernier
     * écrivain du tube disparaît, même si d'autres trames sont encore à venir
     * (flocon CI : {@code BuildEngineServerTest}, build terminé sans que le client
     * voie la trame de fin). Avec un rédacteur unique et durable, le dernier
     * écrivain ne meurt qu'à l'arrêt du serveur — après vidange de la file.</p>
     *
     * <p>Ordre : l'ordre d'émission est l'ordre de mise en file, donc l'ordre du
     * canal — y compris « BuildFinished avant CANCELLED » (l'accusé d'annulation
     * n'est mis en file qu'après l'attente du build, dont la trame de fin est déjà
     * en file) et « BUILD_STARTED avant tout événement du build ».</p>
     */
    private final class WriterChannel {

        private final BlockingQueue<Writing> file = new LinkedBlockingQueue<>();
        private final Thread thread;
        private volatile boolean closed;

        WriterChannel() {
            thread = new Thread(this::loop, "forge-rédacteur");
            thread.setDaemon(true);
            thread.start();
        }

        /**
         * Met une trame en file (appelé par le lecteur du canal et les builds).
         *
         * @param type          type de la trame.
         * @param corrélation   identifiant de corrélation.
         * @param charge        encodeur de la charge utile.
         */
        void write(FrameType type, long correlation,
                    FrameWriter.PayloadWriter load) {
            if (closed) {
                return; // Serveur arrêté : les dernières trames sont abandonnées.
            }
            file.add(new Writing(type, correlation, load));
        }

        /** Vide la file puis arrête le rédacteur (fin de serve). */
        void close() {
            closed = true;
            file.add(new Writing(null, 0, null)); // Pastille d'arrêt.
            try {
                thread.join(TimeUnit.SECONDS.toMillis(5));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void loop() {
            try {
                while (true) {
                    Writing writing = file.take();
                    if (writing.load() == null) {
                        return; // Pastille : tout ce qui précède est déjà écrit.
                    }
                    try {
                        writer.write(writing.type(), writing.correlation(),
                                writing.load());
                    } catch (RuntimeException encodage) {
                        // Une charge invalide ne doit pas tuer le rédacteur : la
                        // trame est perdue, le canal continue.
                        diagnostics.println("Trame non écrite (encodage) : "
                                + encodage.getMessage());
                    }
                }
            } catch (InterruptedException end) {
                Thread.currentThread().interrupt();
            } catch (IOException channelLost) {
                // Le pair a fermé le canal : plus rien ne passera.
                diagnostics.println("Canal de sortie fermé par le pair : "
                        + channelLost.getMessage());
                closed = true;
            }
        }

        /** Une trame en attente (charge nulle = pastille d'arrêt). */
        private record Writing(FrameType type, long correlation,
                                FrameWriter.PayloadWriter load) {
        }
    }

    /**
     * Répond à une requête en réutilisant son identifiant de corrélation — via le fil
     * rédacteur, pour un canal à écrivain unique.
     */
    private void reply(Frame request, FrameType type,
                       FrameWriter.PayloadWriter payload) {
        channel.write(type, request.correlationId(), payload);
    }

    /**
     * Décode la charge utile d'une trame avec le décodeur donné.
     */
    private <T> T decode(Frame frame, PayloadReader<T> reader) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(frame.payload()));
        return reader.readFrom(in);
    }

    /** Lecteur de charge utile typé. */
    @FunctionalInterface
    private interface PayloadReader<T> {

        /**
         * Décode un message depuis le flux.
         *
         * @param in flux source.
         * @return le message décodé.
         * @throws IOException en cas d'erreur de lecture.
         */
        T readFrom(DataInputStream in) throws IOException;
    }

    private long uptimeMillis() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - START_TIME);
    }
}
