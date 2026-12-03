package jo.forge.engine.server;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Journal borné d'un build (correctif P-7, puis R2/constat L-5 : la référence
 * conservait des journaux sans borne — et une simple queue perdait le DÉBUT du
 * build, précisément le modèle, la résolution et les premières tâches, souvent
 * la cause d'un échec tardif).
 *
 * <p>Tout le flux part en temps réel sur le canal ; ce tampon garde une TÊTE et
 * une QUEUE du journal pour la trace exportable et le diagnostic après coup :
 * le début (ce que le build a lu et préparé) et la fin (l'échec et son
 * contexte) survivent, seul le milieu disparaît — et il ne disparaît plus en
 * silence : un marqueur compte les entrées omises. La mémoire reste bornée,
 * quel que soit le build.</p>
 */
public final class JournalBorné {

    /** Capacité par défaut (entrées conservées, hors marqueur). */
    public static final int CAPACITÉ_PAR_DÉFAUT = 500;

    /** Part de la capacité gardée en tête (au moins une entrée). */
    private static final int PART_TÊTE = 5;

    private final int capacitéTête;
    private final int capacitéQueue;
    private final Deque<String> tête = new ArrayDeque<>();
    private final Deque<String> queue = new ArrayDeque<>();
    private boolean têtePleine;
    private long total;

    /**
     * Crée le journal borné : un cinquième de tête, le reste en queue.
     *
     * @param capacité nombre maximal d'entrées conservées (minimum 2).
     */
    public JournalBorné(int capacité) {
        int effective = Math.max(2, capacité);
        this.capacitéTête = Math.max(1, effective / PART_TÊTE);
        this.capacitéQueue = effective - capacitéTête;
    }

    /**
     * Ajoute une entrée : la tête se remplit d'abord (le début du build), puis
     * la queue évince ses plus anciennes (la fin reste).
     *
     * @param entrée la ligne de journal (déjà rédigée des secrets).
     */
    public synchronized void ajouter(String entrée) {
        total++;
        if (têtePleine) {
            queue.addLast(entrée);
            if (queue.size() > capacitéQueue) {
                queue.pollFirst();
            }
        } else {
            tête.addLast(entrée);
            if (tête.size() >= capacitéTête) {
                têtePleine = true;
            }
        }
    }

    /**
     * Copie des entrées conservées, de la plus ancienne à la plus récente :
     * tête, marqueur « N entrées omises » (si le milieu a été évincé), queue.
     *
     * @return la copie (jamais les files internes).
     */
    public synchronized List<String> copie() {
        List<String> résultat = new ArrayList<>(tête);
        if (têtePleine) {
            long omises = total - tête.size() - queue.size();
            if (omises > 0) {
                résultat.add("… " + omises
                        + (omises == 1 ? " entrée omise" : " entrées omises")
                        + " (journal borné à " + (capacitéTête + capacitéQueue)
                        + " entrées : tête et queue conservées) …");
            }
            résultat.addAll(queue);
        }
        return résultat;
    }

    /**
     * Nombre d'entrées conservées (tête et queue, marqueur exclu).
     *
     * @return le nombre courant.
     */
    public synchronized int taille() {
        return tête.size() + queue.size();
    }
}
