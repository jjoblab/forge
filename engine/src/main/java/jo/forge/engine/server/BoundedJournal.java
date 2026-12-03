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
public final class BoundedJournal {

    /** Capacité par défaut (entrées conservées, hors marqueur). */
    public static final int DEFAULT_CAPACITY = 500;

    /** Part de la capacité gardée en tête (au moins une entrée). */
    private static final int PART_HEAD = 5;

    private final int capacityHead;
    private final int capacityQueue;
    private final Deque<String> head = new ArrayDeque<>();
    private final Deque<String> queue = new ArrayDeque<>();
    private boolean headFull;
    private long total;

    /**
     * Crée le journal borné : un cinquième de tête, le reste en queue.
     *
     * @param capacité nombre maximal d'entrées conservées (minimum 2).
     */
    public BoundedJournal(int capacity) {
        int effective = Math.max(2, capacity);
        this.capacityHead = Math.max(1, effective / PART_HEAD);
        this.capacityQueue = effective - capacityHead;
    }

    /**
     * Ajoute une entrée : la tête se remplit d'abord (le début du build), puis
     * la queue évince ses plus anciennes (la fin reste).
     *
     * @param entrée la ligne de journal (déjà rédigée des secrets).
     */
    public synchronized void add(String entered) {
        total++;
        if (headFull) {
            queue.addLast(entered);
            if (queue.size() > capacityQueue) {
                queue.pollFirst();
            }
        } else {
            head.addLast(entered);
            if (head.size() >= capacityHead) {
                headFull = true;
            }
        }
    }

    /**
     * Copie des entrées conservées, de la plus ancienne à la plus récente :
     * tête, marqueur « N entrées omises » (si le milieu a été évincé), queue.
     *
     * @return la copie (jamais les files internes).
     */
    public synchronized List<String> copy() {
        List<String> result = new ArrayList<>(head);
        if (headFull) {
            long omises = total - head.size() - queue.size();
            if (omises > 0) {
                result.add("… " + omises
                        + (omises == 1 ? " entrée omise" : " entrées omises")
                        + " (journal borné à " + (capacityHead + capacityQueue)
                        + " entrées : tête et queue conservées) …");
            }
            result.addAll(queue);
        }
        return result;
    }

    /**
     * Nombre d'entrées conservées (tête et queue, marqueur exclu).
     *
     * @return le nombre courant.
     */
    public synchronized int size() {
        return head.size() + queue.size();
    }
}
