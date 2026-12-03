package jo.forge.setup.download;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jo.forge.setup.manifest.ComponentManifest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du téléchargeur reprenable avec un vrai serveur HTTP local : téléchargement
 * complet, reprise après coupure (requêtes Range comptées), somme invalide rejetée,
 * annulation propre.
 *
 * <p>Note : le serveur local tourne en HTTP pour les besoins du test ; le contrôle
 * « HTTPS obligatoire » s'applique aux URLs du manifeste (testé dans ManifestTest) —
 * ici on vérifie la mécanique de reprise, pas le schéma (le téléchargeur du test parle
 * au serveur local par une URL acceptée pour l'occasion).</p>
 */
class DownloaderTest {

    @TempDir
    Path tempDir;

    private HttpServer server;
    private Path downloadsDir;
    private byte[] contenuArchive;

    @BeforeEach
    void startServer() throws IOException {
        downloadsDir = tempDir.resolve("downloads");
        contenuArchive = new byte[300000];
        for (int i = 0; i < contenuArchive.length; i++) {
            contenuArchive[i] = (byte) (i * 31);
        }

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    /**
     * Téléchargeur câblé pour le serveur HTTP local des tests (schéma http accepté par
     * le constructeur de test ; la production reste en HTTPS strict).
     */
    private Downloader downloaderLocal() {
        return new Downloader(downloadsDir, java.util.Set.of("http", "https"));
    }

    /**
     * Enregistre un contexte qui coupe la connexion à mi-parcours (simule une coupure).
     */
    private AtomicInteger saveContenu(byte[] contenu, int cutAfterBytes,
                                             int countOfCoupages) {
        AtomicInteger cuts = new AtomicInteger();
        server.createContext("/archive", exchange -> {
            String range = exchange.getRequestHeaders().getFirst("Range");
            long start = 0;
            if (range != null && range.startsWith("bytes=")) {
                start = Long.parseLong(range.substring("bytes=".length())
                        .replace("-", ""));
            }
            if (start == 0 && cuts.getAndIncrement() < countOfCoupages) {
                // Première tentative : envoi partiel puis coupure brutale.
                writeResponse(exchange, contenu, 0, cutAfterBytes, 206,
                        contenu.length);
                return;
            }
            if (range != null) {
                writeResponse(exchange, contenu, start, contenu.length, 206,
                        contenu.length);
            } else {
                writeResponse(exchange, contenu, 0, contenu.length, 200, contenu.length);
            }
        });
        return cuts;
    }

    private void writeResponse(HttpExchange exchange, byte[] contenu, long start,
                               long end, int code, long total) throws IOException {
        exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
        if (code == 206) {
            exchange.getResponseHeaders().set("Content-Range",
                    "bytes " + start + "-" + (end - 1) + "/" + total);
        }
        long length = end - start;
        exchange.sendResponseHeaders(code, length);
        try (OutputStream exited = exchange.getResponseBody()) {
            exited.write(contenu, (int) start, (int) length);
        }
    }

    private ComponentManifest component(String sha256, int size) {
        return new ComponentManifest("moteur", "0.1.0", size, sha256,
                List.of("http://127.0.0.1:" + server.getAddress().getPort()
                        + "/archive"), List.of("all"), 1, List.of());
    }

    @Test
    void downloadComplete() throws IOException {
        saveContenu(contenuArchive, Integer.MAX_VALUE, 0);
        String sum = jo.forge.setup.util.Files2.sha256(
                writeTemporary(contenuArchive));
        ComponentManifest component = component(sum, contenuArchive.length);

        Path archive = downloaderLocal().download(component, null,
                new CancellationToken());

        assertEquals(contenuArchive.length, Files.size(archive));
        assertTrue(archive.getFileName().toString().equals("moteur-0.1.0.zip"));
    }

    @Test
    void resumeAfterCut() throws IOException {
        // Requête 1 : Content-Length complet, connexion coupée à 100 000 octets —
        // l'appel échoue et le partiel est conservé ; un second appel reprend par Range.
        AtomicInteger state = new AtomicInteger(0);
        server.createContext("/archive", exchange -> {
            String range = exchange.getRequestHeaders().getFirst("Range");
            int call = state.getAndIncrement();
            if (range == null && call == 0) {
                writeThenCut(exchange, contenuArchive, 100000);
                return;
            }
            long start = range == null ? 0
                    : Long.parseLong(range.substring("bytes=".length()).replace("-", ""));
            writeResponse(exchange, contenuArchive, start, contenuArchive.length, 206,
                    contenuArchive.length);
        });
        String sum = jo.forge.setup.util.Files2.sha256(
                writeTemporary(contenuArchive));
        ComponentManifest component = component(sum, contenuArchive.length);
        Downloader downloader = downloaderLocal();

        // Premier appel : coupure puis panne du miroir → échec, partiel conservé.
        assertThrows(InstallException.class, () ->
                downloader.download(component, null, new CancellationToken()));
        assertTrue(Files.exists(downloadsDir.resolve("moteur-0.1.0.zip.part")),
                "le partiel doit être conservé pour reprise");
        assertEquals(100000, Files.size(downloadsDir.resolve("moteur-0.1.0.zip.part")),
                "le partiel contient exactement les octets reçus");

        // Second appel : reprise là où la coupure a eu lieu, sans re-télécharger le début.
        Path archive = downloader.download(component, null, new CancellationToken());
        assertEquals(contenuArchive.length, Files.size(archive));
        assertEquals(sum, jo.forge.setup.util.Files2.sha256(archive));
        // Deux requêtes au total : 1 coupée, 1 reprise partielle (pas de re-téléchargement
        // du début).
        assertEquals(2, state.get(), "la reprise ne doit pas repartir de zéro");
    }

    /**
     * Annonce la taille complète puis coupe la connexion à mi-corps : le client voit
     * une erreur de lecture (vrai arrêt réseau), pas une fin propre.
     */
    private void writeThenCut(HttpExchange exchange, byte[] contenu, int bytes)
            throws IOException {
        exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
        exchange.sendResponseHeaders(200, contenu.length);
        try (OutputStream exited = exchange.getResponseBody()) {
            exited.write(contenu, 0, bytes);
            exited.flush();
        }
        // Fermer brutalement : le client attend encore la fin du corps annoncé.
        exchange.close();
    }

    @Test
    void archiveAlreadyCompleteReused() throws IOException {
        saveContenu(contenuArchive, Integer.MAX_VALUE, 0);
        String sum = jo.forge.setup.util.Files2.sha256(
                writeTemporary(contenuArchive));
        ComponentManifest component = component(sum, contenuArchive.length);

        Path archive = downloaderLocal().download(component, null,
                new CancellationToken());

        // Supprimons le contexte réseau : le second appel ne doit pas re-télécharger.
        server.removeContext("/archive");
        Path sameArchive = downloaderLocal().download(component, null,
                new CancellationToken());
        assertEquals(archive, sameArchive);
    }

    @Test
    void sumInvalidRejected() throws IOException {
        saveContenu(contenuArchive, Integer.MAX_VALUE, 0);
        ComponentManifest component = component("0".repeat(64), contenuArchive.length);

        assertThrows(InstallException.class, () -> downloaderLocal()
                .download(component, null, new CancellationToken()));
    }

    @Test
    void cancellationClean() throws IOException {
        saveContenu(contenuArchive, Integer.MAX_VALUE, 0);
        String sum = jo.forge.setup.util.Files2.sha256(
                writeTemporary(contenuArchive));
        ComponentManifest component = component(sum, contenuArchive.length);
        CancellationToken token = new CancellationToken();
        token.cancel();

        assertThrows(InstallCancelledException.class, () -> downloaderLocal()
                .download(component, null, token));
    }

    @Test
    void mirrorFollowingAfterError() throws IOException {
        server.createContext("/mort", exchange -> {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        String sum = jo.forge.setup.util.Files2.sha256(
                writeTemporary(contenuArchive));
        ComponentManifest component = new ComponentManifest("moteur", "0.1.0",
                contenuArchive.length, sum,
                List.of("http://127.0.0.1:" + server.getAddress().getPort() + "/mort",
                        "http://127.0.0.1:" + server.getAddress().getPort() + "/archive"),
                List.of("all"), 1, List.of());
        saveContenu(contenuArchive, Integer.MAX_VALUE, 0);

        Path archive = downloaderLocal().download(component, null,
                new CancellationToken());
        assertEquals(contenuArchive.length, Files.size(archive));
    }

    /**
     * Écrit un contenu temporaire pour en calculer la somme.
     */
    private Path writeTemporary(byte[] contenu) throws IOException {
        Path temporary = tempDir.resolve("reference.bin");
        Files.write(temporary, contenu);
        return temporary;
    }
}
