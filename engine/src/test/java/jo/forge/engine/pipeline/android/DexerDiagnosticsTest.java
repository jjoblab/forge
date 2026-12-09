package jo.forge.engine.pipeline.android;

import com.android.tools.r8.Diagnostic;
import jo.forge.engine.text.Texts;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskLogger;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le traducteur RÉSUMÉ des diagnostics du dexeur (rapport appareil v0.4.12) :
 * les métadonnées Kotlin plus récentes que le d8 livré déclenchaient une pile
 * complète PAR CLASSE (jusqu'à six champs de pile par build pourtant réussi) et
 * le comportement par défaut du handler imprimait les infos sur l'erreur
 * standard du moteur. Désormais : une SEULE ligne d'avertissement, les
 * occurrences au DEBUG sans pile, les infos capturées au journal.
 */
class DexerDiagnosticsTest {

    /** Le journal capturé, avec ses niveaux. */
    private final List<String> lines = new CopyOnWriteArrayList<>();

    /** Les diagnostics structurés rapportés (chemin d'erreur non repli). */
    private final List<jo.forge.engine.diag.Diagnostic> reported =
            new CopyOnWriteArrayList<>();

    private TaskContext context() {
        return new TaskContext() {
            @Override public java.nio.file.Path projectRoot() {
                return java.nio.file.Path.of(".");
            }
            @Override public TaskLogger logger() {
                return new TaskLogger() {
                    @Override public void debug(String message) {
                        lines.add("DEBUG " + message);
                    }
                    @Override public void info(String message) {
                        lines.add("INFO " + message);
                    }
                    @Override public void warn(String message) {
                        lines.add("WARN " + message);
                    }
                    @Override public void error(String message) {
                        lines.add("ERROR " + message);
                    }
                };
            }
            @Override public jo.forge.engine.tasks.CancellationFlag cancellation() {
                return new jo.forge.engine.tasks.CancellationFlag();
            }
            @Override public jo.forge.engine.diag.DiagnosticSink diagnostics() {
                return reported::add;
            }
        };
    }

    /** Un diagnostic d8 minimal, portant le message donné. */
    private static Diagnostic diagnostic(String message) {
        return new Diagnostic() {
            @Override public com.android.tools.r8.origin.Origin getOrigin() {
                return null;
            }
            @Override public com.android.tools.r8.position.Position getPosition() {
                return com.android.tools.r8.position.Position.UNKNOWN;
            }
            @Override public String getDiagnosticMessage() {
                return message;
            }
        };
    }

    /**
     * Les métadonnées Kotlin : UNE ligne d'avertissement honnête, les
     * occurrences suivantes au DEBUG SANS pile — jamais le champ de pile
     * d'avant.
     */
    @Test
    void metadonneesKotlinResumesEnUneLigne() {
        DexerDiagnostics handler = new DexerDiagnostics(context(), false);
        handler.warning(diagnostic("Unexpected error during rewriting of Kotlin"
                + " metadata for class 'demo.MainActivity':\n"
                + "com.android.tools.r8.internal.Nk0: Should never be called\n"
                + "\tat com.android.tools.r8.kotlin.c0.a(R8.java:2)\n"
                + "\tat com.android.tools.r8.kotlin.Y.a(R8.java:195)"));
        handler.warning(diagnostic("Unexpected error during rewriting of Kotlin"
                + " metadata for class 'demo.Profile':\n"
                + "com.android.tools.r8.internal.Nk0: Should never be called\n"
                + "\tat com.android.tools.r8.kotlin.c0.a(R8.java:2)"));
        handler.warning(diagnostic("An error occurred when parsing kotlin"
                + " metadata. This normally happens when using a newer version"
                + " of kotlin than the kotlin version released when this"
                + " version of R8 was created."));

        assertEquals(1, lines.stream().filter(l -> l.startsWith("WARN ")).count(),
                "une SEULE ligne visible, jamais une par classe : " + lines);
        assertTrue(lines.stream().filter(l -> l.startsWith("WARN ")).findFirst()
                .orElseThrow().contains("métadonnées Kotlin"),
                "la ligne dit la vérité (écart de version, sans effet) : " + lines);
        assertEquals(3, lines.stream().filter(l -> l.startsWith("DEBUG ")).count(),
                "chaque occurrence reste au journal DEBUG : " + lines);
        assertTrue(lines.stream().noneMatch(l -> l.contains("\tat ")),
                "AUCUNE pile ne journalise plus jamais : " + lines);
    }

    /** Les diagnostics d'info du dexeur rejoignent le journal, plus l'erreur standard. */
    @Test
    void infoCaptureAuJournal() {
        DexerDiagnostics handler = new DexerDiagnostics(context(), false);
        handler.info(diagnostic("Class demo.MainActivity has malformed"
                + " kotlin.Metadata: version 2.2.0, maximum 2.1.0"));
        assertEquals(1, lines.size(), "l'info est capturée : " + lines);
        assertTrue(lines.get(0).startsWith("DEBUG "),
                "l'info vit au niveau DEBUG : " + lines);
    }

    /** Une erreur hors repli devient un diagnostic STRUCTURÉ (saut à l'erreur). */
    @Test
    void erreurHorsRepliDevientDiagnosticStructure() {
        DexerDiagnostics handler = new DexerDiagnostics(context(), false);
        handler.error(diagnostic("Error: type introuvable"));
        assertEquals(1, reported.size(), "l'erreur est rapportée : " + reported);
        assertEquals("d8", reported.get(0).code());
        assertEquals(0, lines.size(), "rien dans le journal texte : " + lines);
    }

    /** En mode repli, une erreur reste le signal DISCRET de reprendre au jar complet. */
    @Test
    void erreurDeRepliResteDiscrete() {
        DexerDiagnostics handler = new DexerDiagnostics(context(), true);
        handler.error(diagnostic("Error: type introuvable"));
        assertEquals(0, reported.size(), "rien de rapporté : le jar complet reprend");
        assertEquals(1, lines.size(), "le signal discret vit au DEBUG : " + lines);
        assertTrue(lines.get(0).startsWith("DEBUG d8 (repli)"),
                "le préfixe du repli est le sien : " + lines);
    }

    /** Un avertissement SANS rapport avec les métadonnées garde son niveau historique. */
    @Test
    void avertissementOrdinaireGardeSonNiveau() {
        new DexerDiagnostics(context(), false)
                .warning(diagnostic("Stripped invalid locals information from 2 methods"));
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).startsWith("WARN "),
                "le mode merge dit les avertissements à WARN : " + lines);

        List<String> discretes = new CopyOnWriteArrayList<>();
        TaskContext repliContext = new TaskContext() {
            @Override public java.nio.file.Path projectRoot() {
                return java.nio.file.Path.of(".");
            }
            @Override public TaskLogger logger() {
                return new TaskLogger() {
                    @Override public void debug(String message) {
                        discretes.add(message);
                    }
                    @Override public void info(String message) { }
                    @Override public void warn(String message) {
                        discretes.add("WARN " + message);
                    }
                    @Override public void error(String message) { }
                };
            }
            @Override public jo.forge.engine.tasks.CancellationFlag cancellation() {
                return new jo.forge.engine.tasks.CancellationFlag();
            }
        };
        new DexerDiagnostics(repliContext, true)
                .warning(diagnostic("Stripped invalid locals information"));
        assertEquals(1, discretes.size());
        assertTrue(!discretes.get(0).startsWith("WARN "),
                "le mode repli garde les avertissements au DEBUG : " + discretes);
    }
}
