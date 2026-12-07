package jo.forge.client.swap;

import java.util.List;

/**
 * La RÉPONSE d'échange côté coquille (le contrat du protocole « FSW1 »,
 * chantier 9, étape 2) — le jumeau de {@code jo.forge.swap.SwapResponse} qui
 * vit dans la bibliothèque injectée (voir {@link SwapRequest} : les deux
 * formes sont épinglées par le test croisé, jamais référencées à l'exécution).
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
