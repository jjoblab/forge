package jo.forge.app;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test du rapport de diagnostic : sections complètes, sections vides marquées,
 * troncature de la trace, et lecture des codes de sortie (propre, signal, explicite,
 * inconnu) — c'est ce que l'utilisateur colle dans un ticket quand un build meurt
 * sur appareil.
 */
class DiagnosticReportTest {

    private static DiagnosticReport.Context context(Integer codeExited) {
        return new DiagnosticReport.Context("0.2.3", 5, "0.2.3", codeExited,
                "Android 14", 34, "arm64-v8a", 5743, "Appareil de test",
                "/projets/multi-modules-java", "Build échoué à core:compileJava");
    }

    @Test
    void reportCompleteWithAllSections() {
        String report = DiagnosticReport.composer(context(-9),
                List.of("build de /projets/demo", "core:compileJava : démarrée"),
                List.of("java.lang.OutOfMemoryError", "\tat jo.forge.engine…"),
                List.of("java.lang.NullPointerException: boutonCopierJournaux",
                        "    à jo.forge.app.MainActivity.onCreate"),
                new DiagnosticReport.TraceLast("app-1.json", "{\"succès\":false}"));

        assertTrue(report.startsWith("Rapport de diagnostic Forge"));
        assertTrue(report.contains("Coquille : 0.2.3 (versionCode 5)"));
        assertTrue(report.contains("Moteur : 0.2.3 — code de sortie : -9"));
        assertTrue(report.contains("Appareil : Android 14 (SDK 34), arm64-v8a, 5743 Mo"));
        assertTrue(report.contains("--- Journal du build ---"));
        assertTrue(report.contains("core:compileJava : démarrée"));
        assertTrue(report.contains("--- Journal du moteur (stderr) ---"));
        assertTrue(report.contains("java.lang.OutOfMemoryError"));
        assertTrue(report.contains("--- Écroulements de la coquille ---"));
        assertTrue(report.contains("NullPointerException: boutonCopierJournaux"));
        assertTrue(report.contains("--- Dernière trace (app-1.json) ---"));
        assertTrue(report.contains("{\"succès\":false}"));
        assertFalse(report.contains("(vide)"), "aucune section vide ici");
    }

    @Test
    void sectionsEmptyAndAbsenceOfTraceMarked() {
        String report = DiagnosticReport.composer(context(null), List.of(),
                List.of(), List.of(), null);
        assertTrue(report.contains("--- Journal du build ---\n(vide)"));
        assertTrue(report.contains("--- Journal du moteur (stderr) ---\n(vide)"));
        assertTrue(report.contains("--- Écroulements de la coquille ---\n(vide)"));
        // Rapport appareil du 2026-11-20 : l'absence de trace disait « build jamais
        // terminé » alors que la cause était la réimportation des exemples (qui
        // supprime le dossier projet, traces comprises) — les deux causes sont citées.
        assertTrue(report.contains(
                "(aucune — le build ne s'est pas terminé, ou le projet"));
        assertTrue(report.contains("réimporté depuis"),
                "la réimportation est citée comme cause alternative");
        assertTrue(report.contains("code de sortie : inconnu"),
                "code null = inconnu, pas un plantage du rapport");
    }

    @Test
    void traceLongTruncatedAtLimit() {
        String content = "x".repeat(DiagnosticReport.LIMIT_TRACE + 5000);
        String report = DiagnosticReport.composer(context(0), List.of(), List.of(),
                List.of(),
                new DiagnosticReport.TraceLast("grosse.json", content));
        assertTrue(report.contains("… (tronquée à " + DiagnosticReport.LIMIT_TRACE
                + " caractères)"));
        assertTrue(report.length() < content.length(),
                "la trace tronquée ne doit pas passer entière");
    }

    @Test
    void descriptionOfCodesOfExited() {
        assertEquals("0 (arrêt propre)", DiagnosticReport.describeCodeExited(0));
        assertEquals("-9 (tué par le signal 9 — souvent le tueur de mémoire du système)",
                DiagnosticReport.describeCodeExited(-9));
        assertEquals("137 (mort probable par le signal 9)",
                DiagnosticReport.describeCodeExited(137));
        assertEquals("2 (sortie explicite du moteur)",
                DiagnosticReport.describeCodeExited(2));
        assertTrue(DiagnosticReport.describeCodeExited(null).startsWith("inconnu"));
    }
}
