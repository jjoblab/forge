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
 * rien ; serialization et parcelize sont PRIS EN CHARGE depuis le chantier 10
 * (jars compilateur LIVRÉS, activation par déclaration — dit en INFO) ; les
 * générateurs de code restants (safeargs, google-services) REFUSENT l'import
 * — un build promis ne peut pas échouer à l'exécution sans prévenir ; les
 * autres (maven-publish…) sont signalés WARN.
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

    /**
     * kotlin("plugin.serialization") : PRIS EN CHARGE (chantier 10) — le jar
     * compilateur est LIVRÉ avec le moteur, l'activation est par DÉCLARATION,
     * dite en INFO, et la déclaration voyage dans le modèle.
     */
    @Test
    void serializationPluginIsSupportedAndDeclared() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins {
                    id 'org.jetbrains.kotlin.plugin.serialization' version '2.2.10'
                }
                """);
        assertTrue(result.warnings().isEmpty(),
                "le plugin livré ne crie pas : " + result.warnings());
        assertTrue(result.infos().stream()
                        .anyMatch(i -> i.contains("serialization")
                                && i.contains("pris en charge")),
                "la prise en charge est dite en INFO : " + result.infos());
        assertTrue(result.model().modules().get(0)
                        .kotlinCompilerPlugins()
                        .contains("org.jetbrains.kotlin.plugin.serialization"),
                "la déclaration voyage dans le modèle");
    }

    /**
     * kotlin-parcelize (l'ALIAS COURT) et l'identifiant complet : le MÊME
     * plugin, NORMALISÉ à l'identifiant canonique dans le modèle (chantier 10).
     */
    @Test
    void parcelizePluginIsSupportedUnderBothIds() throws IOException {
        for (String id : new String[]{"kotlin-parcelize",
                "org.jetbrains.kotlin.plugin.parcelize"}) {
            ImportGradle.ResultImport result = importOf("""
                    plugins {
                        id '%s'
                    }
                    """.formatted(id));
            assertTrue(result.warnings().isEmpty(),
                    id + " : le plugin livré ne crie pas : " + result.warnings());
            assertTrue(result.model().modules().get(0)
                            .kotlinCompilerPlugins().contains(
                                    "org.jetbrains.kotlin.plugin.parcelize"),
                    id + " : la déclaration est NORMALISÉE au canonique");
        }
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
