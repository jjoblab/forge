package jo.forge.setup.manifest;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du canal de distribution : manifeste signé accepté, manifeste falsifié refusé,
 * schéma non HTTPS refusé par le constructeur de production, erreurs réseau claires,
 * convention de l'URL de signature. Vrai serveur HTTP local et vraie paire de clés
 * ECDSA P-256 (celle de la coquille est épinglée, celle du test est générée).
 */
class EngineChannelTest {

    private HttpServer server;
    private KeyPair pair;
    private String keyPublicBase64;
    private final AtomicInteger requestsSignature = new AtomicInteger();

    @BeforeEach
    void prepare() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        pair = generator.generateKeyPair();
        keyPublicBase64 = Base64.getEncoder().encodeToString(
                pair.getPublic().getEncoded());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    // ---- Fabriques ----------------------------------------------------------

    /**
     * Manifeste minimal valide en JSON (via le codec officiel).
     */
    private String manifestJson(String versionEngine) {
        ComponentManifest component = new ComponentManifest("engine-core",
                versionEngine, 42, "a".repeat(64),
                List.of("https://exemple.fr/engine-core.zip"), List.of("all"), 1,
                List.of());
        return ManifestCodec.write(new EngineManifest(1, versionEngine, 1,
                "2026-11-20", List.of(component)));
    }

    /**
     * Signe des octets avec la clé privée de test (SHA-256 avec ECDSA, DER, base64).
     */
    private String signer(byte[] bytes) throws Exception {
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(pair.getPrivate());
        signer.update(bytes);
        return Base64.getEncoder().encodeToString(signer.sign());
    }

    /**
     * Sert un manifeste et sa signature sur le serveur local.
     *
     * @return l'URL du manifeste.
     */
    private String serve(String bodyManifest, String signature) throws IOException {
        byte[] bytes = bodyManifest.getBytes(StandardCharsets.UTF_8);
        server.createContext("/manifest.json", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            reply(exchange, bytes);
        });
        server.createContext("/manifest.sig", exchange -> {
            requestsSignature.incrementAndGet();
            reply(exchange, signature.getBytes(StandardCharsets.UTF_8));
        });
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/manifest.json";
    }

    private static void reply(com.sun.net.httpserver.HttpExchange exchange,
                                 byte[] body) throws IOException {
        try (OutputStream exited = exchange.getResponseBody()) {
            exchange.sendResponseHeaders(200, body.length);
            exited.write(body);
        }
    }

    private EngineChannel channelTest() {
        return new EngineChannel(keyPublicBase64, Set.of("http"));
    }

    // ---- Scénarios ----------------------------------------------------------

    @Test
    void manifestSignAcceptedAndDecode() throws Exception {
        String body = manifestJson("0.2.0");
        String url = serve(body, signer(body.getBytes(StandardCharsets.UTF_8)));

        EngineChannel.ManifestSign read = channelTest().download(url);

        assertEquals("0.2.0", read.manifest().engineVersion());
        assertEquals(1, read.manifest().components().size());
        assertEquals(body, new String(read.bytes(), StandardCharsets.UTF_8));
        assertEquals(1, requestsSignature.get(),
                "la signature doit être demandée exactement une fois");
    }

    @Test
    void manifestFalsifiedRefusedCrisp() throws Exception {
        // Signature couvrant un AUTRE manifeste : le contenu servi a été modifié.
        String url = serve(manifestJson("0.2.0-empoisonné"),
                signer(manifestJson("0.2.0").getBytes(StandardCharsets.UTF_8)));

        ManifestException failure = assertThrows(ManifestException.class,
                () -> channelTest().download(url));
        assertTrue(failure.getMessage().contains("INVALIDE"),
                "le refus doit citer une signature invalide : " + failure.getMessage());
    }

    @Test
    void schemaNoHttpsRefusedPerChannelOfProduction() throws Exception {
        String body = manifestJson("0.2.0");
        // Canal servi en HTTP (boucle locale) : le constructeur de production doit
        // refuser AVANT toute requête réseau.
        String url = serve(body, signer(body.getBytes(StandardCharsets.UTF_8)));

        ManifestException failure = assertThrows(ManifestException.class,
                () -> new EngineChannel(keyPublicBase64).download(url));
        assertTrue(failure.getMessage().contains("HTTPS exigé"),
                "le message doit exiger HTTPS : " + failure.getMessage());
    }

    @Test
    void signatureAbsentGivesErrorClear() throws Exception {
        String body = manifestJson("0.2.0");
        String url = serve(body, signer(body.getBytes(StandardCharsets.UTF_8)));
        server.removeContext("/manifest.sig");
        server.createContext("/manifest.sig", exchange -> {
            try (OutputStream exited = exchange.getResponseBody()) {
                exchange.sendResponseHeaders(404, -1);
            }
        });

        ManifestException failure = assertThrows(ManifestException.class,
                () -> channelTest().download(url));
        assertTrue(failure.getMessage().contains("HTTP 404"),
                "l'erreur doit citer le code : " + failure.getMessage());
    }

    @Test
    void conventionOfUrlOfSignature() {
        assertEquals("https://exemple.fr/manifest.sig",
                EngineChannel.urlSignature("https://exemple.fr/manifest.json"));
        assertEquals("https://exemple.fr/canal.sig",
                EngineChannel.urlSignature("https://exemple.fr/canal"));
    }

    @Test
    void signatureOfKeyOfRotationAccepted() throws Exception {
        // Constat M-2 : pendant une rotation de clé, un manifeste signé par la clé
        // SUIVANTE doit passer un canal qui connaît les DEUX — et rester refusé par
        // une coquille qui ne connaît que la courante (la migration est progressive).
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair following = generator.generateKeyPair();
        String keyFollowingBase64 = Base64.getEncoder().encodeToString(
                following.getPublic().getEncoded());

        String body = manifestJson("0.2.0");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        Signature signerFollowing = Signature.getInstance("SHA256withECDSA");
        signerFollowing.initSign(following.getPrivate());
        signerFollowing.update(bytes);
        String signatureFollowing = Base64.getEncoder().encodeToString(
                signerFollowing.sign());
        String url = serve(body, signatureFollowing);

        // Canal connaissant les deux clés : accepté.
        EngineChannel.ManifestSign read = new EngineChannel(keyPublicBase64,
                keyFollowingBase64, Set.of("http")).download(url);
        assertEquals("0.2.0", read.manifest().engineVersion());

        // Canal ne connaissant que la clé courante : refusé.
        ManifestException failure = assertThrows(ManifestException.class,
                () -> channelTest().download(url));
        assertTrue(failure.getMessage().contains("INVALIDE"),
                "le refus doit citer la signature : " + failure.getMessage());
    }
}
