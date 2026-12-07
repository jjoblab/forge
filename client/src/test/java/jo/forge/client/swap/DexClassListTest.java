package jo.forge.client.swap;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * La lecture des classes d'un dex RÉEL (le fixture classes.dex extrait d'un
 * APK de l'exemple de référence — 11 classes, bibliothèque viewbinding et
 * application demo.app) : le jumeau client de l'analyseur D-19 du moteur.
 */
class DexClassListTest {

    private static final Path FIXTURE = Path.of("src/test/resources/dex",
            "classes.dex");

    @Test
    void lesClassesDUnVraiDex() throws IOException {
        List<String> names = DexClassList.binaryNamesOf(FIXTURE);
        assertEquals(11, names.size(), "le fixture porte 11 classes définies");
        assertTrue(names.contains("demo.app.MainActivity"),
                "l'activité de l'application est définie : " + names);
        assertTrue(names.contains("demo.app.databinding.MainBinding"),
                "la liaison de vue générée est définie");
        assertTrue(names.contains("androidx.viewbinding.R"),
                "les classes de bibliothèque sont définies");
    }

    @Test
    void lesDescripteursDeviennentDesNomsBinaires() throws IOException {
        for (String name : DexClassList.binaryNamesOf(FIXTURE)) {
            assertTrue(!name.startsWith("L") && !name.contains("/"),
                    "un nom binaire, pas un descripteur : " + name);
        }
    }

    @Test
    void unContenuPastiquéEstRefuseNommement() {
        assertRefuse(new byte[10], "trop court");
        assertRefuse(new byte[200], "magic");
        assertRefuse(dexAvecMagicMaisCompteDelirant(), "incohérent");
    }

    private static void assertRefuse(byte[] content, String attendu) {
        try {
            DexClassList.binaryNames(content);
        } catch (IOException refused) {
            assertTrue(refused.getMessage() != null
                            && refused.getMessage().toLowerCase()
                                    .contains(attendu.toLowerCase()),
                    "le message devait dire « " + attendu + " » : "
                            + refused.getMessage());
            return;
        }
        throw new AssertionError("un contenu pastiqué devait être refusé");
    }

    /** Un en-tête dex à la bonne magie mais compte de classes impossible. */
    private static byte[] dexAvecMagicMaisCompteDelirant() {
        try {
            byte[] dex = Files.readAllBytes(FIXTURE);
            java.nio.ByteBuffer.wrap(dex).putInt(96, 900_000);
            return dex;
        } catch (IOException illisible) {
            throw new IllegalStateException("fixture illisible", illisible);
        }
    }
}
