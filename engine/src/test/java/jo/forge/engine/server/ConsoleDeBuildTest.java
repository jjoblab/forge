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
 * (parité Gradle : le moteur dicte ses sorties, la coquille affiche).
 */
class ConsoleDeBuildTest {

    private static BuildEvent.TaskStateEvent tâche(BuildEvent.TaskState état) {
        return new BuildEvent.TaskStateEvent("b1", 1, "app:compileJava", état, 120);
    }

    /**
     * R4 (écart §7.2) : la ligne de DÉMARRAGE existe au niveau INFO — la sortie
     * visible au niveau par défaut ne change pas (l'issue seule), mais le
     * journal exporté sait ce qui tournait.
     */
    @Test
    void ligneDeDémarrageDeTâche() {
        ConsoleDeBuild console = new ConsoleDeBuild(null);
        assertEquals("> Tâche app:compileJava",
                console.ligneDémarrageTâche(tâche(BuildEvent.TaskState.STARTED)));
        assertNull(console.ligneTâche(tâche(BuildEvent.TaskState.STARTED)),
                "aucune ligne d'issue au démarrage (l'issue seul s'affiche)");
    }

    /**
     * R4 (écart §7.2) : l'échec affiche un bloc « ÉCHEC / ce qui s'est passé /
     * essayez » à la Gradle, composé par le moteur — l'équivalent du
     * « What went wrong / Try ».
     */
    @Test
    void blocÉchecÀLaGradle() {
        ConsoleDeBuild console = new ConsoleDeBuild(null);
        java.util.List<String> bloc = console.blocÉchec(
                new BuildEvent.BuildFinished("b1", 1, false, "app:compileJava", 740,
                        "3 tâches : 1 exécutée, 1 à jour, 1 échouée", false),
                java.util.Map.of("ERROR", 3L, "WARNING", 1L));
        assertEquals("ÉCHEC : le build a échoué à la tâche app:compileJava.",
                bloc.get(0));
        assertEquals("* Ce qui s'est passé : tâche app:compileJava — 3 erreurs, 1 avertissement",
                bloc.get(1));
        assertTrue(bloc.get(2).startsWith("* Essayez : relancer en mode détaillé"),
                "la ligne « essayez » clôt le bloc : " + bloc.get(2));
        assertEquals(3, bloc.size(), "trois lignes, pas de bavardage : " + bloc);
    }

    /** R4 : l'échec AVANT toute tâche explique son message dans le bloc. */
    @Test
    void blocÉchecAvantTouteTâche() {
        ConsoleDeBuild console = new ConsoleDeBuild(null);
        java.util.List<String> bloc = console.blocÉchec(
                new BuildEvent.BuildFinished("b1", 1, false, null, 300,
                        "Projet illisible : aucun forge.json", false),
                java.util.Map.of());
        assertEquals("ÉCHEC : le build a échoué avant toute tâche.", bloc.get(0));
        assertEquals("* Ce qui s'est passé : Projet illisible : aucun forge.json",
                bloc.get(1));
    }

    @Test
    void lignesDeTâchesCommeLesConsolesClassiques() {
        ConsoleDeBuild console = new ConsoleDeBuild(null);
        assertEquals("> Tâche app:compileJava", console.ligneTâche(tâche(BuildEvent.TaskState.SUCCEEDED)),
                "une tâche exécutée n'a pas de badge : l'absence de badge dit le travail fait");
        assertEquals("> Tâche app:compileJava — À JOUR",
                console.ligneTâche(tâche(BuildEvent.TaskState.UP_TO_DATE)));
        assertEquals("> Tâche app:compileJava — DU CACHE",
                console.ligneTâche(tâche(BuildEvent.TaskState.FROM_CACHE)));
        assertEquals("> Tâche app:compileJava — SAUTÉE",
                console.ligneTâche(tâche(BuildEvent.TaskState.SKIPPED)));
        assertEquals("> Tâche app:compileJava — ÉCHOUÉE",
                console.ligneTâche(tâche(BuildEvent.TaskState.FAILED)));
        assertNull(console.ligneTâche(tâche(BuildEvent.TaskState.STARTED)),
                "rien au démarrage, comme les consoles classiques");
    }

    @Test
    void verdictRéussiDécomptéEtDuréeLisible() {
        ConsoleDeBuild console = new ConsoleDeBuild(null);
        assertEquals("BUILD RÉUSSI en 12 s — 4 tâches : 3 exécutées, 1 à jour",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, true, null,
                        12_400, "4 tâches : 3 exécutées, 1 à jour", false)));
        assertEquals("BUILD RÉUSSI en 1 min 05 s — ok",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, true, null,
                        65_000, "ok", false)));
        // R3 (constat L-4) : la durée sous la seconde s'affiche en millisecondes
        // — plus de plancher à 1 s (un build de 300 ms affichait « 1 s »).
        assertEquals("BUILD RÉUSSI en 300 ms — 1 tâche : aucune",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, true, null,
                        300, "1 tâche : aucune", false)));
        assertEquals("BUILD RÉUSSI en 740 ms — ok",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, true, null,
                        740, "ok", false)));
    }

    @Test
    void verdictÉchouéSansRedondance() {
        ConsoleDeBuild console = new ConsoleDeBuild(null);
        // R3 (constat L-4) : la tâche fautive est dite UNE fois, le message
        // (le décompte) ne répète plus le verdict.
        assertEquals("BUILD ÉCHOUÉ à la tâche app:dex en 3 s — 2 tâches : 1 exécutée",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, false, "app:dex",
                        3_000, "2 tâches : 1 exécutée", false)));
        assertEquals("BUILD ÉCHOUÉ en 300 ms — modèle invalide",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, false, null,
                        300, "modèle invalide", false)));
    }

    /**
     * R3 (constat L-4, mesuré) : un échec dont le message CONTIENT « annulé »
     * reste un échec — l'annulation est un champ TYPÉ de BuildFinished
     * (protocole 7), plus une recherche de sous-chaîne.
     */
    @Test
    void annulationTypéePasUneRechercheDeTexte() {
        ConsoleDeBuild console = new ConsoleDeBuild(null);
        assertEquals("BUILD ÉCHOUÉ en 800 ms — chemin annulé.xml introuvable",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, false, null,
                        800, "chemin annulé.xml introuvable", false)),
                "un échec dont le message contient « annulé » n'est pas une annulation");
        assertEquals("BUILD ANNULÉ en 240 ms — 2 tâches sautées (non actionnables)",
                console.verdict(new BuildEvent.BuildFinished("b1", 1, false, null,
                        240, "2 tâches sautées (non actionnables)", true)),
                "seul le champ typé cancelled fait un BUILD ANNULÉ");
    }

    @Test
    void ligneDiagnosticAvecSévéritéEtColonne() {
        ConsoleDeBuild console = new ConsoleDeBuild(null);
        // R3 (constat L-3) : sévérité dans la ligne (error:/warning:), colonne
        // quand elle existe — le symbole ⚠ ne distinguait rien.
        assertEquals("error: src/Demo.java:7:12 — symbole introuvable",
                console.ligneDiagnostic(new BuildEvent.DiagnosticEvent("b1", 1,
                        BuildEvent.Severity.ERROR, "src/Demo.java", 7, 12,
                        "javac:err", "symbole introuvable", "java-compiler")));
        assertEquals("warning: src/Demo.java:8 — ressource non citée",
                console.ligneDiagnostic(new BuildEvent.DiagnosticEvent("b1", 1,
                        BuildEvent.Severity.WARNING, "src/Demo.java", 8, 0,
                        null, "ressource non citée", "aapt2")));
        assertEquals("error: diagnostic sans fichier",
                console.ligneDiagnostic(new BuildEvent.DiagnosticEvent("b1", 1,
                        BuildEvent.Severity.ERROR, null, 0, 0, null,
                        "diagnostic sans fichier", "outil")),
                "sans fichier : plus de « ⚠ ? — » (constat L-3 mesuré)");
        assertEquals(BuildEvent.LogEvent.LogLevel.ERROR,
                ConsoleDeBuild.niveauDiagnostic(BuildEvent.Severity.ERROR));
        assertEquals(BuildEvent.LogEvent.LogLevel.WARN,
                ConsoleDeBuild.niveauDiagnostic(BuildEvent.Severity.WARNING));
        assertEquals(BuildEvent.LogEvent.LogLevel.INFO,
                ConsoleDeBuild.niveauDiagnostic(BuildEvent.Severity.INFO));
    }

    @Test
    void ligneTéléchargementEtTaillesLisibles() {
        ConsoleDeBuild console = new ConsoleDeBuild(null);
        assertEquals("↓ ui-android-1.7.1.aar (512 o)", console.ligneTéléchargement(
                new BuildEvent.DownloadEvent("b1", 1, "ui-android-1.7.1.aar", 512, 512, true)));
        assertEquals("↓ ui-android-1.7.1.aar (64 Kio)", console.ligneTéléchargement(
                new BuildEvent.DownloadEvent("b1", 1, "ui-android-1.7.1.aar",
                        64 * 1024, 64 * 1024, true)));
        assertEquals("↓ compose.aar (4,2 Mio)", console.ligneTéléchargement(
                new BuildEvent.DownloadEvent("b1", 1, "compose.aar",
                        4_400_000, 4_400_000, true)));
    }

    @Test
    void leNiveauDemandéTrieSansJamaisTaireLesErreurs() {
        // Console par défaut (LIFECYCLE) : la vie du build, pas les détails.
        ConsoleDeBuild console = new ConsoleDeBuild(null);
        assertTrue(console.visible(BuildEvent.LogEvent.LogLevel.LIFECYCLE));
        assertTrue(console.visible(BuildEvent.LogEvent.LogLevel.WARN));
        assertTrue(console.visible(BuildEvent.LogEvent.LogLevel.ERROR));
        assertFalse(console.visible(BuildEvent.LogEvent.LogLevel.INFO));
        assertFalse(console.visible(BuildEvent.LogEvent.LogLevel.DEBUG));

        // Console détaillée (+ informations et téléchargements).
        ConsoleDeBuild info = new ConsoleDeBuild(BuildEvent.LogEvent.LogLevel.INFO);
        assertTrue(info.visible(BuildEvent.LogEvent.LogLevel.INFO));
        assertFalse(info.visible(BuildEvent.LogEvent.LogLevel.DEBUG));

        // Console silencieuse (l'équivalent du -q) : avertissements et erreurs
        // seulement — une erreur ne peut JAMAIS être filtrée.
        ConsoleDeBuild silencieuse = new ConsoleDeBuild(BuildEvent.LogEvent.LogLevel.WARN);
        assertFalse(silencieuse.visible(BuildEvent.LogEvent.LogLevel.LIFECYCLE));
        assertTrue(silencieuse.visible(BuildEvent.LogEvent.LogLevel.WARN));
        assertTrue(silencieuse.visible(BuildEvent.LogEvent.LogLevel.ERROR));

        // Console bavarde (l'équivalent du -d) : tout.
        ConsoleDeBuild bavarde = new ConsoleDeBuild(BuildEvent.LogEvent.LogLevel.DEBUG);
        for (BuildEvent.LogEvent.LogLevel niveau : BuildEvent.LogEvent.LogLevel.values()) {
            assertTrue(bavarde.visible(niveau));
        }

        assertEquals(BuildEvent.LogEvent.LogLevel.LIFECYCLE, new ConsoleDeBuild(null).niveau(),
                "null est accepté et vaut le défaut LIFECYCLE");
    }
}
