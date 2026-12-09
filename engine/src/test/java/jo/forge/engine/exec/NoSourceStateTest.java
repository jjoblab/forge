package jo.forge.engine.exec;

import jo.forge.api.BuildEvent;
import jo.forge.engine.text.Texts;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L'état de tâche {@code NO_SOURCE} (protocole 16 — le chantier restant du
 * vocabulaire Gradle) : le code filaire décodable, le décompte final qui le
 * dit SANS le compter actionnable, le badge et la dégradation textuelle.
 */
class NoSourceStateTest {

    @Test
    void wire7RoundTripsAsNoSource() {
        assertEquals(7, BuildEvent.TaskState.NO_SOURCE.wireCode(),
                "le code filaire de NO_SOURCE est stable : 7");
        assertEquals(BuildEvent.TaskState.NO_SOURCE,
                BuildEvent.TaskState.fromWire(7),
                "le décodage du code 7 donne NO_SOURCE (MessageIO l'écrit/lit tel quel)");
    }

    @Test
    void counterIssuesCountsNoSourceNotActionable() {
        TaskExecutor.CounterIssues issues = new TaskExecutor.CounterIssues();
        issues.count(BuildEvent.TaskState.SUCCEEDED);
        issues.count(BuildEvent.TaskState.SUCCEEDED);
        issues.count(BuildEvent.TaskState.NO_SOURCE);
        assertEquals("2 tâches actionnables : 2 exécutées, 1 sans source",
                issues.summary(Texts.FRENCH),
                "le résumé dit le sans-source SANS le compter actionnable "
                        + "(comme les sautées)");
        assertEquals("2 actionable tasks: 2 executed, 1 no-source",
                issues.summary(Texts.ENGLISH),
                "le résumé anglais tient le même compte");
    }

    @Test
    void badgesEtDecompteDisentLEtat() {
        assertEquals(" — SANS SOURCE", Texts.FRENCH.badgeNoSource());
        assertEquals(" — NO-SOURCE", Texts.ENGLISH.badgeNoSource());
        assertTrue(Texts.FRENCH.summaryCounts(2, 0, 0, 0, 0, 1)
                        .contains("2 exécutées, 1 sans source"),
                "le décompte cite le sans source : "
                        + Texts.FRENCH.summaryCounts(2, 0, 0, 0, 0, 1));
    }
}
