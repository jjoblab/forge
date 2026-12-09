package jo.forge.engine.deps;

import com.sun.net.httpserver.HttpServer;
import jo.forge.engine.tasks.CancellationFlag;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskLogger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du cache distant de bibliothèques précompilées (chantier 6, D-36) —
 * le critère de la feuille de route : « une entrée falsifiée (mauvaise
 * signature, ou dex ne correspondant pas à l'empreinte source) est rejetée et
 * recalculée localement ». Le serveur est un HTTP local : le VRAI protocole,
 * les VRAIES signatures Ed25519 (clés de test), aucun réseau.
 */
class RemoteDerivedCacheTest {

    @TempDir
    Path tmp;

    /** Le serveur local qui joue le cache distant. */
    private HttpServer server;

    /** Les paquets servis : chemin → octets. */
    private final Map<String, byte[]> served = new ConcurrentHashMap<>();

    /** Les requêtes reçues (le cache négatif ne re-sonde pas). */
    private final AtomicInteger requests = new AtomicInteger();

    private KeyPair pair;
    private String publicHex;

    /** Le contexte qui CAPTURE les avertissements et les téléchargements. */
    private static final class Context implements TaskContext {
        final List<String> warnings = new ArrayList<>();
        final List<jo.forge.api.BuildEvent.DownloadEvent> downloads =
                new ArrayList<>();

        @Override
        public Path projectRoot() {
            return null;
        }

        @Override
        public TaskLogger logger() {
            return new TaskLogger() {
                @Override
                public void debug(String message) {
                }

                @Override
                public void info(String message) {
                }

                @Override
                public void warn(String message) {
                    warnings.add(message);
                }

                @Override
                public void error(String message) {
                }
            };
        }

        @Override
        public CancellationFlag cancellation() {
            return new CancellationFlag();
        }

        @Override
        public java.util.function.Consumer<jo.forge.api.BuildEvent.DownloadEvent>
        downloads() {
            return downloads::add;
        }
    }

    @BeforeEach
    void startServer() throws Exception {
        pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        publicHex = hexOf(pair.getPublic().getEncoded());
        // Le jar assaini factif : TOUJOURS présent (l'empreinte source se
        // recalcule à chaque test, paquet servi ou non).
        Files.writeString(tmp.resolve("source-assainie.jar"),
                "contenu-du-jar-assaini");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            byte[] body = served.get(exchange.getRequestURI().getPath());
            if (body == null) {
                exchange.sendResponseHeaders(404, -1);
            } else {
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(body);
                }
            }
            exchange.close();
        });
        server.start();
        System.setProperty("forge.cacheDistant",
                "http://127.0.0.1:" + server.getAddress().getPort());
        System.setProperty("forge.cacheCle", publicHex);
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
        System.clearProperty("forge.cacheDistant");
        System.clearProperty("forge.cacheCle");
    }

    /** Un seau factice complet : sentinel + un dex. */
    private Path bucketOf(String dexContent) throws IOException {
        Path bucket = tmp.resolve("seaux").resolve("minApi28-final-v1")
                .resolve("aaaa1111bbbb2222cccc3333");
        Files.createDirectories(bucket);
        Files.writeString(bucket.resolve(".bucket-complete"), "1\n");
        Files.writeString(bucket.resolve("classes.dex"), dexContent);
        return bucket;
    }

    /** Paquette un seau (signature valide) et le sert à sa clé. */
    private void serve(Path bucket, String key) throws Exception {
        serve(bucket, key, pair.getPrivate(), null);
    }

    /** Paquette un seau avec une ALTÉRATION éventuelle, et le sert. */
    private void serve(Path bucket, String key, PrivateKey signer,
                       String tamper) throws Exception {
        Path sanitized = tmp.resolve("source-assainie.jar");
        Files.writeString(sanitized, "contenu-du-jar-assaini");
        Path pack = tmp.resolve("paquets").resolve(key + ".zip");
        Files.createDirectories(pack.getParent());
        RemoteCachePublisher.packBucket(bucket, key, sanitized, pack, signer);
        if (tamper != null) {
            repack(pack, tamper);
        }
        served.put("/dex/" + key + ".zip", Files.readAllBytes(pack));
    }

    /** Réécrit un paquet en altérant manifest.json, manifest.sig ou un fichier. */
    private void repack(Path pack, String tamper) throws IOException {
        Path rewritten = Files.createTempFile("paquet-", ".zip");
        try (ZipFile zip = new ZipFile(pack.toFile());
             ZipOutputStream out = new ZipOutputStream(
                     Files.newOutputStream(rewritten))) {
            var entries = zip.stream().filter(e -> !e.isDirectory()).toList();
            for (ZipEntry entry : entries) {
                byte[] content = zip.getInputStream(entry).readAllBytes();
                if (tamper.equals("signature")
                        && entry.getName().equals("manifest.sig")) {
                    content[content.length - 1] ^= 0x55; // Signature falsifiée.
                }
                if (tamper.equals("manifeste")
                        && entry.getName().equals("manifest.json")) {
                    content = new String(content, StandardCharsets.UTF_8)
                            .replace("aaaa1111bbbb2222cccc3333", "eeee4444ffff5555")
                            .getBytes(StandardCharsets.UTF_8);
                }
                if (tamper.equals("payload")
                        && entry.getName().equals("classes.dex")) {
                    content = "dex-falsifié".getBytes(StandardCharsets.UTF_8);
                }
                ZipEntry copy = new ZipEntry(entry.getName());
                copy.setTime(315532800000L);
                out.putNextEntry(copy);
                out.write(content);
                out.closeEntry();
            }
        }
        Files.move(rewritten, pack, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private static String hexOf(byte[] bytes) {
        StringBuilder hex = new StringBuilder();
        for (byte b : bytes) {
            hex.append(Character.forDigit((b >> 4) & 0xF, 16));
            hex.append(Character.forDigit(b & 0xF, 16));
        }
        return hex.toString();
    }

    private static String shaOf(String text) {
        return RemoteDerivedCache.sha256(
                text.getBytes(StandardCharsets.UTF_8));
    }

    /** Le SHA-256 complet du jar assaini factice — celui que le moteur recalcule. */
    private String sourceSha() throws IOException {
        return shaOf(Files.readString(tmp.resolve("source-assainie.jar")));
    }

    /**
     * Le paquet VALIDE : rapporté, dépaqueté, sentinel comprise — et les
     * événements de téléchargement portent fileKind=PREDEX (protocole 14).
     */
    @Test
    void validPackageIsFetchedWithPredexEvents() throws Exception {
        Path bucket = bucketOf("dex-du-seau");
        serve(bucket, "minApi28-final-v1/aaaa1111bbbb2222cccc3333");
        RemoteDerivedCache cache = RemoteDerivedCache.of(true, false);
        Path target = tmp.resolve("local").resolve("minApi28-final-v1")
                .resolve("aaaa1111bbbb2222cccc3333");
        Context context = new Context();
        assertTrue(cache.fetchDexBucket("minApi28-final-v1/aaaa1111bbbb2222cccc3333",
                        target, sourceSha(), context),
                "le paquet valide est rapporté");
        assertTrue(Files.isRegularFile(target.resolve(".bucket-complete")),
                "la sentinel est dépaquetée");
        assertEquals("dex-du-seau",
                Files.readString(target.resolve("classes.dex")));
        assertTrue(context.warnings.isEmpty(), "aucun avertissement");
        assertEquals(2, context.downloads.size(), "début + fin de téléchargement");
        assertEquals("PREDEX", context.downloads.get(0).fileKind(),
                "fileKind=PREDEX (protocole 14)");
        assertTrue(context.downloads.get(1).done());
    }

    /** Signature falsifiée : rejetée, dite en WARN, seau local nettoyé. */
    @Test
    void falsifiedSignatureIsRejected() throws Exception {
        Path bucket = bucketOf("dex-du-seau");
        serve(bucket, "minApi28-final-v1/aaaa1111bbbb2222cccc3333",
                pair.getPrivate(), "signature");
        RemoteDerivedCache cache = RemoteDerivedCache.of(true, false);
        Path target = tmp.resolve("local").resolve("minApi28-final-v1")
                .resolve("aaaa1111bbbb2222cccc3333");
        Context context = new Context();
        assertFalse(cache.fetchDexBucket("minApi28-final-v1/aaaa1111bbbb2222cccc3333",
                        target, sourceSha(), context),
                "la signature falsifiée est rejetée — calcul local");
        assertTrue(!context.warnings.isEmpty(), "le rejet est DIT en WARN");
        assertFalse(Files.exists(target), "aucun demi-seau ne survit");
    }

    /**
     * Dex qui ne correspond pas à l'EMPREINTE SOURCE (le critère exact de la
     * feuille de route) : le manifeste signé porte l'empreinte d'un AUTRE
     * jar — rejet, WARN, calcul local.
     */
    @Test
    void packageOfAnotherSourceIsRejected() throws Exception {
        Path bucket = bucketOf("dex-d-un-autre-jar");
        serve(bucket, "minApi28-final-v1/aaaa1111bbbb2222cccc3333");
        RemoteDerivedCache cache = RemoteDerivedCache.of(true, false);
        Path target = tmp.resolve("local").resolve("minApi28-final-v1")
                .resolve("aaaa1111bbbb2222cccc3333");
        Context context = new Context();
        // Le moteur a téléchargé un AUTRE jar de Maven : son empreinte ne
        // correspond pas au paquet servi.
        assertFalse(cache.fetchDexBucket("minApi28-final-v1/aaaa1111bbbb2222cccc3333",
                        target, shaOf("un-autre-jar-téléchargé-de-maven"), context),
                "un paquet d'une autre source est rejeté");
        assertTrue(!context.warnings.isEmpty(), "le rejet est DIT en WARN");
    }

    /** Charge utile falsifiée (empreinte de fichier invalide) : rejet. */
    @Test
    void tamperedPayloadIsRejected() throws Exception {
        Path bucket = bucketOf("dex-du-seau");
        serve(bucket, "minApi28-final-v1/aaaa1111bbbb2222cccc3333",
                pair.getPrivate(), "payload");
        RemoteDerivedCache cache = RemoteDerivedCache.of(true, false);
        Path target = tmp.resolve("local").resolve("minApi28-final-v1")
                .resolve("aaaa1111bbbb2222cccc3333");
        Context context = new Context();
        assertFalse(cache.fetchDexBucket("minApi28-final-v1/aaaa1111bbbb2222cccc3333",
                        target, sourceSha(), context),
                "une charge utile falsifiée est rejetée");
        assertTrue(!context.warnings.isEmpty(), "le rejet est DIT en WARN");
    }

    /** Manifeste signé d'une autre clé : rejet (la clé embarquée est la loi). */
    @Test
    void manifestOfAnotherKeyIsRejected() throws Exception {
        KeyPair another = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Path bucket = bucketOf("dex-signé-ailleurs");
        serve(bucket, "minApi28-final-v1/aaaa1111bbbb2222cccc3333",
                another.getPrivate(), null);
        RemoteDerivedCache cache = RemoteDerivedCache.of(true, false);
        Path target = tmp.resolve("local").resolve("minApi28-final-v1")
                .resolve("aaaa1111bbbb2222cccc3333");
        Context context = new Context();
        assertFalse(cache.fetchDexBucket("minApi28-final-v1/aaaa1111bbbb2222cccc3333",
                        target, sourceSha(), context),
                "un paquet signé d'une autre clé est rejeté");
    }

    /** Une clé absente (404) n'est PAS re-sondée : le cache négatif mémoire. */
    @Test
    void absentKeyIsProbedOnce() throws Exception {
        RemoteDerivedCache cache = RemoteDerivedCache.of(true, false);
        Path target = tmp.resolve("local").resolve("minApi28-final-v1")
                .resolve("eeee4444ffff5555");
        Context context = new Context();
        assertFalse(cache.fetchDexBucket("minApi28-final-v1/eeee4444ffff5555",
                target, sourceSha(), context), "absente : calcul local");
        assertFalse(cache.fetchDexBucket("minApi28-final-v1/eeee4444ffff5555",
                target, sourceSha(), context), "toujours absente");
        assertEquals(1, requests.get(),
                "la clé absente n'est sondée qu'UNE fois (cache négatif)");
        assertTrue(context.warnings.isEmpty(),
                "une absence n'est pas une anomalie — pas de WARN");
    }

    /** Les options coupent la consultation : null, jamais de requête. */
    @Test
    void optionsCutTheConsultation() {
        assertNull(RemoteDerivedCache.of(false, false),
                "remoteCache=false coupe tout");
        assertNull(RemoteDerivedCache.of(true, true),
                "le mode hors ligne coupe tout");
    }

    /**
     * Le protocole 14 en round-trip : BuildOptions.remoteCache et
     * DownloadEvent.fileKind traversent le fil, et une coquille ANCIENNE
     * (charge tronquée) lit les DÉFAUTS (cache consulté, nature vide).
     */
    @Test
    void protocolFourteenRoundTripAndDegradation() throws Exception {
        // Round-trip complet : la requête porte remoteCache, l'événement fileKind.
        jo.forge.api.BuildRequest request = new jo.forge.api.BuildRequest("b",
                "/projet", new jo.forge.api.BuildOptions(2, false, false, false,
                4096, "x86_64",
                jo.forge.api.BuildEvent.LogEvent.LogLevel.LIFECYCLE,
                List.of("assemble"), "fr", false, false));
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        var out = new java.io.DataOutputStream(bytes);
        jo.forge.api.MessageIO.writeBuildRequest(out, request);
        var decoded = jo.forge.api.MessageIO.readBuildRequest(
                new java.io.DataInputStream(
                        new java.io.ByteArrayInputStream(bytes.toByteArray())));
        assertFalse(decoded.options().remoteCache(),
                "remoteCache=false traverse le fil");

        // Une COQUILLE ANCIENNE (protocole 13) : la charge s'arrête après
        // refreshDependencies — écrite À LA MAIN, champ par champ, comme
        // l'ancienne coquille l'écrivait (protocole 17 : la charge a grandi,
        // tronquer « le dernier octet » ne simule plus rien). Le défaut vaut
        // « consulté ».
        java.io.ByteArrayOutputStream oldBytes =
                new java.io.ByteArrayOutputStream();
        var oldOut = new java.io.DataOutputStream(oldBytes);
        jo.forge.api.MessageIO.writeString(oldOut, "b");
        jo.forge.api.MessageIO.writeString(oldOut, "/projet");
        oldOut.writeInt(2);
        oldOut.writeBoolean(false);
        oldOut.writeBoolean(false);
        oldOut.writeBoolean(false);
        oldOut.writeLong(4096);
        jo.forge.api.MessageIO.writeString(oldOut, "x86_64");
        oldOut.writeInt(jo.forge.api.BuildEvent.LogEvent.LogLevel.LIFECYCLE
                .wireCode());
        jo.forge.api.MessageIO.writeStringList(oldOut, List.of("assemble"));
        jo.forge.api.MessageIO.writeString(oldOut, "fr");
        oldOut.writeBoolean(false); // refreshDependencies — fin de charge (13).
        var oldDecoded = jo.forge.api.MessageIO.readBuildRequest(
                new java.io.DataInputStream(
                        new java.io.ByteArrayInputStream(oldBytes.toByteArray())));
        assertTrue(oldDecoded.options().remoteCache(),
                "une coquille ancienne laisse le cache consulté (dégradation)");
        // La dégradation du protocole 17 (options à la Gradle) : une charge
        // qui s'arrête après remoteCache (protocole 14) lit les DÉFAUTS de
        // Gradle — pas de re-exécution, arrêt à l'échec, pas de simulation,
        // rien d'exclu, tous les tests, console plain, pas de profil.
        java.io.ByteArrayOutputStream p14 = new java.io.ByteArrayOutputStream();
        var p14Out = new java.io.DataOutputStream(p14);
        p14.write(oldBytes.toByteArray(), 0, oldBytes.size());
        p14Out.writeBoolean(false); // remoteCache — fin de charge (14).
        var p14Decoded = jo.forge.api.MessageIO.readBuildRequest(
                new java.io.DataInputStream(
                        new java.io.ByteArrayInputStream(p14.toByteArray())));
        assertFalse(p14Decoded.options().rerunTasks(),
                "protocole 14 : pas de re-exécution forcée (le défaut)");
        assertFalse(p14Decoded.options().continueOnFailure(),
                "protocole 14 : arrêt à la première fautive (le défaut Gradle)");
        assertFalse(p14Decoded.options().dryRun(),
                "protocole 14 : pas de simulation (le défaut)");
        assertTrue(p14Decoded.options().excludedTasks().isEmpty(),
                "protocole 14 : rien d'exclu (le défaut)");
        assertNull(p14Decoded.options().testFilter(),
                "protocole 14 : tous les tests (le défaut)");
        assertEquals("plain", p14Decoded.options().consoleMode(),
                "protocole 14 : console plain (le défaut)");
        assertFalse(p14Decoded.options().profile(),
                "protocole 14 : pas de profil (le défaut)");

        // L'événement de téléchargement : fileKind PREDEX en round-trip.
        java.io.ByteArrayOutputStream eventBytes = new java.io.ByteArrayOutputStream();
        var eventOut = new java.io.DataOutputStream(eventBytes);
        jo.forge.api.MessageIO.writeBuildEvent(eventOut,
                new jo.forge.api.BuildEvent.DownloadEvent("b", 1L, "x.zip", 0,
                        10, true, 7, "app:dex", "", false, "PREDEX"));
        var event = (jo.forge.api.BuildEvent.DownloadEvent) jo.forge.api.MessageIO
                .readBuildEvent(new java.io.DataInputStream(
                        new java.io.ByteArrayInputStream(eventBytes.toByteArray())));
        assertEquals("PREDEX", event.fileKind(), "fileKind traverse le fil");
        assertEquals("", event.coordinate());

        // Le défaut du protocole 9 : le vieil événement sans fileKind.
        java.io.ByteArrayOutputStream legacyBytes = new java.io.ByteArrayOutputStream();
        var legacyOut = new java.io.DataOutputStream(legacyBytes);
        jo.forge.api.MessageIO.writeString(legacyOut, ""); // buildId
        legacyOut.writeByte(6); // KIND_DOWNLOAD
        legacyOut.writeLong(1L);
        jo.forge.api.MessageIO.writeString(legacyOut, "ancien.zip");
        legacyOut.writeLong(5);
        legacyOut.writeLong(5);
        legacyOut.writeBoolean(true);
        var legacy = (jo.forge.api.BuildEvent.DownloadEvent) jo.forge.api.MessageIO
                .readBuildEvent(new java.io.DataInputStream(
                        new java.io.ByteArrayInputStream(
                                legacyBytes.toByteArray())));
        assertEquals("", legacy.fileKind(), "un moteur ancien : nature vide");
        assertEquals("ancien.zip", legacy.resource());
    }
}
