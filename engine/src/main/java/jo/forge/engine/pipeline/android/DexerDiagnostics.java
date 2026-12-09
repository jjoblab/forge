package jo.forge.engine.pipeline.android;

import com.android.tools.r8.Diagnostic;
import com.android.tools.r8.DiagnosticsHandler;
import jo.forge.engine.tasks.TaskContext;

/**
 * Les diagnostics du dexeur, RÉSUMÉS (rapport appareil v0.4.12) : le d8 livré
 * avec le moteur ne sait pas réécrire les métadonnées Kotlin 2.2.0 que produit
 * le compilateur Kotlin du moteur — chaque classe Kotlin compilée déclenchait
 * un « Unexpected error during rewriting of Kotlin metadata » AVEC sa pile
 * complète (jusqu'à six champs de pile par build pourtant RÉUSSI), et le
 * comportement PAR DÉFAUT du handler imprime en plus les diagnostics d'info
 * (« Class X has malformed kotlin.Metadata ») directement sur l'erreur
 * standard du moteur — la coquille les affichait en vrac, hors console, hors
 * trace. Le bruit ensevelissait les vrais messages de la tâche dex.
 *
 * <p>Le contrat de ce traducteur :</p>
 * <ul>
 *   <li>les avertissements de métadonnées Kotlin deviennent UNE ligne honnête
 *       par invocation (le dex produit est sain : les annotations
 *       {@code @kotlin.Metadata} restent telles quelles, seules les
 *       réécritures de renommage sont impossibles — et le mode debug ne
 *       renomme rien) ; chaque occurrence reste au journal DEBUG, SANS pile ;</li>
 *   <li>les diagnostics d'info rejoignent le journal DEBUG de la tâche au
 *       lieu de l'erreur standard du processus ;</li>
 *   <li>les erreurs sont localisées en diagnostics structurés (saut à
 *       l'erreur dans l'éditeur) — sauf en mode REPLI du passage par classe,
 *       où elles ne sont que le signal discret de reprendre au jar complet
 *       (qui dira l'erreur réelle s'il y en a une).</li>
 * </ul>
 */
final class DexerDiagnostics implements DiagnosticsHandler {

    /** Le contexte de la tâche (journal et puits de diagnostics). */
    private final TaskContext context;

    /**
     * Mode repli du passage par classe : une erreur n'effraie pas la console —
     * le jar complet reprend, lui dira l'erreur réelle si elle est réelle.
     */
    private final boolean repli;

    /** L'avertissement de métadonnées a-t-il déjà été dit (une fois par invocation) ? */
    private boolean metadataDite;

    DexerDiagnostics(TaskContext context, boolean repli) {
        this.context = context;
        this.repli = repli;
    }

    @Override
    public void info(Diagnostic diagnostic) {
        context.logger().debug("d8 : " + firstLine(diagnostic));
    }

    @Override
    public void warning(Diagnostic diagnostic) {
        String message = diagnostic.getDiagnosticMessage();
        if (isKotlinMetadata(message)) {
            if (!metadataDite) {
                metadataDite = true;
                context.logger().warn(context.texts().d8KotlinMetadata());
            }
            context.logger().debug("d8 : " + firstLine(diagnostic));
            return;
        }
        if (repli) {
            context.logger().debug("d8 : " + message);
        } else {
            context.logger().warn("d8 : " + message);
        }
    }

    @Override
    public void error(Diagnostic diagnostic) {
        if (repli) {
            context.logger().debug("d8 (repli) : " + diagnostic.getDiagnosticMessage());
            return;
        }
        jo.forge.engine.diag.Diagnostic translated =
                new jo.forge.engine.diag.Diagnostic(
                        jo.forge.api.BuildEvent.Severity.ERROR,
                        diagnostic.getOrigin() == null ? ""
                                : diagnostic.getOrigin().toString(),
                        0, 0,
                        "d8",
                        diagnostic.getDiagnosticMessage(),
                        "dexeur");
        context.diagnostics().report(translated);
    }

    /**
     * Un diagnostic parle-t-il des métadonnées Kotlin (les trois formulations
     * constatées du même écart de version : réécriture impossible, analyse
     * impossible, métadonnée dite malformée) ?
     */
    private static boolean isKotlinMetadata(String message) {
        String lowered = message.toLowerCase(java.util.Locale.ROOT);
        return lowered.contains("kotlin metadata") || lowered.contains("kotlin.metadata");
    }

    /** La première ligne d'un message de diagnostic (la pile ne journalise plus jamais). */
    private static String firstLine(Diagnostic diagnostic) {
        String message = diagnostic.getDiagnosticMessage();
        int line = message.indexOf('\n');
        return line > 0 ? message.substring(0, line) : message;
    }
}
