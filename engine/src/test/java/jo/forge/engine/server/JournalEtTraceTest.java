package jo.forge.engine.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du journal borné et de la trace exportable.
 */
class JournalEtTraceTest {

    @TempDir
    Path temporaire;

    @Test
    void journalBornéConserveTêteEtQueueAvecMarqueur() {
        JournalBorné journal = new JournalBorné(3);
        journal.ajouter("un");
        journal.ajouter("deux");
        journal.ajouter("trois");
        journal.ajouter("quatre");
        List<String> copie = journal.copie();
        // R2 (constat L-5) : la queue seule perdait le DÉBUT du build — le modèle,
        // la résolution, les premières tâches, souvent la cause d'un échec tardif.
        // La tête et la queue sont conservées, le milieu évincé est compté.
        assertEquals("un", copie.get(0), "le début du build reste");
        assertEquals("quatre", copie.get(copie.size() - 1), "la fin du build reste");
        assertTrue(copie.stream().anyMatch(l -> l.contains("1 entrée omise")),
                "le milieu évincé est compté : " + copie);
        assertTrue(copie.stream().noneMatch(l -> l.equals("deux")),
                "l'entrée évincée n'est plus là (mémoire bornée)");
        assertEquals(3, journal.taille(), "tête + queue = capacité");
    }

    @Test
    void journalSousCapacitéResteCompletSansMarqueur() {
        JournalBorné journal = new JournalBorné(100);
        for (int i = 1; i <= 60; i++) {
            journal.ajouter("entrée " + i);
        }
        List<String> copie = journal.copie();
        assertEquals(60, copie.size(), "rien n'est évincé sous la capacité");
        assertEquals("entrée 1", copie.get(0));
        assertEquals("entrée 60", copie.get(59));
        assertTrue(copie.stream().noneMatch(l -> l.contains("omise")),
                "aucun marqueur sans omission : " + copie);
    }

    @Test
    void traceÉcriteAtomiquementEtComplète() throws Exception {
        BuildTrace trace = new BuildTrace("b42", "/projets/demo", "0.2.0",
                List.of(new BuildTrace.Tâche("app:compileJava", "SUCCEEDED", 120),
                        new BuildTrace.Tâche("app:jar", "UP_TO_DATE", 0)),
                Map.of("ERROR", 2L, "WARNING", 1L),
                List.of("INFO build démarré", "ERROR échec partiel"));
        Path écrit = trace.écrire(temporaire.resolve("traces"), 2500, false);

        assertTrue(Files.isRegularFile(écrit), "la trace est écrite");
        assertTrue(écrit.getFileName().toString().equals("b42.json"));
        String contenu = Files.readString(écrit);
        assertTrue(contenu.contains("\"app:compileJava\""));
        assertTrue(contenu.contains("\"SUCCEEDED\""));
        assertTrue(contenu.contains("\"ERROR\""));
        assertTrue(contenu.contains("INFO build démarré"));
        assertTrue(contenu.contains("\"succès\""));
        assertTrue(Files.list(temporaire.resolve("traces")).noneMatch(
                p -> p.getFileName().toString().endsWith(".part")),
                "aucun temporaire oublié");
    }

    /**
     * R5 (constat L-6) : la rétention garde les 20 plus récentes — un répertoire
     * traces/ ne croît plus sans borne ; et la liste blanche refuse un
     * identifiant qui sortirait du répertoire (../).
     */
    @Test
    void rétentionDesTracesEtListeBlancheDIdentifiant() throws Exception {
        Path traces = temporaire.resolve("traces");
        for (int i = 1; i <= 25; i++) {
            new BuildTrace("b-" + i, "/projets/demo", "0.3.2",
                    List.of(), Map.of(), List.of("INFO build " + i))
                    .écrire(traces, 100, true);
        }
        try (var fichiers = Files.list(traces)) {
            long gardées = fichiers.filter(f -> f.getFileName().toString().endsWith(".json"))
                    .count();
            assertEquals(BuildTrace.RÉTENTION, gardées,
                    "les 20 plus récentes restent, les 5 plus anciennes sortent");
        }
        assertTrue(Files.isRegularFile(traces.resolve("b-25.json")),
                "la plus récente reste");
        org.junit.jupiter.api.Assertions.assertFalse(
                Files.isRegularFile(traces.resolve("b-1.json")),
                "la plus ancienne est purgée");

        IllegalArgumentException refus = org.junit.jupiter.api.Assertions
                .assertThrows(IllegalArgumentException.class,
                        () -> new BuildTrace("../évasion", "/p", "0", List.of(),
                                Map.of(), List.of()));
        assertTrue(refus.getMessage().contains("[A-Za-z0-9._-]"),
                "le message cite la liste blanche : " + refus.getMessage());
    }

    /**
     * R2 (constat L-2) : une tâche échouée porte sa pile d'exception dans la
     * trace JSON — le post-mortem dit POURQUOI, pas seulement QUE la tâche a
     * échoué.
     */
    @Test
    void pileDexceptionDansLaTraceDuneTâcheÉchouée() throws Exception {
        BuildTrace trace = new BuildTrace("b43", "/projets/demo", "0.2.0",
                List.of(new BuildTrace.Tâche("app:compileJava", "FAILED", 40,
                        List.of("java.io.IOException: fichier introuvable",
                                "    à jo.forge.Foo.bar(Foo.java:12)",
                                "Causé par : java.nio.file.NoSuchFileException : x",
                                "    à jo.forge.Baz.qux(Baz.java:7)"))),
                Map.of("ERROR", 1L),
                List.of("ERROR Échec de app:compileJava : fichier introuvable"));
        Path écrit = trace.écrire(temporaire.resolve("traces"), 900, false);
        String contenu = Files.readString(écrit);
        assertTrue(contenu.contains("\"pile\""),
                "le champ pile existe pour la tâche échouée");
        assertTrue(contenu.contains("Causé par : java.nio.file.NoSuchFileException"),
                "la cause racine est dans la pile");
        assertTrue(contenu.contains("Foo.java:12"), "les cadres sont dans la pile");
    }
}
