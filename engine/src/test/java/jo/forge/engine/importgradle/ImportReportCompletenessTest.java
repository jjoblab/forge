package jo.forge.engine.importgradle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Complétude du rapport d'import (constat F1 du rapport d'analyse) : RIEN n'est
 * jeté. Les constructions qui peuvent CHANGER LES SORTIES du build passent en
 * WARN ({@code apply}, {@code tasks.*}, {@code sourceSets}, {@code afterEvaluate},
 * {@code viewBinding { enabled }}, {@code signingConfigs}, {@code packaging},
 * {@code composeOptions}, {@code buildTypes} déclarant des champs) ; les
 * neutres restent INFO — visibles au niveau INFO, jamais comme bruit.
 */
class ImportReportCompletenessTest {

    @TempDir
    Path temporary;

    private void write(String path, String content) throws IOException {
        Path file = temporary.resolve(path);
        file.getParent().toFile().mkdirs();
        java.nio.file.Files.writeString(file, content);
    }

    private ImportGradle.ResultImport importOf(String moduleScript)
            throws IOException {
        write("settings.gradle", """
                rootProject.name = 'demo'
                include ':app'
                """);
        write("app/build.gradle", moduleScript);
        return ImportGradle.importWarned(temporary);
    }

    /** tasks.register accroché au build : WARN — plus jamais jeté (F1, F2). */
    @Test
    void tasksRegisterIsWarned() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins { id 'com.android.application' }
                android {
                    namespace 'demo.app'
                    defaultConfig { minSdk 28 }
                }
                tasks.register('copyLicenses', Copy) {
                    from 'licences'
                    into 'src/main/assets'
                }
                """);
        assertTrue(result.warnings().stream().anyMatch(w ->
                        w.contains("tâche personnalisée") && w.contains("copyLicenses")),
                "tasks.register remonte en WARN DÉDIÉ (F2) : " + result.warnings());
        assertFalse(result.infos().stream().anyMatch(i -> i.contains("tasks")),
                "il n'y retourne pas en INFO : " + result.infos());
    }

    /** apply from: peut déclarer dépendances et tâches : WARN (F1). */
    @Test
    void applyFromIsWarned() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins { id 'java-library' }
                apply from: 'deps.gradle'
                """);
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("apply")),
                "apply from: remonte en WARN : " + result.warnings());
    }

    /**
     * L'ancienne forme viewBinding { enabled = true } : LUE (constat F4) —
     * avant, le bloc était jeté et la compilation échouait sur un
     * « cannot find symbol …Binding » sans cause visible.
     */
    @Test
    void oldViewBindingBlockIsWarned() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins { id 'com.android.application' }
                android {
                    namespace 'demo.app'
                    defaultConfig { minSdk 28 }
                    viewBinding {
                        enabled = true
                    }
                }
                """);
        assertTrue(result.warnings().stream().noneMatch(w -> w.contains("viewBinding")),
                "plus de faux avertissement : le bloc est LU : " + result.warnings());
        assertTrue(result.model().module("app").orElseThrow()
                        .android().orElseThrow().buildFeatures().viewBinding(),
                "viewBinding { enabled = true } ALLUME la génération");
    }

    /**
     * buildTypes.debug déclarant resValue : LU (constat F4 — R.string.env
     * existera) ; le bloc n'est plus signalé comme perdu.
     */
    @Test
    void buildTypesWithResValueIsWarned() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins { id 'com.android.application' }
                android {
                    namespace 'demo.app'
                    defaultConfig { minSdk 28 }
                    buildTypes {
                        debug {
                            resValue 'string', 'env', 'dev'
                        }
                    }
                }
                """);
        assertTrue(result.warnings().stream().noneMatch(w -> w.contains("buildTypes")),
                "debug.resValue est LU, pas signalé : " + result.warnings());
        assertTrue(result.infos().stream().anyMatch(i -> i.contains("buildTypes.debug lu")),
                "la lecture de debug est dite en INFO : " + result.infos());
        org.junit.jupiter.api.Assertions.assertEquals(1, result.model()
                        .module("app").orElseThrow()
                        .android().orElseThrow().resValues().size(),
                "R.string.env existera (resValue lu du buildTypes.debug)");
    }

    /** buildTypes neutre (release/minify) : INFO, pas de bruit (F1). */
    @Test
    void neutralBuildTypesStaysInfo() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins { id 'com.android.application' }
                android {
                    namespace 'demo.app'
                    defaultConfig { minSdk 28 }
                    buildTypes {
                        release {
                            minifyEnabled true
                        }
                    }
                }
                """);
        assertTrue(result.warnings().stream().noneMatch(w -> w.contains("buildTypes")),
                "un buildTypes neutre ne crie pas : " + result.warnings());
        assertTrue(result.infos().stream().anyMatch(i -> i.contains("buildTypes")),
                "il reste TRACE en INFO : " + result.infos());
    }

    /** buildTypes.release : LU (chantier 7 — la chaîne release existe). */
    @Test
    void releaseBuildTypesIsSignaledInfoNotWarn() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins { id 'com.android.application' }
                android {
                    namespace 'demo.app'
                    defaultConfig { minSdk 28 }
                    buildTypes {
                        release {
                            resValue 'string', 'env', 'prod'
                            minifyEnabled true
                        }
                    }
                }
                """);
        assertTrue(result.warnings().stream().noneMatch(w -> w.contains("buildTypes")),
                "release ne crie pas (il est construit, chantier 7) : "
                        + result.warnings());
        assertTrue(result.infos().stream()
                        .anyMatch(i -> i.contains("buildTypes.release lu")),
                "release est tracé en INFO (chantier 7) : " + result.infos());
    }

    /** Constructions neutres : INFO, jamais WARN — le bruit reste bas (F1). */
    @Test
    void neutralConstructionsAreInfoNotWarn() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins { id 'java-library' }
                group = 'com.exemple'
                version = '1.0'
                description = 'module de démo'
                wrapper { gradleVersion = '8.7' }
                repositories { mavenCentral() }
                """);
        assertTrue(result.warnings().isEmpty(),
                "rien de neutre ne passe en WARN : " + result.warnings());
        List<String> infos = result.infos();
        assertTrue(infos.stream().anyMatch(i -> i.contains("group")),
                "group est tracé en INFO : " + infos);
        assertTrue(infos.stream().anyMatch(i -> i.contains("version")),
                "version est tracée en INFO : " + infos);
        assertTrue(infos.stream().anyMatch(i -> i.contains("wrapper")),
                "wrapper est tracé en INFO : " + infos);
    }

    /**
     * La forme POINTÉE sourceSets.main.resources.srcDir (hors bloc) : WARN —
     * elle déplace des sources. Le BLOC sourceSets { } bien formé, lui, est LU
     * (srcDirs importés, lot L3) et reste silencieux.
     */
    @Test
    void sourceSetsCallAndAfterEvaluateAreWarned() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins { id 'java-library' }
                sourceSets.main.resources.srcDir 'gen'
                afterEvaluate {
                    println 'configuré'
                }
                """);
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("sourceSets")),
                "sourceSets.* remonte en WARN : " + result.warnings());
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("afterEvaluate")),
                "afterEvaluate remonte en WARN : " + result.warnings());
    }
}
