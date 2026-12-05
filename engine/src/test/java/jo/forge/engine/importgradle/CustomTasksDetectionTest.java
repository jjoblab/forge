package jo.forge.engine.importgradle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Détection dédiée des tâches personnalisées (constat F2 du rapport
 * d'analyse) : une ligne WARN par tâche — son NOM, son TYPE, et CE QUI EN
 * DÉPEND (l'accroche au build). La génération déclarative exécutable viendra
 * ensuite ; aujourd'hui, l'exigence est l'HONNÊTETÉ : un projet qui génère
 * des sources ou copie des assets avant le build produit un APK différent, et
 * l'import le dit nommément.
 */
class CustomTasksDetectionTest {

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

    /**
     * tasks.register('copyLicences', Copy) accrochée à preBuild : le WARN
     * dédié porte le nom, le type et l'accroche.
     */
    @Test
    void customTaskWithHookIsNamedTypedAndAttached() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins { id 'com.android.application' }
                android {
                    namespace 'demo.app'
                    defaultConfig { minSdk 28 }
                }
                tasks.register('copyLicences', Copy) {
                    from 'licences'
                    into 'src/main/assets'
                }
                preBuild.dependsOn 'copyLicences'
                """);
        assertTrue(result.warnings().stream().anyMatch(w ->
                        w.contains("« copyLicences »") && w.contains("(Copy)")
                                && w.contains("preBuild en dépend")),
                "le WARN dédié porte nom, type et accroche : " + result.warnings());
        assertTrue(result.warnings().stream().anyMatch(w ->
                        w.contains("les sorties peuvent différer")),
                "il dit la conséquence : " + result.warnings());
    }

    /**
     * tasks.named('preBuild') { dependsOn('copyLicences') } : la forme KTS de
     * l'accroche, lue pareil.
     */
    @Test
    void hookThroughTasksNamedIsRead() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins { id 'com.android.application' }
                android {
                    namespace 'demo.app'
                    defaultConfig { minSdk 28 }
                }
                tasks.register('genVersion', WriteProperties) {
                    outputFile = file('src/main/assets/version.properties')
                }
                tasks.named('preBuild') {
                    dependsOn 'genVersion'
                }
                """);
        assertTrue(result.warnings().stream().anyMatch(w ->
                        w.contains("« genVersion »") && w.contains("preBuild en dépend")),
                "l'accroche de la forme tasks.named est lue : " + result.warnings());
    }

    /** Une tâche SANS accroche : dite telle quelle — « aucune tâche n'en dépend ». */
    @Test
    void orphanCustomTaskSaysNoHook() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins { id 'com.android.application' }
                android {
                    namespace 'demo.app'
                    defaultConfig { minSdk 28 }
                }
                tasks.register('auditQualite', Verify) {
                    group = 'verification'
                }
                """);
        assertTrue(result.warnings().stream().anyMatch(w ->
                        w.contains("« auditQualite »")
                                && w.contains("aucune tâche du build n'en dépend")),
                "sans accroche, le WARN le dit : " + result.warnings());
    }

    /** La synthèse LIFECYCLE compte les écarts (E.8) — testée au niveau chargeur. */
    @Test
    void warningsAreTheDeviationsCounted() throws IOException {
        ImportGradle.ResultImport result = importOf("""
                plugins { id 'com.android.application' }
                android {
                    namespace 'demo.app'
                    defaultConfig { minSdk 28 }
                    buildFeatures {
                        dataBinding true
                    }
                }
                """);
        assertTrue(!result.warnings().isEmpty(),
                "un écart (dataBinding) est signalé : " + result.warnings());
    }
}
