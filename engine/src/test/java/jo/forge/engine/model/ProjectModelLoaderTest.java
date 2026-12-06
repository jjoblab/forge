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
    Path temporary;

    @Test
    void withoutScriptsGradleForgeJsonResteRead() throws IOException {
        write("forge.json", """
                {
                  "modelVersion": 1,
                  "repositories": [],
                  "modules": [{"name": "seul", "type": "java-library"}]
                }
                """);
        ProjectModelLoader.LoadedModel loaded = ProjectModelLoader.load(temporary);
        assertEquals("seul", loaded.model().modules().get(0).name());
        assertTrue(loaded.warnings().stream()
                        .anyMatch(a -> a.contains("forge.json est déprécié")),
                "le repli hérité porte l'avertissement de dépréciation (lot L4) : "
                        + loaded.warnings());
    }

    @Test
    void ScriptsGradleGagnentAndForgeJsonIsReported() throws IOException {
        write("settings.gradle", "include ':gradle'\n");
        write("gradle/build.gradle", "plugins { id 'java-library' }\n");
        write("forge.json", """
                {
                  "modelVersion": 1,
                  "repositories": [],
                  "modules": [{"name": "ancien", "type": "java-library"}]
                }
                """);
        ProjectModelLoader.LoadedModel loaded = ProjectModelLoader.load(temporary);
        assertEquals("gradle", loaded.model().modules().get(0).name(),
                "settings.gradle présent : les scripts sont la source");
        assertTrue(loaded.warnings().stream()
                        .anyMatch(a -> a.contains("forge.json ignoré")),
                "les deux sources coexistent : l'avertissement le dit : "
                        + loaded.warnings());
    }

    @Test
    void WarningsOfImportRemontent() throws IOException {
        write("settings.gradle", "include ':a'\n");
        write("a/build.gradle", """
                plugins { id 'java-library' }
                dependencies {
                    implementation "com.exemple:outils:${version}"
                }
                """);
        ProjectModelLoader.LoadedModel loaded = ProjectModelLoader.load(temporary);
        assertTrue(loaded.warnings().stream()
                        .anyMatch(a -> a.contains("version interpolée non résolue")),
                "l'avertissement de l'import remonte au chargeur : "
                        + loaded.warnings());
    }

    @Test
    void withoutNoneSourceRefusalClean() {
        ModelException refusal = assertThrows(ModelException.class,
                () -> ProjectModelLoader.load(temporary));
        assertTrue(refusal.getMessage().contains("forge.json"),
                "le message cite la source attendue : " + refusal.getMessage());
    }

    /**
     * Lot L4 : le cache dérivé — le modèle importé est écrit sous
     * {@code .forge/model/<hachage>.json} (diffable, jetable) et relu tel
     * quel : un second chargement donne le MÊME modèle et les MÊMES
     * avertissements.
     */
    @Test
    void CacheDriftedIsWrittenThenRelu() throws IOException {
        write("settings.gradle", "include ':a'\n");
        write("a/build.gradle", """
                plugins { id 'java-library' }
                dependencies {
                    implementation "com.exemple:outils:${version}"
                }
                """);
        ProjectModelLoader.LoadedModel first = ProjectModelLoader.load(temporary);
        assertTrue(first.warnings().stream()
                        .anyMatch(a -> a.contains("version interpolée non résolue")),
                "l'avertissement est là au premier passage : " + first.warnings());
        try (var files = Files.list(temporary.resolve(".forge").resolve("model"))) {
            assertTrue(files.anyMatch(f -> f.getFileName().toString().endsWith(".json")),
                    "le cache dérivé est écrit : .forge/model/");
        }
        ProjectModelLoader.LoadedModel second = ProjectModelLoader.load(temporary);
        assertEquals(first.model(), second.model(),
                "le second chargement relit le cache — même modèle");
        assertTrue(second.warnings().stream()
                        .anyMatch(a -> a.contains("version interpolée non résolue")),
                "les avertissements reviennent du cache : " + second.warnings());
    }

    /**
     * Lot L4 : le mode strict ({@code forge.strict=true} dans le
     * gradle.properties du projet) — un avertissement d'import devient une
     * DECLINED de build, citée (rapport §6.4, recommandé en CI).
     */
    @Test
    void ModeStrictRefusedWarningsOfImport() throws IOException {
        write("settings.gradle", "include ':a'\n");
        write("gradle.properties", "forge.strict=true\n");
        write("a/build.gradle", """
                plugins { id 'java-library' }
                dependencies {
                    implementation "com.exemple:outils:${version}"
                }
                """);
        ModelException refusal = assertThrows(ModelException.class,
                () -> ProjectModelLoader.load(temporary));
        assertTrue(refusal.getMessage().contains("forge.strict"),
                "le message cite le mode strict : " + refusal.getMessage());
        assertTrue(refusal.getMessage().contains("a/build.gradle"),
                "le message cite le fichier fautif : " + refusal.getMessage());
    }

    /** Le mode strict sans avertissement : le build passe. */
    @Test
    void ModeStrictWithoutWarningPasses() throws IOException {
        write("settings.gradle", "include ':a'\n");
        write("gradle.properties", "forge.strict=true\n");
        write("a/build.gradle", "plugins { id 'java-library' }\n");
        ProjectModelLoader.LoadedModel loaded = ProjectModelLoader.load(temporary);
        assertEquals("a", loaded.model().modules().get(0).name());
        assertTrue(loaded.warnings().isEmpty(),
                "aucun avertissement : le strict passe : " + loaded.warnings());
    }

    /**
     * Constat F1 du rapport d'analyse : les entrées INFO de l'import (blocs
     * neutres — group, version…) remontent AUSSI — au niveau INFO, jamais comme
     * avertissements — et survivent au cache dérivé. Le mode strict les ignore
     * (seuls les WARN échouent).
     */
    @Test
    void InfosOfImportRemontentAndSurviventAuCache() throws IOException {
        write("settings.gradle", "include ':a'\n");
        write("a/build.gradle", """
                plugins { id 'java-library' }
                group = 'com.exemple'
                version = '1.0'
                """);
        ProjectModelLoader.LoadedModel first = ProjectModelLoader.load(temporary);
        assertTrue(first.warnings().isEmpty(),
                "les blocs neutres ne crient pas : " + first.warnings());
        assertTrue(first.infos().stream().anyMatch(i -> i.contains("group")),
                "group est tracé en INFO : " + first.infos());

        // Le cache dérivé rend les MÊMES infos au second chargement.
        ProjectModelLoader.LoadedModel second = ProjectModelLoader.load(temporary);
        assertEquals(first.infos(), second.infos(),
                "les infos reviennent du cache : " + second.infos());

        // Le mode strict n'échoue PAS sur des infos — seuls les WARN comptent.
        write("gradle.properties", "forge.strict=true\n");
        ProjectModelLoader.LoadedModel strict = ProjectModelLoader.load(temporary);
        assertEquals("a", strict.model().modules().get(0).name());
    }

    private void write(String path, String content) throws IOException {
        Path file = temporary.resolve(path);
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        Files.writeString(file, content);
    }
}
