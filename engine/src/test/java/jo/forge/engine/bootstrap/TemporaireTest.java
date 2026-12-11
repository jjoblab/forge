package jo.forge.engine.bootstrap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du répertoire temporaire garanti au démarrage (rapport du
 * 2026-12-10 22:50 : le frontend KSP de kotlin-ksp est mort parce que
 * sqlite-jdbc, embarqué par room-compiler 2.7.0, VALIDE le répertoire
 * temporaire — {@code /tmp}, inexistant pour un processus applicatif
 * Android — avant d'y extraire sa bibliothèque native).
 */
class TemporaireTest {

    @TempDir
    Path tmp;

    @Test
    void remplaçantCrééSousLeFoyerQuandLeDéfautEstInutilisable()
            throws IOException {
        // FORGE_ENGINE_DIR = <foyer>/engines/<version> → le remplaçant vit
        // à <foyer>/tmp, créé, avec les QUATRE droits (l'exécution est
        // l'exigence citée par le message d'erreur de sqlite-jdbc).
        Path engineDir = tmp.resolve("foyer").resolve("engines").resolve("0.4.23");
        Files.createDirectories(engineDir);
        Path remplaçant = Temporaire.résoudre("/tmp", engineDir.toString(), null);
        assertEquals(tmp.resolve("foyer").resolve("tmp"), remplaçant,
                "le remplaçant vit sous la racine du foyer");
        assertTrue(Files.isDirectory(remplaçant), "le remplaçant est créé");
        assertTrue(Files.isReadable(remplaçant) && Files.isWritable(remplaçant)
                && Files.isExecutable(remplaçant),
                "lecture, écriture et exécution — l'exigence de sqlite-jdbc");

        // La propriété sert de repli quand l'environnement ne la porte pas.
        assertEquals(remplaçant, Temporaire.résoudre("/tmp", null,
                engineDir.toString()), "la propriété forge.engineDir remplace l'env");
    }

    @Test
    void sansFoyerConnuLeRemplaçantEstAbsent() {
        assertNull(Temporaire.résoudre("/tmp", null, null),
                "sans FORGE_ENGINE_DIR ni propriété : rien à garantir");
    }

    @Test
    void garantirDétourneLesPropriétésVersLeRemplaçant() {
        String tmpdirAvant = System.getProperty("java.io.tmpdir");
        String sqliteAvant = System.getProperty("org.sqlite.tmpdir");
        System.setProperty("java.io.tmpdir",
                tmp.resolve("absent").toString()); // n'existe pas : inutilisable
        System.setProperty("forge.engineDir",
                tmp.resolve("foyer").resolve("engines").resolve("0.4.23").toString());
        try {
            Temporaire.garantir(null);
            assertEquals(tmp.resolve("foyer").resolve("tmp").toString(),
                    System.getProperty("java.io.tmpdir"),
                    "java.io.tmpdir pointe sur le remplaçant créé");
            assertEquals(tmp.resolve("foyer").resolve("tmp").toString(),
                    System.getProperty("org.sqlite.tmpdir"),
                    "sqlite-jdbc lit org.sqlite.tmpdir, cité par son erreur");
        } finally {
            if (tmpdirAvant == null) {
                System.clearProperty("java.io.tmpdir");
            } else {
                System.setProperty("java.io.tmpdir", tmpdirAvant);
            }
            if (sqliteAvant == null) {
                System.clearProperty("org.sqlite.tmpdir");
            } else {
                System.setProperty("org.sqlite.tmpdir", sqliteAvant);
            }
            System.clearProperty("forge.engineDir");
        }
    }

    @Test
    void garantirNeToucheRienQuandLeDéfautEstUtilisable() {
        // Sur JVM (bac à sable, CI), /tmp existe : aucune écriture, aucune
        // propriété bougée — la méthode est un no-op franc.
        String tmpdirAvant = System.getProperty("java.io.tmpdir");
        System.clearProperty("org.sqlite.tmpdir");
        try {
            Temporaire.garantir(null);
            assertEquals(tmpdirAvant, System.getProperty("java.io.tmpdir"),
                    "un défaut utilisable reste en place");
            assertNull(System.getProperty("org.sqlite.tmpdir"),
                    "sqlite-jdbc garde son absence de défaut — le sien suit java.io");
        } finally {
            if (tmpdirAvant != null) {
                System.setProperty("java.io.tmpdir", tmpdirAvant);
            }
        }
    }

    @Test
    void unRépertoireInexistantNEstPasUtilisable() throws IOException {
        Path absent = tmp.resolve("jamais-créé");
        assertFalse(Files.isDirectory(absent), "précondition : il n'existe pas");
        // La garde est interne mais son effet se voit : résoudre sur un
        // défaut INEXISTANT sans foyer rend null — aucun faux positif.
        assertNull(Temporaire.résoudre(absent.toString(), null, null));
    }
}
