package jo.forge.app;

import org.junit.jupiter.api.Test;

import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Test de la clé publique de production épinglée : elle doit être une clé ECDSA
 * P-256 bien formée (la vérification d'un manifeste réel signé par le jeton CI se
 * fait dans la chaîne de publication, avec la clé privée).
 */
class ForgeKeysTest {

    @Test
    void keyPublicWellFormed() throws Exception {
        byte[] bytes = Base64.getDecoder().decode(
                ForgeKeys.MANIFEST_PUBLIC_KEY);
        PublicKey key = KeyFactory.getInstance("EC")
                .generatePublic(new X509EncodedKeySpec(bytes));
        assertNotNull(key);
        assertEquals("EC", key.getAlgorithm());
        // P-256 : point de 65 octets (préfixe 0x04 + X + Y de 32 octets) dans la
        // clé encodée.
        assertEquals(91, bytes.length, "taille X.509 d'une clé P-256 attendue");
    }
}
