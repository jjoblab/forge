package jo.forge.setup.manifest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test de bout en bout de l'outil manifeste : une paire générée par l'outil signe un
 * manifeste que le vérificateur de la coquille accepte (round-trip complet de la
 * chaîne de publication).
 */
class ManifestToolTest {

    @TempDir
    Path temporary;

    @Test
    void signerThenVerifyRoundTrip() throws Exception {
        // Génération par l'outil.
        Path publique = temporary.resolve("public.b64");
        Path priv = temporary.resolve("private.b64");
        ManifestTool.main(new String[]{"generate-key",
                publique.toString(), priv.toString()});
        assertTrue(Files.size(publique) > 0);
        assertTrue(Files.size(priv) > 0);

        // Un manifeste réel, signé par l'outil.
        Path manifest = temporary.resolve("manifest.json");
        Files.writeString(manifest, """
                {"manifestVersion":1,"engineVersion":"0.2.0","minAppVersion":1,
                 "publishedAt":"2026-11-20","components":[]}
                """);
        Path signature = temporary.resolve("manifest.sig");
        ManifestTool.main(new String[]{"sign",
                manifest.toString(), priv.toString(), signature.toString()});

        // Le vérificateur de la coquille accepte (octets exacts).
        ManifestVerifier verifier = new ManifestVerifier(
                Files.readString(publique));
        assertTrue(verifier.verify(Files.readAllBytes(manifest),
                Files.readString(signature)),
                "la signature de l'outil doit être valide pour la coquille");
    }

    @Test
    void signatureIndependentValidAlso() throws Exception {
        // La même signature produite directement par l'API JDK doit être acceptée :
        // garantit que l'outil n'introduit aucun format exotique.
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(256);
        KeyPair pair = generator.generateKeyPair();
        byte[] contenu = "contenu de test".getBytes();
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(pair.getPrivate());
        signer.update(contenu);
        String signature = Base64.getEncoder().encodeToString(signer.sign());

        ManifestVerifier verifier = new ManifestVerifier(
                Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()));
        assertTrue(verifier.verify(contenu, signature));
    }
}
