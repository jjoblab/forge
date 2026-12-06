package jo.forge.bench;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rapports et comparaison CI du banc : le JSON s'écrit et se RELIT à
 * l'identique (la référence CI dépend de cette symétrie), le Markdown dit
 * l'essentiel, et la tolérance de 20 % alerte sans faux positif.
 */
class ResultsComparisonTest {

    @TempDir
    Path temp;

    private static MesureScenario measurement(String project, CodeScenario code,
                                         boolean success, long durationMs) {
        return new MesureScenario(project, code, success, durationMs,
                Map.of("app:compileJava", new MesureScenario.MeasuredTask(
                        success ? "SUCCEEDED" : "FAILED", durationMs,
                        Map.of("recompiledFiles", 3L))),
                1024, 220, 40, success ? "" : "erreur de compilation");
    }

    @Test
    void theJsonRoundTripsExactly() throws IOException {
        MesureScenario.Report report = new MesureScenario.Report(
                "ci-jvm", "2026-12-06", "0.4.8",
                List.of(measurement("multi-modules-java", CodeScenario.S3, true, 1234)));
        Path file = temp.resolve("rapport.json");
        Results.writeJson(report, file);
        MesureScenario.Report reread = Results.readJson(file);
        assertEquals(report.device(), reread.device());
        assertEquals(report.dateIso(), reread.dateIso());
        assertEquals(report.engineVersion(), reread.engineVersion());
        assertEquals(1, reread.measurements().size());
        MesureScenario measurementReread = reread.measurements().get(0);
        assertEquals("multi-modules-java", measurementReread.project());
        assertEquals(CodeScenario.S3, measurementReread.scenario());
        assertTrue(measurementReread.success());
        assertEquals(1234, measurementReread.durationMs());
        assertEquals(1024, measurementReread.downloadedBytes());
        assertEquals(220, measurementReread.enginePeakMb());
        MesureScenario.MeasuredTask task =
                measurementReread.tasks().get("app:compileJava");
        assertEquals("SUCCEEDED", task.state());
        assertEquals(Map.of("recompiledFiles", 3L), task.counters());
    }

    @Test
    void theMarkdownCarriesMeasuresAndCounters() throws IOException {
        MesureScenario.Report report = new MesureScenario.Report(
                "jvm-banc", "2026-12-06", "0.4.8",
                List.of(measurement("multi-modules-java", CodeScenario.S3, true, 1234)));
        String markdown = Results.markdown(report);
        assertTrue(markdown.contains("multi-modules-java"), "le projet doit y être");
        assertTrue(markdown.contains("S3"), "le scénario doit y être");
        assertTrue(markdown.contains("1234 ms"), "la durée doit y être");
        assertTrue(markdown.contains("recompiledFiles=3"),
                "les compteurs du détail par tâche doivent y être");
        assertFalse(markdown.contains("ÉCHEC"), "une réussite n'est pas un échec");
    }

    @Test
    void countersSumWalksTasks() {
        MesureScenario measurement = new MesureScenario("p", CodeScenario.S3, true, 1,
                Map.of("a:compileJava", new MesureScenario.MeasuredTask(
                                "SUCCEEDED", 1, Map.of("recompiledFiles", 3L)),
                        "b:compileKotlin", new MesureScenario.MeasuredTask(
                                "SUCCEEDED", 1, Map.of("recompiledFiles", 4L))),
                0, 0, 0, "");
        assertEquals(7, Results.sumCounter(measurement, "recompiledFiles"));
    }

    @Test
    void comparisonAlertsBeyondTwentyPercentAndTheFloor() {
        MesureScenario.Report reference = new MesureScenario.Report(
                "ci-jvm", "2026-11-01", "0.4.8",
                List.of(measurement("multi-modules-java", CodeScenario.S2, true, 1000)));
        // +50 % ET +500 ms (au-delà du plancher) : régression signalée.
        Comparison.Verdict slow = Comparison.compare(reference,
                List.of(measurement("multi-modules-java", CodeScenario.S2, true, 1500)));
        assertTrue(slow.failed());
        assertEquals(1, slow.compared());
        // +20 % exactement : toléré (le seuil est strictement AU-DELÀ de 20 %).
        Comparison.Verdict limit = Comparison.compare(reference,
                List.of(measurement("multi-modules-java", CodeScenario.S2, true, 1200)));
        assertFalse(limit.failed(), "+20 % exactement reste dans la tolérance");
        // Plus rapide : jamais une alerte.
        Comparison.Verdict fast = Comparison.compare(reference,
                List.of(measurement("multi-modules-java", CodeScenario.S2, true, 400)));
        assertFalse(fast.failed());
        // Absent de la référence : ignoré, pas une régression.
        Comparison.Verdict unknown = Comparison.compare(reference,
                List.of(measurement("kotlin-hilt", CodeScenario.S4, true, 99999)));
        assertFalse(unknown.failed());
        assertEquals(1, unknown.ignored());
    }

    /**
     * Le plancher ABSOLU (constat du 2026-12-05, exécutants partagés de la
     * CI) : un écart relatif énorme sur une durée minuscule (60 ms → 246 ms,
     * mesuré sur le MÊME code d'un run à l'autre) est la variance de la
     * machine, pas une régression — verdict « bruit », le job ne tombe pas.
     */
    @Test
    void relativeDeviationOnATinyDurationIsNoiseNotARegression() {
        MesureScenario.Report reference = new MesureScenario.Report(
                "ci-jvm", "2026-11-01", "0.4.8",
                List.of(measurement("multi-modules-java", CodeScenario.S3, true, 60)));
        Comparison.Verdict noise = Comparison.compare(reference,
                List.of(measurement("multi-modules-java", CodeScenario.S3, true, 246)));
        assertFalse(noise.failed(),
                "+310 % sur 60 ms = +186 ms absolus, sous le plancher : bruit");
        assertEquals(1, noise.compared());
        assertTrue(noise.lines().stream().anyMatch(l -> l.contains("bruit")),
                "l'écart se VOIT quand même (verdict bruit) : " + noise.lines());
        // Au-delà du plancher en ABSOLU, la régression alerte même petite en
        // relatif : 4 000 ms → 4 500 ms = +12,5 % mais +500 ms — pas de bruit
        // ici (sous la tolérance relative) ; 4 000 → 5 000 ms = +25 % ET
        // +1 000 ms : régression.
        MesureScenario.Report large = new MesureScenario.Report(
                "ci-jvm", "2026-11-01", "0.4.8",
                List.of(measurement("kotlin-hilt", CodeScenario.S4, true, 4000)));
        assertTrue(Comparison.compare(large, List.of(
                measurement("kotlin-hilt", CodeScenario.S4, true, 5000))).failed(),
                "+25 % ET +1 000 ms : régression franche");
        assertFalse(Comparison.compare(large, List.of(
                measurement("kotlin-hilt", CodeScenario.S4, true, 4500))).failed(),
                "+12,5 % reste dans la tolérance relative");
    }
}
