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
class BenchProjectTest {

    /** La racine du dépôt, depuis le répertoire de test du module bench. */
    private static Path examples() {
        Path root = BenchMain.repoRoot();
        Path examples = root.resolve("examples");
        assertTrue(Files.isDirectory(examples),
                "répertoire examples introuvable depuis " + root);
        return examples;
    }

    @Test
    void eachMarkerAppearsExactlyOnceInItsExample() throws IOException {
        for (BenchProject project : BenchProject.catalog()) {
            Path projectRoot = examples().resolve(project.name());
            assertTrue(Files.isDirectory(projectRoot),
                    "exemple du banc introuvable : " + project.name());
            for (List<EditionScenario> editions : project.scenarios().values()) {
                for (EditionScenario edition : editions) {
                    Path target = projectRoot.resolve(edition.path());
                    assertTrue(Files.isRegularFile(target),
                            project.name() + " : cible absente " + edition.path());
                    String text = Files.readString(target, StandardCharsets.UTF_8);
                    int occurrences = count(text, edition.marker());
                    assertEquals(1, occurrences,
                            project.name() + " : marqueur de scénario présent "
                                    + occurrences + " fois (1 attendu) dans "
                                    + edition.path() + " — mettez à jour la"
                                    + " définition du scénario dans ProjetBanc");
                }
            }
        }
    }

    @Test
    void roadmapRequiredProjectsAreInTheCatalog() {
        List<String> names = BenchProject.catalog().stream().map(BenchProject::name).toList();
        for (String required : List.of("application-compose", "kotlin-hilt",
                "multi-modules-java", "application-moderne")) {
            assertTrue(names.contains(required), "projet exigé absent du banc : " + required);
        }
        assertNotNull(BenchProject.byName("application-android"));
    }

    @Test
    void catalogHasNoDuplicate() {
        List<String> names = BenchProject.catalog().stream().map(BenchProject::name).toList();
        assertEquals(names.size(), names.stream().distinct().count(),
                "un projet du banc apparaît deux fois");
    }

    private static int count(String text, String marker) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(marker, index)) >= 0) {
            count++;
            index += marker.length();
        }
        return count;
    }
}
