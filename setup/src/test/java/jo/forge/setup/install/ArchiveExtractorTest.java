package jo.forge.setup.install;

import jo.forge.setup.download.InstallException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests de l'extracteur : extraction normale et gardes (zip-slip, chemin absolu,
 * bombe zip).
 */
class ArchiveExtractorTest {

    @TempDir
    Path tempDir;

    private Path zipSimple(String nameEntry, byte[] data) throws IOException {
        Path file = tempDir.resolve("simple.zip");
        try (ZipOutputStream exited = new ZipOutputStream(
                Files.newOutputStream(file))) {
            exited.putNextEntry(new ZipEntry(nameEntry));
            exited.write(data);
            exited.closeEntry();
        }
        return file;
    }

    @Test
    void extractionNormal() throws IOException {
        Path archive = zipSimple("dossier/fichier.txt", "bonjour".getBytes(
                StandardCharsets.UTF_8));
        Path target = tempDir.resolve("cible");
        new ArchiveExtractor().extract(archive, target);
        assertEquals("bonjour", Files.readString(target.resolve("dossier/fichier.txt")));
    }

    @Test
    void zipSlipRefused() throws IOException {
        Path archive = zipSimple("../../ailleurs/evil.txt",
                "pwn".getBytes(StandardCharsets.UTF_8));
        Path target = tempDir.resolve("cible");
        InstallException error = assertThrows(InstallException.class,
                () -> new ArchiveExtractor().extract(archive, target));
        assertTrue(error.getMessage().contains("refus"),
                "le refus doit être explicite : " + error.getMessage());
    }

    @Test
    void pathAbsoluRefused() throws IOException {
        Path archive = zipSimple("/etc/evil.txt", "x".getBytes(StandardCharsets.UTF_8));
        assertThrows(InstallException.class, () -> new ArchiveExtractor()
                .extract(archive, tempDir.resolve("cible")));
    }

    @Test
    void diskWindowsRefused() throws IOException {
        Path archive = zipSimple("C:/evil.txt", "x".getBytes(StandardCharsets.UTF_8));
        assertThrows(InstallException.class, () -> new ArchiveExtractor()
                .extract(archive, tempDir.resolve("cible")));
    }

    @Test
    void capOfSizeRespects() throws IOException {
        // Archive d'apparence modeste mais contenu décompressé énorme (répétition).
        byte[] big = new byte[64 * 1024];
        Path archive = zipSimple("gros.bin", big);
        ArchiveExtractor bounded = new ArchiveExtractor(32 * 1024); // plafond 32 Ko
        assertThrows(InstallException.class, () -> bounded
                .extract(archive, tempDir.resolve("cible")));
    }

    @Test
    void enteredBombInterruptedDuringCopy() throws IOException {
        // Constat B-3 : le plafond était contrôlé APRÈS l'écriture complète d'une
        // entrée — une seule « bombe » très compressible écrivait bien au-delà du
        // plafond sur le disque AVANT d'être détectée. Elle est désormais
        // interrompue EN FLUX, au premier tampon de trop.
        Path archive = zipSimple("bombe.bin", new byte[16 * 1024]);
        ArchiveExtractor bounded = new ArchiveExtractor(4 * 1024);
        InstallException failure = assertThrows(InstallException.class,
                () -> bounded.extract(archive, tempDir.resolve("cible")));
        assertTrue(failure.getMessage().contains("interrompue"),
                "le refus doit dire l'interruption en flux : " + failure.getMessage());
        Path partial = tempDir.resolve("cible/bombe.bin");
        assertTrue(Files.exists(partial), "l'entrée a bel et bien commencé");
        assertTrue(Files.size(partial) < 16 * 1024,
                "l'entrée fautive est interrompue, pas écrite en entier ("
                        + Files.size(partial) + " octets)");
    }

    @Test
    void capOfEntriesRespected() throws IOException {
        // Constat B-3 : un million de micro-entrées est une bombe aussi — le
        // nombre d'entrées est plafonné, pas seulement la taille totale.
        Path archive = tempDir.resolve("beaucoup.zip");
        try (ZipOutputStream exited = new ZipOutputStream(
                Files.newOutputStream(archive))) {
            for (int i = 0; i < 3; i++) {
                exited.putNextEntry(new ZipEntry("f" + i));
                exited.write('x');
                exited.closeEntry();
            }
        }
        ArchiveExtractor bounded = new ArchiveExtractor(1024 * 1024, 2);
        InstallException failure = assertThrows(InstallException.class,
                () -> bounded.extract(archive, tempDir.resolve("cible")));
        assertTrue(failure.getMessage().contains("entrées"),
                "le refus doit citer le plafond d'entrées : " + failure.getMessage());
    }
}
