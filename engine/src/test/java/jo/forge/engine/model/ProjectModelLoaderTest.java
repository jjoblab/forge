package jo.forge.engine.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du chargeur de modèle (lot L0) : précédence des sources — scripts
 * Gradle s'ils existent, {@code forge.json} en repli — et avertissements
 * remontés à l'appelant (jamais une disparition silencieuse).
 */
class ProjectModelLoaderTest {

    @TempDir
    Path temporaire;

    @Test
    void sansScriptsGradleLeForgeJsonResteLu() throws IOException {
        écrire("forge.json", """
                {
                  "modelVersion": 1,
                  "repositories": [],
                  "modules": [{"name": "seul", "type": "java-library"}]
                }
                """);
        ProjectModelLoader.LoadedModel loaded = ProjectModelLoader.load(temporaire);
        assertEquals("seul", loaded.model().modules().get(0).name());
        assertTrue(loaded.warnings().stream()
                        .anyMatch(a -> a.contains("forge.json est déprécié")),
                "le repli hérité porte l'avertissement de dépréciation (lot L4) : "
                        + loaded.warnings());
    }

    @Test
    void lesScriptsGradleGagnentEtLeForgeJsonEstSignalé() throws IOException {
        écrire("settings.gradle", "include ':gradle'\n");
        écrire("gradle/build.gradle", "plugins { id 'java-library' }\n");
        écrire("forge.json", """
                {
                  "modelVersion": 1,
                  "repositories": [],
                  "modules": [{"name": "ancien", "type": "java-library"}]
                }
                """);
        ProjectModelLoader.LoadedModel loaded = ProjectModelLoader.load(temporaire);
        assertEquals("gradle", loaded.model().modules().get(0).name(),
                "settings.gradle présent : les scripts sont la source");
        assertTrue(loaded.warnings().stream()
                        .anyMatch(a -> a.contains("forge.json ignoré")),
                "les deux sources coexistent : l'avertissement le dit : "
                        + loaded.warnings());
    }

    @Test
    void lesAvertissementsDImportRemontent() throws IOException {
        écrire("settings.gradle", "include ':a'\n");
        écrire("a/build.gradle", """
                plugins { id 'java-library' }
                dependencies {
                    implementation "com.exemple:outils:${version}"
                }
                """);
        ProjectModelLoader.LoadedModel loaded = ProjectModelLoader.load(temporaire);
        assertTrue(loaded.warnings().stream()
                        .anyMatch(a -> a.contains("version interpolée non résolue")),
                "l'avertissement de l'import remonte au chargeur : "
                        + loaded.warnings());
    }

    @Test
    void sansAucuneSourceRefusPropre() {
        ModelException refus = assertThrows(ModelException.class,
                () -> ProjectModelLoader.load(temporaire));
        assertTrue(refus.getMessage().contains("forge.json"),
                "le message cite la source attendue : " + refus.getMessage());
    }

    /**
     * Lot L4 : le cache dérivé — le modèle importé est écrit sous
     * {@code .forge/model/<hachage>.json} (diffable, jetable) et relu tel
     * quel : un second chargement donne le MÊME modèle et les MÊMES
     * avertissements.
     */
    @Test
    void leCacheDérivéEstÉcritPuisRelu() throws IOException {
        écrire("settings.gradle", "include ':a'\n");
        écrire("a/build.gradle", """
                plugins { id 'java-library' }
                dependencies {
                    implementation "com.exemple:outils:${version}"
                }
                """);
        ProjectModelLoader.LoadedModel premier = ProjectModelLoader.load(temporaire);
        assertTrue(premier.warnings().stream()
                        .anyMatch(a -> a.contains("version interpolée non résolue")),
                "l'avertissement est là au premier passage : " + premier.warnings());
        try (var fichiers = Files.list(temporaire.resolve(".forge").resolve("model"))) {
            assertTrue(fichiers.anyMatch(f -> f.getFileName().toString().endsWith(".json")),
                    "le cache dérivé est écrit : .forge/model/");
        }
        ProjectModelLoader.LoadedModel second = ProjectModelLoader.load(temporaire);
        assertEquals(premier.model(), second.model(),
                "le second chargement relit le cache — même modèle");
        assertTrue(second.warnings().stream()
                        .anyMatch(a -> a.contains("version interpolée non résolue")),
                "les avertissements reviennent du cache : " + second.warnings());
    }

    /**
     * Lot L4 : le mode strict ({@code forge.strict=true} dans le
     * gradle.properties du projet) — un avertissement d'import devient une
     * ERREUR de build, citée (rapport §6.4, recommandé en CI).
     */
    @Test
    void leModeStrictRefuseLesAvertissementsDimport() throws IOException {
        écrire("settings.gradle", "include ':a'\n");
        écrire("gradle.properties", "forge.strict=true\n");
        écrire("a/build.gradle", """
                plugins { id 'java-library' }
                dependencies {
                    implementation "com.exemple:outils:${version}"
                }
                """);
        ModelException refus = assertThrows(ModelException.class,
                () -> ProjectModelLoader.load(temporaire));
        assertTrue(refus.getMessage().contains("forge.strict"),
                "le message cite le mode strict : " + refus.getMessage());
        assertTrue(refus.getMessage().contains("a/build.gradle"),
                "le message cite le fichier fautif : " + refus.getMessage());
    }

    /** Le mode strict sans avertissement : le build passe. */
    @Test
    void leModeStrictSansAvertissementPasse() throws IOException {
        écrire("settings.gradle", "include ':a'\n");
        écrire("gradle.properties", "forge.strict=true\n");
        écrire("a/build.gradle", "plugins { id 'java-library' }\n");
        ProjectModelLoader.LoadedModel loaded = ProjectModelLoader.load(temporaire);
        assertEquals("a", loaded.model().modules().get(0).name());
        assertTrue(loaded.warnings().isEmpty(),
                "aucun avertissement : le strict passe : " + loaded.warnings());
    }

    private void écrire(String chemin, String contenu) throws IOException {
        Path fichier = temporaire.resolve(chemin);
        if (fichier.getParent() != null) {
            Files.createDirectories(fichier.getParent());
        }
        Files.writeString(fichier, contenu);
    }
}
