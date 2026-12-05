package jo.forge.engine.exec;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Générateur des identifiants d'opérations de l'arbre (protocole 12, §10 du
 * rapport d'analyse) : UN SEUL espace d'identifiants pour toutes les natures —
 * build, tâche, résolution, téléchargement — pour qu'un parent soit
 * référenceable sans collision entre compteurs indépendants (le téléchargement
 * n°3 du transport et la tâche n°3 de l'exécuteur sont DEUX opérations :
 * leurs identifiants ne doivent jamais se confondre dans le flux).
 *
 * <p>Unique par processus : un moteur ne sert qu'un build à la fois, et les
 * identifiants ne voyagent que dans le flux du build courant. Le premier
 * identifiant vaut 1 — 0 reste « pas de parent » (la racine).</p>
 */
public final class OperationIds {

    /** La séquence du processus. */
    private static final AtomicLong SEQUENCE = new AtomicLong();

    private OperationIds() {
        // Constante uniquement : pas d'instanciation.
    }

    /**
     * L'identifiant de la prochaine opération.
     *
     * @return un identifiant strictement positif, unique dans le processus.
     */
    public static long next() {
        return SEQUENCE.incrementAndGet();
    }
}
