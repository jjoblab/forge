package jo.forge.engine.importgradle;

import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ModelCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Critère d'acceptation 6.7.5 (lot L4) : pour chaque exemple du dépôt, le
 * modèle importé des scripts Gradle est ÉGAL au modèle lu du
 * {@code forge.json} — le fichier déclaratif devient le TEST DE PARITÉ de
 * l'import, il n'est plus la source du moteur (décision D-24).
 */
class ExamplesParityTest {

    /** Racine du dépôt (le test tourne depuis le module engine). */
    private static final Path ROOT_REPOSITORY = Path.of("..");

    /**
     * Les onze exemples : scripts Gradle et forge.json disent LE MÊME projet.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "multi-modules-java",
            "kotlin-simple",
            "application-android",
            "application-kotlin",
            "application-compose",
            "application-bibliotheque",
            "kotlin-dsl",
            "application-moderne",
            "kotlin-ksp",
            "application-serialization",
            "application-parcelize",
    })
    void ModelImportedIsEqualAtForgeJson(String example) {
        Path root = ROOT_REPOSITORY.resolve("examples").resolve(example)
                .toAbsolutePath().normalize();
        assertTrue(Files.isRegularFile(root.resolve("settings.gradle"))
                        || Files.isRegularFile(root.resolve("settings.gradle.kts")),
                "l'exemple a ses scripts Gradle : " + root);

        ImportGradle.ResultImport result = ImportGradle.importWarned(root);
        ForgeModel imported = result.model();

        ForgeModel declared = ModelCodec.read(root);
        assertEquals(declared, imported,
                "l'import des scripts Gradle donne LE MÊME modèle que le"
                        + " forge.json (l'exemple " + example + ") — avertissements : "
                        + result.warnings());
    }

    /**
     * Les avertissements d'import des exemples restent propres : un exemple
     * doit s'importer sans rien à signaler (sinon la parité cache un angle
     * mort).
     */
    @Test
    void noneWarningOnExamples() {
        for (String example : new String[]{
                "multi-modules-java", "kotlin-simple", "application-android",
                "application-kotlin", "application-compose",
                "application-bibliotheque", "kotlin-dsl", "application-moderne",
                "application-serialization", "application-parcelize"}) {
            Path root = ROOT_REPOSITORY.resolve("examples").resolve(example)
                    .toAbsolutePath().normalize();
            ImportGradle.ResultImport result = ImportGradle.importWarned(root);
            assertTrue(result.warnings().isEmpty(),
                    "l'exemple " + example + " s'importe sans avertissement : "
                            + result.warnings());
        }
    }
}
