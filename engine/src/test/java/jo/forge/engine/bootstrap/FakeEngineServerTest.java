package jo.forge.engine.bootstrap;

import jo.forge.api.BuildEvent;
import jo.forge.api.BuildOptions;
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
import jo.forge.api.ProtocolVersions;
import jo.forge.api.Status;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du serveur factice en conversation directe (tubes, sans processus) : poignée de
 * main, refus d'incompatibilité, ping, état, builds scriptés et annulation.
 */
class FakeEngineServerTest {

    private FakeEngineServer server;
    private FrameWriter toServer;
    private PipedOutputStream toServerStream;
    private FrameReader sinceServer;
    private Thread threadServer;

    @BeforeEach
    void start() throws IOException {
        // Câblage : la coquille (test) écrit vers le serveur, le serveur écrit vers la coquille.
        toServerStream = new PipedOutputStream();
        PipedInputStream entryServer = new PipedInputStream(toServerStream, 1 << 16);
        PipedOutputStream exitedServer = new PipedOutputStream();
        PipedInputStream toShell = new PipedInputStream(exitedServer, 1 << 16);

        server = new FakeEngineServer(exitedServer,
                new PrintStream(new ByteArrayOutputStream(), true));
        toServer = new FrameWriter(toServerStream);
        sinceServer = new FrameReader(toShell);

        threadServer = new Thread(() -> {
            try {
                server.serve(entryServer);
            } catch (IOException ignored) {
                // Fin de test : le tube est fermé, le serveur s'arrête.
            }
        }, "serveur-factice-test");
        threadServer.setDaemon(true);
        threadServer.start();
    }

    @AfterEach
    void stop() throws IOException, InterruptedException {
        // Fermer le tube d'entrée débloque la lecture bloquante du serveur.
        toServerStream.close();
        threadServer.join(TimeUnit.SECONDS.toMillis(2));
    }

    private Frame read() throws IOException {
        Frame frame = sinceServer.readFrame();
        assertTrue(frame != null, "trame attendue, pas de fin de canal");
        return frame;
    }

    private <T> T load(Frame frame, Reader<T> reader) throws IOException {
        return reader.read(new DataInputStream(
                new ByteArrayInputStream(frame.payload())));
    }

    @Test
    void handshakeOfMainAndPing() throws IOException {
        Frame helloFrame = read();
        assertEquals(FrameType.HELLO, helloFrame.type());
        Hello hello = load(helloFrame, MessageIO::readHello);
        assertEquals(FakeEngineServer.ENGINE_VERSION, hello.engineVersion());
        assertEquals(ProtocolVersions.PROTOCOL_MIN, hello.protocolMin());
        assertEquals(ProtocolVersions.PROTOCOL_MAX, hello.protocolMax());

        toServer.write(FrameType.CLIENT_HELLO, 1, out ->
                MessageIO.writeClientHello(out, new ClientHello("test-shell", 1)));
        assertEquals(FrameType.CLIENT_HELLO, read().type());

        toServer.write(Frame.empty(FrameType.PING, 2));
        Frame pong = read();
        assertEquals(FrameType.PONG, pong.type());
        assertEquals(2, pong.correlationId());
    }

    @Test
    void versionIncompatibleRefused() throws IOException {
        read(); // HELLO
        toServer.write(FrameType.CLIENT_HELLO, 1, out ->
                MessageIO.writeClientHello(out, new ClientHello("test-shell", 99)));
        Frame error = read();
        assertEquals(FrameType.PROTOCOL_ERROR, error.type());
        String message = load(error, MessageIO::readErrorMessage);
        assertTrue(message.contains("99"), "le message doit citer la version refusée");
    }

    @Test
    void stateThenBuildSucceeded() throws IOException {
        greet();

        toServer.write(Frame.empty(FrameType.STATUS_REQUEST, 5));
        Status state = load(read(), MessageIO::readStatus);
        assertEquals(EngineState.IDLE, state.state());

        toServer.write(FrameType.START_BUILD, 6, out -> MessageIO.writeBuildRequest(out,
                new BuildRequest("build-ok", "/projets/demo",
                        new BuildOptions(2, false, false, false, 4096, "arm64-v8a"))));
        Frame startup = read();
        assertEquals(FrameType.BUILD_STARTED, startup.type());
        assertEquals("build-ok", load(startup, MessageIO::readBuildStarted).buildId());

        boolean endView = false;
        while (!endView) {
            Frame frame = read();
            assertEquals(FrameType.BUILD_EVENT, frame.type());
            BuildEvent event = load(frame, MessageIO::readBuildEvent);
            assertEquals("build-ok", event.buildId());
            endView = event instanceof BuildEvent.BuildFinished end && end.success();
        }
    }

    @Test
    void buildFailsWithDiagnostic() throws IOException {
        greet();
        toServer.write(FrameType.START_BUILD, 6, out -> MessageIO.writeBuildRequest(out,
                new BuildRequest("fail-1", "/projets/demo",
                        new BuildOptions(2, false, false, false, 4096, "arm64-v8a"))));
        read(); // BUILD_STARTED

        boolean failureSeen = false;
        boolean diagnosticSeen = false;
        while (!failureSeen) {
            BuildEvent event = load(read(), MessageIO::readBuildEvent);
            if (event instanceof BuildEvent.DiagnosticEvent diag) {
                assertEquals(BuildEvent.Severity.ERROR, diag.severity());
                diagnosticSeen = true;
            }
            if (event instanceof BuildEvent.BuildFinished end) {
                failureSeen = true;
                assertTrue(!end.success());
                assertEquals("demo:compile", end.failedTask());
            }
        }
        assertTrue(diagnosticSeen, "un diagnostic d'erreur doit précéder l'échec");
    }

    @Test
    void cancellationBuildLong() throws IOException {
        greet();
        toServer.write(FrameType.START_BUILD, 6, out -> MessageIO.writeBuildRequest(out,
                new BuildRequest("slow-1", "/projets/demo",
                        new BuildOptions(2, false, false, false, 4096, "arm64-v8a"))));
        read(); // BUILD_STARTED

        toServer.write(FrameType.CANCEL_BUILD, 7, out ->
                MessageIO.writeCancelRequest(out, new CancelRequest("slow-1")));
        // Les événements du build scripté peuvent précéder l'accusé (threads
        // distincts, ordre non garanti) : on draine jusqu'à l'accusé.
        Frame acked = null;
        for (int i = 0; i < 10 && acked == null; i++) {
            Frame frame = read();
            if (frame.type() == FrameType.CANCELLED) {
                acked = frame;
            }
        }
        org.junit.jupiter.api.Assertions.assertNotNull(acked,
                "l'accusé d'annulation doit arriver (après les événements en vol)");
        Cancelled cancellation = load(acked, MessageIO::readCancelled);
        assertEquals("slow-1", cancellation.buildId());
        assertTrue(cancellation.wasRunning(), "le build était en cours");
    }

    private void greet() throws IOException {
        read(); // HELLO
        toServer.write(FrameType.CLIENT_HELLO, 1, out ->
                MessageIO.writeClientHello(out, new ClientHello("test-shell", 1)));
        read(); // accusé CLIENT_HELLO
    }

    /** Lecteur typé de charge utile. */
    @FunctionalInterface
    private interface Reader<T> {

        T read(DataInputStream in) throws IOException;
    }
}
