package jo.forge.engine.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du journal borné et de la trace exportable.
 */
class LogAndTraceTest {

    @TempDir
    Path temporary;

    @Test
    void logBoundedKeptHeadAndQueueWithMarker() {
        BoundedLog log = new BoundedLog(3);
        log.add("un");
        log.add("deux");
        log.add("trois");
        log.add("quatre");
        List<String> copy = log.copy();
        // R2 (constat L-5) : la queue seule perdait le DÉBUT du build — le modèle,
        // la résolution, les premières tâches, souvent la cause d'un échec tardif.
        // La tête et la queue sont conservées, le milieu évincé est compté.
        assertEquals("un", copy.get(0), "le début du build reste");
        assertEquals("quatre", copy.get(copy.size() - 1), "la fin du build reste");
        assertTrue(copy.stream().anyMatch(l -> l.contains("1 entrée omise")),
                "le milieu évincé est compté : " + copy);
        assertTrue(copy.stream().noneMatch(l -> l.equals("deux")),
                "l'entrée évincée n'est plus là (mémoire bornée)");
        assertEquals(3, log.size(), "tête + queue = capacité");
    }

    @Test
    void logUnderCapacityResteCompleteWithoutMarker() {
        BoundedLog log = new BoundedLog(100);
        for (int i = 1; i <= 60; i++) {
            log.add("entrée " + i);
        }
        List<String> copy = log.copy();
        assertEquals(60, copy.size(), "rien n'est évincé sous la capacité");
        assertEquals("entrée 1", copy.get(0));
        assertEquals("entrée 60", copy.get(59));
        assertTrue(copy.stream().noneMatch(l -> l.contains("omise")),
                "aucun marqueur sans omission : " + copy);
    }

    @Test
    void traceWrittenAtomiquementAndComplete() throws Exception {
        BuildTrace trace = new BuildTrace("b42", "/projets/demo", "0.2.0",
                List.of(new BuildTrace.Task("app:compileJava", "SUCCEEDED", 120),
                        new BuildTrace.Task("app:jar", "UP_TO_DATE", 0)),
                Map.of("ERROR", 2L, "WARNING", 1L),
                List.of("INFO build démarré", "ERROR échec partiel"));
        Path written = trace.write(temporary.resolve("traces"), 2500, false);

        assertTrue(Files.isRegularFile(written), "la trace est écrite");
        assertTrue(written.getFileName().toString().equals("b42.json"));
        String content = Files.readString(written);
        assertTrue(content.contains("\"app:compileJava\""));
        assertTrue(content.contains("\"SUCCEEDED\""));
        assertTrue(content.contains("\"ERROR\""));
        assertTrue(content.contains("INFO build démarré"));
        assertTrue(content.contains("\"succès\""));
        assertTrue(Files.list(temporary.resolve("traces")).noneMatch(
                p -> p.getFileName().toString().endsWith(".part")),
                "aucun temporaire oublié");
    }

    /**
     * R5 (constat L-6) : la rétention garde les 20 plus récentes — un répertoire
     * traces/ ne croît plus sans borne ; et la liste blanche refuse un
     * identifiant qui sortirait du répertoire (../).
     */
    @Test
    void retentionOfTracesAndListWhiteOfIdentifier() throws Exception {
        Path traces = temporary.resolve("traces");
        for (int i = 1; i <= 25; i++) {
            new BuildTrace("b-" + i, "/projets/demo", "0.3.2",
                    List.of(), Map.of(), List.of("INFO build " + i))
                    .write(traces, 100, true);
            // La date de modification est POSÉE explicitement : l'écriture des
            // 25 traces tient en une milliseconde et le système de fichiers
            // leur donnerait la MÊME — le tri par date seule serait alors
            // arbitraire (leçon : le départage par nom est la ceinture, la date
            // distincte est la bretelle).
            Files.setLastModifiedTime(traces.resolve("b-" + i + ".json"),
                    FileTime.fromMillis(java.time.Instant.now().toEpochMilli()
                            - (25 - i) * 60_000L));
        }
        try (var files = Files.list(traces)) {
            long kept = files.filter(f -> f.getFileName().toString().endsWith(".json"))
                    .count();
            assertEquals(BuildTrace.RETENTION, kept,
                    "les 20 plus récentes restent, les 5 plus anciennes sortent");
        }
        assertTrue(Files.isRegularFile(traces.resolve("b-25.json")),
                "la plus récente reste");
        org.junit.jupiter.api.Assertions.assertFalse(
                Files.isRegularFile(traces.resolve("b-1.json")),
                "la plus ancienne est purgée");

        IllegalArgumentException refusal = org.junit.jupiter.api.Assertions
                .assertThrows(IllegalArgumentException.class,
                        () -> new BuildTrace("../évasion", "/p", "0", List.of(),
                                Map.of(), List.of()));
        assertTrue(refusal.getMessage().contains("[A-Za-z0-9._-]"),
                "le message cite la liste blanche : " + refusal.getMessage());
    }

    /**
     * R2 (constat L-2) : une tâche échouée porte sa pile d'exception dans la
     * trace JSON — le post-mortem dit POURQUOI, pas seulement QUE la tâche a
     * échoué.
     */
    @Test
    void stackOfExceptionInTraceOfAeTaskFailed() throws Exception {
        BuildTrace trace = new BuildTrace("b43", "/projets/demo", "0.2.0",
                List.of(new BuildTrace.Task("app:compileJava", "FAILED", 40,
                        List.of("java.io.IOException: fichier introuvable",
                                "    à jo.forge.Foo.bar(Foo.java:12)",
                                "Causé par : java.nio.file.NoSuchFileException : x",
                                "    à jo.forge.Baz.qux(Baz.java:7)"))),
                Map.of("ERROR", 1L),
                List.of("ERROR Échec de app:compileJava : fichier introuvable"));
        Path written = trace.write(temporary.resolve("traces"), 900, false);
        String content = Files.readString(written);
        assertTrue(content.contains("\"pile\""),
                "le champ pile existe pour la tâche échouée");
        assertTrue(content.contains("Causé par : java.nio.file.NoSuchFileException"),
                "la cause racine est dans la pile");
        assertTrue(content.contains("Foo.java:12"), "les cadres sont dans la pile");
    }

    /**
     * Chantier 0 (banc de performances) : les COMPTEURS d'une tâche rejoignent
     * la trace JSON (format v2) — champ « compteurs » absent des tâches qui
     * n'en ont pas (les lecteurs de la v1 n'y voient aucune différence).
     */
    @Test
    void countersOfTaskInTheTrace() throws Exception {
        BuildTrace trace = new BuildTrace("b44", "/projets/demo", "0.4.8",
                List.of(new BuildTrace.Task("app:compileJava", "SUCCEEDED", 120,
                                List.of(),
                                java.util.Map.of("recompiledFiles", 3L)),
                        new BuildTrace.Task("app:jar", "UP_TO_DATE", 0)),
                Map.of(), List.of("INFO build"));
        Path written = trace.write(temporary.resolve("traces"), 2500, true);
        String content = Files.readString(written);
        assertTrue(content.contains("\"compteurs\""),
                "le champ compteurs existe pour la tâche qui en a posé");
        assertTrue(content.contains("\"recompiledFiles\""),
                "le compteur nommé est écrit");
        assertTrue(content.contains("\"version\":2")
                        || content.replaceAll("\\s", "").contains("\"version\":2"),
                "le format de trace est monté en version 2");
        int first = content.indexOf("\"compteurs\"");
        org.junit.jupiter.api.Assertions.assertEquals(content.lastIndexOf("\"compteurs\""),
                first,
                "une seule tâche porte des compteurs : l'autre n'a pas le champ");
    }
}
