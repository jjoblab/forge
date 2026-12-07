package jo.forge.client.swap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le client d'échange de BOUT EN BOUT contre un vrai serveur de session (la
 * moitié serveur du module :swap, celle qui vit dans l'application) branchée
 * sur une socket TCP locale en guise de socket abstraite — le CONNECTEUR
 * seul change entre le test et l'appareil.
 */
class HotSwapClientTest {

    /** Le serveur factice : la SESSION RÉELLE (jo.forge.swap) + des faux. */
    private ServerSocket server;
    private Thread listener;

    /** Combien de classes le faux agent a redéfinies. */
    private final AtomicInteger redefinies = new AtomicInteger();

    @AfterEach
    void arreter() throws IOException {
        if (server != null && !server.isClosed()) {
            server.close();
        }
    }

    /** Démarre la session réelle sur une socket TCP, avec N classes connues. */
    private int demarrer(int codeAgent, String... classesConnues)
            throws IOException {
        server = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
        int port = server.getLocalPort();
        listener = new Thread(() -> {
            try (Socket accepted = server.accept()) {
                accepted.setSoTimeout(10_000);
                try (InputStream in = accepted.getInputStream();
                     OutputStream out = accepted.getOutputStream()) {
                    jo.forge.swap.SwapSession.handle(in, out,
                            name -> {
                                for (String known : classesConnues) {
                                    if (known.equals(name)) {
                                        return Object.class;
                                    }
                                }
                                throw new ClassNotFoundException(name);
                            },
                            (classes, dexes) -> {
                                redefinies.addAndGet(classes.length);
                                return codeAgent;
                            });
                }
            } catch (IOException failure) {
                // La fermeture du test peut couper la socket : silencieux.
            }
        }, "serveur-factice");
        listener.setDaemon(true);
        listener.start();
        return port;
    }

    /** Un connecteur TCP de test (sur l'appareil : LocalSocket abstraite). */
    private static HotSwapClient.Connector connecteur(int port) {
        return name -> {
            try {
                Socket socket = new Socket(
                        java.net.InetAddress.getLoopbackAddress(), port);
                return new HotSwapClient.Connection() {
                    @Override
                    public OutputStream out() {
                        try {
                            return socket.getOutputStream();
                        } catch (IOException unopened) {
                            throw new java.io.UncheckedIOException(unopened);
                        }
                    }

                    @Override
                    public InputStream in() {
                        try {
                            return socket.getInputStream();
                        } catch (IOException unopened) {
                            throw new java.io.UncheckedIOException(unopened);
                        }
                    }

                    @Override
                    public void close() throws IOException {
                        socket.close();
                    }
                };
            } catch (IOException unconnectable) {
                throw new java.io.UncheckedIOException(unconnectable);
            }
        };
    }

    /** Le dex du fixture (11 classes réelles, dont demo.app.MainActivity). */
    private static SwapRequest.Dex dexReel() throws IOException {
        return new SwapRequest.Dex("classes.dex",
                Files.readAllBytes(Path.of("src/test/resources/dex",
                        "classes.dex")));
    }

    @Test
    void lechangeCompletEstAppliqueAuBonPort() throws Exception {
        int port = demarrer(0, "demo.app.MainActivity", "demo.app.R",
                "demo.app.BuildConfig", "demo.app.R$id", "demo.app.R$layout",
                "demo.app.R$string", "demo.app.databinding.MainBinding",
                "androidx.viewbinding.R", "androidx.viewbinding.R$id",
                "androidx.viewbinding.R$layout", "androidx.viewbinding.R$string");
        HotSwapClient client = new HotSwapClient(connecteur(port));
        HotSwapClient.Result result = client.swap("demo.app",
                List.of(dexReel()));
        assertEquals(HotSwapClient.Outcome.APPLIED, result.outcome(),
                result.message());
        assertEquals(11, result.asked(), "le fixture définit 11 classes");
        assertEquals(11, result.redefined());
        assertEquals(11, redefinies.get(),
                "UN lot atomique de 11 classes chez l'agent");
    }

    @Test
    void laClasseAbsenteRendLechangeRefuse() throws Exception {
        // Le serveur ne connaît AUCUNE classe : tout le lot est absent.
        int port = demarrer(0);
        HotSwapClient client = new HotSwapClient(connecteur(port));
        HotSwapClient.Result result = client.swap("demo.app",
                List.of(dexReel()));
        assertEquals(HotSwapClient.Outcome.REFUSED, result.outcome(),
                "un état mixte (classes absentes) commande la réinstallation");
        assertEquals(0, redefinies.get());
        assertTrue(result.message() != null && !result.message().isBlank(),
                "le refus dit sa raison");
    }

    @Test
    void leRefusJVMTIEstRefuseAvecLeMessage() throws Exception {
        // 63 : une MÉTHODE ajoutée — la limite d'Apply Changes.
        int port = demarrer(63, "demo.app.MainActivity");
        HotSwapClient client = new HotSwapClient(connecteur(port));
        HotSwapClient.Result result = client.swap("demo.app",
                List.of(dexReel()));
        assertEquals(HotSwapClient.Outcome.REFUSED, result.outcome());
        assertTrue(result.message().contains("MÉTHODE"),
                "le message traduit le code JVMTI : " + result.message());
    }

    @Test
    void personneNEcoute() throws Exception {
        // Une socket TCP fermée tient le rôle d'une application arrêtée.
        ServerSocket mort = new ServerSocket(0, 1,
                java.net.InetAddress.getLoopbackAddress());
        int port = mort.getLocalPort();
        mort.close();
        HotSwapClient client = new HotSwapClient(connecteur(port));
        HotSwapClient.Result result = client.swap("demo.app",
                List.of(dexReel()));
        assertEquals(HotSwapClient.Outcome.NOT_RUNNING, result.outcome(),
                "l'application qui n'écoute pas est le cas ordinaire");
    }
}
