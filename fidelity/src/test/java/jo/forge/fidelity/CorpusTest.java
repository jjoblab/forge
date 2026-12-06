package jo.forge.fidelity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le lecteur de corpus contre le VRAI corpus du dépôt : le schéma tient, les
 * commits sont épinglés (40 hexadécimaux — jamais HEAD), les catégories sont
 * connues, et un corpus cassé refusé avec sa ligne.
 */
class CorpusTest {

    private static Path repoCorpus() throws IOException {
        Path root = FidelityMain.repoRoot();
        Path corpus = root.resolve("fidelity/corpus.yml");
        assertTrue(Files.isRegularFile(corpus), "corpus.yml introuvable : " + corpus);
        return corpus;
    }

    @Test
    void repoCorpusReadsWithPinnedCommits() throws IOException {
        List<CorpusEntry> entries = Corpus.read(repoCorpus());
        assertTrue(entries.size() >= 30,
                "la feuille de route exige 30 à 50 projets : " + entries.size());
        for (CorpusEntry entry : entries) {
            assertEquals(40, entry.commit().length(),
                    entry.name() + " : le commit doit être un SHA-1 complet (figé)");
            assertTrue(entry.commit().matches("[0-9a-f]{40}"),
                    entry.name() + " : SHA hexadécimal");
            assertTrue(entry.url().startsWith("https://github.com/"),
                    entry.name() + " : URL GitHub https");
            assertNotNull(entry.repoName(), entry.name() + " : nom de dépôt");
            assertTrue(!entry.module().isBlank(), entry.name() + " : module défini");
        }
    }

    @Test
    void theCorpusCoversTheRequiredCategories() throws IOException {
        List<CorpusEntry> entries = Corpus.read(repoCorpus());
        List<String> all = entries.stream().flatMap(e -> e.categories().stream())
                .distinct().toList();
        for (String required : List.of("java", "kotlin", "compose", "hilt", "room",
                "multimodule", "dsl-groovy", "dsl-kotlin", "catalogue",
                "plugins-non-supportes")) {
            assertTrue(all.contains(required),
                    "catégorie exigée absente du corpus : " + required);
        }
        assertTrue(entries.stream().anyMatch(e -> e.hasCategory("plugins-non-supportes")),
                "les sondeurs de refus franc sont exigés (safeargs, google-services…)");
    }

    @Test
    void unknownFieldIsRejectedWithItsLine(@TempDir Path temp) throws IOException {
        Path file = temp.resolve("corpus.yml");
        Files.writeString(file, """
                corpus:
                  - name: test
                    url: https://github.com/x/y
                    commit: 0123456789abcdef0123456789abcdef01234567
                    champInconnu: valeur
                """, StandardCharsets.UTF_8);
        IllegalArgumentException rejection = assertThrows(IllegalArgumentException.class,
                () -> Corpus.read(file));
        assertTrue(rejection.getMessage().contains("corpus.yml:5"),
                "le message cite la ligne : " + rejection.getMessage());
    }

    @Test
    void incompleteEntryIsRejected() throws IOException {
        Path file = tempFile("""
                corpus:
                  - name: incomplet
                    url: https://github.com/x/y
                """);
        assertThrows(IllegalArgumentException.class, () -> Corpus.read(file));
    }

    private Path tempFile(String content) throws IOException {
        Path file = Path.of(System.getProperty("java.io.tmpdir"),
                "corpus-test-" + System.nanoTime() + ".yml");
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    @Test
    void acceptedDeviationsAreReadWithTheirReasons() throws IOException {
        Path file = tempFile("""
                # commentaire
                accepted-deviations:
                  - axis: contenus
                    pattern: "META-INF/kotlin.*"
                    reason: "métadonnées d'outillage, sans effet à l'exécution"
                  - axis: ""
                    pattern: ""
                    reason: "règle attrape-tout interdite en production — test"
                """);
        List<Verdicts.AcceptedDeviation> rules = Verdicts.acceptedDeviations(file);
        assertEquals(2, rules.size());
        assertEquals("contenus", rules.get(0).axis());
        assertTrue(rules.get(1).covers(
                new ApkComparison.Deviation("classes", "n'importe quoi")));
    }

    @Test
    void theVerdictFollowsTheRoadmapGrid() {
        assertEquals("RÉFÉRENCE_EN_ÉCHEC",
                Verdicts.classify(false, false, true, List.of(), List.of()));
        assertEquals("NON_PRIS_EN_CHARGE_SIGNALÉ",
                Verdicts.classify(true, true, false, List.of(), List.of()));
        assertEquals("ÉCHEC",
                Verdicts.classify(true, false, false, List.of(), List.of()));
        assertEquals("IDENTIQUE",
                Verdicts.classify(true, false, true, List.of(), List.of()));
        // Un écart sans règle d'acceptation : ÉCART (le bug bloquant).
        ApkComparison.Deviation deviation = new ApkComparison.Deviation("contenus",
                "entrée absente de Forge : kotlin/metadata");
        assertEquals("ÉCART",
                Verdicts.classify(true, false, true, List.of(deviation), List.of()));
        // La même avec la règle : ÉQUIVALENT.
        Verdicts.AcceptedDeviation accepted = new Verdicts.AcceptedDeviation("contenus",
                "kotlin/metadata", "outillage");
        assertEquals("ÉQUIVALENT",
                Verdicts.classify(true, false, true, List.of(deviation),
                        List.of(accepted)));
        // L'axe de la règle ne couvre pas : reste ÉCART.
        Verdicts.AcceptedDeviation otherAxis = new Verdicts.AcceptedDeviation("classes",
                "kotlin/metadata", "mauvais axe");
        assertEquals("ÉCART",
                Verdicts.classify(true, false, true, List.of(deviation),
                        List.of(otherAxis)));
    }
}
