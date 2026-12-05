package jo.forge.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Capture des diagnostics du moteur (stderr) et du code de sortie — la chaîne qui
 * manque sur appareil quand le moteur meurt au milieu d'un build : sans elle, la trace
 * d'écroulement part avec le processus.
 *
 * <p>Deux angles : (1) un processus séparé qui écrit sur stderr puis meurt d'un code
 * connu, observé directement au travers d'{@link EngineConnection} ; (2) le moteur
 * factice complet lancé par {@link EngineClient} avec l'écoute du journal — arrêt
 * propre, code 0, journal vide.</p>
 */
class CaptureDiagnosticsEngineTest {

    /** Binaire java courant (le même qui exécute ces tests). */
    private static String java() {
        return ProcessHandle.current().info().command().orElse("java");
    }

    /** Attend qu'un fournisseur retard publie une valeur non nulle (sentinelle). */
    private static Integer waitCode(Supplier<Integer> code, long timeoutMs)
            throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        Integer value = code.get();
        while (value == null && System.currentTimeMillis() < end) {
            Thread.sleep(20);
            value = code.get();
        }
        return value;
    }

    @Test
    @Timeout(30)
    void stderrCaptureAndCodeOfExitedPublished() throws Exception {
        Process process = new ProcessBuilder(java(), "-cp",
                System.getProperty("java.class.path"),
                "jo.forge.client.fixtures.ChattyEngine").start();
        List<String> received = new CopyOnWriteArrayList<>();
        CountDownLatch died = new CountDownLatch(1);
        EngineConnection connection = new EngineConnection(process,
                event -> { }, frame -> { }, died::countDown, received::add).start();

        assertTrue(died.await(15, TimeUnit.SECONDS),
                "la mort du processus doit être signalée sur le canal");
        Integer code = waitCode(connection::codeExited, 5000);
        assertNotNull(code, "la sentinelle doit publier le code de sortie");
        assertEquals(7, code, "le code de sortie volontaire doit être rapporté tel quel");
        assertEquals(List.of("diagnostic un", "diagnostic deux", "diagnostic trois"),
                received, "chaque ligne de stderr doit atteindre le consommateur");
        // Le journal interne porte les lignes de stderr PLUS la raison de la
        // coupure du canal (publiée au journal depuis le correctif du chantier
        // 0 : un build en cours, sans requête pendante, n'aurait jamais su
        // POURQUOI le canal était mort) — la dernière ligne la nomme.
        assertTrue(connection.logErrors().size() == received.size() + 1
                        && connection.logErrors().subList(0, received.size()).equals(received)
                        && connection.logErrors().get(received.size()).contains("canal"),
                "le journal interne porte les lignes de stderr puis la coupure du canal : "
                        + connection.logErrors());
    }

    /**
     * Régression constatée sur appareil (v0.2.3) : « code de sortie : inconnu (processus
     * encore vivant ou code non encore publié) » pour un moteur pourtant mort — une
     * sentinelle muette (interrompue, en retard) ne doit jamais faire mentir le
     * diagnostic. {@code codeSortie()} se guérit seul : processus fini sans publication
     * = {@code waitFor} immédiat et code publié sur place.
     */
    @Test
    @Timeout(30)
    void codePublishedSameWhenSentinelNePublishedNever() throws Exception {
        // Connexion NON démarrée : aucun fil ne tourne — le pire cas d'une sentinelle
        // muette. Le processus meurt seul (code 7 du même ChattyEngine).
        Process process = new ProcessBuilder(java(), "-cp",
                System.getProperty("java.class.path"),
                "jo.forge.client.fixtures.ChattyEngine").start();
        EngineConnection connection = new EngineConnection(process,
                event -> { }, frame -> { }, () -> { }, null);

        assertEquals(7, process.waitFor(),
                "le processus témoin meurt bien de son code volontaire");
        assertEquals(Integer.valueOf(7), connection.codeExited(),
                "codeSortie doit publier le code d'un processus fini, même sans sentinelle");
    }

    @Test
    @Timeout(30)
    void logBoundedAtLastLines() {
        EngineLog log = new EngineLog(3);
        for (int i = 1; i <= 5; i++) {
            log.add("ligne " + i);
        }
        assertEquals(List.of("ligne 1", "ligne 2", "ligne 3", "ligne 4", "ligne 5")
                .subList(2, 5), log.copy(), "les plus anciennes sortent");
        assertEquals(List.of("ligne 4", "ligne 5"), log.last(2),
                "les n dernières demandées sont rendues");
        assertEquals(3, log.size());
    }

    @Test
    @Timeout(60)
    void engineFakeStopCleanCodeZeroLogAccessible() throws Exception {
        VmSpec spec = new VmSpec(List.of(System.getProperty("java.class.path")),
                "jo.forge.engine.bootstrap.EngineMain", 256, List.of("--fake"));
        EngineClient client = EngineClient.launch(new JavaVmLauncher(), spec,
                "0.1.0-test", event -> { }, () -> { }, null);
        assertTrue(client.ping().get(10, TimeUnit.SECONDS) > 0);
        assertTrue(client.logErrors().isEmpty(),
                "le moteur factice silencieux n'écrit rien sur stderr");

        client.shutdown().get(10, TimeUnit.SECONDS);
        assertEquals(0, client.awaitExit(), "arrêt propre attendu");
        assertEquals(0, waitCode(client::codeExited, 5000),
                "la sentinelle doit publier le code 0 après l'arrêt effectif");
    }
}
