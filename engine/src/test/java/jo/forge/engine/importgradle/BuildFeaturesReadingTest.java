package jo.forge.engine.importgradle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lecture des build features et options KSP (constats F4 et F7 du rapport
 * d'analyse) : {@code viewBinding { enabled }}, {@code compose true},
 * {@code buildTypes.debug} (champs, resValue, suffixe), {@code resValue} du
 * defaultConfig, {@code ksp { arg(...) }} — lus et portés au modèle ; messages
 * dédiés pour les features non prises en charge.
 */
class BuildFeaturesReadingTest {

    @TempDir
    Path temporary;

    private ImportGradle.ResultImport importOf(String moduleScript)
            throws IOException {
        Path file = temporary.resolve("app/build.gradle");
        file.getParent().toFile().mkdirs();
        java.nio.file.Files.writeString(file, moduleScript);
        java.nio.file.Files.writeString(temporary.resolve("settings.gradle"),
                "include ':app'\n");
        return ImportGradle.importWarned(temporary);
    }

    /** buildFeatures { compose true } : LU, sans faux avertissement (F4). */
    @Test
    void composeDeclaredIsReadNotWarned() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins { id 'com.android.application' }
                android {
                    namespace 'demo.app'
                    defaultConfig { minSdk 28 }
                    buildFeatures {
                        compose true
                        viewBinding true
                    }
                }
                """);
        assertTrue(result.warnings().stream().noneMatch(w -> w.contains("compose")),
                "plus de faux « non compris » sur compose : " + result.warnings());
        assertTrue(result.model().module("app").orElseThrow().android()
                        .orElseThrow().buildFeatures().compose(),
                "compose déclaré est PORTÉ au modèle (la sonde décide à l'exécution)");
        assertTrue(result.model().module("app").orElseThrow().android()
                        .orElseThrow().buildFeatures().viewBinding());
    }

    /** resValue du defaultConfig : lu, porté à la facette (F4). */
    @Test
    void resValueOfDefaultConfigIsRead() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins { id 'com.android.application' }
                android {
                    namespace 'demo.app'
                    defaultConfig {
                        minSdk 28
                        resValue 'string', 'app_name', 'Mon application'
                    }
                }
                """);
        var resValues = result.model().module("app").orElseThrow()
                .android().orElseThrow().resValues();
        assertEquals(1, resValues.size(), "resValue est lu : " + resValues);
        assertEquals("string", resValues.get(0).type());
        assertEquals("app_name", resValues.get(0).name());
        assertEquals("Mon application", resValues.get(0).value());
    }

    /** buildTypes.debug : buildConfigField et suffixe appliqués (F4). */
    @Test
    void debugBuildTypeFieldsAndSuffixAreApplied() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins { id 'com.android.application' }
                android {
                    namespace 'demo.app'
                    defaultConfig { minSdk 28 }
                    buildTypes {
                        debug {
                            applicationIdSuffix '.debug'
                            buildConfigField 'String', 'ENV', '"dev"'
                        }
                    }
                }
                """);
        var app = result.model().module("app").orElseThrow().android().orElseThrow();
        assertEquals("demo.app.debug", app.applicationId(),
                "le suffixe s'ajoute à l'identifiant (namespace par défaut) — "
                        + "sémantique AGP");
        assertTrue(app.buildConfigFields().stream()
                        .anyMatch(f -> "ENV".equals(f.name())),
                "le champ BuildConfig du buildTypes.debug est lu : "
                        + app.buildConfigFields());
    }

    /** ksp { arg("clef", "valeur") } : lu, porté au module (F7). */
    @Test
    void kspArgOptionsAreRead() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins {
                    id 'com.android.application'
                    id 'org.jetbrains.kotlin.android'
                }
                android {
                    namespace 'demo.app'
                    defaultConfig { minSdk 28 }
                }
                ksp {
                    arg('room.schemaLocation', '$projectDir/schemas')
                    arg('room.generateKotlin', 'true')
                }
                """);
        var options = result.model().module("app").orElseThrow().kspOptions();
        assertEquals("true", options.get("room.generateKotlin"),
                "room.generateKotlin est porté à la tâche kspKotlin : " + options);
        assertTrue(options.containsKey("room.schemaLocation"),
                "room.schemaLocation est porté (le schéma Room sera exporté) : "
                        + options);
        assertTrue(result.warnings().stream().noneMatch(w -> w.contains("ksp")),
                "le bloc ksp{} honnête ne crie pas : " + result.warnings());
    }

    /** Message DÉDIÉ par build feature non prise en charge (F4). */
    @Test
    void unsupportedFeaturesCarryDedicatedMessages() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins { id 'com.android.application' }
                android {
                    namespace 'demo.app'
                    defaultConfig { minSdk 28 }
                    buildFeatures {
                        dataBinding true
                        aidl true
                    }
                }
                """);
        assertTrue(result.warnings().stream().anyMatch(w ->
                        w.contains("dataBinding") && w.contains("layouts")),
                "dataBinding dit CE QUI CASSE : " + result.warnings());
        assertTrue(result.warnings().stream().anyMatch(w ->
                        w.contains("aidl") && w.contains(".aidl")),
                "aidl dit ce qui casse : " + result.warnings());
        assertFalse(result.model().module("app").orElseThrow().android()
                        .orElseThrow().buildFeatures().viewBinding(),
                "les features non prises en charge ne débordent pas sur les autres");
    }
}
