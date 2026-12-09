package jo.forge.api;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Codecs des charges utiles du protocole : un encodeur et un décodeur par message.
 *
 * <p>Toutes les chaînes sont écrites en UTF-8 avec une longueur sur 32 bits (les
 * {@code writeUTF} de la plate-forme sont limités à 64 Kio, insuffisant pour des listes
 * de chemins). Un champ chaîne nul est encodé par la longueur {@code -1} ; les listes
 * sont préfixées par leur taille. Ces règles sont la version 1 du format — tout
 * changement passe par une nouvelle version de protocole
 * (voir {@link ProtocolVersions}).</p>
 */
public final class MessageIO {

    /** Marqueur filaire d'une chaîne nulle. */
    private static final int NULL_STRING = -1;

    /** Longueur maximale raisonnable d'une chaîne : 64 Mio (garde-fou contre un canal fou). */
    private static final int MAX_STRING_BYTES = 64 * 1024 * 1024;

    /** Codes des types d'événement dans la charge utile de {@code BUILD_EVENT}. */
    private static final int KIND_LOG = 1;
    private static final int KIND_DIAGNOSTIC = 2;
    private static final int KIND_TASK_STATE = 3;
    private static final int KIND_PROGRESS = 4;
    private static final int KIND_FINISHED = 5;
    private static final int KIND_DOWNLOAD = 6;
    private static final int KIND_HEARTBEAT = 7;
    // Protocole 12 (§10, constats B7-B8) : l'arbre d'opérations — un début,
    // une progression cadencée, une issue garantie par opération.
    private static final int KIND_OPERATION_STARTED = 8;
    private static final int KIND_OPERATION_PROGRESS = 9;
    private static final int KIND_OPERATION_FINISHED = 10;

    private MessageIO() {
        // Utilitaire statique : pas d'instanciation.
    }

    // ---- Chaînes et listes -------------------------------------------------

    /**
     * Écrit une chaîne UTF-8 (ou le marqueur nul).
     *
     * @param out flux cible.
     * @param value chaîne, éventuellement nulle.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeString(DataOutput out, String value) throws IOException {
        if (value == null) {
            out.writeInt(NULL_STRING);
            return;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    /**
     * Lit une chaîne UTF-8 (éventuellement nulle).
     *
     * @param in flux source.
     * @return la chaîne lue, ou {@code null}.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static String readString(DataInput in) throws IOException {
        int length = in.readInt();
        if (length == NULL_STRING) {
            return null;
        }
        if (length < 0 || length > MAX_STRING_BYTES) {
            throw new ProtocolException("Longueur de chaîne invalide : " + length);
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * Écrit une liste de chaînes (éventuellement vide, jamais nulle côté écrivain).
     *
     * @param out flux cible.
     * @param values liste de chaînes.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeStringList(DataOutput out, List<String> values) throws IOException {
        out.writeInt(values.size());
        for (String value : values) {
            writeString(out, value);
        }
    }

    /**
     * Lit une liste de chaînes.
     *
     * @param in flux source.
     * @return la liste lue, éventuellement vide.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static List<String> readStringList(DataInput in) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > 1000_000) {
            throw new ProtocolException("Taille de liste invalide : " + size);
        }
        List<String> values = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            values.add(readString(in));
        }
        return values;
    }

    // ---- Poignée de main et état -------------------------------------------

    /**
     * Encode un {@link Hello}.
     *
     * @param out    flux cible.
     * @param message message à encoder.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeHello(DataOutput out, Hello message) throws IOException {
        writeString(out, message.engineVersion());
        out.writeInt(message.protocolMin());
        out.writeInt(message.protocolMax());
        writeStringList(out, message.capabilities());
    }

    /**
     * Décode un {@link Hello}.
     *
     * @param in flux source.
     * @return le message décodé.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static Hello readHello(DataInput in) throws IOException {
        return new Hello(readString(in), in.readInt(), in.readInt(), readStringList(in));
    }

    /**
     * Encode un {@link ClientHello}.
     *
     * @param out    flux cible.
     * @param message message à encoder.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeClientHello(DataOutput out, ClientHello message) throws IOException {
        writeString(out, message.shellVersion());
        out.writeInt(message.protocolVersion());
    }

    /**
     * Décode un {@link ClientHello}.
     *
     * @param in flux source.
     * @return le message décodé.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static ClientHello readClientHello(DataInput in) throws IOException {
        return new ClientHello(readString(in), in.readInt());
    }

    /**
     * Encode un {@link Status}.
     *
     * @param out    flux cible.
     * @param message message à encoder.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeStatus(DataOutput out, Status message) throws IOException {
        writeString(out, message.engineVersion());
        out.writeInt(message.state().wireCode());
        out.writeLong(message.uptimeMillis());
        writeStringList(out, message.capabilities());
    }

    /**
     * Décode un {@link Status}.
     *
     * @param in flux source.
     * @return le message décodé.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static Status readStatus(DataInput in) throws IOException {
        return new Status(readString(in), EngineState.fromWire(in.readInt()),
                in.readLong(), readStringList(in));
    }

    /**
     * Encode un {@link Pong}.
     *
     * @param out    flux cible.
     * @param message message à encoder.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writePong(DataOutput out, Pong message) throws IOException {
        out.writeLong(message.engineTimestamp());
    }

    /**
     * Décode un {@link Pong}.
     *
     * @param in flux source.
     * @return le message décodé.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static Pong readPong(DataInput in) throws IOException {
        return new Pong(in.readLong());
    }

    // ---- Pression mémoire (protocole 13, chantier 1) ------------------------

    /**
     * Encode une notification de pression mémoire (charge utile : un booléen
     * « critique » — arrêt franc du travailleur de compilation — ou simple
     * vidage des caches).
     *
     * @param out      flux destination.
     * @param critique {@code true} pour la pression critique.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeMemoryPressure(DataOutput out, boolean critical)
            throws IOException {
        out.writeBoolean(critical);
    }

    /**
     * Décode une notification de pression mémoire.
     *
     * @param in flux source.
     * @return {@code true} si la pression est critique (arrêt franc).
     * @throws IOException en cas d'erreur de lecture.
     */
    public static boolean readMemoryPressure(DataInput in) throws IOException {
        return in.readBoolean();
    }

    // ---- Builds ------------------------------------------------------------

    /**
     * Encode un {@link BuildRequest}.
     *
     * <p>Le niveau de console (protocole 4) part en fin de charge utile : un moteur
     * plus ancien lit ses champs fixes et ignore l'excédent — pas de rupture. Les
     * tâches demandées (protocole 5) suivent la même règle : écrites après le
     * niveau, lues à défaut par un lecteur plus ancien qui s'arrête avant. La
     * langue des sorties (protocole 8) ferme la charge : même règle — un moteur
     * plus ancien ignore, un lecteur plus ancien tolère la fin de charge (le
     * moteur suit alors son défaut de processus).</p>
     *
     * @param out    flux cible.
     * @param message message à encoder.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeBuildRequest(DataOutput out, BuildRequest message) throws IOException {
        writeString(out, message.buildId());
        writeString(out, message.projectRoot());
        out.writeInt(message.options().parallelism());
        out.writeBoolean(message.options().lowMemory());
        out.writeBoolean(message.options().offline());
        out.writeBoolean(message.options().verbose());
        out.writeLong(message.options().totalRamMb());
        writeString(out, message.options().abi());
        out.writeInt(message.options().consoleLevel().wireCode());
        writeStringList(out, message.options().tasks());
        // Protocole 8 (additif, fin de charge) : la LANGUE des sorties. Une chaîne
        // NULLE est le marqueur d'une coquille qui ne connaît pas la langue — le
        // moteur suit alors son défaut de processus, jamais un « fr » figé qui
        // volerait le choix d'un moteur lancé --lang=en.
        writeString(out, message.options().language());
        // Protocole 10 (additif, fin de charge) : --refresh-dependencies — une
        // coquille plus ancienne ignore l'excédent, un moteur plus ancien ne
        // l'écrit pas (lecture tolérante : faux).
        out.writeBoolean(message.options().refreshDependencies());
        // Protocole 14 (additif, fin de charge) : le cache distant de
        // bibliothèques précompilées — un moteur plus ancien ne l'écrit pas
        // (lecture tolérante : consulté).
        out.writeBoolean(message.options().remoteCache());
        // Protocole 17 (additif, fin de charge) : les OPTIONS à la Gradle.
        // Une coquille plus ancienne ignore l'excédent, un moteur plus ancien
        // ne les écrit pas (lecture tolérante : les défauts de Gradle).
        out.writeBoolean(message.options().rerunTasks());
        out.writeBoolean(message.options().continueOnFailure());
        out.writeBoolean(message.options().dryRun());
        writeStringList(out, message.options().excludedTasks());
        writeString(out, message.options().testFilter());
        writeString(out, message.options().consoleMode());
        out.writeBoolean(message.options().profile());
    }

    /**
     * Décode un {@link BuildRequest}.
     *
     * <p>Lecteur tolérant, quatre paliers : une charge d'avant le protocole 4 s'arrête
     * après l'ABI (fin de flux avant le niveau de console) — le niveau est alors
     * dérivé du booléen {@code verbose} historique ; une charge d'avant le
     * protocole 5 s'arrête après le niveau (fin de flux avant la liste de tâches)
     * — la cible est alors le graphe complet, la forme d'alors ; une charge d'avant
     * le protocole 8 s'arrête après les tâches (fin de flux avant la langue) — la
     * langue est alors nulle et le moteur suit son défaut de processus ; une
     * charge d'avant le protocole 10 s'arrête après la langue (fin de flux avant
     * le rafraîchissement) — les dépendances suivent alors le cache, la forme
     * d'alors.</p>
     *
     * @param in flux source.
     * @return le message décodé.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static BuildRequest readBuildRequest(DataInput in) throws IOException {
        String buildId = readString(in);
        String projectRoot = readString(in);
        int parallelism = in.readInt();
        boolean lowMemory = in.readBoolean();
        boolean offline = in.readBoolean();
        boolean verbose = in.readBoolean();
        long totalRamMb = in.readLong();
        String abi = readString(in);
        BuildEvent.LogEvent.LogLevel consoleLevel;
        try {
            consoleLevel = BuildEvent.LogEvent.LogLevel.fromWire(in.readInt());
        } catch (java.io.EOFException loadOld) {
            consoleLevel = verbose ? BuildEvent.LogEvent.LogLevel.DEBUG
                    : BuildEvent.LogEvent.LogLevel.LIFECYCLE;
        }
        List<String> tasks;
        try {
            tasks = readStringList(in);
        } catch (java.io.EOFException beforeProtocolCinq) {
            tasks = List.of();
        }
        String language;
        try {
            language = readString(in);
        } catch (java.io.EOFException beforeProtocolHuit) {
            language = null;
        }
        boolean refreshDependencies;
        try {
            refreshDependencies = in.readBoolean();
        } catch (java.io.EOFException beforeProtocolTen) {
            refreshDependencies = false;
        }
        // Protocole 14 (additif, fin de charge) : le cache distant de
        // bibliothèques précompilées — une coquille ancienne ne l'envoie pas,
        // le défaut y vaut « consulté » (un échec retombe sur le calcul local).
        boolean remoteCache;
        try {
            remoteCache = in.readBoolean();
        } catch (java.io.EOFException beforeProtocolFourteen) {
            remoteCache = true;
        }
        // Protocole 17 (additif, fin de charge) : les OPTIONS à la Gradle —
        // une charge plus ancienne s'arrête avant elles, les DÉFAUTS de
        // Gradle s'appliquent (tout exécuter selon l'oracle, arrêter à la
        // première tâche fautive, pas de simulation, rien d'exclu, tous les
        // tests, console plain, pas de profil).
        boolean rerunTasks;
        try {
            rerunTasks = in.readBoolean();
        } catch (java.io.EOFException beforeProtocolSeventeen) {
            rerunTasks = false;
        }
        boolean continueOnFailure;
        try {
            continueOnFailure = in.readBoolean();
        } catch (java.io.EOFException beforeProtocolSeventeen) {
            continueOnFailure = false;
        }
        boolean dryRun;
        try {
            dryRun = in.readBoolean();
        } catch (java.io.EOFException beforeProtocolSeventeen) {
            dryRun = false;
        }
        List<String> excludedTasks;
        try {
            excludedTasks = readStringList(in);
        } catch (java.io.EOFException beforeProtocolSeventeen) {
            excludedTasks = List.of();
        }
        String testFilter;
        try {
            testFilter = readString(in);
        } catch (java.io.EOFException beforeProtocolSeventeen) {
            testFilter = null;
        }
        String consoleMode;
        try {
            consoleMode = readString(in);
        } catch (java.io.EOFException beforeProtocolSeventeen) {
            consoleMode = "plain";
        }
        boolean profile;
        try {
            profile = in.readBoolean();
        } catch (java.io.EOFException beforeProtocolSeventeen) {
            profile = false;
        }
        return new BuildRequest(buildId, projectRoot,
                new BuildOptions(parallelism, lowMemory, offline, verbose, totalRamMb,
                        abi, consoleLevel, tasks, language, refreshDependencies,
                        remoteCache, rerunTasks, continueOnFailure, dryRun,
                        excludedTasks, testFilter, consoleMode, profile));
    }

    /**
     * Encode un {@link CancelRequest}.
     *
     * @param out    flux cible.
     * @param message message à encoder.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeCancelRequest(DataOutput out, CancelRequest message)
            throws IOException {
        writeString(out, message.buildId());
    }

    /**
     * Encode une {@link InstallRequest} (protocole 17, D-44).
     *
     * @param out    flux cible.
     * @param message message à encoder.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeInstallRequest(DataOutput out, InstallRequest message)
            throws IOException {
        writeString(out, message.buildId());
        writeString(out, message.apkPath());
    }

    /**
     * Décode une {@link InstallRequest}.
     *
     * @param in flux source.
     * @return le message décodé.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static InstallRequest readInstallRequest(DataInput in) throws IOException {
        return new InstallRequest(readString(in), readString(in));
    }

    /**
     * Décode un {@link CancelRequest}.
     *
     * @param in flux source.
     * @return le message décodé.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static CancelRequest readCancelRequest(DataInput in) throws IOException {
        return new CancelRequest(readString(in));
    }

    /**
     * Encode un {@link BuildStarted}.
     *
     * @param out    flux cible.
     * @param message message à encoder.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeBuildStarted(DataOutput out, BuildStarted message) throws IOException {
        writeString(out, message.buildId());
    }

    /**
     * Décode un {@link BuildStarted}.
     *
     * @param in flux source.
     * @return le message décodé.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static BuildStarted readBuildStarted(DataInput in) throws IOException {
        return new BuildStarted(readString(in));
    }

    /**
     * Encode un {@link Cancelled}.
     *
     * @param out    flux cible.
     * @param message message à encoder.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeCancelled(DataOutput out, Cancelled message) throws IOException {
        writeString(out, message.buildId());
        out.writeBoolean(message.wasRunning());
    }

    /**
     * Décode un {@link Cancelled}.
     *
     * @param in flux source.
     * @return le message décodé.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static Cancelled readCancelled(DataInput in) throws IOException {
        return new Cancelled(readString(in), in.readBoolean());
    }

    // ---- Tâches (protocole 5) ----------------------------------------------

    /**
     * Encode un {@link TasksRequest}.
     *
     * <p>Les modules demandés (protocole 6) partent en fin de charge utile : un
     * moteur plus ancien lit la racine et ignore l'excédent (la trame est bornée
     * en longueur — pas de rupture) ; la liste vide reste la forme « tout le
     * projet ».</p>
     *
     * @param out    flux cible.
     * @param message message à encoder.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeTasksRequest(DataOutput out, TasksRequest message)
            throws IOException {
        writeString(out, message.projectRoot());
        writeStringList(out, message.modules());
    }

    /**
     * Décode un {@link TasksRequest}.
     *
     * <p>Lecteur tolérant : une charge d'avant le protocole 6 s'arrête après la
     * racine (fin de flux avant la liste de modules) — le sous-ensemble est
     * alors vide, la forme « tout le projet » d'alors.</p>
     *
     * @param in flux source.
     * @return le message décodé.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static TasksRequest readTasksRequest(DataInput in) throws IOException {
        String projectRoot = readString(in);
        List<String> modules;
        try {
            modules = readStringList(in);
        } catch (java.io.EOFException beforeProtocolSix) {
            modules = List.of();
        }
        return new TasksRequest(projectRoot, modules);
    }

    /**
     * Encode un {@link TasksResponse}.
     *
     * @param out    flux cible.
     * @param message message à encoder.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeTasksResponse(DataOutput out, TasksResponse message)
            throws IOException {
        writeString(out, message.projectRoot());
        out.writeInt(message.tasks().size());
        for (TaskDescription task : message.tasks()) {
            writeTaskDescription(out, task);
        }
    }

    /**
     * Décode un {@link TasksResponse}.
     *
     * @param in flux source.
     * @return le message décodé.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static TasksResponse readTasksResponse(DataInput in) throws IOException {
        String projectRoot = readString(in);
        int count = in.readInt();
        if (count < 0 || count > 10000) {
            throw new IOException("Nombre de tâches invraisemblable : " + count);
        }
        List<TaskDescription> tasks = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            tasks.add(readTaskDescription(in));
        }
        return new TasksResponse(projectRoot, tasks);
    }

    /**
     * Encode un descripteur de tâche.
     */
    private static void writeTaskDescription(DataOutput out, TaskDescription task)
            throws IOException {
        writeString(out, task.name());
        writeString(out, task.group());
        writeString(out, task.description());
        writeStringList(out, task.dependencies());
        out.writeBoolean(task.lifecycle());
    }

    /**
     * Décode un descripteur de tâche.
     */
    private static TaskDescription readTaskDescription(DataInput in) throws IOException {
        return new TaskDescription(readString(in), readString(in), readString(in),
                readStringList(in), in.readBoolean());
    }

    // ---- Événements --------------------------------------------------------

    /**
     * Encode un {@link BuildEvent} (quel que soit son sous-type).
     *
     * @param out    flux cible.
     * @param event  événement à encoder.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeBuildEvent(DataOutput out, BuildEvent event) throws IOException {
        writeString(out, event.buildId());
        if (event instanceof BuildEvent.LogEvent log) {
            out.writeByte(KIND_LOG);
            out.writeLong(log.timestamp());
            out.writeInt(log.level().wireCode());
            writeString(out, log.message());
        } else if (event instanceof BuildEvent.DiagnosticEvent diag) {
            out.writeByte(KIND_DIAGNOSTIC);
            out.writeLong(diag.timestamp());
            out.writeInt(diag.severity().wireCode());
            writeString(out, diag.file());
            out.writeInt(diag.line());
            out.writeInt(diag.column());
            writeString(out, diag.code());
            writeString(out, diag.message());
            writeString(out, diag.tool());
        } else if (event instanceof BuildEvent.TaskStateEvent task) {
            out.writeByte(KIND_TASK_STATE);
            out.writeLong(task.timestamp());
            writeString(out, task.taskName());
            out.writeInt(task.state().wireCode());
            out.writeLong(task.durationMs());
            // Protocole 11 (additif, fin de charge — constat §5) : l'annulation
            // typée de la tâche ; un lecteur ancien ignore l'excédent.
            out.writeBoolean(task.cancelled());
        } else if (event instanceof BuildEvent.ProgressEvent progress) {
            out.writeByte(KIND_PROGRESS);
            out.writeLong(progress.timestamp());
            out.writeInt(progress.tasksTotal());
            out.writeInt(progress.tasksDone());
        } else if (event instanceof BuildEvent.DownloadEvent download) {
            out.writeByte(KIND_DOWNLOAD);
            out.writeLong(download.timestamp());
            writeString(out, download.resource());
            out.writeLong(download.bytesDownloaded());
            out.writeLong(download.bytesTotal());
            out.writeBoolean(download.done());
            // Protocole 9 (additif, fin de charge — constats B1-B3) : identifiant,
            // tâche, coordonnée et issue d'échec — un lecteur plus ancien ignore
            // l'excédent, un moteur plus ancien ne l'écrit pas (lecture tolérante).
            out.writeLong(download.id());
            writeString(out, download.taskName());
            writeString(out, download.coordinate());
            out.writeBoolean(download.failed());
            // Protocole 14 (additif, fin de charge) : la NATURE du fichier —
            // vide pour un artefact Maven, PREDEX pour le cache distant.
            writeString(out, download.fileKind());
        } else if (event instanceof BuildEvent.HeartbeatEvent heartbeat) {
            out.writeByte(KIND_HEARTBEAT);
            out.writeLong(heartbeat.timestamp());
            writeString(out, heartbeat.taskName());
            writeString(out, heartbeat.message());
            out.writeLong(heartbeat.elapsedMs());
        } else if (event instanceof BuildEvent.BuildFinished finished) {
            out.writeByte(KIND_FINISHED);
            out.writeLong(finished.timestamp());
            out.writeBoolean(finished.success());
            writeString(out, finished.failedTask());
            out.writeLong(finished.durationMs());
            writeString(out, finished.message());
            // Protocole 7 (additif, fin de charge) : annulation TYPÉE — un moteur
            // plus ancien ne l'écrit pas, un lecteur plus ancien ignore l'excédent.
            out.writeBoolean(finished.cancelled());
        } else if (event instanceof BuildEvent.OperationStarted started) {
            out.writeByte(KIND_OPERATION_STARTED);
            out.writeLong(started.timestamp());
            out.writeLong(started.id());
            out.writeLong(started.parentId());
            out.writeInt(started.kind().wireCode());
            writeString(out, started.label());
            writeString(out, started.taskName());
            writeString(out, started.details());
        } else if (event instanceof BuildEvent.OperationProgress progress) {
            out.writeByte(KIND_OPERATION_PROGRESS);
            out.writeLong(progress.timestamp());
            out.writeLong(progress.id());
            out.writeLong(progress.done());
            out.writeLong(progress.total());
            out.writeInt(progress.unit().wireCode());
            writeString(out, progress.message());
        } else if (event instanceof BuildEvent.OperationFinished operationFinished) {
            out.writeByte(KIND_OPERATION_FINISHED);
            out.writeLong(operationFinished.timestamp());
            out.writeLong(operationFinished.id());
            out.writeInt(operationFinished.outcome().wireCode());
            out.writeLong(operationFinished.durationMs());
            writeString(out, operationFinished.failure());
        } else {
            throw new ProtocolException("Type d'événement non géré : " + event.getClass());
        }
    }

    /**
     * Décode un {@link BuildEvent}.
     *
     * @param in flux source.
     * @return l'événement décodé.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static BuildEvent readBuildEvent(DataInput in) throws IOException {
        String buildId = readString(in);
        int kind = in.readUnsignedByte();
        long timestamp = in.readLong();
        switch (kind) {
            case KIND_LOG:
                return new BuildEvent.LogEvent(buildId, timestamp,
                        BuildEvent.LogEvent.LogLevel.fromWire(in.readInt()), readString(in));
            case KIND_DIAGNOSTIC:
                return new BuildEvent.DiagnosticEvent(buildId, timestamp,
                        BuildEvent.Severity.fromWire(in.readInt()), readString(in),
                        in.readInt(), in.readInt(), readString(in), readString(in),
                        readString(in));
            case KIND_TASK_STATE:
                // Protocole 11 (additif) : l'annulation en fin de charge —
                // absente d'un moteur ancien, le défaut y vaut « non ».
                return new BuildEvent.TaskStateEvent(buildId, timestamp, readString(in),
                        BuildEvent.TaskState.fromWire(in.readInt()), in.readLong(),
                        readCancelledField(in));
            case KIND_PROGRESS:
                return new BuildEvent.ProgressEvent(buildId, timestamp,
                        in.readInt(), in.readInt());
            case KIND_DOWNLOAD:
                // Protocole 9 (additif) : id, tâche, coordonnée et issue d'échec
                // terminent la charge — absents d'un moteur plus ancien, les
                // défauts y valent « sans contexte, non échoué ».
                // Protocole 14 (additif) : la nature du fichier (chaîne vide
                // pour un artefact Maven).
                return new BuildEvent.DownloadEvent(buildId, timestamp, readString(in),
                        in.readLong(), in.readLong(), in.readBoolean(),
                        readIdField(in), readStringField(in), readStringField(in),
                        readCancelledField(in), readStringField(in));
            case KIND_HEARTBEAT:
                return new BuildEvent.HeartbeatEvent(buildId, timestamp, readString(in),
                        readString(in), in.readLong());
            case KIND_FINISHED:
                // Protocole 7 (additif) : l'annulation typée est le DERNIER champ —
                // absent d'un moteur plus ancien, la fin de charge y vaut « non ».
                return new BuildEvent.BuildFinished(buildId, timestamp, in.readBoolean(),
                        readString(in), in.readLong(), readString(in),
                        readCancelledField(in));
            case KIND_OPERATION_STARTED:
                return new BuildEvent.OperationStarted(buildId, timestamp, in.readLong(),
                        in.readLong(), BuildEvent.OperationKind.fromWire(in.readInt()),
                        readString(in), readString(in), readString(in));
            case KIND_OPERATION_PROGRESS:
                return new BuildEvent.OperationProgress(buildId, timestamp, in.readLong(),
                        in.readLong(), in.readLong(),
                        BuildEvent.ProgressUnit.fromWire(in.readInt()), readString(in));
            case KIND_OPERATION_FINISHED:
                return new BuildEvent.OperationFinished(buildId, timestamp, in.readLong(),
                        BuildEvent.OperationOutcome.fromWire(in.readInt()), in.readLong(),
                        readString(in));
            default:
                throw new ProtocolException("Type d'événement inconnu : " + kind);
        }
    }

    // ---- Erreurs -----------------------------------------------------------

    /**
     * Lit le champ d'annulation TYPÉ en fin de charge (protocole 7, R3) : le
     * champ est le DERNIER de la charge — un moteur plus ancien ne l'écrit
     * pas, une fin de charge y vaut donc « non » (l'information vivait alors
     * dans le texte du message, imparfaitement — constat L-4).
     *
     * @param in flux source, positionné sur le dernier champ s'il existe.
     * @return la valeur lue, ou {@code false} si la charge est épuisée.
     * @throws IOException en cas d'erreur de lecture autre que la fin.
     */
    private static boolean readCancelledField(DataInput in) throws IOException {
        try {
            return in.readBoolean();
        } catch (java.io.EOFException loadExhausted) {
            return false;
        }
    }

    /** Champ additif long (protocole 9) : 0 si la charge d'un moteur ancien s'arrête. */
    private static long readIdField(DataInput in) throws IOException {
        try {
            return in.readLong();
        } catch (java.io.EOFException loadExhausted) {
            return 0;
        }
    }

    /** Champ additif chaîne (protocole 9) : vide si la charge d'un moteur ancien s'arrête. */
    private static String readStringField(DataInput in) throws IOException {
        try {
            return readString(in);
        } catch (java.io.EOFException loadExhausted) {
            return "";
        }
    }

    /**
     * Encode le message d'une trame d'erreur ({@code PROTOCOL_ERROR}, {@code INTERNAL_ERROR}).
     *
     * @param out     flux cible.
     * @param message message humain.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeErrorMessage(DataOutput out, String message) throws IOException {
        writeString(out, message);
    }

    /**
     * Décode le message d'une trame d'erreur.
     *
     * @param in flux source.
     * @return le message humain.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static String readErrorMessage(DataInput in) throws IOException {
        return readString(in);
    }

    // ---- Espace de travail (protocole 15, chantier 8) -----------------------

    /**
     * Encode une ouverture d'espace de travail ({@code WORKSPACE_OPEN}).
     *
     * @param out      flux cible.
     * @param message  la requête.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeWorkspaceOpen(DataOutput out,
                                          WorkspaceOpen message) throws IOException {
        writeString(out, message.projectRoot());
    }

    /**
     * Décode une ouverture d'espace de travail.
     *
     * @param in flux source.
     * @return la requête.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static WorkspaceOpen readWorkspaceOpen(DataInput in) throws IOException {
        return new WorkspaceOpen(readString(in));
    }

    /**
     * Encode un module de l'espace de travail.
     */
    private static void writeWorkspaceModule(DataOutput out,
                                             WorkspaceModule module) throws IOException {
        writeString(out, module.name());
        writeString(out, module.type());
        writeString(out, module.language());
        out.writeInt(module.javaRelease());
        writeStringList(out, module.sourceRoots());
        writeStringList(out, module.generatedRoots());
        writeStringList(out, module.testSourceRoots());
        writeStringList(out, module.resourceRoots());
        writeStringList(out, module.moduleDependencies());
        out.writeBoolean(module.android());
        out.writeBoolean(module.composeActive());
        writeStringList(out, module.compilerPlugins());
    }

    /**
     * Décode un module de l'espace de travail.
     */
    private static WorkspaceModule readWorkspaceModule(DataInput in) throws IOException {
        return new WorkspaceModule(readString(in), readString(in), readString(in),
                in.readInt(), readStringList(in), readStringList(in),
                readStringList(in), readStringList(in), readStringList(in),
                in.readBoolean(), in.readBoolean(), readStringList(in));
    }

    /**
     * Encode le modèle de l'espace de travail ({@code WORKSPACE_MODEL}).
     *
     * @param out     flux cible.
     * @param message la réponse.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeWorkspaceModel(DataOutput out,
                                           WorkspaceModel message) throws IOException {
        writeString(out, message.projectRoot());
        writeStringList(out, message.importGaps());
        out.writeBoolean(message.kotlinCompilerAvailable());
        writeString(out, message.kotlinCompilerVersion());
        out.writeInt(message.modules().size());
        for (WorkspaceModule module : message.modules()) {
            writeWorkspaceModule(out, module);
        }
    }

    /**
     * Décode le modèle de l'espace de travail.
     *
     * @param in flux source.
     * @return la réponse.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static WorkspaceModel readWorkspaceModel(DataInput in) throws IOException {
        String projectRoot = readString(in);
        List<String> importGaps = readStringList(in);
        boolean kotlinAvailable = in.readBoolean();
        String kotlinVersion = readString(in);
        int count = in.readInt();
        if (count < 0 || count > 1000_000) {
            throw new ProtocolException("Taille de liste invalide : " + count);
        }
        List<WorkspaceModule> modules = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            modules.add(readWorkspaceModule(in));
        }
        return new WorkspaceModel(projectRoot, modules, importGaps,
                kotlinAvailable, kotlinVersion);
    }

    /**
     * Encode une demande de classpath ({@code WORKSPACE_CLASSPATH}).
     *
     * @param out     flux cible.
     * @param message la requête.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeWorkspaceClasspathRequest(DataOutput out,
                                                      WorkspaceClasspathRequest message)
            throws IOException {
        writeString(out, message.projectRoot());
        writeString(out, message.module());
        writeString(out, message.scope());
    }

    /**
     * Décode une demande de classpath.
     *
     * @param in flux source.
     * @return la requête.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static WorkspaceClasspathRequest readWorkspaceClasspathRequest(
            DataInput in) throws IOException {
        return new WorkspaceClasspathRequest(readString(in), readString(in),
                readString(in));
    }

    /**
     * Encode une entrée de classpath.
     */
    private static void writeWorkspaceClasspathEntry(DataOutput out,
                                                     WorkspaceClasspathEntry entry)
            throws IOException {
        writeString(out, entry.coordinate());
        writeString(out, entry.path());
        writeString(out, entry.sha256());
        writeString(out, entry.packaging());
        writeString(out, entry.explodedDirectory());
    }

    /**
     * Décode une entrée de classpath.
     */
    private static WorkspaceClasspathEntry readWorkspaceClasspathEntry(
            DataInput in) throws IOException {
        return new WorkspaceClasspathEntry(readString(in), readString(in),
                readString(in), readString(in), readString(in));
    }

    /**
     * Encode la réponse de classpath ({@code WORKSPACE_CLASSPATHS}).
     *
     * @param out     flux cible.
     * @param message la réponse.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeWorkspaceClasspaths(DataOutput out,
                                                WorkspaceClasspaths message)
            throws IOException {
        writeString(out, message.projectRoot());
        writeString(out, message.module());
        writeString(out, message.scope());
        out.writeBoolean(message.resolved());
        out.writeInt(message.entries().size());
        for (WorkspaceClasspathEntry entry : message.entries()) {
            writeWorkspaceClasspathEntry(out, entry);
        }
    }

    /**
     * Décode la réponse de classpath.
     *
     * @param in flux source.
     * @return la réponse.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static WorkspaceClasspaths readWorkspaceClasspaths(
            DataInput in) throws IOException {
        String projectRoot = readString(in);
        String module = readString(in);
        String scope = readString(in);
        boolean resolved = in.readBoolean();
        int count = in.readInt();
        if (count < 0 || count > 1000_000) {
            throw new ProtocolException("Taille de liste invalide : " + count);
        }
        List<WorkspaceClasspathEntry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            entries.add(readWorkspaceClasspathEntry(in));
        }
        return new WorkspaceClasspaths(projectRoot, module, scope, entries,
                resolved);
    }

    /**
     * Encode une demande de données Android ({@code WORKSPACE_ANDROID}).
     *
     * @param out     flux cible.
     * @param message la requête.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeWorkspaceAndroidRequest(DataOutput out,
                                                    WorkspaceAndroidRequest message)
            throws IOException {
        writeString(out, message.projectRoot());
        writeString(out, message.module());
    }

    /**
     * Décode une demande de données Android.
     *
     * @param in flux source.
     * @return la requête.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static WorkspaceAndroidRequest readWorkspaceAndroidRequest(
            DataInput in) throws IOException {
        return new WorkspaceAndroidRequest(readString(in), readString(in));
    }

    /**
     * Encode un AAR explosé.
     */
    private static void writeWorkspaceAar(DataOutput out, WorkspaceAar aar)
            throws IOException {
        writeString(out, aar.coordinate());
        writeString(out, aar.directory());
        writeString(out, aar.manifest());
        writeString(out, aar.resDirectory());
        writeString(out, aar.rTxt());
    }

    /**
     * Décode un AAR explosé.
     */
    private static WorkspaceAar readWorkspaceAar(DataInput in) throws IOException {
        return new WorkspaceAar(readString(in), readString(in), readString(in),
                readString(in), readString(in));
    }

    /**
     * Encode les données Android ({@code WORKSPACE_ANDROID_DATA}).
     *
     * @param out     flux cible.
     * @param message la réponse.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeWorkspaceAndroidData(DataOutput out,
                                                 WorkspaceAndroidData message)
            throws IOException {
        writeString(out, message.projectRoot());
        writeString(out, message.module());
        writeString(out, message.namespace());
        writeString(out, message.applicationId());
        out.writeInt(message.minSdk());
        out.writeInt(message.targetSdk());
        out.writeInt(message.compileSdk());
        writeStringList(out, message.resourceDirs());
        writeString(out, message.manifest());
        out.writeBoolean(message.viewBinding());
        out.writeBoolean(message.dataBinding());
        out.writeBoolean(message.buildConfig());
        out.writeBoolean(message.nonTransitiveRClass());
        out.writeBoolean(message.nonFinalResIds());
        out.writeInt(message.resValues().size());
        for (WorkspaceResValue resValue : message.resValues()) {
            writeString(out, resValue.type());
            writeString(out, resValue.name());
            writeString(out, resValue.value());
        }
        out.writeInt(message.buildConfigFields().size());
        for (WorkspaceBuildConfigField field : message.buildConfigFields()) {
            writeString(out, field.type());
            writeString(out, field.name());
            writeString(out, field.value());
        }
        writeString(out, message.androidJar());
        out.writeInt(message.aars().size());
        for (WorkspaceAar aar : message.aars()) {
            writeWorkspaceAar(out, aar);
        }
    }

    /**
     * Décode les données Android.
     *
     * @param in flux source.
     * @return la réponse.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static WorkspaceAndroidData readWorkspaceAndroidData(
            DataInput in) throws IOException {
        String projectRoot = readString(in);
        String module = readString(in);
        String namespace = readString(in);
        String applicationId = readString(in);
        int minSdk = in.readInt();
        int targetSdk = in.readInt();
        int compileSdk = in.readInt();
        List<String> resourceDirs = readStringList(in);
        String manifest = readString(in);
        boolean viewBinding = in.readBoolean();
        boolean dataBinding = in.readBoolean();
        boolean buildConfig = in.readBoolean();
        boolean nonTransitiveRClass = in.readBoolean();
        boolean nonFinalResIds = in.readBoolean();
        int countResValues = in.readInt();
        if (countResValues < 0 || countResValues > 1000_000) {
            throw new ProtocolException("Taille de liste invalide : "
                    + countResValues);
        }
        List<WorkspaceResValue> resValues = new ArrayList<>(countResValues);
        for (int i = 0; i < countResValues; i++) {
            resValues.add(new WorkspaceResValue(readString(in), readString(in),
                    readString(in)));
        }
        int countFields = in.readInt();
        if (countFields < 0 || countFields > 1000_000) {
            throw new ProtocolException("Taille de liste invalide : "
                    + countFields);
        }
        List<WorkspaceBuildConfigField> fields =
                new ArrayList<>(countFields);
        for (int i = 0; i < countFields; i++) {
            fields.add(new WorkspaceBuildConfigField(readString(in),
                    readString(in), readString(in)));
        }
        String androidJar = readString(in);
        int countAars = in.readInt();
        if (countAars < 0 || countAars > 1000_000) {
            throw new ProtocolException("Taille de liste invalide : " + countAars);
        }
        List<WorkspaceAar> aars = new ArrayList<>(countAars);
        for (int i = 0; i < countAars; i++) {
            aars.add(readWorkspaceAar(in));
        }
        return new WorkspaceAndroidData(projectRoot, module, namespace,
                applicationId, minSdk, targetSdk, compileSdk, resourceDirs,
                manifest, viewBinding, dataBinding, buildConfig,
                nonTransitiveRClass, nonFinalResIds, resValues, fields,
                androidJar, aars);
    }

    /**
     * Encode une demande de préparation ({@code WORKSPACE_PREPARE}).
     *
     * @param out     flux cible.
     * @param message la requête.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeWorkspacePrepareRequest(DataOutput out,
                                                    WorkspacePrepareRequest message)
            throws IOException {
        writeString(out, message.projectRoot());
        writeString(out, message.module());
    }

    /**
     * Décode une demande de préparation.
     *
     * @param in flux source.
     * @return la requête.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static WorkspacePrepareRequest readWorkspacePrepareRequest(
            DataInput in) throws IOException {
        return new WorkspacePrepareRequest(readString(in), readString(in));
    }

    /**
     * Encode un module préparé.
     */
    private static void writeWorkspacePreparedModule(DataOutput out,
                                                     WorkspacePreparedModule module)
            throws IOException {
        writeString(out, module.module());
        writeString(out, module.buildConfig());
        writeString(out, module.viewBinding());
        writeString(out, module.ksp());
        writeString(out, module.hilt());
    }

    /**
     * Décode un module préparé.
     */
    private static WorkspacePreparedModule readWorkspacePreparedModule(
            DataInput in) throws IOException {
        return new WorkspacePreparedModule(readString(in), readString(in),
                readString(in), readString(in), readString(in));
    }

    /**
     * Encode la réponse de préparation ({@code WORKSPACE_PREPARED}).
     *
     * @param out     flux cible.
     * @param message la réponse.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeWorkspacePrepared(DataOutput out,
                                              WorkspacePrepared message)
            throws IOException {
        writeString(out, message.projectRoot());
        out.writeLong(message.durationMs());
        out.writeBoolean(message.success());
        writeStringList(out, message.failures());
        out.writeInt(message.prepared().size());
        for (WorkspacePreparedModule module : message.prepared()) {
            writeWorkspacePreparedModule(out, module);
        }
    }

    /**
     * Décode la réponse de préparation.
     *
     * @param in flux source.
     * @return la réponse.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static WorkspacePrepared readWorkspacePrepared(
            DataInput in) throws IOException {
        String projectRoot = readString(in);
        long durationMs = in.readLong();
        boolean success = in.readBoolean();
        List<String> failures = readStringList(in);
        int count = in.readInt();
        if (count < 0 || count > 1000_000) {
            throw new ProtocolException("Taille de liste invalide : " + count);
        }
        List<WorkspacePreparedModule> prepared = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            prepared.add(readWorkspacePreparedModule(in));
        }
        return new WorkspacePrepared(projectRoot, prepared, durationMs, success,
                failures);
    }

    /**
     * Encode une notification de changement ({@code WORKSPACE_CHANGED}).
     *
     * @param out     flux cible.
     * @param message la notification.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeWorkspaceChanged(DataOutput out,
                                             WorkspaceChanged message) throws IOException {
        writeString(out, message.projectRoot());
        writeString(out, message.module());
        writeString(out, message.what());
    }

    /**
     * Décode une notification de changement.
     *
     * @param in flux source.
     * @return la notification.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static WorkspaceChanged readWorkspaceChanged(
            DataInput in) throws IOException {
        return new WorkspaceChanged(readString(in), readString(in),
                readString(in));
    }

    /**
     * Encode un diagnostic de l'espace de travail.
     */
    private static void writeWorkspaceDiagnostic(DataOutput out,
                                                 WorkspaceDiagnostic diagnostic)
            throws IOException {
        writeString(out, diagnostic.severity());
        writeString(out, diagnostic.file());
        out.writeInt(diagnostic.line());
        out.writeInt(diagnostic.column());
        writeString(out, diagnostic.code());
        writeString(out, diagnostic.message());
        writeString(out, diagnostic.tool());
    }

    /**
     * Décode un diagnostic de l'espace de travail.
     */
    private static WorkspaceDiagnostic readWorkspaceDiagnostic(
            DataInput in) throws IOException {
        return new WorkspaceDiagnostic(readString(in), readString(in),
                in.readInt(), in.readInt(), readString(in), readString(in),
                readString(in));
    }

    /**
     * Encode une notification de diagnostics de build
     * ({@code WORKSPACE_DIAGNOSTICS}).
     *
     * @param out     flux cible.
     * @param message la notification.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeWorkspaceDiagnosticsBuild(DataOutput out,
                                                      WorkspaceDiagnosticsBuild message)
            throws IOException {
        writeString(out, message.projectRoot());
        writeString(out, message.file());
        out.writeInt(message.diagnostics().size());
        for (WorkspaceDiagnostic diagnostic : message.diagnostics()) {
            writeWorkspaceDiagnostic(out, diagnostic);
        }
    }

    /**
     * Décode une notification de diagnostics de build.
     *
     * @param in flux source.
     * @return la notification.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static WorkspaceDiagnosticsBuild readWorkspaceDiagnosticsBuild(
            DataInput in) throws IOException {
        String projectRoot = readString(in);
        String file = readString(in);
        int count = in.readInt();
        if (count < 0 || count > 1000_000) {
            throw new ProtocolException("Taille de liste invalide : " + count);
        }
        List<WorkspaceDiagnostic> diagnostics = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            diagnostics.add(readWorkspaceDiagnostic(in));
        }
        return new WorkspaceDiagnosticsBuild(projectRoot, file, diagnostics);
    }

    /**
     * Encode une demande d'analyse Kotlin ({@code WORKSPACE_ANALYZE_KOTLIN}).
     *
     * @param out     flux cible.
     * @param message la requête.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeWorkspaceAnalyzeKotlin(DataOutput out,
                                                   WorkspaceAnalyzeKotlin message)
            throws IOException {
        writeString(out, message.projectRoot());
        writeString(out, message.module());
        out.writeLong(message.documentVersion());
        writeStringList(out, message.modified());
        writeStringList(out, message.removed());
        out.writeInt(message.unsaved().size());
        for (WorkspaceAnalyzeKotlin.UnsavedContent content : message.unsaved()) {
            writeString(out, content.path());
            writeString(out, content.content());
        }
    }

    /**
     * Décode une demande d'analyse Kotlin.
     *
     * @param in flux source.
     * @return la requête.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static WorkspaceAnalyzeKotlin readWorkspaceAnalyzeKotlin(
            DataInput in) throws IOException {
        String projectRoot = readString(in);
        String module = readString(in);
        long documentVersion = in.readLong();
        List<String> modified = readStringList(in);
        List<String> removed = readStringList(in);
        int count = in.readInt();
        if (count < 0 || count > 1000_000) {
            throw new ProtocolException("Taille de liste invalide : " + count);
        }
        List<WorkspaceAnalyzeKotlin.UnsavedContent> unsaved =
                new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            unsaved.add(new WorkspaceAnalyzeKotlin.UnsavedContent(
                    readString(in), readString(in)));
        }
        return new WorkspaceAnalyzeKotlin(projectRoot, module, documentVersion,
                modified, removed, unsaved);
    }

    /**
     * Encode la réponse d'analyse Kotlin ({@code WORKSPACE_KOTLIN_ANALYSIS}).
     *
     * @param out     flux cible.
     * @param message la réponse.
     * @throws IOException en cas d'erreur d'écriture.
     */
    public static void writeWorkspaceKotlinAnalysis(DataOutput out,
                                                    WorkspaceKotlinAnalysis message)
            throws IOException {
        writeString(out, message.projectRoot());
        writeString(out, message.module());
        out.writeLong(message.documentVersion());
        out.writeLong(message.durationMs());
        out.writeInt(message.recompiledFiles());
        out.writeBoolean(message.warm());
        out.writeBoolean(message.available());
        out.writeInt(message.diagnostics().size());
        for (WorkspaceDiagnostic diagnostic : message.diagnostics()) {
            writeWorkspaceDiagnostic(out, diagnostic);
        }
    }

    /**
     * Décode la réponse d'analyse Kotlin.
     *
     * @param in flux source.
     * @return la réponse.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static WorkspaceKotlinAnalysis readWorkspaceKotlinAnalysis(
            DataInput in) throws IOException {
        String projectRoot = readString(in);
        String module = readString(in);
        long documentVersion = in.readLong();
        long durationMs = in.readLong();
        int recompiledFiles = in.readInt();
        boolean warm = in.readBoolean();
        boolean available = in.readBoolean();
        int count = in.readInt();
        if (count < 0 || count > 1000_000) {
            throw new ProtocolException("Taille de liste invalide : " + count);
        }
        List<WorkspaceDiagnostic> diagnostics = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            diagnostics.add(readWorkspaceDiagnostic(in));
        }
        return new WorkspaceKotlinAnalysis(projectRoot, module, documentVersion,
                diagnostics, durationMs, recompiledFiles, warm, available);
    }
}
