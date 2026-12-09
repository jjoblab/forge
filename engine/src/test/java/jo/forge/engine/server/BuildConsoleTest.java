package jo.forge.engine.server;

import jo.forge.api.BuildEvent;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests de la console du moteur (D-21) : le FORMAT des lignes composées et le TRI
 * par niveau — les deux responsabilités qui déménagent de la coquille vers le moteur
 * (parité Gradle : le moteur dicte ses sorties, la coquille affiche). Réforme D-44 :
 * le chemin complet ({@code :app:…}), une ligne par tâche à son issue, le verdict
 * sans tâche fautive ni décompte (le décompte est une LIGNE SÉPARÉE), la durée au
 * format compact de Gradle.
 */
class BuildConsoleTest {

    private static BuildEvent.TaskStateEvent task(BuildEvent.TaskState state) {
        return new BuildEvent.TaskStateEvent("b1", 1, "app:compileJava", state, 120);
    }

    /**
     * R4 (écart §7.2, réforme D-44) : la ligne de DÉMARRAGE existe pour le
     * JOURNAL (la trace sait ce qui tournait) — la console PLAIN de Gradle
     * n'affiche qu'une ligne par tâche, à son ISSUE.
     */
    @Test
    void lineOfStartupOfTask() {
        BuildConsole console = new BuildConsole(null);
        assertEquals("> Tâche :app:compileJava",
                console.lineStartupTask(task(BuildEvent.TaskState.STARTED)));
        assertNull(console.lineTask(task(BuildEvent.TaskState.STARTED)),
                "aucune ligne d'issue au démarrage (l'issue seul s'affiche)");
    }

    /**
     * R4 (écart §7.2, réforme D-44) : l'échec affiche le bloc EXACT de Gradle —
     * « FAILURE » / « * What went wrong » / « Execution failed for task ':x'. »
     * / « &gt; cause (comptes corrects) » / « * Try ».
     */
    @Test
    void blockFailureAtGradle() {
        BuildConsole console = new BuildConsole(null);
        java.util.List<String> block = console.blockFailure(
                new BuildEvent.BuildFinished("b1", 1, false, "app:compileJava", 740,
                        "3 tâches : 1 exécutée, 1 à jour, 1 échouée", false),
                java.util.Map.of("ERROR", 3L, "WARNING", 1L),
                "symbole introuvable");
        assertEquals("ÉCHEC : le build a échoué d'une exception.",
                block.get(0));
        assertEquals("", block.get(1), "une ligne vide sépare, comme Gradle");
        assertEquals("* Ce qui s'est passé :", block.get(2));
        // La tâche fautive vit ICI, pas dans le verdict (D-44).
        assertEquals("Exécution échouée pour la tâche ':app:compileJava'.",
                block.get(3));
        // La cause, avec le décompte CORRECT (réforme du « 33 errors »).
        assertEquals("> symbole introuvable (3 erreurs, 1 avertissement)",
                block.get(4));
        assertEquals("", block.get(5));
        assertTrue(block.get(6).startsWith("* Essayez : relancer en mode détaillé"),
                "la ligne « essayez » clôt le bloc : " + block.get(6));
        assertEquals(7, block.size(), "sept lignes, le bloc exact de Gradle : " + block);
    }

    /** R4 : l'échec AVANT toute tâche explique son message dans le bloc. */
    @Test
    void blockFailureBeforeAllTask() {
        BuildConsole console = new BuildConsole(null);
        java.util.List<String> block = console.blockFailure(
                new BuildEvent.BuildFinished("b1", 1, false, null, 300,
                        "Projet illisible : aucun forge.json", false),
                java.util.Map.of(), null);
        assertEquals("ÉCHEC : le build a échoué avant toute tâche.", block.get(0));
        assertEquals("* Ce qui s'est passé :", block.get(2));
        assertEquals("> Projet illisible : aucun forge.json", block.get(3));
    }

    @Test
    void linesOfTasksAsConsolesClassiques() {
        BuildConsole console = new BuildConsole(null);
        // D-44 : le chemin complet, deux-points initial — comme Gradle.
        assertEquals("> Tâche :app:compileJava",
                console.lineTask(task(BuildEvent.TaskState.SUCCEEDED)),
                "une tâche exécutée n'a pas de badge : l'absence de badge dit le travail fait");
        assertEquals("> Tâche :app:compileJava — À JOUR",
                console.lineTask(task(BuildEvent.TaskState.UP_TO_DATE)));
        assertEquals("> Tâche :app:compileJava — DU CACHE",
                console.lineTask(task(BuildEvent.TaskState.FROM_CACHE)));
        assertEquals("> Tâche :app:compileJava — SANS SOURCE",
                console.lineTask(task(BuildEvent.TaskState.NO_SOURCE)),
                "NO-SOURCE visible au bout de la ligne, comme Gradle (rapport v0.4.13)");
        assertEquals("> Tâche :app:compileJava — SAUTÉE",
                console.lineTask(task(BuildEvent.TaskState.SKIPPED)));
        assertEquals("> Tâche :app:compileJava — ÉCHOUÉE",
                console.lineTask(task(BuildEvent.TaskState.FAILED)));
        assertNull(console.lineTask(task(BuildEvent.TaskState.STARTED)),
                "rien au démarrage, comme les consoles classiques");
        // Défensif : un nom déjà préfixé (chemin Gradle) ne double pas le
        // deux-points.
        assertEquals("> Tâche :app:compileJava",
                console.lineTask(withPath(task(BuildEvent.TaskState.SUCCEEDED))));
    }

    /** Un événement de tâche au nom déjà préfixé (chemin Gradle en entrée). */
    private static BuildEvent.TaskStateEvent withPath(BuildEvent.TaskStateEvent event) {
        return new BuildEvent.TaskStateEvent(event.buildId(), event.timestamp(),
                ":" + event.taskName(), event.state(), event.durationMs());
    }

    @Test
    void verdictSucceededCountedAndDurationReadable() {
        BuildConsole console = new BuildConsole(null);
        // D-44 : le décompte ne vit plus dans le verdict — LIGNE SÉPARÉE.
        assertEquals("BUILD RÉUSSI en 12s",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, true, null,
                        12400, "4 tâches actionnables : 3 exécutées, 1 à jour", false)));
        assertEquals("BUILD RÉUSSI en 1m 5s",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, true, null,
                        65000, "ok", false)));
        // R3 (constat L-4) : la durée sous la seconde s'affiche en millisecondes
        // — plus de plancher à 1 s (un build de 300 ms affichait « 1 s »).
        assertEquals("BUILD RÉUSSI en 300ms",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, true, null,
                        300, "1 tâche : aucune", false)));
        assertEquals("BUILD RÉUSSI en 740ms",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, true, null,
                        740, "ok", false)));
        // Le décompte se montre après le verdict, comme ligne séparée.
        assertTrue(console.showsSummary("4 tâches actionnables : 3 exécutées, 1 à jour"));
        assertFalse(console.showsSummary(null));
        assertFalse(console.showsSummary("  "));
    }

    @Test
    void verdictFailedWithoutRedondance() {
        BuildConsole console = new BuildConsole(null);
        // R3 (constat L-4) + D-44 : le verdict ne cite NI la tâche fautive (le
        // bloc l'a déjà nommée) NI le décompte (ligne séparée).
        assertEquals("BUILD ÉCHOUÉ en 3s",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, false, "app:dex",
                        3000, "2 tâches : 1 exécutée", false)));
        assertEquals("BUILD ÉCHOUÉ en 300ms",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, false, null,
                        300, "modèle invalide", false)));
    }

    /**
     * R3 (constat L-4, mesuré) : un échec dont le message CONTIENT « annulé »
     * reste un échec — l'annulation est un champ TYPÉ de BuildFinished
     * (protocole 7), plus une recherche de sous-chaîne.
     */
    @Test
    void cancellationTypedStepRechercheOfText() {
        BuildConsole console = new BuildConsole(null);
        assertEquals("BUILD ÉCHOUÉ en 800ms",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, false, null,
                        800, "chemin annulé.xml introuvable", false)),
                "un échec dont le message contient « annulé » n'est pas une annulation");
        assertEquals("BUILD ANNULÉ en 240ms",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, false, null,
                        240, "2 tâches sautées (non actionnables)", true)),
                "seul le champ typé cancelled fait un BUILD ANNULÉ");
    }

    @Test
    void lineDiagnosticWithSeverityAndColumn() {
        BuildConsole console = new BuildConsole(null);
        // R3 (constat L-3) : sévérité dans la ligne (error:/warning:), colonne
        // quand elle existe — le symbole ⚠ ne distinguait rien.
        assertEquals("error: src/Demo.java:7:12 — symbole introuvable",
                console.lineDiagnostic(new BuildEvent.DiagnosticEvent("b1", 1,
                        BuildEvent.Severity.ERROR, "src/Demo.java", 7, 12,
                        "javac:err", "symbole introuvable", "java-compiler")));
        assertEquals("warning: src/Demo.java:8 — ressource non citée",
                console.lineDiagnostic(new BuildEvent.DiagnosticEvent("b1", 1,
                        BuildEvent.Severity.WARNING, "src/Demo.java", 8, 0,
                        null, "ressource non citée", "aapt2")));
        assertEquals("error: diagnostic sans fichier",
                console.lineDiagnostic(new BuildEvent.DiagnosticEvent("b1", 1,
                        BuildEvent.Severity.ERROR, null, 0, 0, null,
                        "diagnostic sans fichier", "outil")),
                "sans fichier : plus de « ⚠ ? — » (constat L-3 mesuré)");
        assertEquals(BuildEvent.LogEvent.LogLevel.ERROR,
                BuildConsole.levelDiagnostic(BuildEvent.Severity.ERROR));
        assertEquals(BuildEvent.LogEvent.LogLevel.WARN,
                BuildConsole.levelDiagnostic(BuildEvent.Severity.WARNING));
        assertEquals(BuildEvent.LogEvent.LogLevel.INFO,
                BuildConsole.levelDiagnostic(BuildEvent.Severity.INFO));
    }

    @Test
    void lineDownloadAndSizesLisibles() {
        BuildConsole console = new BuildConsole(null);
        assertEquals("↓ ui-android-1.7.1.aar (512 o)", console.lineDownload(
                new BuildEvent.DownloadEvent("b1", 1, "ui-android-1.7.1.aar", 512, 512, true)));
        assertEquals("↓ ui-android-1.7.1.aar (64 Kio)", console.lineDownload(
                new BuildEvent.DownloadEvent("b1", 1, "ui-android-1.7.1.aar",
                        64 * 1024, 64 * 1024, true)));
        assertEquals("↓ compose.aar (4,2 Mio)", console.lineDownload(
                new BuildEvent.DownloadEvent("b1", 1, "compose.aar",
                        4400_000, 4400_000, true)));
    }

    @Test
    void LevelRequestedSortedWithoutNeverTaireErrors() {
        // Console par défaut (LIFECYCLE) : la vie du build, pas les détails.
        BuildConsole console = new BuildConsole(null);
        assertTrue(console.visible(BuildEvent.LogEvent.LogLevel.LIFECYCLE));
        assertTrue(console.visible(BuildEvent.LogEvent.LogLevel.WARN));
        assertTrue(console.visible(BuildEvent.LogEvent.LogLevel.ERROR));
        assertFalse(console.visible(BuildEvent.LogEvent.LogLevel.INFO));
        assertFalse(console.visible(BuildEvent.LogEvent.LogLevel.DEBUG));

        // Console détaillée (+ informations et téléchargements).
        BuildConsole info = new BuildConsole(BuildEvent.LogEvent.LogLevel.INFO);
        assertTrue(info.visible(BuildEvent.LogEvent.LogLevel.INFO));
        assertFalse(info.visible(BuildEvent.LogEvent.LogLevel.DEBUG));

        // Console silencieuse (l'équivalent du -q) : avertissements et erreurs
        // seulement — une erreur ne peut JAMAIS être filtrée.
        BuildConsole silent = new BuildConsole(BuildEvent.LogEvent.LogLevel.WARN);
        assertFalse(silent.visible(BuildEvent.LogEvent.LogLevel.LIFECYCLE));
        assertTrue(silent.visible(BuildEvent.LogEvent.LogLevel.WARN));
        assertTrue(silent.visible(BuildEvent.LogEvent.LogLevel.ERROR));

        // Console bavarde (l'équivalent du -d) : tout.
        BuildConsole verbose = new BuildConsole(BuildEvent.LogEvent.LogLevel.DEBUG);
        for (BuildEvent.LogEvent.LogLevel level : BuildEvent.LogEvent.LogLevel.values()) {
            assertTrue(verbose.visible(level));
        }

        assertEquals(BuildEvent.LogEvent.LogLevel.LIFECYCLE, new BuildConsole(null).level(),
                "null est accepté et vaut le défaut LIFECYCLE");
    }

    /**
     * Protocole 8 : la langue des sorties est un argument — la console
     * anglophone lit comme le moteur de référence ({@code > Task :app:…},
     * {@code FAILURE:}, {@code * What went wrong:}, {@code Execution failed
     * for task}, {@code BUILD SUCCESSFUL in 10s}), sans que le français d'un
     * moteur installé ne change.
     */
    @Test
    void englishConsoleReadsLikeTheReferenceEngine() {
        BuildConsole console = new BuildConsole(null,
                jo.forge.engine.text.Texts.ENGLISH);
        assertEquals("> Task :app:compileJava",
                console.lineStartupTask(task(BuildEvent.TaskState.STARTED)));
        assertEquals("> Task :app:compileJava — UP-TO-DATE",
                console.lineTask(task(BuildEvent.TaskState.UP_TO_DATE)));
        assertEquals("> Task :app:compileJava — FAILED",
                console.lineTask(task(BuildEvent.TaskState.FAILED)));
        assertEquals("> Task :app:compileJava — SKIPPED",
                console.lineTask(task(BuildEvent.TaskState.SKIPPED)));
        assertEquals("BUILD SUCCESSFUL in 740ms",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, true, null,
                        740, "done", false)));
        assertEquals("BUILD FAILED in 740ms",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, false,
                        "app:compileJava", 740, "done", false)));
        java.util.List<String> block = console.blockFailure(
                new BuildEvent.BuildFinished("b1", 1, false, "app:compileJava", 740,
                        "3 tasks: 1 executed, 1 up-to-date, 1 failed", false),
                java.util.Map.of("ERROR", 3L, "WARNING", 1L), null);
        assertEquals("FAILURE: Build failed with an exception.",
                block.get(0));
        assertEquals("* What went wrong:", block.get(2));
        assertEquals("Execution failed for task ':app:compileJava'.",
                block.get(3));
        assertEquals("> (3 errors, 1 warning)", block.get(4),
                "sans cause structurée, le décompte honnête reste dit");
        assertTrue(block.get(6).startsWith("* Try: rerun with the verbose"),
                "the Try line closes the block: " + block.get(6));
        // Le français par défaut reste le texte d'avant : aucune coquille
        // installée ne voit ses sorties changer sans demander "en".
        BuildConsole french = new BuildConsole(null);
        assertEquals("> Tâche :app:compileJava — ÉCHOUÉE",
                french.lineTask(task(BuildEvent.TaskState.FAILED)));
    }
}
