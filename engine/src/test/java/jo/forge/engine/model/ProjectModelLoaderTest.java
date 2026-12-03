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
        assertTrue(loaded.warnings().isEmpty(),
                "le repli hérité ne signale rien : " + loaded.warnings());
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

    private void écrire(String chemin, String contenu) throws IOException {
        Path fichier = temporaire.resolve(chemin);
        if (fichier.getParent() != null) {
            Files.createDirectories(fichier.getParent());
        }
        Files.writeString(fichier, contenu);
    }
}
