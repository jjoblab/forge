package jo.forge.setup.manifest;

import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * Vérification d'authenticité du manifeste : signature ECDSA P-256 (SHA-256) sur les
 * octets exacts du fichier, clé publique épinglée dans la coquille.
 *
 * <p>La signature couvre le fichier brut, pas une re-sérialisation : toute
 * réinterprétation du JSON est détectée. Format de clé : point d'encodage X.509 en
 * base64 ; format de signature : DER.</p>
 */
public final class ManifestVerifier {

    private final PublicKey keyPublic;

    /**
     * Crée le vérificateur avec la clé publique épinglée.
     *
     * @param clePubliqueBase64 clé publique X.509 encodée en base64 (une seule ligne).
     * @throws ManifestException si la clé est illisible ou d'un type inattendu.
     */
    public ManifestVerifier(String keyPublicBase64) {
        this.keyPublic = readKey(keyPublicBase64);
    }

    /**
     * Vérifie la signature d'un manifeste.
     *
     * @param manifesteOctets octets exacts du fichier manifeste téléchargé.
     * @param signatureDer    signature DER encodée en base64 (fichier compagnon).
     * @return {@code true} si la signature est valide pour ces octets.
     * @throws ManifestException si la signature est illisible.
     */
    public boolean verify(byte[] manifestBytes, String signatureDerived) {
        byte[] signature;
        try {
            signature = Base64.getDecoder().decode(signatureDerived.trim());
        } catch (IllegalArgumentException unreadable) {
            throw new ManifestException("Signature illisible (base64 invalide)");
        }
        try {
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(keyPublic);
            verifier.update(manifestBytes);
            return verifier.verify(signature);
        } catch (Exception failure) {
            throw new ManifestException(
                    "Vérification impossible : " + failure.getMessage(), failure);
        }
    }

    /**
     * Décode la clé publique épinglée.
     */
    private static PublicKey readKey(String base64) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64.trim());
        } catch (IllegalArgumentException unreadable) {
            throw new ManifestException("Clé publique illisible (base64 invalide)");
        }
        try {
            KeyFactory factory = KeyFactory.getInstance("EC");
            return factory.generatePublic(new X509EncodedKeySpec(bytes));
        } catch (Exception failure) {
            throw new ManifestException("Clé publique invalide : " + failure.getMessage(), failure);
        }
    }
}
