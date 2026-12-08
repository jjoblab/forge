package jo.forge.client;

import jo.forge.api.BuildEvent;
import jo.forge.api.BuildRequest;
import jo.forge.api.BuildStarted;
import jo.forge.api.Cancelled;
import jo.forge.api.CancelRequest;
import jo.forge.api.ClientHello;
import jo.forge.api.Frame;
import jo.forge.api.FrameType;
import jo.forge.api.Hello;
import jo.forge.api.MessageIO;
import jo.forge.api.ProtocolVersions;
import jo.forge.api.Status;
import jo.forge.api.TasksRequest;
import jo.forge.api.TasksResponse;
import jo.forge.api.WorkspaceAnalyzeKotlin;
import jo.forge.api.WorkspaceAndroidData;
import jo.forge.api.WorkspaceAndroidRequest;
import jo.forge.api.WorkspaceChanged;
import jo.forge.api.WorkspaceClasspathRequest;
import jo.forge.api.WorkspaceClasspaths;
import jo.forge.api.WorkspaceDiagnosticsBuild;
import jo.forge.api.WorkspaceKotlinAnalysis;
import jo.forge.api.WorkspaceModel;
import jo.forge.api.WorkspaceOpen;
import jo.forge.api.WorkspacePrepared;
import jo.forge.api.WorkspacePrepareRequest;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Client du moteur : lance la VM enfant, négocie le protocole puis expose les fonctions
 * du contrat (ping, état, build, annulation, arrêt).
 *
 * <p>Utilisation :</p>
 * <pre>{@code
 * EngineClient client = EngineClient.launch(
 *         new JavaVmLauncher(), spec, "1.2.3", événements -> ...);
 * Status état = client.status().get(5, TimeUnit.SECONDS);
 * client.startBuild(requête);
 * client.shutdown().get(5, TimeUnit.SECONDS);
 * }</pre>
 *
 * <p>La négociation suit la décision D-07 : le moteur annonce sa plage de protocole ;
 * la coquille refuse proprement si sa version n'y entre pas, le moteur refuse
 * proprement la version choisie si elle sort de la sienne. Les événements de build
 * arrivent en flux vers le consommateur unique donné au lancement.</p>
 */
public final class EngineClient {

    /** Délai par défaut des requêtes en secondes. */
    private static final int DEFAULT_TIMEOUT_SECONDS = 15;

    /** Délai des requêtes courtes (état, sonde, arrêt) en secondes. */
    private static final int TIMEOUT_SHORT_S = 15;

    /**
     * Délai de l'accusé de DÉMARRAGE d'un build ou d'un sync (le moteur lit le
     * modèle et dresse le graphe avant d'accuser — un appareil modeste peut être
     * lent), en secondes.
     */
    private static final int TIMEOUT_STARTUP_S = 60;

    /**
     * Délai de l'accusé d'ANNULATION : il n'arrive qu'une fois le build TOTALEMENT
     * arrêté (exigence D-08) — un dexage en cours doit finir son seau, en secondes.
     */
    private static final int TIMEOUT_CANCELLATION_S = 180;

    private final EngineConnection connection;
    private final Hello hello;
    /** Version de protocole effectivement négociée à la poignée de main. */
    private final int protocolNegotiated;

    private EngineClient(EngineConnection connection, Hello hello, int protocolNegotiated) {
        this.connection = connection;
        this.hello = hello;
        this.protocolNegotiated = protocolNegotiated;
    }

    /**
     * Lance le moteur, attend sa poignée de main et répond la nôtre.
     *
     * @param launcher      stratégie de lancement de la VM (appareil ou développement).
     * @param spec          description de la VM moteur.
     * @param shellVersion  version de la coquille (journal et diagnostic côté moteur).
     * @param eventConsumer consommateur des événements de build (appelé depuis le thread
     *                      lecteur ; doit être rapide et non bloquant).
     * @param onDead        rappel de mort du moteur (redémarrage, diagnostic).
     * @return le client connecté, protocole négocié.
     * @throws EngineConnection.EngineConnectionException si le lancement, la poignée de
     *         main ou la négociation échoue.
     */
    public static EngineClient launch(VmLauncher launcher, VmSpec spec, String shellVersion,
                                      Consumer<BuildEvent> eventConsumer, Runnable onDead) {
        return launch(launcher, spec, shellVersion, eventConsumer, onDead, null);
    }

    /**
     * Lance le moteur en écoutant, en plus, son journal de diagnostics : chaque ligne
     * que le processus moteur écrit sur stderr (traces d'écroulement, exceptions non
     * attrapées) est transmise au consommateur et conservée dans le journal borné du
     * client ({@link #journalErreurs()}) — la coquille s'en sert pour déboguer une mort
     * du moteur sur appareil.
     *
     * @param launcher      stratégie de lancement de la VM (appareil ou développement).
     * @param spec          description de la VM moteur.
     * @param shellVersion  version de la coquille (journal et diagnostic côté moteur).
     * @param eventConsumer consommateur des événements de build (appelé depuis le thread
     *                      lecteur ; doit être rapide et non bloquant).
     * @param onDead        rappel de mort du moteur (redémarrage, diagnostic).
     * @param engineLog consommateur des lignes de stderr du moteur (null : journal
     *                      interne seul) ; appelé depuis le fil de drainage.
     * @return le client connecté, protocole négocié.
     * @throws EngineConnection.EngineConnectionException si le lancement, la poignée de
     *         main ou la négociation échoue.
     */
    public static EngineClient launch(VmLauncher launcher, VmSpec spec, String shellVersion,
                                      Consumer<BuildEvent> eventConsumer, Runnable onDead,
                                      Consumer<String> logEngine) {
        Process process;
        try {
            process = launcher.start(spec);
        } catch (IOException ioError) {
            throw new EngineConnection.EngineConnectionException(
                    "Lancement du moteur impossible : " + ioError.getMessage(), ioError);
        }
        CompletableFuture<Frame> helloFrame = new CompletableFuture<>();
        EngineConnection connection = new EngineConnection(process, eventConsumer,
                helloFrame::complete, onDead, logEngine);
        connection.start();

        // La poignée de main est une trame spontanée : on l'attend sur le flux.
        HelloHandshake handshake = awaitHello(connection, helloFrame);
        int chosen = chooseProtocol(handshake.hello());
        ClientHello clientHello = new ClientHello(shellVersion, chosen);
        Frame acknowledgement = bounded(connection
                .request(FrameType.CLIENT_HELLO, out -> MessageIO.writeClientHello(
                        out, clientHello)), DEFAULT_TIMEOUT_SECONDS,
                "l'accusé de poignée de main").join();
        if (acknowledgement.type() == FrameType.PROTOCOL_ERROR) {
            connection.kill();
            throw new EngineConnection.EngineConnectionException(
                    "Moteur incompatible : " + decodeError(acknowledgement));
        }
        if (acknowledgement.type() != FrameType.CLIENT_HELLO) {
            connection.kill();
            throw new EngineConnection.EngineConnectionException(
                    "Accusé de poignée de main inattendu : " + acknowledgement.type());
        }
        return new EngineClient(connection, handshake.hello(), chosen);
    }

    /**
     * Poignée de main reçue au lancement.
     *
     * @return le message {@code HELLO} du moteur.
     */
    public Hello hello() {
        return hello;
    }

    /**
     * Version de protocole négociée avec ce moteur : la capacité RÉELLE du canal
     * (pas la plage annoncée par {@link #hello()}). La coquille s'en sert pour ses
     * dégradations — depuis le protocole 4, une coquille moderne n'affiche plus que
     * les lignes de console COMPOSÉES PAR LE MOTEUR (D-21) ; face à un moteur plus
     * ancien, elle retombe sur sa composition locale d'avant.
     *
     * @return la version négociée (entier positif).
     */
    public int protocolVersion() {
        return protocolNegotiated;
    }

    /**
     * Journal de diagnostics du moteur : lignes de stderr capturées en continu, bornées
     * aux 500 dernières — vide si le moteur n'a rien écrit.
     *
     * @return la copie des lignes.
     */
    public List<String> logErrors() {
        return connection.logErrors();
    }

    /**
     * Code de sortie du moteur (0 = propre, négatif = signal, positif = échec interne),
     * ou {@code null} tant que le processus vit.
     *
     * @return le code, ou null.
     */
    public Integer codeExited() {
        return connection.codeExited();
    }

    /**
     * Interroge l'état du moteur.
     *
     * @return le futur de l'état.
     */
    public CompletableFuture<Status> status() {
        return bounded(connection.request(FrameType.STATUS_REQUEST, out -> { })
                        .thenApply(frame -> decode(frame, MessageIO::readStatus)),
                TIMEOUT_SHORT_S, "status");
    }

    /**
     * Sonde la vivacité du moteur.
     *
     * @return le futur de l'horodatage moteur du pong.
     */
    public CompletableFuture<Long> ping() {
        return bounded(connection.request(FrameType.PING, out -> { })
                        .thenApply(frame -> decode(frame, MessageIO::readPong).engineTimestamp()),
                TIMEOUT_SHORT_S, "ping");
    }

    /**
     * Lance un build ; les événements arrivent en flux vers le consommateur.
     *
     * @param request la requête de build.
     * @return le futur de l'accusé de démarrage (identifiant acté par le moteur).
     */
    public CompletableFuture<BuildStarted> startBuild(BuildRequest request) {
        return bounded(connection.request(FrameType.START_BUILD,
                        out -> MessageIO.writeBuildRequest(out, request))
                        .thenApply(frame -> decode(frame, MessageIO::readBuildStarted)),
                TIMEOUT_STARTUP_S, "le démarrage du build");
    }

    /**
     * Lance un sync : résolution des dépendances et préparation du modèle, SANS
     * compilation (protocole 2 ; un moteur ancien refuse proprement la trame).
     * Les événements arrivent en flux vers le consommateur, la fin reste un
     * {@code BuildFinished}.
     *
     * @param request la requête (mêmes champs qu'un build).
     * @return le futur de l'accusé de démarrage (identifiant acté par le moteur).
     */
    public CompletableFuture<BuildStarted> sync(BuildRequest request) {
        // Garde-fou : une trame inconnue TUE le lecteur d'un moteur plus ancien —
        // le refus doit venir de la coquille, jamais du moteur.
        if (hello.protocolMax() < 2) {
            CompletableFuture<BuildStarted> refusal = new CompletableFuture<>();
            refusal.completeExceptionally(new EngineConnection.EngineConnectionException(
                    "Sync non supporté : le moteur installé est trop ancien "
                            + "(protocole " + hello.protocolMax() + " < 2) — mettez "
                            + "le moteur à jour"));
            return refusal;
        }
        return bounded(connection.request(FrameType.SYNC_BUILD,
                        out -> MessageIO.writeBuildRequest(out, request))
                        .thenApply(frame -> {
                            if (frame.type() == FrameType.PROTOCOL_ERROR) {
                                // Moteur plus ancien que le protocole 2 : refus propre, le
                                // canal reste ouvert pour les builds ordinaires.
                                throw new EngineConnection.EngineConnectionException(
                                        "Sync non supporté par ce moteur (protocole trop ancien)"
                                                + " : " + decodeError(frame));
                            }
                            return decode(frame, MessageIO::readBuildStarted);
                        }),
                TIMEOUT_STARTUP_S, "le sync");
    }

    /**
     * Demande le répertoire des tâches d'un projet (protocole 5) : une LECTURE,
     * jamais un build — l'équivalent de {@code gradlew tasks}. Le moteur répond
     * en une trame : descripteurs (nom, groupe, description, dépendances, tâches
     * de cycle de vie {@code assemble}/{@code clean}).
     *
     * @param projectRoot racine du projet (dossier contenant {@code forge.json}).
     * @return le futur du répertoire.
     */
    public CompletableFuture<TasksResponse> tasks(String projectRoot) {
        return tasks(projectRoot, null);
    }

    /**
     * Demande le répertoire des tâches D'UN SOUS-ENSEMBLE de modules (protocole
     * 6, décision D-23 — l'équivalent de {@code gradlew :core:tasks}) : le
     * moteur filtre le graphe aux modules demandés et y dérive les agrégats
     * propres ({@code core:assemble}, {@code core:clean}).
     *
     * <p>La liste part en fin de charge : un moteur plus ancien l'ignore (trame
     * bornée), la forme reste « tout le projet » — le champ est sans risque
     * même face à un protocole 5. Une liste vide ou nulle demande tout le
     * projet ; un module inconnu est refusé proprement par le moteur.</p>
     *
     * @param projectRoot racine du projet (dossier contenant {@code forge.json}).
     * @param modules     modules demandés (noms sans préfixe) ; vide ou nul =
     *                    tout le projet.
     * @return le futur du répertoire du sous-ensemble.
     */
    public CompletableFuture<TasksResponse> tasks(String projectRoot,
                                                  List<String> modules) {
        // Garde-fou : une trame inconnue TUE le lecteur d'un moteur plus ancien —
        // le refus doit venir de la coquille, jamais du moteur.
        if (hello.protocolMax() < 5) {
            CompletableFuture<TasksResponse> refusal = new CompletableFuture<>();
            refusal.completeExceptionally(new EngineConnection.EngineConnectionException(
                    "Répertoire de tâches non supporté : le moteur installé est trop "
                            + "ancien (protocole " + hello.protocolMax() + " < 5) — "
                            + "mettez le moteur à jour"));
            return refusal;
        }
        return bounded(connection.request(FrameType.TASKS_REQUEST,
                        out -> MessageIO.writeTasksRequest(out,
                                new TasksRequest(projectRoot, modules)))
                        .thenApply(frame -> {
                            if (frame.type() == FrameType.PROTOCOL_ERROR) {
                                throw new EngineConnection.EngineConnectionException(
                                        "Répertoire de tâches refusé par le moteur : "
                                                + decodeError(frame));
                            }
                            if (frame.type() == FrameType.INTERNAL_ERROR) {
                                throw new EngineConnection.EngineConnectionException(
                                        decodeError(frame));
                            }
                            return decode(frame, MessageIO::readTasksResponse);
                        }),
                TIMEOUT_STARTUP_S, "le répertoire de tâches");
    }

    /**
     * Annule un build ; l'accusé n'arrive qu'une fois le build totalement arrêté
     * (exigence D-08).
     *
     * @param buildId identifiant du build à annuler.
     * @return le futur de l'accusé d'annulation.
     */
    public CompletableFuture<Cancelled> cancel(String buildId) {
        return bounded(connection.request(FrameType.CANCEL_BUILD,
                        out -> MessageIO.writeCancelRequest(out, new CancelRequest(buildId)))
                        .thenApply(frame -> decode(frame, MessageIO::readCancelled)),
                TIMEOUT_CANCELLATION_S, "l'annulation");
    }

    /**
     * Demande l'arrêt propre du moteur puis ferme le canal.
     *
     * @return le futur complété quand l'arrêt est envoyé (la mort suit de près).
     */
    public CompletableFuture<Void> shutdown() {
        return bounded(connection.request(FrameType.SHUTDOWN, out -> { })
                        .thenApply(frame -> (Void) null),
                TIMEOUT_SHORT_S, "l'arrêt");
    }

    /**
     * Notifie le moteur d'une PRESSION MÉMOIRE du système (protocole 13,
     * chantier 1 de la feuille de route) : la coquille traduit ici son
     * {@code onTrimMemory} — elle est la composante visible du processus, elle
     * seule reçoit le signal. Le moteur relayera à son travailleur de
     * compilation : vidage des caches, ou arrêt franc si critique (il
     * redémarrera paresseusement à la prochaine compilation).
     *
     * <p>Notification SANS réponse : l'envoi est immédiat, rien n'est attendu.
     * Best effort : si le canal est mort, l'exception part — l'appelant
     * l'avale (le moteur mort n'a plus de travailleur à soulager).</p>
     *
     * @param critique {@code true} si le système est à court de mémoire
     *                 ({@code TRIM_MEMORY_RUNNING_LOW} et au-delà) : arrêt
     *                 franc du travailleur ; {@code false} : simple vidage des
     *                 caches.
     * @throws IOException si l'écriture sur le canal échoue (moteur mort).
     */
    public void memoryPressure(boolean critical) throws IOException {
        connection.send(FrameType.MEMORY_PRESSURE,
                out -> MessageIO.writeMemoryPressure(out, critical));
    }

    // ---- Espace de travail (protocole 15, chantier 8) -----------------------
    // La bibliothèque cliente du pont :forge-bridge (code-lsp historique) VIT ICI — le
    // module :client (pur Java, dépendant de :api seul) se publie avec
    // forge-api (./gradlew publishToMavenLocal) : « un petit jar, sans
    // dépendance lourde » (feuille de route, 8.2).

    /** Délai des demandes de l'espace de travail (lectures + analyse), en secondes. */
    private static final long TIMEOUT_WORKSPACE_S = 60;

    /** Délai de la PRÉPARATION (résolution, générations — peut télécharger), en secondes. */
    private static final long TIMEOUT_PREPARE_S = 600;

    /** Les écoutes des notifications de l'espace de travail (posées à la volée). */
    private final java.util.List<java.util.function.Consumer<WorkspaceChanged>>
            listenersChanged = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.List<java.util.function.Consumer<WorkspaceDiagnosticsBuild>>
            listenersDiagnostics = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * Le protocole « espace de travail » est-il disponible sur CE moteur ?
     *
     * @return vrai si le moteur installé connaît le protocole 15.
     */
    public boolean workspaceAvailable() {
        return hello.protocolMax() >= 15;
    }

    /**
     * Abonne une écoute aux notifications de CHANGEMENT de l'espace de travail
     * ({@code workspace/changed}) : ce qui a changé dans un module à l'issue
     * d'un build — le pont reconfigure À CHAUD le module touché.
     *
     * @param listener l'écoute (appelée depuis le thread lecteur : rapide,
     *                 jamais bloquante).
     */
    public void onWorkspaceChanged(java.util.function.Consumer<WorkspaceChanged> listener) {
        ensureWorkspaceListening();
        listenersChanged.add(listener);
    }

    /**
     * Abonne une écoute aux diagnostics de build groupés par fichier
     * ({@code workspace/diagnosticsBuild}) — le pont les relaie aux serveurs
     * LSP.
     *
     * @param listener l'écoute (appelée depuis le thread lecteur : rapide,
     *                 jamais bloquante).
     */
    public void onWorkspaceDiagnostics(
            java.util.function.Consumer<WorkspaceDiagnosticsBuild> listener) {
        ensureWorkspaceListening();
        listenersDiagnostics.add(listener);
    }

    /** Pose l'écoute spontanée du canal si elle ne l'est pas déjà (une fois). */
    private void ensureWorkspaceListening() {
        if (workspaceListening.compareAndSet(false, true)) {
            connection.spontaneousSecondary(frame -> {
                if (frame.type() == FrameType.WORKSPACE_CHANGED) {
                    WorkspaceChanged changed = decode(frame,
                            MessageIO::readWorkspaceChanged);
                    for (java.util.function.Consumer<WorkspaceChanged> listener
                            : listenersChanged) {
                        listener.accept(changed);
                    }
                } else if (frame.type() == FrameType.WORKSPACE_DIAGNOSTICS) {
                    WorkspaceDiagnosticsBuild diagnostics = decode(frame,
                            MessageIO::readWorkspaceDiagnosticsBuild);
                    for (java.util.function.Consumer<WorkspaceDiagnosticsBuild> listener
                            : listenersDiagnostics) {
                        listener.accept(diagnostics);
                    }
                }
            });
        }
    }

    /** L'écoute spontanée de l'espace de travail est-elle déjà posée. */
    private final java.util.concurrent.atomic.AtomicBoolean workspaceListening =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Ouvre l'espace de travail d'un projet (protocole 15) : le modèle VU PAR
     * L'ÉDITEUR — modules, racines de sources (générées comprises), niveau
     * Java, Kotlin (Compose, plugins), écarts d'import. Une LECTURE, jamais un
     * build.
     *
     * @param projectRoot la racine du projet.
     * @return le futur du modèle de l'espace de travail.
     */
    public CompletableFuture<WorkspaceModel> workspaceOpen(String projectRoot) {
        CompletableFuture<WorkspaceModel> refusal = refuseIfWorkspaceAbsent();
        if (refusal != null) {
            return refusal;
        }
        return bounded(connection.request(FrameType.WORKSPACE_OPEN,
                        out -> MessageIO.writeWorkspaceOpen(out,
                                new WorkspaceOpen(projectRoot)))
                        .thenApply(frame -> workspace(frame, FrameType.WORKSPACE_MODEL,
                                MessageIO::readWorkspaceModel, "l'ouverture")),
                TIMEOUT_WORKSPACE_S, "l'ouverture de l'espace de travail");
    }

    /**
     * Demande le classpath ordonné d'un module pour une portée (protocole 15)
     * — compile, test, ksp ou processors : entrées ordonnées, sha256 par
     * entrée, répertoire d'explosion des AAR.
     *
     * @param projectRoot la racine du projet.
     * @param module      le module.
     * @param scope       la portée ({@code compile}, {@code test}, {@code ksp},
     *                    {@code processors}).
     * @return le futur du classpath.
     */
    public CompletableFuture<WorkspaceClasspaths> workspaceClasspath(String projectRoot,
                                                                     String module,
                                                                     String scope) {
        CompletableFuture<WorkspaceClasspaths> refusal = refuseIfWorkspaceAbsent();
        if (refusal != null) {
            return refusal;
        }
        return bounded(connection.request(FrameType.WORKSPACE_CLASSPATH,
                        out -> MessageIO.writeWorkspaceClasspathRequest(out,
                                new WorkspaceClasspathRequest(projectRoot, module,
                                        scope)))
                        .thenApply(frame -> workspace(frame,
                                FrameType.WORKSPACE_CLASSPATHS,
                                MessageIO::readWorkspaceClasspaths, "le classpath")),
                TIMEOUT_WORKSPACE_S, "le classpath de l'espace de travail");
    }

    /**
     * Demande les données Android d'un module (protocole 15) : champ pour
     * champ celles de {@code ContractAndroidEngine} de lspjava, plus
     * {@code android.jar} et les AAR explosés (manifeste, res, R.txt).
     *
     * @param projectRoot la racine du projet.
     * @param module      le module (doit porter une facette Android).
     * @return le futur des données Android.
     */
    public CompletableFuture<WorkspaceAndroidData> workspaceAndroid(String projectRoot,
                                                                    String module) {
        CompletableFuture<WorkspaceAndroidData> refusal = refuseIfWorkspaceAbsent();
        if (refusal != null) {
            return refusal;
        }
        return bounded(connection.request(FrameType.WORKSPACE_ANDROID,
                        out -> MessageIO.writeWorkspaceAndroidRequest(out,
                                new WorkspaceAndroidRequest(projectRoot, module)))
                        .thenApply(frame -> workspace(frame,
                                FrameType.WORKSPACE_ANDROID_DATA,
                                MessageIO::readWorkspaceAndroidData, "les données android")),
                TIMEOUT_WORKSPACE_S, "les données android de l'espace de travail");
    }

    /**
     * Prépare l'espace de travail (protocole 15) : exécute UNIQUEMENT les
     * générations utiles à l'éditeur — résolution (AAR explosés, R.txt),
     * BuildConfig, ViewBinding, KSP — sans dex ni empaquetage. L'ouverture
     * d'un projet côté éditeur : tout existe avant la première complétion.
     *
     * @param projectRoot la racine du projet.
     * @param module      le SEUL module à préparer ; vide ou null : TOUS.
     * @return le futur des racines générées.
     */
    public CompletableFuture<WorkspacePrepared> workspacePrepare(String projectRoot,
                                                                 String module) {
        CompletableFuture<WorkspacePrepared> refusal = refuseIfWorkspaceAbsent();
        if (refusal != null) {
            return refusal;
        }
        return bounded(connection.request(FrameType.WORKSPACE_PREPARE,
                        out -> MessageIO.writeWorkspacePrepareRequest(out,
                                new WorkspacePrepareRequest(projectRoot, module)))
                        .thenApply(frame -> workspace(frame,
                                FrameType.WORKSPACE_PREPARED,
                                MessageIO::readWorkspacePrepared, "la préparation")),
                TIMEOUT_PREPARE_S, "la préparation de l'espace de travail");
    }

    /**
     * Demande l'analyse Kotlin faisant autorité (protocole 15) : la
     * compilation K2 incrémentale sans écriture de sortie, contenus non
     * enregistrés compris — le second niveau de diagnostics du plan d'espace de travail (code-lsp historique).
     *
     * @param request la requête (module, fichiers modifiés, contenus non
     *                enregistrés, version du document).
     * @return le futur de l'analyse (diagnostics K2, voie, durée).
     */
    public CompletableFuture<WorkspaceKotlinAnalysis> workspaceAnalyzeKotlin(
            WorkspaceAnalyzeKotlin request) {
        CompletableFuture<WorkspaceKotlinAnalysis> refusal = refuseIfWorkspaceAbsent();
        if (refusal != null) {
            return refusal;
        }
        return bounded(connection.request(FrameType.WORKSPACE_ANALYZE_KOTLIN,
                        out -> MessageIO.writeWorkspaceAnalyzeKotlin(out, request))
                        .thenApply(frame -> workspace(frame,
                                FrameType.WORKSPACE_KOTLIN_ANALYSIS,
                                MessageIO::readWorkspaceKotlinAnalysis, "l'analyse Kotlin")),
                TIMEOUT_WORKSPACE_S, "l'analyse Kotlin de l'espace de travail");
    }

    /** Le refus franc d'un moteur sans le protocole 15 (avant toute trame). */
    private <T> CompletableFuture<T> refuseIfWorkspaceAbsent() {
        if (workspaceAvailable()) {
            return null;
        }
        CompletableFuture<T> refusal = new CompletableFuture<>();
        refusal.completeExceptionally(new EngineConnection.EngineConnectionException(
                "Espace de travail non supporté : le moteur installé est trop "
                        + "ancien (protocole " + hello.protocolMax() + " < 15) — "
                        + "mettez le moteur à jour"));
        return refusal;
    }

    /** Décode une réponse de l'espace de travail (ou l'erreur franche du moteur). */
    private <T> T workspace(Frame frame, FrameType expected, Decoder<T> decoder,
                            String request) {
        if (frame.type() == FrameType.PROTOCOL_ERROR) {
            throw new EngineConnection.EngineConnectionException(
                    "Espace de travail refusé par le moteur : " + decodeError(frame));
        }
        if (frame.type() == FrameType.INTERNAL_ERROR) {
            throw new EngineConnection.EngineConnectionException(
                    request + " échoué : " + decodeError(frame));
        }
        if (frame.type() != expected) {
            throw new EngineConnection.EngineConnectionException(
                    "Réponse inattendue à " + request + " : " + frame.type());
        }
        return decode(frame, decoder);
    }

    /**
     * Le processus du moteur (chantier 0, banc de performances) : le banc mesure
     * le pic mémoire par lecture de {@code /proc} et surveille ses enfants
     * (aapt2, processus compilateur) — un usage LECTURE, jamais un arrêt sauvage.
     *
     * @return le processus moteur vivant (ou fini) de la connexion.
     */
    public Process process() {
        return connection.process();
    }

    /**
     * Détruit immédiatement le moteur (moteur fou, dernier recours).
     */
    public void kill() {
        connection.kill();
    }

    /**
     * Attend la fin effective du processus moteur.
     *
     * @return le code de sortie.
     * @throws InterruptedException si l'attente est interrompue.
     */
    public int awaitExit() throws InterruptedException {
        return connection.awaitExit();
    }

    // ---- Aides -------------------------------------------------------------

    /**
     * Borné un futur de requête par un délai (constat M-3) : sans borne, une requête
     * vers un moteur gelé par le système (ou écroulé en silence) restait en attente
     * À JAMAIS — l'interface de la coquille montrait un build « en démarrage »
     * sans fin. Le dépassement devient une erreur parlante, pas un silence.
     */
    private static <T> CompletableFuture<T> bounded(CompletableFuture<T> future, long timeoutS,
                                                   String request) {
        return future.orTimeout(timeoutS, TimeUnit.SECONDS).exceptionally(error -> {
            Throwable cause = error instanceof CompletionException && error.getCause() != null
                    ? error.getCause() : error;
            if (cause instanceof TimeoutException) {
                throw new EngineConnection.EngineConnectionException(
                        "Le moteur n'a pas répondu à " + request + " en " + timeoutS
                                + " s — gelé par le système ou écroulé en silence");
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new EngineConnection.EngineConnectionException(
                    "Requête " + request + " échouée : " + cause, cause);
        });
    }

    /**
     * Attend la trame HELLO spontanée du moteur.
     */
    private static HelloHandshake awaitHello(EngineConnection connection,
                                              CompletableFuture<Frame> helloFrame) {
        try {
            Frame frame = helloFrame.get(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (frame.type() != FrameType.HELLO) {
                throw new EngineConnection.EngineConnectionException(
                        "Première trame inattendue : " + frame.type());
            }
            return new HelloHandshake(decode(frame, MessageIO::readHello));
        } catch (TimeoutException timeout) {
            connection.kill();
            throw new EngineConnection.EngineConnectionException(
                    "Le moteur n'a pas salué (démarrage trop lent ou écroulé)");
        } catch (Exception failure) {
            connection.kill();
            throw new EngineConnection.EngineConnectionException(
                    "Poignée de main échouée : " + rootMessage(failure), failure);
        }
    }

    /**
     * Choisit la version de protocole commune la plus haute, ou refuse proprement.
     */
    private static int chooseProtocol(Hello hello) {
        int min = Math.max(ProtocolVersions.PROTOCOL_MIN, hello.protocolMin());
        int max = Math.min(ProtocolVersions.PROTOCOL_MAX, hello.protocolMax());
        if (min > max) {
            throw new EngineConnection.EngineConnectionException(
                    "Protocoles incompatibles : coquille "
                            + ProtocolVersions.PROTOCOL_MIN + "-" + ProtocolVersions.PROTOCOL_MAX
                            + ", moteur " + hello.protocolMin() + "-" + hello.protocolMax());
        }
        return max;
    }

    /**
     * Décode une trame avec le décodeur donné.
     */
    private static <T> T decode(Frame frame, Decoder<T> decoder) {
        try {
            DataInputStream in = new DataInputStream(
                    new ByteArrayInputStream(frame.payload()));
            return decoder.readFrom(in);
        } catch (IOException ioError) {
            throw new EngineConnection.EngineConnectionException(
                    "Charge utile illisible (" + frame.type() + ") : " + ioError.getMessage(),
                    ioError);
        }
    }

    private static String decodeError(Frame frame) {
        try {
            DataInputStream in = new DataInputStream(
                    new ByteArrayInputStream(frame.payload()));
            return MessageIO.readErrorMessage(in);
        } catch (IOException ioError) {
            return "message illisible";
        }
    }

    private static String rootMessage(Throwable error) {
        if (error instanceof CompletionException && error.getCause() != null) {
            return rootMessage(error.getCause());
        }
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }

    /** Décodeur de charge utile. */
    @FunctionalInterface
    private interface Decoder<T> {

        /**
         * Décode un message.
         *
         * @param in flux source.
         * @return le message.
         * @throws IOException en cas d'erreur de lecture.
         */
        T readFrom(DataInputStream in) throws IOException;
    }

    /** Porteur interne de la poignée de main. */
    private record HelloHandshake(Hello hello) {
    }
}
