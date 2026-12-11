package jo.forge.engine.importgradle;

import jo.forge.engine.gradle.GradleModelBuilder;
import jo.forge.engine.model.ModelCodec;
import jo.forge.engine.model.ModelException;
import jo.forge.engine.text.Texts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le banc de la langue du lecteur de modèle statique (suite de D-26, le
 * chantier 0 de la feuille de route de limites-et-suite.md) : le MÊME
 * projet importé en anglais et en français — chaque langue parle seule,
 * avertissements ET exceptions. La v0.4.2 avait localisé la console de
 * tâches ; ce lot ferme ce qui restait en français : le rapport d'import
 * (les constructions Gradle non comprises) et les exceptions de
 * validation du modèle.
 */
class ImportLangueTest {

    @TempDir
    Path tmp;

    /**
     * Un projet qui parle les DEUX langues du rapport : un plugin
     * méconnu, un dépôt ivy, une dépendance de forme inconnue, un kapt,
     * une build feature non livrée, une condition jamais évaluée, un
     * catalogue absent pour un alias — les familles réelles du terrain.
     */
    private Path projetBavard() throws IOException {
        Files.writeString(tmp.resolve("settings.gradle"), """
                rootProject.name = 'bavard'
                include 'app'
                """);
        Files.createDirectories(tmp.resolve("app"));
        Files.writeString(tmp.resolve("app/build.gradle"), """
                plugins {
                    id 'com.android.application'
                    id 'org.jetbrains.kotlin.kapt'
                }
                repositories {
                    ivy { url 'https://exemple.ivy/depots' }
                }
                dependencies {
                    implementation platform('org.jetbrains.kotlinx:kotlinx-coroutines-bom:1.6.1')
                    kapt 'com.google.dagger:hilt-compiler:2.56.2'
                    implementation libs.inconnu
                    annotationProcessor 'groupe:artefact'
                }
                android {
                    namespace 'exemple.app'
                    aidl true
                    if (System.getenv('CI') != null) {
                        applicationId 'exemple.app.ci'
                    }
                    buildTypes {
                        boutique {
                            applicationIdSuffix '.boutique'
                        }
                    }
                }
                """);
        return tmp;
    }

    @Test
    @Timeout(120)
    void leRapportDimportParleLaLangueDemandée() throws Exception {
        // L'ANGLAIS : chaque famille du rapport s'y dit en anglais — et
        // AUCUN mot français n'y reste (l'accent est le marqueur le plus
        // sûr : é, è, ç n'existent pas dans ce lot anglais).
        ImportGradle.ResultImport anglais = ImportGradle.importWarned(
                projetBavard(), Texts.of("en"));
        List<String> rapportEn = anglais.warnings();
        assertTrue(rapportEn.stream().anyMatch(ligne ->
                        ligne.contains("catalog-based dependency unresolved")),
                "l'alias sans catalogue se dit en anglais : " + rapportEn);
        assertTrue(rapportEn.stream().anyMatch(ligne ->
                        ligne.contains("read but never run")),
                "le kapt se dit en anglais : " + rapportEn);
        assertTrue(rapportEn.stream().anyMatch(ligne ->
                        ligne.contains("unrecognized ivy repository, ignored")),
                "le dépôt ivy se dit en anglais : " + rapportEn);
        assertTrue(rapportEn.stream().anyMatch(ligne ->
                        ligne.contains("build feature aidl not supported")),
                "la build feature se dit en anglais : " + rapportEn);
        assertTrue(rapportEn.stream().anyMatch(ligne ->
                        ligne.contains("condition never evaluated")),
                "la condition jamais évaluée se dit en anglais : " + rapportEn);
        assertTrue(anglais.infos().stream().anyMatch(ligne ->
                        ligne.contains("buildTypes.boutique ignored")),
                "la variante ignorée se dit en anglais (INFO) : "
                        + anglais.infos());
        assertTrue(rapportEn.stream().noneMatch(ligne ->
                        ligne.toLowerCase(Locale.ROOT)
                                .matches(".*[éèêàçûô].*")),
                "aucun mot accentué français ne reste : " + rapportEn);

        // Le rapport ANGLAIS se distingue du FRANÇAIS sur le MÊME projet :
        // les deux langues ne mélangent JAMAIS leurs messages.
        ImportGradle.ResultImport français = ImportGradle.importWarned(
                projetBavard(), Texts.of("fr"));
        List<String> rapportFr = français.warnings();
        assertTrue(rapportFr.stream().anyMatch(ligne ->
                        ligne.contains("dépendance par catalogue non résolue")),
                "le même alias se dit en français : " + rapportFr);
        assertTrue(rapportFr.stream().anyMatch(ligne ->
                        ligne.contains("lu mais jamais exécuté")),
                "le même kapt se dit en français : " + rapportFr);
    }

    @Test
    @Timeout(120)
    void leRapportDimportParleLeFrançaisParDéfaut() throws Exception {
        // La langue historique des bancs existants : les surcharges sans
        // catalogue restent françaises — la compatibilité des or.
        ImportGradle.ResultImport défaut = ImportGradle.importWarned(
                projetBavard());
        assertTrue(défaut.warnings().stream().anyMatch(ligne ->
                        ligne.contains("processeur non reconnu, ignoré")),
                "la surcharge historique parle français : "
                        + défaut.warnings());
    }

    @Test
    @Timeout(120)
    void lesExceptionsDeValidationParlentLaLangueDemandée() {
        // Un forge.json invalide : le verbe se traduit, le champ fautif
        // reste cité tel quel (le chemin JSON ne se traduit pas).
        String modulesVides = "{\"modelVersion\":"
                + jo.forge.engine.model.ForgeModel.CURRENT_MODEL_VERSION
                + ", \"repositories\": [], \"modules\": []}";
        ModelException en = assertThrows(ModelException.class,
                () -> ModelCodec.parse(modulesVides, Texts.of("en")));
        assertTrue(en.getMessage().contains("is empty"),
                "l'exception anglaise dit empty : " + en.getMessage());
        assertFalse(en.getMessage().contains("est vide"),
                "aucun français ne reste : " + en.getMessage());

        ModelException fr = assertThrows(ModelException.class,
                () -> ModelCodec.parse(modulesVides, Texts.of("fr")));
        assertTrue(fr.getMessage().contains("est vide"),
                "l'exception française dit vide : " + fr.getMessage());

        // Le type trouvé se dit aussi dans la langue : un nombre où une
        // chaîne est attendue.
        String mauvaisNom = "{\"modelVersion\":"
                + jo.forge.engine.model.ForgeModel.CURRENT_MODEL_VERSION
                + ", \"repositories\": [], \"modules\": [{\"name\": 3,"
                + " \"type\": \"java-library\"}]}";
        ModelException typeEn = assertThrows(ModelException.class,
                () -> ModelCodec.parse(mauvaisNom, Texts.of("en")));
        assertTrue(typeEn.getMessage().contains("the number 3"),
                "le type trouvé se dit en anglais : " + typeEn.getMessage());
    }

    @Test
    @Timeout(120)
    void lesExceptionsDimportParlentLaLangueDemandée() throws Exception {
        // Sans settings.gradle : le refus d'import se compose aussi dans
        // la langue — les surcharges historiques restent françaises.
        Files.writeString(tmp.resolve("build.gradle"), "plugins { id 'java' }");
        ModelException en = assertThrows(ModelException.class,
                () -> GradleModelBuilder.on(tmp, Texts.of("en")).build());
        assertTrue(en.getMessage().contains("not a Gradle project"),
                "le refus anglais se dit : " + en.getMessage());
        assertFalse(en.getMessage().contains("n'est pas un projet"),
                "aucun français ne reste : " + en.getMessage());

        ModelException fr = assertThrows(ModelException.class,
                () -> GradleModelBuilder.on(tmp).build());
        assertTrue(fr.getMessage().contains("ce n'est pas un projet Gradle"),
                "la surcharge historique parle français : " + fr.getMessage());
    }
}
