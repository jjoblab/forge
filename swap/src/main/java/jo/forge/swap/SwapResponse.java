package jo.forge.swap;

import java.util.List;

/**
 * La RÉPONSE d'échange (le contrat du protocole « FSW1 », chantier 9, étape 2).
 *
 * <p>La redéfinition JVMTI est ATOMIQUE (un seul appel RedefineClasses pour
 * tout le lot — tout ou rien) ; les verdicts PAR CLASSE ne distinguent donc
 * que trois cas, et le statut global dit si l'échange est COMPLET :</p>
 * <ul>
 *   <li>{@link Status#OK} — toutes les classes demandées sont redéfinies :
 *       le changement vit dans l'application lancée, rien à réinstaller ;</li>
 *   <li>{@link Status#PARTIAL} — certaines classes étaient ABSENTES du
 *       processus (une classe AJOUTÉE ne peut pas être « redéfinie » : le
 *       chargeur ne la connaît pas) : l'application est dans un état MIXTE,
 *       le client doit retomber sur la réinstallation ;</li>
 *   <li>{@link Status#ERROR} — l'attache a échoué ou la redéfinition a été
 *       refusée (corps de méthode seulement : une méthode ajoutée, un
 *       schéma changé — les limites d'Apply Changes, dites par le message).</li>
 * </ul>
 *
 * @param status     le statut global.
 * @param redefined  le nombre de classes réellement redéfinies.
 * @param verdicts   le verdict par classe (l'ordre de la demande).
 * @param message    le diagnostic lisible (vide au succès), JAMAIS null.
 */
public final class SwapResponse {

    /** Le statut global de l'échange. */
    public enum Status {

        /** Toutes les classes demandées sont redéfinies. */
        OK,

        /** Certaines classes étaient absentes : état mixte, réinstaller. */
        PARTIAL,

        /** Échec (attache ou redéfinition) : le message dit pourquoi. */
        ERROR
    }

    /** Le verdict d'UNE classe. */
    public enum Verdict {

        /** Redéfinie avec succès. */
        REDEFINED,

        /** Absente du processus (ajoutée) : ne peut pas être redéfinie. */
        ABSENT,

        /** Erreur (lot refusé, attache impossible). */
        ERROR
    }

    private final Status status;
    private final int redefined;
    private final List<Verdict> verdicts;
    private final String message;

    public SwapResponse(Status status, int redefined, List<Verdict> verdicts,
                        String message) {
        this.status = status;
        this.redefined = redefined;
        this.verdicts = List.copyOf(verdicts);
        this.message = message == null ? "" : message;
    }

    /** Le statut global. */
    public Status status() {
        return status;
    }

    /** Le nombre de classes redéfinies. */
    public int redefined() {
        return redefined;
    }

    /** Le verdict par classe (l'ordre de la demande). */
    public List<Verdict> verdicts() {
        return verdicts;
    }

    /** Le diagnostic lisible (vide au succès). */
    public String message() {
        return message;
    }
}
