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
 * {@link ProjetBancTest}.
 */
class EditionScenarioTest {

    @TempDir
    Path temp;

    private Path ecrire(String contenu) throws IOException {
        Path fichier = temp.resolve("cible.txt");
        Files.writeString(fichier, contenu, StandardCharsets.UTF_8);
        return fichier;
    }

    @Test
    void remplacerChangeLaSeuleOccurrence() throws IOException {
        Path fichier = ecrire("salut(\"Bonjour, \" + nom);\n");
        new EditionScenario("cible.txt", EditionScenario.Type.REMPLACER,
                "\"Bonjour, \"", "\"Bonsoir, \"").appliquer(temp);
        assertEquals("salut(\"Bonsoir, \" + nom);\n", Files.readString(fichier));
    }

    @Test
    void remplacerRefuseUnMarqueurAbsent() throws IOException {
        Path fichier = ecrire("rien à voir\n");
        assertThrows(IllegalStateException.class, () -> new EditionScenario(
                "cible.txt", EditionScenario.Type.REMPLACER, "absent", "x")
                .appliquer(temp));
        // Le fichier reste intact : un refus ne détruit rien.
        assertEquals("rien à voir\n", Files.readString(fichier));
    }

    @Test
    void remplacerRefuseUnMarqueurMultiple() throws IOException {
        ecrire("un\ndeux\nun\n");
        assertThrows(IllegalStateException.class, () -> new EditionScenario(
                "cible.txt", EditionScenario.Type.REMPLACER, "un", "x")
                .appliquer(temp));
    }

    @Test
    void insererAvantPlaceLeContenuAvantLaLigne() throws IOException {
        Path fichier = ecrire("a\n    marquage\nb\n");
        new EditionScenario("cible.txt", EditionScenario.Type.INSERER_AVANT,
                "marquage", "ajout1\najout2").appliquer(temp);
        assertEquals("a\najout1\najout2\n    marquage\nb\n", Files.readString(fichier));
    }

    @Test
    void insererApresPlaceLeContenuApresLaLigne() throws IOException {
        Path fichier = ecrire("dependencies {\n    api project(':core')\n}\n");
        new EditionScenario("cible.txt", EditionScenario.Type.INSERER_APRES,
                "dependencies {",
                "    implementation 'com.google.code.gson:gson:2.10.1'")
                .appliquer(temp);
        assertEquals("""
                dependencies {
                    implementation 'com.google.code.gson:gson:2.10.1'
                    api project(':core')
                }
                """, Files.readString(fichier));
        // La dépendance est bien DANS le bloc : après « dependencies { »,
        // avant la fermante.
        String texte = Files.readString(fichier);
        int ouverture = texte.indexOf("dependencies {");
        int fermante = texte.lastIndexOf('}');
        int dependance = texte.indexOf("implementation 'com.google.code.gson");
        assertTrue(ouverture < dependance && dependance < fermante,
                "la dépendance doit vivre dans le bloc dependencies");
    }

    @Test
    void insererRefuseUneCibleIntrouvable() {
        assertThrows(IllegalStateException.class, () -> new EditionScenario(
                "introuvable.txt", EditionScenario.Type.INSERER_AVANT, "x", "y")
                .appliquer(temp));
    }

    @Test
    void laSelectionGardeS1EtS2EtRespecteLapplicabilite() {
        ProjetBanc multiModules = ProjetBanc.deNom("multi-modules-java");
        // Demande explicite de S3 seul : S3 seul — le banc ajoute l'échauffement
        // non mesuré, jamais un S1 qui viderait les caches par surprise.
        List<CodeScenario> codes = multiModules.scenariosEffectifs(
                List.of(CodeScenario.S3));
        assertEquals(List.of(CodeScenario.S3), codes);
        // S1/S2 demandés : applicables à tout projet.
        assertEquals(List.of(CodeScenario.S1, CodeScenario.S2),
                multiModules.scenariosEffectifs(List.of(CodeScenario.S1, CodeScenario.S2)));
        // S4 (Kotlin) n'existe pas dans ce projet Java pur : même demandé, absent.
        assertTrue(multiModules.scenariosEffectifs(
                List.of(CodeScenario.S4)).stream().noneMatch(c -> c == CodeScenario.S4));
        // Sans sélection : tout l'applicable, S1/S2 compris.
        List<CodeScenario> tout = multiModules.scenariosEffectifs(null);
        assertTrue(tout.containsAll(List.of(CodeScenario.S1, CodeScenario.S2,
                CodeScenario.S3, CodeScenario.S5, CodeScenario.S7)));
        assertFalse(tout.contains(CodeScenario.S4));
        assertFalse(tout.contains(CodeScenario.S6));
    }
}
