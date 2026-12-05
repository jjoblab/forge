package jo.forge.engine.diag;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests de la rédaction de secrets (R1) : une TABLE entrée → sortie exacte —
 * le séparateur est conservé, AUCUN caractère de la valeur ne l'est — plus les
 * familles couvertes et les messages sains préservés.
 */
class SecretRedactorTest {

    /**
     * La table de vérité : chaque entrée produit EXACTEMENT la sortie attendue
     * (plus fort que « le secret n'y est plus » : la corruption de séparateur
     * et les fuites partielles du constat L-1 deviennent visibles).
     */
    @Test
    void writesExactlyAccordingTable() {
        Map<String, String> table = new LinkedHashMap<>();
        // Affectations étiquetées : séparateur conservé, valeur intégrale.
        table.put("password=hunter2", "password=[rédigé]");
        table.put("password: hunter2", "password: [rédigé]");
        table.put("token: tok_abcdefghijklmnopqrstuvwxyz0123", "token: [rédigé]");
        table.put("MOTDEPASSE=hunter2", "MOTDEPASSE=[rédigé]");
        table.put("api-key: 0123456789abcdef", "api-key: [rédigé]");
        table.put("clé secrète = trèstrèslongueclé", "clé secrète = [rédigé]");
        // Composés du constat L-1 : storePassword, keyPassword, *_token, *_secret.
        table.put("storePassword=monMotDePasse", "storePassword=[rédigé]");
        table.put("keyPassword: abc", "keyPassword: [rédigé]");
        table.put("access_token=abc123def", "access_token=[rédigé]");
        table.put("client_secret=d4f5e6a7b8c9", "client_secret=[rédigé]");
        // Valeur au milieu d'un message (le reste est conservé).
        table.put("connexion échouée : password=SuperSecret123 serveur inaccessible",
                "connexion échouée : password=[rédigé] serveur inaccessible");
        table.put("jeton: abc123def456 refusé", "jeton: [rédigé] refusé");
        // Valeurs quotées : les quotes sont conservées (un JSON reste un JSON).
        table.put("{\"storePassword\": \"monMotDePasse\"}", "{\"storePassword\": \"[rédigé]\"}");
        table.put("token='abc-123-def'", "token='[rédigé]'");
        // Jetons porteur.
        table.put("Authorization: Bearer abcdef123456",
                "Authorization: Bearer [rédigé]");
        table.put("requête rejetée : Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.xyz",
                "requête rejetée : Authorization: Bearer [rédigé]");
        // Identifiants intégrés aux URL (constat L-1).
        table.put("https://user:s3cr3t@repo.example.com/maven2",
                "https://[rédigé]@repo.example.com/maven2");
        table.put("téléchargé depuis http://ci:NeLeDisPas@nexus.example.com/libs",
                "téléchargé depuis http://[rédigé]@nexus.example.com/libs");
        // Longue valeur sans séparateur (famille valeur-longue).
        table.put("secret abcdefghijklmnopqrstuvwx",
                "secret [rédigé]");
        for (Map.Entry<String, String> entered : table.entrySet()) {
            assertEquals(entered.getValue(), SecretRedactor.write(entered.getKey()),
                    "entrée : " + entered.getKey());
        }
    }

    /**
     * Les secrets rédigés ne laissent AUCUN fragment de la valeur passer
     * (le correctif R1 : l'ancien rédacteur conservait la première lettre, et
     * laissait passer storePassword / keyPassword / les identifiants d'URL).
     */
    @Test
    void noneFragmentOfValueNIsRevealed() {
        String[][] cases = {
                {"password=hunter2", "hunter2", "hunte"},
                {"Authorization: Bearer abcdef123456", "abcdef123456", "abcdef123"},
                {"token: tok_abcdefghijklmnopqrstuvwxyz0123", "tok_abcdefghij", "tok_"},
                {"https://user:s3cr3t@repo.example.com/maven2", "user:s3cr3t", "s3cr3t"},
                {"storePassword=monMotDePasse", "monMotDePasse", "onMotDePass"},
        };
        for (String[] row : cases) {
            String written = SecretRedactor.write(row[0]);
            for (int i = 1; i < row.length; i++) {
                assertFalse(written.contains(row[i]),
                        "fragment révélé dans « " + written + " »");
            }
            assertTrue(written.contains(SecretRedactor.BRAND),
                    "la marque doit figurer : " + written);
        }
    }

    @Test
    void familiesDocumented() {
        assertEquals(java.util.List.of("affectation", "porteur", "valeur-longue",
                "url-identifiants"), SecretRedactor.families());
    }

    @Test
    void preservesMessagesHealthy() {
        for (String message : new String[]{
                "compilation de 12 fichiers vers app/build/classes/java/main",
                "BUILD SUCCESSFUL, 0 errors",
                "> Tâche app:compileJava — À JOUR",
                "résolution depuis https://repo.maven.apache.org/maven2 (aucun identifiant)",
                "minSdk 28, targetSdk 34, versionCode 2"}) {
            assertEquals(message, SecretRedactor.write(message),
                    "un message sans secret passe inchangé : " + message);
        }
    }
}
