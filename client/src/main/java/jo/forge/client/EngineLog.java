package jo.forge.client;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Journal borné des diagnostics du moteur : les lignes que le processus moteur écrit
 * sur stderr (traces d'écroulement de la VM, exceptions non attrapées, messages
 * internes du serveur).
 *
 * <p>Pourquoi vider stderr dans un tampon borné : (1) un tube non lu se remplit
 * (quelques dizaines de Ko) et finit par BLOQUER le moteur qui écrit dedans ;
 * (2) c'est la seule trace qui survit à une mort brutale du processus (signal du
 * noyau, mémoire saturée) : le journal de build, lui, vit dans le moteur et
 * disparaît avec lui.</p>
 *
 * <p>Thread-sûreté : écrit par le fil de drainage de stderr, lu par l'interface ou
 * les tests — tout accès passe par des méthodes synchronisées.</p>
 */
public final class EngineLog {

    /** Capacité par défaut (lignes conservées). */
    public static final int DEFAULT_CAPACITY = 500;

    private final int capacity;
    private final Deque<String> lines = new ArrayDeque<>();

    /**
     * Crée le journal borné.
     *
     * @param capacité nombre maximal de lignes conservées (minimum 1).
     */
    public EngineLog(int capacity) {
        this.capacity = Math.max(1, capacity);
    }

    /**
     * Ajoute une ligne (la plus ancienne sort si la capacité est atteinte).
     *
     * @param ligne la ligne lue sur stderr du moteur.
     */
    public synchronized void add(String line) {
        if (lines.size() >= capacity) {
            lines.pollFirst();
        }
        lines.addLast(line);
    }

    /**
     * Copie des lignes conservées, de la plus ancienne à la plus récente.
     *
     * @return la copie (jamais la file interne).
     */
    public synchronized List<String> copy() {
        return new ArrayList<>(lines);
    }

    /**
     * Les n dernières lignes conservées (moins s'il n'y en a pas assez), de la plus
     * ancienne à la plus récente — pour un affichage concis à la mort du moteur.
     *
     * @param n nombre de lignes demandé (minimum 1).
     * @return au plus n lignes, éventuellement vide.
     */
    public synchronized List<String> last(int n) {
        int wanted = Math.max(1, n);
        int size = lines.size();
        if (size <= wanted) {
            return new ArrayList<>(lines);
        }
        return new ArrayList<>(lines.stream()
                .skip(size - wanted)
                .toList());
    }

    /**
     * Nombre de lignes conservées.
     *
     * @return le nombre courant.
     */
    public synchronized int size() {
        return lines.size();
    }
}
