package jo.forge.setup.manifest;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du manifeste : analyse, validation, signature ECDSA et rejets.
 */
class ManifestTest {

    private static KeyPair pair;
    private static String keyPublicBase64;

    @BeforeAll
    static void generateKeys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        pair = generator.generateKeyPair();
        keyPublicBase64 = Base64.getEncoder()
                .encodeToString(pair.getPublic().getEncoded());
    }

    private static String signer(byte[] content) throws Exception {
        Signature signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(pair.getPrivate());
        signature.update(content);
        return Base64.getEncoder().encodeToString(signature.sign());
    }

    private static ComponentManifest component(String id) {
        return new ComponentManifest(id, "0.1.0", 100, "a".repeat(64),
                List.of("https://exemple.fr/" + id + ".zip"), List.of("all"), 1, List.of());
    }

    @Test
    void parseAndRewriteRoundTrip() {
        String json = """
                {
                  "manifestVersion": 1,
                  "engineVersion": "0.1.0",
                  "minAppVersion": 1,
                  "publishedAt": "2026-11-20T08:00:00Z",
                  "components": [
                    {"id": "engine-core", "version": "0.1.0", "size": 100,
                     "sha256": "%s",
                     "urls": ["https://exemple.fr/engine-core.zip"],
                     "abis": ["all"], "minAppVersion": 1, "depends": []},
                    {"id": "kotlin", "version": "2.0.0", "size": 200,
                     "sha256": "%s",
                     "urls": ["https://exemple.fr/kotlin.zip"],
                     "abis": ["all"], "minAppVersion": 1, "depends": ["engine-core"]}
                  ]
                }
                """.formatted("a".repeat(64), "b".repeat(64));
        EngineManifest manifest = ManifestCodec.parse(json);
        assertEquals(2, manifest.components().size());
        assertEquals(List.of("engine-core"), manifest.component("kotlin").depends());

        // Ré-écriture et re-lecture : mêmes données.
        EngineManifest reread = ManifestCodec.parse(ManifestCodec.write(manifest));
        assertEquals(manifest, reread);
    }

    @Test
    void sequenceAntiRollbackTripAndResteAbsentPerDefault() {
        // Constat M-2 : la séquence est signée comme le reste du manifeste et
        // voyage à l'identique ; un manifeste SANS séquence reste octet pour octet
        // celui d'avant (coquilles anciennes et tests intacts).
        ComponentManifest component = component("engine-core");
        EngineManifest without = new EngineManifest(1, "0.1.0", 1, "date",
                List.of(component));
        assertFalse(ManifestCodec.write(without).contains("séquence"),
                "sans séquence, le JSON ne change pas");
        assertEquals(0, ManifestCodec.parse(ManifestCodec.write(without)).sequence());

        EngineManifest with = new EngineManifest(1, "0.1.0", 1, "date",
                List.of(component), 42);
        String json = ManifestCodec.write(with);
        assertTrue(json.contains("séquence"), "la séquence est écrite : " + json);
        assertEquals(42, ManifestCodec.parse(json).sequence(),
                "la séquence survit au round-trip");
    }

    @Test
    void filterPerAbi() {
        ComponentManifest forArm = new ComponentManifest("aapt2-arm64-v8a", "34.0.0", 1,
                "c".repeat(64), List.of("https://exemple.fr/a.zip"),
                List.of("arm64-v8a"), 1, List.of());
        EngineManifest manifest = new EngineManifest(1, "0.1.0", 1, "date",
                List.of(component("engine-core"), forArm));
        assertEquals(2, manifest.forAbi("arm64-v8a").size());
        assertEquals(1, manifest.forAbi("x86_64").size());
    }

    @Test
    void httpRefusedALanalyse() {
        String json = """
                {
                  "manifestVersion": 1,
                  "engineVersion": "0.1.0",
                  "minAppVersion": 1,
                  "publishedAt": "d",
                  "components": [
                    {"id": "x", "version": "1.0.0", "size": 1, "sha256": "%s",
                     "urls": ["http://exemple.fr/x.zip"],
                     "abis": ["all"], "minAppVersion": 1, "depends": []}
                  ]
                }
                """.formatted("d".repeat(64));
        ManifestException error = assertThrows(ManifestException.class,
                () -> ManifestCodec.parse(json));
        assertTrue(error.getMessage().contains("HTTPS"),
                "le message doit expliquer le refus HTTPS");
    }

    @Test
    void shaInvalidRefused() {
        assertThrows(ManifestException.class, () ->
                new ComponentManifest("x", "1.0.0", 1, "court", List.of("https://x.fr/a"),
                        List.of("all"), 1, List.of()));
    }

    @Test
    void fingerprintOptionalButControlled() {
        // Absente (manifeste antérieur à v0.2.9) : acceptée, jamais réutilisable.
        ComponentManifest withoutFingerprint = new ComponentManifest("x", "1.0.0", 1,
                "e".repeat(64), List.of("https://x.fr/a"), List.of("all"), 1, List.of());
        assertNull(withoutFingerprint.fingerprint());

        // Présente et bien formée : acceptée, conservée par la ré-écriture.
        ComponentManifest withFingerprint = new ComponentManifest("x", "1.0.0", 1,
                "e".repeat(64), List.of("https://x.fr/a"), List.of("all"), 1, List.of(),
                "f".repeat(64));
        assertEquals("f".repeat(64), withFingerprint.fingerprint());
        String json = ManifestCodec.write(new EngineManifest(1, "0.1.0", 1, "date",
                List.of(withFingerprint)));
        assertTrue(json.contains("\"empreinte\""),
                "l'empreinte est écrite dans le manifeste");
        assertEquals("f".repeat(64),
                ManifestCodec.parse(json).component("x").fingerprint());
        assertFalse(ManifestCodec.write(new EngineManifest(1, "0.1.0", 1, "date",
                List.of(withoutFingerprint))).contains("empreinte"),
                "pas de champ empreinte pour un composant qui n'en a pas");

        // Mal formée : refusée net (un manifeste mal construit, pas un cas toléré).
        assertThrows(ManifestException.class, () -> new ComponentManifest("x", "1.0.0",
                1, "e".repeat(64), List.of("https://x.fr/a"), List.of("all"), 1,
                List.of(), "court"));
    }

    @Test
    void dependencyUnknownRefused() {
        ComponentManifest orphan = new ComponentManifest("x", "1.0.0", 1, "e".repeat(64),
                List.of("https://x.fr/a"), List.of("all"), 1, List.of("inexistant"));
        assertThrows(ManifestException.class, () ->
                new EngineManifest(1, "0.1.0", 1, "date", List.of(orphan)));
    }

    @Test
    void versionManifestUnknownRefused() {
        String json = """
                {"manifestVersion": 99, "engineVersion": "0.1.0", "minAppVersion": 1,
                 "publishedAt": "d", "components": []}
                """;
        assertThrows(ManifestException.class, () -> ManifestCodec.parse(json));
    }

    @Test
    void signatureValidThenFalsified() throws Exception {
        byte[] content = "{\"ok\": true}".getBytes(StandardCharsets.UTF_8);
        ManifestVerifier verifier = new ManifestVerifier(keyPublicBase64);
        assertTrue(verifier.verify(content, signer(content)),
                "la signature valide doit être acceptée");

        // Un seul octet changé : rejet net.
        byte[] falsified = "{\"ok\": false}".getBytes(StandardCharsets.UTF_8);
        assertFalse(verifier.verify(falsified, signer(content)),
                "une signature d'un autre contenu doit être refusée");
    }

    @Test
    void keyPublicInvalidRefused() {
        assertThrows(ManifestException.class,
                () -> new ManifestVerifier("ceci-nest-pas-une-cle"));
    }
}
