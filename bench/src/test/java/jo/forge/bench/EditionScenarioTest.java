package jo.forge.bench;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Les scénarios du banc : les MÉCANIQUES d'édition (remplacer, insérer,
 * refus sur marqueur absent ou multiple) et la SÉLECTION des scénarios par
 * projet. Les cibles RÉELLES des exemples sont vérifiées par
 * {@link BenchProjectTest}.
 */
class EditionScenarioTest {

    @TempDir
    Path temp;

    private Path write(String content) throws IOException {
        Path file = temp.resolve("cible.txt");
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    @Test
    void replaceChangesTheOnlyOccurrence() throws IOException {
        Path file = write("salut(\"Bonjour, \" + nom);\n");
        new EditionScenario("cible.txt", EditionScenario.Type.REMPLACER,
                "\"Bonjour, \"", "\"Bonsoir, \"").apply(temp);
        assertEquals("salut(\"Bonsoir, \" + nom);\n", Files.readString(file));
    }

    @Test
    void replaceRejectsAMissingMarker() throws IOException {
        Path file = write("rien à voir\n");
        assertThrows(IllegalStateException.class, () -> new EditionScenario(
                "cible.txt", EditionScenario.Type.REMPLACER, "absent", "x")
                .apply(temp));
        // Le fichier reste intact : un refus ne détruit rien.
        assertEquals("rien à voir\n", Files.readString(file));
    }

    @Test
    void replaceRejectsADuplicateMarker() throws IOException {
        write("un\ndeux\nun\n");
        assertThrows(IllegalStateException.class, () -> new EditionScenario(
                "cible.txt", EditionScenario.Type.REMPLACER, "un", "x")
                .apply(temp));
    }

    @Test
    void insertBeforePlacesContentBeforeTheLine() throws IOException {
        Path file = write("a\n    marquage\nb\n");
        new EditionScenario("cible.txt", EditionScenario.Type.INSERT_BEFORE,
                "marquage", "ajout1\najout2").apply(temp);
        assertEquals("a\najout1\najout2\n    marquage\nb\n", Files.readString(file));
    }

    @Test
    void insertAfterPlacesContentAfterTheLine() throws IOException {
        Path file = write("dependencies {\n    api project(':core')\n}\n");
        new EditionScenario("cible.txt", EditionScenario.Type.INSERT_AFTER,
                "dependencies {",
                "    implementation 'com.google.code.gson:gson:2.10.1'")
                .apply(temp);
        assertEquals("""
                dependencies {
                    implementation 'com.google.code.gson:gson:2.10.1'
                    api project(':core')
                }
                """, Files.readString(file));
        // La dépendance est bien DANS le bloc : après « dependencies { »,
        // avant la fermante.
        String text = Files.readString(file);
        int opening = text.indexOf("dependencies {");
        int closing = text.lastIndexOf('}');
        int dependency = text.indexOf("implementation 'com.google.code.gson");
        assertTrue(opening < dependency && dependency < closing,
                "la dépendance doit vivre dans le bloc dependencies");
    }

    @Test
    void insertRejectsAMissingTarget() {
        assertThrows(IllegalStateException.class, () -> new EditionScenario(
                "introuvable.txt", EditionScenario.Type.INSERT_BEFORE, "x", "y")
                .apply(temp));
    }

    @Test
    void selectionKeepsS1S2AndHonorsApplicability() {
        BenchProject multiModules = BenchProject.byName("multi-modules-java");
        // Demande explicite de S3 seul : S3 seul — le banc ajoute l'échauffement
        // non mesuré, jamais un S1 qui viderait les caches par surprise.
        List<CodeScenario> codes = multiModules.effectiveScenarios(
                List.of(CodeScenario.S3));
        assertEquals(List.of(CodeScenario.S3), codes);
        // S1/S2 demandés : applicables à tout projet.
        assertEquals(List.of(CodeScenario.S1, CodeScenario.S2),
                multiModules.effectiveScenarios(List.of(CodeScenario.S1, CodeScenario.S2)));
        // S4 (Kotlin) n'existe pas dans ce projet Java pur : même demandé, absent.
        assertTrue(multiModules.effectiveScenarios(
                List.of(CodeScenario.S4)).stream().noneMatch(c -> c == CodeScenario.S4));
        // Sans sélection : tout l'applicable, S1/S2 compris.
        List<CodeScenario> all = multiModules.effectiveScenarios(null);
        assertTrue(all.containsAll(List.of(CodeScenario.S1, CodeScenario.S2,
                CodeScenario.S3, CodeScenario.S5, CodeScenario.S7)));
        assertFalse(all.contains(CodeScenario.S4));
        assertFalse(all.contains(CodeScenario.S6));
    }
}
