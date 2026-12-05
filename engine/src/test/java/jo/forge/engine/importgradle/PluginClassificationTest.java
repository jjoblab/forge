package jo.forge.engine.importgradle;

import jo.forge.engine.model.ModelException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Liste explicite des plugins (constat F3 du rapport d'analyse) : un plugin
 * inconnu n'est plus accepté en silence. Les plugins pris en charge ne disent
 * rien ; les générateurs de code (serialization, parcelize, safeargs,
 * google-services) REFUSENT l'import — un build promis ne peut pas échouer à
 * l'exécution sans prévenir ; les autres (maven-publish…) sont signalés WARN.
 */
class PluginClassificationTest {

    @TempDir
    Path temporary;

    private void write(String path, String content) throws IOException {
        Path file = temporary.resolve(path);
        file.getParent().toFile().mkdirs();
        java.nio.file.Files.writeString(file, content);
    }

    private ImportGradle.ResultImport importOf(String moduleScript)
            throws IOException {
        write("settings.gradle", "include ':a'\n");
        write("a/build.gradle", moduleScript);
        return ImportGradle.importWarned(temporary);
    }

    /** Les plugins pris en charge : silence — aucun bruit (F3). */
    @Test
    void supportedPluginsAreSilent() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins {
                    id 'java-library'
                    id 'org.jetbrains.kotlin.jvm'
                    id 'com.google.devtools.ksp'
                }
                """);
        assertTrue(result.warnings().isEmpty(),
                "les plugins pris en charge ne crient pas : " + result.warnings());
    }

    /** kotlin(\"plugin.serialization\") : REFUS — le code généré manque (F3). */
    @Test
    void serializationPluginRefusesImport() throws IOException {
        ModelException refusal = assertThrows(ModelException.class, () -> importOf("""
                plugins {
                    id 'org.jetbrains.kotlin.plugin.serialization' version '1.9.24'
                }
                """));
        assertTrue(refusal.getMessage().contains("serialization"),
                "le message cite le plugin : " + refusal.getMessage());
        assertTrue(refusal.getMessage().contains("@Serializable"),
                "le message dit la casse : " + refusal.getMessage());
    }

    /** kotlin-parcelize : REFUS — writeToParcel/CREATOR manquants (F3). */
    @Test
    void parcelizePluginRefusesImport() throws IOException {
        ModelException refusal = assertThrows(ModelException.class, () -> importOf("""
                plugins {
                    id 'kotlin-parcelize'
                }
                """));
        assertTrue(refusal.getMessage().contains("parcelize"),
                "le message cite le plugin : " + refusal.getMessage());
    }

    /** safeargs : REFUS — les Directions/Args manquent (F3). */
    @Test
    void safeargsPluginRefusesImport() throws IOException {
        ModelException refusal = assertThrows(ModelException.class, () -> importOf("""
                plugins {
                    id 'androidx.navigation.safeargs.kotlin'
                }
                """));
        assertTrue(refusal.getMessage().contains("safeargs"),
                "le message cite le plugin : " + refusal.getMessage());
    }

    /** google-services : REFUS — Firebase échouerait à l'exécution (F3). */
    @Test
    void googleServicesPluginRefusesImport() throws IOException {
        ModelException refusal = assertThrows(ModelException.class, () -> importOf("""
                plugins {
                    id 'com.google.gms.google-services' version '4.4.2'
                }
                """));
        assertTrue(refusal.getMessage().contains("google-services"),
                "le message cite le plugin : " + refusal.getMessage());
        assertTrue(refusal.getMessage().contains("Firebase"),
                "le message dit la casse : " + refusal.getMessage());
    }

    /** Un plugin sans effet (maven-publish) : WARN dédié, jamais un silence (F3). */
    @Test
    void ineffectivePluginIsWarned() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins {
                    id 'java-library'
                    id 'maven-publish'
                }
                """);
        assertTrue(result.warnings().stream()
                        .anyMatch(w -> w.contains("maven-publish")
                                && w.contains("non pris en charge")),
                "maven-publish est signalé : " + result.warnings());
        assertTrue(result.warnings().stream()
                        .noneMatch(w -> w.contains("java-library")),
                "le plugin pris en charge reste silencieux : " + result.warnings());
    }

    /** L'identifiant historique kotlin-kapt : WARN dédié (F3, F6). */
    @Test
    void kaptPluginIdIsWarned() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins {
                    id 'java-library'
                    id 'kotlin-kapt'
                }
                """);
        assertTrue(result.warnings().stream()
                        .anyMatch(w -> w.contains("kotlin-kapt") && w.contains("kapt")),
                "kotlin-kapt est signalé : " + result.warnings());
    }
}
