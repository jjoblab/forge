package jo.forge.engine.pipeline.android;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    /**
     * v0.4.8 (rapport atelier : « android.jar (API 35) introuvable » tuait le
     * build AVANT toute tâche sur un moteur où seul platform-34 est installé) :
     * la plate-forme exacte manque, la plus proche installée AU-DESSUS sert —
     * compiler contre plus récent est sûr.
     */
    @Test
    void platformAbsentExactTheNearestAboveServes() throws IOException {
        String oldJar = System.clearProperty("forge.androidJar");
        try {
            Path home = temporary.resolve("engines/0.4.8");
            writePlatform(home, 34);
            writePlatform(home, 36);

            Path jar = AndroidToolsLocator.androidJar(35, home);

            assertTrue(jar.endsWith("platform-36/android.jar"),
                    "la plus petite installée au-dessus de 35 : " + jar);
            assertEquals(36, AndroidToolsLocator.levelOfJar(jar));
        } finally {
            restoreProperty("forge.androidJar", oldJar);
        }
    }

    /**
     * v0.4.8 : rien au-dessus du niveau voulu, la plus haute installée
     * EN-DESSOUS sert — le build continue, la tâche signale la substitution.
     */
    @Test
    void nothingAboveTheHighestBelowServes() throws IOException {
        String oldJar = System.clearProperty("forge.androidJar");
        try {
            Path home = temporary.resolve("engines/0.4.8");
            writePlatform(home, 33);
            writePlatform(home, 34);

            Path jar = AndroidToolsLocator.androidJar(35, home);

            assertTrue(jar.endsWith("platform-34/android.jar"),
                    "la plus haute installée en dessous de 35 : " + jar);
            assertEquals(34, AndroidToolsLocator.levelOfJar(jar));
        } finally {
            restoreProperty("forge.androidJar", oldJar);
        }
    }

    /** La plate-forme exacte reste la réponse quand elle existe. */
    @Test
    void exactPlatformStillWins() throws IOException {
        String oldJar = System.clearProperty("forge.androidJar");
        try {
            Path home = temporary.resolve("engines/0.4.8");
            writePlatform(home, 34);
            writePlatform(home, 35);

            Path jar = AndroidToolsLocator.androidJar(35, home);

            assertTrue(jar.endsWith("platform-35/android.jar"),
                    "le composant exact d'abord : " + jar);
        } finally {
            restoreProperty("forge.androidJar", oldJar);
        }
    }

    /**
     * Aucune plate-forme installée : l'échec franc reste (message
     * actionnable) — la tolérance n'invente pas de composant. Sauté quand la
     * machine de test porte un SDK local (ANDROID_HOME : la résolution de
     * secours y réussit, le chemin d'exception n'y est jamais pris — même
     * discipline que messageAapt2Introuvable, voir la javadod du localisateur).
     */
    @Test
    void noPlatformAtAllStillFailsFrankly() throws IOException {
        org.junit.jupiter.api.Assumptions.assumeFalse(localSdkPresent(),
                "la machine porte un SDK local : le repli y réussit");
        String oldJar = System.clearProperty("forge.androidJar");
        try {
            Path home = temporary.resolve("engines/0.4.8");
            Files.createDirectories(home.resolve("components"));

            IllegalStateException rejection = assertThrows(
                    IllegalStateException.class,
                    () -> AndroidToolsLocator.androidJar(35, home));
            assertTrue(rejection.getMessage().contains("platform-35"),
                    "l'échec cite le composant exact : " + rejection.getMessage());
        } finally {
            restoreProperty("forge.androidJar", oldJar);
        }
    }

    /** Le niveau lu d'un jar hors répertoire nommé : -1, rien à signaler. */
    @Test
    void levelOfJarOutsideNamedDirectory() throws IOException {
        assertEquals(-1, AndroidToolsLocator.levelOfJar(
                temporary.resolve("android.jar")));
        assertEquals(-1, AndroidToolsLocator.levelOfJar(null));
    }

    private void writePlatform(Path home, int api) throws IOException {
        Path component = home.resolve("components/platform-" + api);
        Files.createDirectories(component);
        Files.write(component.resolve("android.jar"),
                new byte[]{0x50, 0x4b, 0x03, 0x04});
    }

    /** La machine de test porte-t-elle un SDK local lisible (ANDROID_HOME) ? */
    private static boolean localSdkPresent() {
        for (String variable : java.util.List.of("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
            String value = System.getenv(variable);
            if (value != null && !value.isBlank()
                    && Files.isDirectory(Path.of(value).resolve("platforms"))) {
                return true;
            }
        }
        return false;
    }

    private static void restoreProperty(String name, String value) {
        if (value != null) {
            System.setProperty(name, value);
        }
    }
}
