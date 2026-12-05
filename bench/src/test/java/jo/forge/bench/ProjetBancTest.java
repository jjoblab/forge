package jo.forge.bench;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le catalogue des projets du banc contre les VRAIS exemples du dépôt : chaque
 * marqueur d'édition doit exister, EXACTEMENT une fois, dans le fichier cible
 * de l'exemple — un exemple remanié qui casserait un scénario est attrapé ICI,
 * pas au milieu d'une mesure de performance.
 */
class ProjetBancTest {

    /** La racine du dépôt, depuis le répertoire de test du module bench. */
    private static Path exemples() {
        Path racine = BenchMain.racineDepot();
        Path exemples = racine.resolve("examples");
        assertTrue(Files.isDirectory(exemples),
                "répertoire examples introuvable depuis " + racine);
        return exemples;
    }

    @Test
    void chaqueMarqueurExisteExactementUneFoisDansSonExemple() throws IOException {
        for (ProjetBanc projet : ProjetBanc.catalogue()) {
            Path racineProjet = exemples().resolve(projet.nom());
            assertTrue(Files.isDirectory(racineProjet),
                    "exemple du banc introuvable : " + projet.nom());
            for (List<EditionScenario> editions : projet.scenarios().values()) {
                for (EditionScenario edition : editions) {
                    Path cible = racineProjet.resolve(edition.chemin());
                    assertTrue(Files.isRegularFile(cible),
                            projet.nom() + " : cible absente " + edition.chemin());
                    String texte = Files.readString(cible, StandardCharsets.UTF_8);
                    int occurrences = compter(texte, edition.marqueur());
                    assertEquals(1, occurrences,
                            projet.nom() + " : marqueur de scénario présent "
                                    + occurrences + " fois (1 attendu) dans "
                                    + edition.chemin() + " — mettez à jour la"
                                    + " définition du scénario dans ProjetBanc");
                }
            }
        }
    }

    @Test
    void lesProjetsExigesParLaFeuilleDeRouteSontAuCatalogue() {
        List<String> noms = ProjetBanc.catalogue().stream().map(ProjetBanc::nom).toList();
        for (String exige : List.of("application-compose", "kotlin-hilt",
                "multi-modules-java", "application-moderne")) {
            assertTrue(noms.contains(exige), "projet exigé absent du banc : " + exige);
        }
        assertNotNull(ProjetBanc.deNom("application-android"));
    }

    @Test
    void leCatalogueEstSansDoublon() {
        List<String> noms = ProjetBanc.catalogue().stream().map(ProjetBanc::nom).toList();
        assertEquals(noms.size(), noms.stream().distinct().count(),
                "un projet du banc apparaît deux fois");
    }

    private static int compter(String texte, String marqueur) {
        int count = 0;
        int index = 0;
        while ((index = texte.indexOf(marqueur, index)) >= 0) {
            count++;
            index += marqueur.length();
        }
        return count;
    }
}
