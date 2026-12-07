package jo.forge.engine.pipeline.android;

import jo.forge.engine.tasks.CancellationFlag;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskLogger;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le provisoire du dexage de la bibliothèque d'échange (v0.4.9, rapport
 * appareil) : {@code dexCached} créait son répertoire de travail dans
 * {@code java.io.tmpdir} — {@code /tmp} par défaut, INEXISTANT pour un
 * processus applicatif Android. L'exemple {@code application-android} mourait
 * à {@code packageApk} de {@code NoSuchFileException: /tmp/forge-swap-…}.
 * Le provisoire vit désormais DANS le cache du module ; ce test rejoue le
 * mode de la panne (un java.io.tmpdir qui n'existe pas).
 */
class SwapLibraryTest {

    @TempDir
    Path tmp;

    /** Contexte minimal muet (le motif de LibraryDexTaskTest). */
    private static final class Context implements TaskContext {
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
    }

    @BeforeAll
    static void laRessourceDoitExister() {
        Assumptions.assumeTrue(SwapLibrary.available(),
                "ressource d'échange absente du classpath (moteur construit "
                        + "sans SDK) — test ignoré");
    }

    @Test
    void leProvisoireVitDansLeCacheDuModulePasDansTmp() throws Exception {
        Path cache = tmp.resolve("intermediates").resolve("swap");
        // LE MODE DE LA PANNE APPAREIL : java.io.tmpdir pointe un répertoire
        // qui n'existe pas (sur l'appareil, /tmp) — l'ancien code mourait
        // ici de NoSuchFileException avant même de dexer.
        String tmpdirAvant = System.getProperty("java.io.tmpdir");
        System.setProperty("java.io.tmpdir",
                tmp.resolve("inexistant").toString());
        try {
            byte[] premier = SwapLibrary.dexCached(cache, null, new Context());
            assertTrue(premier.length > 4,
                    "le dex de la bibliothèque d'échange est produit");
            List<Path> dexes;
            try (Stream<Path> walk = Files.walk(cache)) {
                dexes = walk.filter(
                        f -> f.getFileName().toString().endsWith(".dex"))
                        .toList();
            }
            assertEquals(1, dexes.size(),
                    "le dex vit dans le cache du module, pas ailleurs");
            // Le second passage lit le cache : mêmes octets, aucun travail.
            byte[] second = SwapLibrary.dexCached(cache, null, new Context());
            assertArrayEquals(premier, second,
                    "le cache rend le même dex sans re-dexer");
        } finally {
            System.setProperty("java.io.tmpdir", tmpdirAvant);
        }
    }
}
