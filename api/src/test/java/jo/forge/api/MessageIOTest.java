package jo.forge.api;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests des codecs de messages : aller-retour de chaque type, chaînes longues, valeurs
 * nulles et rejets de codes inconnus.
 */
class MessageIOTest {

    private static DataOutputStream out() {
        return new DataOutputStream(new ByteArrayOutputStream());
    }

    private static <T> T roundTrip(T message, Writer<T> writer, Reader<T> reader)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        writer.writeTo(out, message);
        return reader.readFrom(new DataInputStream(
                new ByteArrayInputStream(bytes.toByteArray())));
    }

    @Test
    void helloComplete() throws IOException {
        Hello message = new Hello("1.2.3", 1, 4, List.of("ping", "fake-build"));
        Hello relue = roundTrip(message, MessageIO::writeHello, MessageIO::readHello);
        assertEquals(message, relue);
    }

    @Test
    void clientHello() throws IOException {
        ClientHello message = new ClientHello("0.4.0", 2);
        assertEquals(message, roundTrip(message, MessageIO::writeClientHello,
                MessageIO::readClientHello));
    }

    @Test
    void statusWithState() throws IOException {
        Status message = new Status("1.2.3", EngineState.BUILDING, 12345,
                List.of("ping"));
        assertEquals(message, roundTrip(message, MessageIO::writeStatus, MessageIO::readStatus));
    }

    @Test
    void buildRequestAndOptions() throws IOException {
        BuildRequest message = new BuildRequest("build-7", "/projets/demo",
                new BuildOptions(3, false, true, true, 4096, "arm64-v8a"));
        assertEquals(message, roundTrip(message, MessageIO::writeBuildRequest,
                MessageIO::readBuildRequest));
    }

    /**
     * Protocole 10 (constats C1-C2) : {@code --refresh-dependencies} survit à
     * l'aller-retour ; une charge de coquille plus ancienne (sans le booléen)
     * se lit avec FAUX — les dépendances suivent le cache, la forme d'alors.
     */
    @Test
    void buildRequestRefreshDependenciesRoundTripAndLegacy() throws IOException {
        BuildRequest refresh = new BuildRequest("build-8", "/projets/demo",
                new BuildOptions(3, false, false, false, 4096, "arm64-v8a",
                        BuildEvent.LogEvent.LogLevel.LIFECYCLE, List.of(), "fr", true));
        BuildRequest relue = roundTrip(refresh, MessageIO::writeBuildRequest,
                MessageIO::readBuildRequest);
        assertTrue(relue.options().refreshDependencies(),
                "--refresh-dependencies survit à l'aller-retour");

        // Charge d'une coquille protocole 8 : la langue est le DERNIER champ.
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            MessageIO.writeString(out, "build-9");
            MessageIO.writeString(out, "/p");
            out.writeInt(2);
            out.writeBoolean(false);
            out.writeBoolean(false);
            out.writeBoolean(false);
            out.writeLong(4096);
            MessageIO.writeString(out, "arm64-v8a");
            out.writeInt(BuildEvent.LogEvent.LogLevel.LIFECYCLE.wireCode());
            MessageIO.writeStringList(out, List.of());
            MessageIO.writeString(out, "fr");
            // RIEN de plus : le rafraîchissement n'existait pas.
        }
        BuildRequest old = MessageIO.readBuildRequest(new DataInputStream(
                new ByteArrayInputStream(bytes.toByteArray())));
        assertFalse(old.options().refreshDependencies(),
                "une charge d'avant le protocole 10 rafraîchit : jamais");
    }

    @Test
    void buildRequestWithLevelOfConsole() throws IOException {
        for (BuildEvent.LogEvent.LogLevel level : BuildEvent.LogEvent.LogLevel.values()) {
            BuildRequest message = new BuildRequest("b-" + level, "/p",
                    new BuildOptions(2, false, false, false, 4096, "arm64-v8a", level));
            BuildRequest relue = roundTrip(message, MessageIO::writeBuildRequest,
                    MessageIO::readBuildRequest);
            assertEquals(level, relue.options().consoleLevel(),
                    "le niveau de console doit survivre à l'aller-retour");
            assertEquals(level == BuildEvent.LogEvent.LogLevel.DEBUG,
                    relue.options().verbose(),
                    "verbose dérive du niveau (une seule source de vérité)");
        }
    }

    @Test
    void loadOfBeforeWithoutLevelOfConsoleReplacesPerDefault() throws IOException {
        // Une coquille d'avant le protocole 4 n'écrit PAS le niveau de console : le
        // lecteur tolérant dérive du booléen verbose (bavard → DEBUG, sinon le
        // LIFECYCLE par défaut) — l'ancienne charge reste lisible.
        for (boolean verbose : new boolean[] {false, true}) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            MessageIO.writeString(out, "b-ancienne");
            MessageIO.writeString(out, "/projets/demo");
            out.writeInt(2);
            out.writeBoolean(false);
            out.writeBoolean(true);
            out.writeBoolean(verbose);
            out.writeLong(4096);
            MessageIO.writeString(out, "arm64-v8a");

            BuildRequest relue = MessageIO.readBuildRequest(new DataInputStream(
                    new ByteArrayInputStream(bytes.toByteArray())));
            assertEquals(verbose ? BuildEvent.LogEvent.LogLevel.DEBUG
                            : BuildEvent.LogEvent.LogLevel.LIFECYCLE,
                    relue.options().consoleLevel());
        }
    }

    @Test
    void buildRequestWithTasks() throws IOException {
        // La cible du build (protocole 5) survit à l'aller-retour : noms complets
        // ET tâches de cycle de vie.
        BuildRequest message = new BuildRequest("b-cible", "/projets/demo",
                new BuildOptions(2, false, false, false, 4096, "arm64-v8a", null,
                        List.of("app:compileJava", "assemble")));
        BuildRequest relue = roundTrip(message, MessageIO::writeBuildRequest,
                MessageIO::readBuildRequest);
        assertEquals(List.of("app:compileJava", "assemble"), relue.options().tasks(),
                "la cible demandée doit survivre à l'aller-retour");
        assertEquals(List.of(), new BuildRequest("b-vide", "/p",
                new BuildOptions(2, false, false, false, 4096, "x86_64", null, null))
                .options().tasks(),
                "null devient la liste vide (le graphe complet)");
    }

    @Test
    void buildRequestWithLanguage() throws IOException {
        // La langue des sorties (protocole 8) survit à l'aller-retour : la
        // coquille choisit, le moteur compose.
        for (String language : new String[] {"fr", "en"}) {
            BuildRequest message = new BuildRequest("b-" + language, "/projets/demo",
                    new BuildOptions(2, false, false, false, 4096, "arm64-v8a", null,
                            List.of(), language));
            BuildRequest relue = roundTrip(message, MessageIO::writeBuildRequest,
                    MessageIO::readBuildRequest);
            assertEquals(language, relue.options().language(),
                    "la langue demandée doit survivre à l'aller-retour");
        }
        // La langue ABSENTE reste absente : c'est le marqueur d'une coquille
        // qui ne la connaît pas — le moteur suit alors SON défaut de processus
        // (--lang, FORGE_LANG), jamais un « fr » figé qui volerait le choix
        // d'un moteur lancé --lang=en.
        assertNull(new BuildRequest("b-sans", "/p",
                        new BuildOptions(2, false, false, false, 4096, "x86_64", null,
                                List.of(), null)).options().language(),
                "null reste null (le défaut du moteur décide)");
    }

    @Test
    void loadOfBeforeWithoutLanguageLueAbsente() throws IOException {
        // Une coquille d'avant le protocole 8 n'écrit PAS la langue : le
        // lecteur tolérant lit la fin de charge comme ABSENTE (null) — le
        // moteur suit son défaut de processus. L'ancienne charge reste
        // lisible, sans rupture.
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        MessageIO.writeString(out, "b-avant-huit");
        MessageIO.writeString(out, "/projets/demo");
        out.writeInt(2);
        out.writeBoolean(false);
        out.writeBoolean(true);
        out.writeBoolean(false);
        out.writeLong(4096);
        MessageIO.writeString(out, "arm64-v8a");
        out.writeInt(BuildEvent.LogEvent.LogLevel.LIFECYCLE.wireCode());
        MessageIO.writeStringList(out, List.of("assemble"));

        BuildRequest relue = MessageIO.readBuildRequest(new DataInputStream(
                new ByteArrayInputStream(bytes.toByteArray())));
        assertNull(relue.options().language(),
                "une charge d'avant le protocole 8 porte la langue ABSENTE");
    }

    @Test
    void loadOfBeforeWithoutTasksResteGraphComplete() throws IOException {
        // Une coquille d'avant le protocole 5 n'écrit PAS la liste de tâches : le
        // lecteur tolérant s'arrête après le niveau de console — la cible est le
        // graphe complet, la forme d'alors. Rien ne casse.
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        MessageIO.writeString(out, "b-avant-cinq");
        MessageIO.writeString(out, "/projets/demo");
        out.writeInt(2);
        out.writeBoolean(false);
        out.writeBoolean(false);
        out.writeBoolean(false);
        out.writeLong(4096);
        MessageIO.writeString(out, "arm64-v8a");
        out.writeInt(BuildEvent.LogEvent.LogLevel.LIFECYCLE.wireCode());
        // Fin de charge : pas de liste de tâches.

        BuildRequest relue = MessageIO.readBuildRequest(new DataInputStream(
                new ByteArrayInputStream(bytes.toByteArray())));
        assertEquals(List.of(), relue.options().tasks(),
                "sans liste écrite, la cible reste le graphe complet");
    }

    @Test
    void requestAndDirectoryOfTasks() throws IOException {
        // Le répertoire (protocole 5) : racine, descripteurs complets (groupe,
        // description, dépendances, marque de cycle de vie) — aller-retour exact.
        TasksRequest request = new TasksRequest("/projets/demo");
        assertEquals(request, roundTrip(request, MessageIO::writeTasksRequest,
                MessageIO::readTasksRequest));
        assertEquals(List.of(), roundTrip(request, MessageIO::writeTasksRequest,
                MessageIO::readTasksRequest).modules(),
                "la forme historique reste « tout le projet »");

        // Protocole 6 (D-23) : le sous-ensemble de modules survit intact.
        TasksRequest underTogether = new TasksRequest("/projets/demo",
                List.of("app", "core"));
        assertEquals(underTogether, roundTrip(underTogether,
                MessageIO::writeTasksRequest, MessageIO::readTasksRequest),
                "le répertoire par sous-ensemble doit survivre intact");

        TasksResponse directory = new TasksResponse("/projets/demo", List.of(
                new TaskDescription("app:compileJava", "compilation",
                        "Compile les sources Java du module",
                        List.of("app:resolveDependencies"), false),
                new TaskDescription("assemble", "cycle de vie",
                        "Assemble les sorties de tous les modules du projet",
                        List.of("app:signApk"), true),
                new TaskDescription("clean", "cycle de vie",
                        "Supprime le répertoire build/ du projet", List.of(), true)));
        TasksResponse reread = roundTrip(directory, MessageIO::writeTasksResponse,
                MessageIO::readTasksResponse);
        assertEquals(directory, reread, "le répertoire complet doit survivre intact");
        assertTrue(reread.tasks().stream().anyMatch(TaskDescription::lifecycle),
                "les tâches de cycle de vie restent marquées");
    }

    @Test
    void requestOfBeforeWithoutModulesResteAllProject() throws IOException {
        // Une coquille d'avant le protocole 6 n'écrit PAS la liste de modules :
        // le lecteur tolérant s'arrête après la racine — le sous-ensemble est
        // vide, la vue reste « tout le projet ». Rien ne casse.
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        MessageIO.writeString(out, "/projets/demo");
        // Fin de charge : pas de liste de modules.

        TasksRequest relue = MessageIO.readTasksRequest(new DataInputStream(
                new ByteArrayInputStream(bytes.toByteArray())));
        assertEquals("/projets/demo", relue.projectRoot());
        assertEquals(List.of(), relue.modules(),
                "sans liste écrite, la vue reste tout le projet");
    }

    @Test
    void stringBeyond64KiB() throws IOException {
        String large = "é".repeat(70000); // 2 octets par caractère : 140 000 octets.
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        MessageIO.writeString(out, large);
        String relue = MessageIO.readString(
                new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
        assertEquals(large, relue);
    }

    @Test
    void stringsNullesAndEmpty() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        MessageIO.writeString(out, null);
        MessageIO.writeString(out, "");
        DataInputStream in = new DataInputStream(
                new ByteArrayInputStream(bytes.toByteArray()));
        assertNull(MessageIO.readString(in));
        assertEquals("", MessageIO.readString(in));
    }

    @Test
    void eachTypeEvent() throws IOException {
        BuildEvent[] events = {
            new BuildEvent.LogEvent("b1", 1, BuildEvent.LogEvent.LogLevel.WARN, "attention"),
            new BuildEvent.LogEvent("b1", 2, BuildEvent.LogEvent.LogLevel.LIFECYCLE,
                    "> Tâche app:compileJava — À JOUR"),
            new BuildEvent.DiagnosticEvent("b1", 3, BuildEvent.Severity.ERROR, "A.java",
                    12, 3, "javac:err", "symbole introuvable", "compilateur-java"),
            new BuildEvent.TaskStateEvent("b1", 3, "app:compile",
                    BuildEvent.TaskState.UP_TO_DATE, 45),
            new BuildEvent.TaskStateEvent("b1", 6, "app:resolveDependencies",
                    BuildEvent.TaskState.FROM_CACHE, 12),
            new BuildEvent.ProgressEvent("b1", 4, 10, 6),
            new BuildEvent.BuildFinished("b1", 5, false, "app:compile", 1234, "échec"),
            new BuildEvent.DownloadEvent("b1", 7, "ui-android-1.7.1.aar", 0, 4000_000, false),
            new BuildEvent.DownloadEvent("b1", 8, "ui-android-1.7.1.aar", 4000_000,
                    4000_000, true),
            new BuildEvent.DownloadEvent("b1", 9, "pom-inconnu.xml", 512, -1, false),
            new BuildEvent.HeartbeatEvent("b1", 10, "app:dex", "", 30000),
            new BuildEvent.HeartbeatEvent("b1", 11, "app:dex",
                    "dexage : 12/41 — ui-android-1.7.1.aar", 61500),
        };
        for (BuildEvent event : events) {
            assertEquals(event, roundTrip(event, MessageIO::writeBuildEvent,
                    MessageIO::readBuildEvent));
        }
    }

    /**
     * Protocole 9 (constats B1-B3) : le téléchargement identifié fait SON
     * aller-retour complet — id, tâche, coordonnée, dépôt et issue d'échec.
     */
    @Test
    void downloadEventProtocole9IdentifieRoundTrip() throws IOException {
        BuildEvent.DownloadEvent event = new BuildEvent.DownloadEvent("b1", 7,
                "ui-android-1.7.1.aar", 2202009, 4000_000, false,
                42, "app:resolveDependencies",
                "androidx.compose.ui:ui-android:1.7.1", false);
        assertEquals(event, roundTrip(event, MessageIO::writeBuildEvent,
                MessageIO::readBuildEvent));

        // L'issue d'échec aussi (B3) : done + failed ferment le téléchargement.
        BuildEvent.DownloadEvent failed = new BuildEvent.DownloadEvent("b1", 8,
                "runtime-android-1.7.1.aar", 1200, -1, true,
                43, "app:resolveDependencies",
                "androidx.compose.runtime:runtime-android:1.7.1", true);
        assertEquals(failed, roundTrip(failed, MessageIO::writeBuildEvent,
                MessageIO::readBuildEvent));
    }

    /**
     * Protocole 9 (additif) : une charge d'ANCIEN moteur — sans les quatre
     * champs de fin — se lit SANS DECLINED, avec les défauts (id 0, sans tâche,
     * sans coordonnée, non échoué) : la dégradation est propre dans les deux
     * sens, comme l'annulation typée du protocole 7.
     */
    @Test
    void downloadEventOldPayloadReadsWithDefaults() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            MessageIO.writeString(out, "b1");
            out.writeByte(6); // KIND_DOWNLOAD
            out.writeLong(7);
            MessageIO.writeString(out, "ui-android-1.7.1.aar");
            out.writeLong(0);
            out.writeLong(4000_000);
            out.writeBoolean(false);
            // RIEN de plus : la charge d'un moteur protocole 2 à 8 s'arrête là.
        }
        BuildEvent.DownloadEvent read = (BuildEvent.DownloadEvent)
                MessageIO.readBuildEvent(new DataInputStream(
                        new ByteArrayInputStream(bytes.toByteArray())));
        assertEquals("ui-android-1.7.1.aar", read.resource());
        assertEquals(0, read.id(), "sans identifiant : le défaut est 0");
        assertEquals("", read.taskName(), "sans tâche : chaîne vide");
        assertEquals("", read.coordinate(), "sans coordonnée : chaîne vide");
        assertFalse(read.failed(), "sans issue : non échoué");
        assertFalse(read.done());
    }

    /**
     * Protocole 12 (§10) : les trois moments d'une opération de l'arbre font
     * leur aller-retour complet — identifiant, parent, nature, libellé, tâche,
     * détails, progression (octets/éléments, message) et issue typée avec sa
     * cause.
     */
    @Test
    void operationEventsRoundTrip() throws IOException {
        BuildEvent.OperationStarted build = new BuildEvent.OperationStarted("b1", 1,
                101, 0, BuildEvent.OperationKind.BUILD, "MonProjet", "", "");
        BuildEvent.OperationStarted task = new BuildEvent.OperationStarted("b1", 2,
                102, 101, BuildEvent.OperationKind.TASK, "app:resolveDependencies",
                "app:resolveDependencies", "");
        BuildEvent.OperationStarted resolve = new BuildEvent.OperationStarted("b1", 3,
                103, 102, BuildEvent.OperationKind.RESOLVE, "compileClasspath",
                "app:resolveDependencies", "");
        BuildEvent.OperationStarted download = new BuildEvent.OperationStarted("b1", 4,
                104, 103, BuildEvent.OperationKind.DOWNLOAD, "ui-android-1.7.1.aar",
                "app:resolveDependencies",
                "androidx.compose.ui:ui-android:1.7.1 — dl.google.com");
        BuildEvent.OperationProgress bytes = new BuildEvent.OperationProgress("b1", 5,
                104, 2202009, 4404019, BuildEvent.ProgressUnit.BYTES, "");
        BuildEvent.OperationProgress items = new BuildEvent.OperationProgress("b1", 6,
                102, 12, 41, BuildEvent.ProgressUnit.ITEMS,
                "dexage : 12/41 bibliothèques");
        BuildEvent.OperationProgress unknown = new BuildEvent.OperationProgress("b1", 7,
                102, -1, -1, BuildEvent.ProgressUnit.ITEMS, "compilation…");
        BuildEvent.OperationFinished success = new BuildEvent.OperationFinished("b1", 8,
                104, BuildEvent.OperationOutcome.SUCCESS, 1840, "");
        BuildEvent.OperationFinished failed = new BuildEvent.OperationFinished("b1", 9,
                105, BuildEvent.OperationOutcome.FAILED, 30012,
                "délai de lecture dépassé (30 s)");
        BuildEvent.OperationFinished cancelled = new BuildEvent.OperationFinished("b1", 10,
                102, BuildEvent.OperationOutcome.CANCELLED, 45, "");
        BuildEvent.OperationFinished fromCache = new BuildEvent.OperationFinished("b1", 11,
                106, BuildEvent.OperationOutcome.FROM_CACHE, 2, "");
        for (BuildEvent event : new BuildEvent[] {build, task, resolve, download,
                bytes, items, unknown, success, failed, cancelled, fromCache}) {
            assertEquals(event, roundTrip(event, MessageIO::writeBuildEvent,
                    MessageIO::readBuildEvent));
        }
    }

    /**
     * Protocole 12 : les codes filaires des natures, issues et unités sont
     * STABLES (un lecteur ancien ne les reçoit jamais, un lecteur neuf doit
     * lire ce qu'un moteur de CETTE version écrit).
     */
    @Test
    void operationCodesFiliaires() {
        assertEquals(1, BuildEvent.OperationKind.BUILD.wireCode());
        assertEquals(4, BuildEvent.OperationKind.DOWNLOAD.wireCode());
        assertEquals(BuildEvent.OperationKind.TOOL, BuildEvent.OperationKind.fromWire(5));
        assertEquals(3, BuildEvent.OperationOutcome.CANCELLED.wireCode());
        assertEquals(BuildEvent.OperationOutcome.FROM_CACHE,
                BuildEvent.OperationOutcome.fromWire(5));
        assertEquals(BuildEvent.ProgressUnit.BYTES,
                BuildEvent.ProgressUnit.fromWire(1));
        assertEquals(BuildEvent.ProgressUnit.ITEMS,
                BuildEvent.ProgressUnit.fromWire(2));
    }

    @Test
    void stateFromCacheAndEventDownloadOntCodesFiliaires() {
        assertEquals(6, BuildEvent.TaskState.FROM_CACHE.wireCode());
        assertEquals(BuildEvent.TaskState.FROM_CACHE,
                BuildEvent.TaskState.fromWire(6));
        assertThrows(ProtocolException.class, () -> BuildEvent.TaskState.fromWire(99));
    }

    @Test
    void lifecycleASonCodeFiliaireAndPlaceInSeverity() {
        // Code filaire : identifiant STABLE, choisi librement (5 — pas d'ordre).
        assertEquals(5, BuildEvent.LogEvent.LogLevel.LIFECYCLE.wireCode());
        assertEquals(BuildEvent.LogEvent.LogLevel.LIFECYCLE,
                BuildEvent.LogEvent.LogLevel.fromWire(5));
        assertThrows(ProtocolException.class,
                () -> BuildEvent.LogEvent.LogLevel.fromWire(99));

        // Sévérité : la grandeur ordonnée du filtrage de console (D-21).
        BuildEvent.LogEvent.LogLevel[] ofPlusLightAtPlusHeavy = {
                BuildEvent.LogEvent.LogLevel.DEBUG,
                BuildEvent.LogEvent.LogLevel.INFO,
                BuildEvent.LogEvent.LogLevel.LIFECYCLE,
                BuildEvent.LogEvent.LogLevel.WARN,
                BuildEvent.LogEvent.LogLevel.ERROR,
        };
        for (int i = 1; i < ofPlusLightAtPlusHeavy.length; i++) {
            assertTrue(ofPlusLightAtPlusHeavy[i - 1].severity()
                            < ofPlusLightAtPlusHeavy[i].severity(),
                    "la sévérité ordonne DEBUG < INFO < LIFECYCLE < WARN < ERROR");
        }
    }

    @Test
    void buildRequestInvalidRefused() {
        assertThrows(ProtocolException.class,
                () -> new BuildRequest("", "/x", new BuildOptions(1, false, false, false, 1,
                        "arm64-v8a")));
    }

    @Test
    void cancelRequestEmptyRefused() {
        assertThrows(ProtocolException.class, () -> new CancelRequest(""));
    }

    @Test
    void stateEngineUnknownRefused() {
        assertThrows(ProtocolException.class, () -> EngineState.fromWire(99));
    }

    /** Écrivain typé pour l'aller-retour. */
    @FunctionalInterface
    private interface Writer<T> {

        void writeTo(DataOutputStream out, T message) throws IOException;
    }

    /** Lecteur typé pour l'aller-retour. */
    @FunctionalInterface
    private interface Reader<T> {

        T readFrom(DataInputStream in) throws IOException;
    }
}
