package jo.forge.app;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du journal d'écroulements de la coquille : un « force close » (exception
 * non attrapée) doit laisser une pile d'appels lisible dans un fichier borné,
 * sans jamais boucler ni masquer l'écroulement d'origine.
 */
class CrashLogTest {

    @TempDir
    Path temporary;

    /** Gestionnaire précédent factice : le journal doit lui déléguer TOUJOURS. */
    private static final class Sensor implements Thread.UncaughtExceptionHandler {
        final AtomicBoolean called = new AtomicBoolean();
        Throwable last;

        @Override
        public void uncaughtException(Thread thread, Throwable failure) {
            called.set(true);
            last = failure;
        }
    }

    @Test
    void collapseWrittenStackAndDelegatesAtManagerPrevious() {
        CrashLog log = new CrashLog(temporary.resolve("crash.txt"));
        Sensor sensor = new Sensor();
        log.previous = sensor;

        IllegalStateException failure = new IllegalStateException("boum à l'ouverture");
        log.manager.uncaughtException(Thread.currentThread(), failure);

        assertTrue(sensor.called.get(), "le gestionnaire précédent doit être rappelé");
        assertEquals(failure, sensor.last);
        String written = log.copy();
        assertTrue(written.contains("IllegalStateException: boum à l'ouverture"));
        assertTrue(written.contains("fil « " + Thread.currentThread().getName() + " »"));
        assertTrue(written.contains("à jo.forge.app.CrashLogTest"),
                "la pile d'appels doit être écrite");
    }

    @Test
    void stringOfCausesWritten() {
        CrashLog log = new CrashLog(temporary.resolve("crash.txt"));
        log.previous = new Sensor();
        Exception root = new IllegalArgumentException("cause racine");
        Exception wrapper = new IllegalStateException("enveloppe", root);

        log.manager.uncaughtException(Thread.currentThread(), wrapper);

        String written = log.copy();
        assertTrue(written.contains("enveloppe"));
        assertTrue(written.contains("causée par : java.lang.IllegalArgumentException: cause racine"),
                "la cause doit suivre l'exception");
    }

    @Test
    void boundingFileInGardantCollapsesRecent() throws Exception {
        CrashLog log = new CrashLog(temporary.resolve("crash.txt"));
        log.previous = new Sensor();
        Path file = log.file();
        Files.createDirectories(temporary);

        log.manager.uncaughtException(Thread.currentThread(),
                new IllegalStateException("premier"));
        // Bourrage artificiel : le journal réel grossit par écroulements successifs.
        Files.write(file, "x".repeat(CrashLog.LIMIT_BYTES + 4096)
                        .getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.APPEND);
        log.manager.uncaughtException(Thread.currentThread(),
                new IllegalStateException("dernier"));

        assertTrue(Files.size(file) <= CrashLog.LIMIT_BYTES + 4096,
                "le fichier borné ne doit pas dépasser la limite (marge : une entrée)");
        assertTrue(Files.size(file) < CrashLog.LIMIT_BYTES / 2 + 8192,
                "le bourrage initial doit avoir été supprimé");
        String written = log.copy();
        assertTrue(written.contains("journal borné"), "la coupure doit être marquée");
        assertFalse(written.contains("premier"), "l'ancien écroulement est sorti du journal");
        assertTrue(written.contains("dernier"), "l'écroulement récent est conservé");
    }

    @Test
    void failureOfWritingWithoutLoopAndDelegationPreserved() {
        // Répertoire impossible : un fichier fait office de répertoire parent.
        CrashLog log = new CrashLog(
                temporary.resolve("bloqué").resolve("crash.txt"));
        // « bloqué » n'existe pas encore comme FICHIER seulement après écriture :
        // on le crée comme fichier pour rendre createDirectories impossible.
        try {
            Files.write(temporary.resolve("bloqué"), new byte[0]);
        } catch (Exception ignored) {
            // Si la création échoue, le test garde son sens : écrire dessous échoue.
        }
        Sensor sensor = new Sensor();
        log.previous = sensor;

        log.manager.uncaughtException(Thread.currentThread(),
                new IllegalStateException("aucune écriture possible"));
        // Aucune exception propagée, et la délégation a quand même eu lieu.
        assertTrue(sensor.called.get(),
                "la panne du journal ne doit pas masquer la délégation");
        assertEquals("", log.copy(), "rien n'a pu être écrit");
    }

    @Test
    void copyEmptyWhenNoneCollapse() {
        CrashLog log = new CrashLog(temporary.resolve("crash.txt"));
        assertEquals("", log.copy());
    }
}
