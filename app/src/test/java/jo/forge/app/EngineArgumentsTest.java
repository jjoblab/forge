package jo.forge.app;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Tests de la traduction des saisies en arguments du moteur (D-25) : la
 * coquille de référence expose les paramètres d'exécution comme une ligne de
 * build — la traduction doit être prévisible, et la sémantique rester au
 * moteur (une saisie invalide rend le défaut, jamais une invention).
 */
class EngineArgumentsTest {

    @Test
    void emptyOrNullMeansWholeGraph() {
        assertEquals(List.of(), EngineArguments.parseTasks(null));
        assertEquals(List.of(), EngineArguments.parseTasks(""));
        assertEquals(List.of(), EngineArguments.parseTasks("   "));
        assertEquals(List.of(), EngineArguments.parseTasks(" , ; ,, ;"));
    }

    @Test
    void separatorsAreFree() {
        assertEquals(List.of("assemble"), EngineArguments.parseTasks("assemble"));
        assertEquals(List.of("assemble", "core:assemble"),
                EngineArguments.parseTasks("assemble, core:assemble"));
        assertEquals(List.of("assemble", "core:assemble"),
                EngineArguments.parseTasks("assemble core:assemble"));
        assertEquals(List.of("assemble", "core:assemble", "app:compileJava"),
                EngineArguments.parseTasks("assemble; core:assemble ;app:compileJava"));
    }

    @Test
    void piecesAreTrimmedAndEmptiesDropped() {
        assertEquals(List.of("clean", "app:jar"),
                EngineArguments.parseTasks("  clean , , app:jar  "));
    }

    @Test
    void parallelismPassesThroughAsRead() {
        assertEquals(1, EngineArguments.parseParallelism("1", 2));
        assertEquals(2, EngineArguments.parseParallelism("2", 2));
        assertEquals(8, EngineArguments.parseParallelism("8", 2));
        // Aucun plafond local : le moteur borne selon son budget (D-25).
        assertEquals(64, EngineArguments.parseParallelism("64", 2));
    }

    @Test
    void invalidParallelismFallsBack() {
        assertEquals(2, EngineArguments.parseParallelism(null, 2));
        assertEquals(2, EngineArguments.parseParallelism("", 2));
        assertEquals(2, EngineArguments.parseParallelism("  ", 2));
        assertEquals(2, EngineArguments.parseParallelism("deux", 2));
        assertEquals(2, EngineArguments.parseParallelism("2.5", 2));
        assertEquals(2, EngineArguments.parseParallelism("2147483648", 2));
        assertEquals(2, EngineArguments.parseParallelism("0", 2));
        assertEquals(2, EngineArguments.parseParallelism("-4", 2));
    }

    @Test
    void fallbackItselfIsGuarded() {
        assertEquals(1, EngineArguments.parseParallelism("abc", 0));
        assertEquals(1, EngineArguments.parseParallelism("abc", -3));
        assertEquals(5, EngineArguments.parseParallelism("abc", 5));
    }

    /**
     * Protocole 8 : la langue des sorties du moteur se lit par ses noms
     * usuels, insensibles à la casse — et l'inconnu rend le DÉFAUT (le
     * français, la langue historique : aucune sortie installée ne change
     * sans demander l'anglais).
     */
    @Test
    void languageReadsKnownNames() {
        assertEquals("fr", EngineArguments.parseLanguage(null));
        assertEquals("fr", EngineArguments.parseLanguage(""));
        assertEquals("fr", EngineArguments.parseLanguage("  "));
        assertEquals("fr", EngineArguments.parseLanguage("fr"));
        assertEquals("fr", EngineArguments.parseLanguage("FR"));
        assertEquals("fr", EngineArguments.parseLanguage(" français "));
        assertEquals("fr", EngineArguments.parseLanguage("francais"));
        assertEquals("fr", EngineArguments.parseLanguage("French"));
        assertEquals("en", EngineArguments.parseLanguage("en"));
        assertEquals("en", EngineArguments.parseLanguage("EN"));
        assertEquals("en", EngineArguments.parseLanguage("English"));
        assertEquals("en", EngineArguments.parseLanguage(" anglais "));
        // L'inconnu rend le défaut, exactement comme le parallélisme : le
        // moteur n'a pas à connaître les fautes de frappe.
        assertEquals("fr", EngineArguments.parseLanguage("de"));
        assertEquals("fr", EngineArguments.parseLanguage("espagnol"));
    }

    /** Le bouton de la coquille tourne en rond : français → anglais → français. */
    @Test
    void languageCyclesBetweenFrenchAndEnglish() {
        assertEquals("en", EngineArguments.nextLanguage("fr"));
        assertEquals("fr", EngineArguments.nextLanguage("en"));
        // Un code inconnu part de l'anglais — le cycle repart proprement.
        assertEquals("en", EngineArguments.nextLanguage(null));
        assertEquals("en", EngineArguments.nextLanguage("de"));
    }

    /** parseLigne (protocole 17, D-44) : la saisie libre parle comme une
     *  ligne de gradlew — la cible ET ses options. */
    @Test
    void parseLigneReadsTargetAndGradleOptions() {
        EngineArguments.LigneDeBuild ligne = EngineArguments.parseLigne(
                ":app:compileDebugKotlin --dry-run -x :app:test --tests *Foyer"
                        + " --console=rich --rerun-tasks --continue --profile");
        assertEquals(java.util.List.of(":app:compileDebugKotlin"),
                ligne.tasks(), "la cible seule reste, les options se consomment");
        assertTrue(ligne.dryRun());
        assertTrue(ligne.rerunTasks());
        assertTrue(ligne.continueOnFailure());
        assertTrue(ligne.profile());
        assertEquals(java.util.List.of(":app:test"), ligne.excluded(),
                "-x répète");
        assertEquals("*Foyer", ligne.testFilter());
        assertEquals("rich", ligne.consoleMode());
    }

    /** Le défaut : rien demandé, aucun flag — les comportements de Gradle. */
    @Test
    void parseLigneDefaultsToGradleBehaviors() {
        EngineArguments.LigneDeBuild ligne = EngineArguments.parseLigne(null);
        assertTrue(ligne.tasks().isEmpty());
        assertFalse(ligne.dryRun());
        assertFalse(ligne.rerunTasks());
        assertFalse(ligne.continueOnFailure());
        assertFalse(ligne.profile());
        assertTrue(ligne.excluded().isEmpty());
        assertNull(ligne.testFilter());
        assertNull(ligne.consoleMode());
    }

    /** -m et --tests X (forme à espace) se lisient comme Gradle. */
    @Test
    void parseLigneShortForms() {
        EngineArguments.LigneDeBuild ligne = EngineArguments.parseLigne(
                "assemble -m --tests demo.FoyerTest --console plain");
        assertEquals(java.util.List.of("assemble"), ligne.tasks());
        assertTrue(ligne.dryRun(), "-m est la forme courte de --dry-run");
        assertEquals("demo.FoyerTest", ligne.testFilter(),
                "--tests à espace se lit");
        assertEquals("plain", ligne.consoleMode());
    }
}
