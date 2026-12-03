package jo.forge.setup.manifest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * Outil en ligne de commande du manifeste signé (chaîne de publication, étape 12) :
 * génération de la paire de clés, signature, vérification.
 *
 * <p>Schéma (identique à {@link ManifestVerifier}) : ECDSA P-256, SHA-256, signature
 * DER en base64 sur les octets EXACTS du fichier manifeste. Clé publique : X.509 en
 * base64 (épinglée dans la coquille) ; clé privée : PKCS#8 en base64 (JETON CI,
 * jamais dans le dépôt).</p>
 *
 * <p>Usage :</p>
 * <pre>
 *   generate-key &lt;sortie-clé-publique-b64&gt; &lt;sortie-clé-privée-b64&gt;
 *   signer &lt;manifeste.json&gt; &lt;clé-privée-b64&gt; &lt;sortie.signature&gt;
 *   verifier &lt;manifeste.json&gt; &lt;clé-publique-b64&gt; &lt;signature&gt;
 * </pre>
 */
public final class ManifestTool {

    private ManifestTool() {
    }

    /**
     * Point d'entrée de l'outil.
     *
     * @param args commande et arguments.
     * @throws Exception en cas d'erreur (message lisible sur stderr, code 1).
     */
    public static void main(String[] args) throws Exception {
        try {
            if (args.length == 3 && "generate-key".equals(args[0])) {
                generateKey(Path.of(args[1]), Path.of(args[2]));
            } else if (args.length == 4 && "sign".equals(args[0])) {
                sign(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]));
            } else if (args.length == 4 && "verify".equals(args[0])) {
                verify(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]));
            } else {
                usage();
            }
        } catch (Exception failure) {
            System.err.println("Erreur : " + failure.getMessage());
            System.exit(1);
        }
    }

    private static void usage() {
        System.err.println("""
                Usage :
                  generate-key <sortie-clé-publique-b64> <sortie-clé-privée-b64>
                  sign <manifeste.json> <clé-privée-b64> <sortie.signature>
                  verify <manifeste.json> <clé-publique-b64> <signature>""");
        System.exit(2);
    }

    /**
     * Génère une paire de clés de signature de manifeste.
     */
    private static void generateKey(Path exitedPublic, Path exitedPrivate)
            throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(256, new SecureRandom());
        KeyPair pair = generator.generateKeyPair();
        Files.writeString(exitedPublic,
                Base64.getEncoder().encodeToString(
                        pair.getPublic().getEncoded()));
        Files.writeString(exitedPrivate,
                Base64.getEncoder().encodeToString(
                        pair.getPrivate().getEncoded()));
        restrictAtOwner(exitedPrivate);
        System.out.println("Paire de clés écrite (publique X.509, privée PKCS#8,"
                + " toutes deux en base64). La clé PRIVÉE ne doit jamais être"
                + " versionnée.");
    }

    /**
     * Pose rw------- sur le fichier de clé privée (constat B-6) : le jeton CI qui
     * signe les manifestes ne doit être lisible que de son propriétaire — réflexe
     * peu coûteux là où le système de fichiers connaît les permissions POSIX
     * (ailleurs, les permissions du répertoire s'appliquent).
     */
    private static void restrictAtOwner(Path file) {
        try {
            Files.setPosixFilePermissions(file,
                    java.nio.file.attribute.PosixFilePermissions
                            .fromString("rw-------"));
        } catch (IOException | UnsupportedOperationException stepPosix) {
            // Système sans permissions POSIX : rien de plus à faire.
        }
    }

    /**
     * Signe un manifeste avec une clé privée PKCS#8 en base64.
     */
    private static void sign(Path manifest, Path keyPrivate, Path exited)
            throws Exception {
        PrivateKey key = readKeyPrivate(Files.readString(keyPrivate));
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(key);
        signer.update(Files.readAllBytes(manifest));
        byte[] signature = signer.sign();
        Files.writeString(exited, Base64.getEncoder().encodeToString(signature));
        System.out.println("Signature écrite : " + exited);
    }

    /**
     * Vérifie une signature (parité avec la vérification de la coquille).
     */
    private static void verify(Path manifest, Path keyPublic, Path signature)
            throws IOException {
        ManifestVerifier verifier = new ManifestVerifier(
                Files.readString(keyPublic));
        boolean valid = verifier.verify(Files.readAllBytes(manifest),
                Files.readString(signature));
        System.out.println(valid
                ? "Signature VALIDE"
                : "Signature INVALIDE");
        if (!valid) {
            System.exit(1);
        }
    }

    private static PrivateKey readKeyPrivate(String base64) throws Exception {
        byte[] bytes = Base64.getDecoder().decode(base64.trim());
        return KeyFactory.getInstance("EC")
                .generatePrivate(new PKCS8EncodedKeySpec(bytes));
    }

    // Référence statique pour la lisibilité des imports (clé publique X.509).
    @SuppressWarnings("unused")
    private static PublicKey readKeyPublic(String base64) throws Exception {
        byte[] bytes = Base64.getDecoder().decode(base64.trim());
        return KeyFactory.getInstance("EC")
                .generatePublic(new X509EncodedKeySpec(bytes));
    }
}
