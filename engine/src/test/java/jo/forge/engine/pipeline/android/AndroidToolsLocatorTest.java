package jo.forge.engine.pipeline.android;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du localisateur d'outils Android du moteur : la plus haute
 * plate-forme installée (correctif v0.2.7 — les bibliothèques Java sur ART
 * compilent contre elle).
 */
class AndroidToolsLocatorTest {

    @TempDir
    Path temporary;

    @Test
    void PlusHighFlatShapeInstalledWins() throws IOException {
        Path home = temporary.resolve("engines/0.2.7");
        for (int api : new int[]{33, 34, 36}) {
            Path component = home.resolve("components/platform-" + api);
            Files.createDirectories(component);
            Files.write(component.resolve("android.jar"),
                    new byte[]{0x50, 0x4b, 0x03, 0x04});
        }

        assertEquals(36, AndroidToolsLocator.platformPlusHigh(home),
                "le niveau le plus élevé des composants installés");
    }

    @Test
    void directoriesNoConformesIgnored() throws IOException {
        Path home = temporary.resolve("engines/0.2.7");
        Files.createDirectories(home.resolve("components/platform-34"));
        Files.write(home.resolve("components/platform-34/android.jar"),
                new byte[]{0x50, 0x4b, 0x03, 0x04});
        // Sans android.jar : ignoré.
        Files.createDirectories(home.resolve("components/platform-99"));
        // Niveau non numérique : ignoré.
        Files.createDirectories(home.resolve("components/platform-beta"));
        // Autre composant : ignoré.
        Files.createDirectories(home.resolve("components/aapt2-arm64-v8a"));
        Files.write(home.resolve("components/aapt2-arm64-v8a/aapt2"),
                "binaire".getBytes());

        assertEquals(34, AndroidToolsLocator.platformPlusHigh(home),
                "seule la plate-forme portant un android.jar compte");
    }

    @Test
    void noneFlatShapeRendersLess() throws IOException {
        assertEquals(-1, AndroidToolsLocator.platformPlusHigh(null),
                "sans moteur installé");
        assertEquals(-1, AndroidToolsLocator.platformPlusHigh(temporary),
                "sans composants");
    }

    @Test
    void messageAbsenceAapt2NamedComponentExact() {
        // Rapport appareil du 2026-11-20 : « installez le composant aapt2 » sans
        // le suffixe d'ABI ne désignait AUCUN composant réel de l'assistant —
        // le message doit citer aapt2-arm64-v8a tel qu'il figure au manifeste.
        String message = AndroidToolsLocator.messageAapt2Introuvable("arm64-v8a");
        assertTrue(message.contains("aapt2-arm64-v8a"),
                "le composant exact est nommé : " + message);
        assertTrue(message.contains("assistant du moteur"),
                "l'action à mener est citée");
        assertTrue(message.contains("forge.aapt2"),
                "le repli machine de développement est cité");
    }
}
