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
class ParitéExemplesTest {

    /** Racine du dépôt (le test tourne depuis le module engine). */
    private static final Path RACINE_DÉPÔT = Path.of("..");

    /**
     * Les cinq exemples : scripts Gradle et forge.json disent LE MÊME projet.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "multi-modules-java",
            "kotlin-simple",
            "application-android",
            "application-kotlin",
            "application-compose",
    })
    void leModèleImportéEstÉgalAuForgeJson(String exemple) {
        Path racine = RACINE_DÉPÔT.resolve("examples").resolve(exemple)
                .toAbsolutePath().normalize();
        assertTrue(Files.isRegularFile(racine.resolve("settings.gradle")),
                "l'exemple a ses scripts Gradle : " + racine);

        ImportGradle.RésultatImport résultat = ImportGradle.importerAverti(racine);
        ForgeModel importé = résultat.modèle();

        ForgeModel déclaré = ModelCodec.read(racine);
        assertEquals(déclaré, importé,
                "l'import des scripts Gradle donne LE MÊME modèle que le"
                        + " forge.json (l'exemple " + exemple + ") — avertissements : "
                        + résultat.avertissements());
    }

    /**
     * Les avertissements d'import des exemples restent propres : un exemple
     * doit s'importer sans rien à signaler (sinon la parité cache un angle
     * mort).
     */
    @Test
    void aucunAvertissementSurLesExemples() {
        for (String exemple : new String[]{
                "multi-modules-java", "kotlin-simple", "application-android",
                "application-kotlin", "application-compose"}) {
            Path racine = RACINE_DÉPÔT.resolve("examples").resolve(exemple)
                    .toAbsolutePath().normalize();
            ImportGradle.RésultatImport résultat = ImportGradle.importerAverti(racine);
            assertTrue(résultat.avertissements().isEmpty(),
                    "l'exemple " + exemple + " s'importe sans avertissement : "
                            + résultat.avertissements());
        }
    }
}
