package jo.forge.engine.pipeline.java;

/**
 * La façade PUBLIQUE du travailleur chaud (chantier 1) : ce que le reste du
 * moteur peut lui demander. Le travailleur lui-même vit dans son paquet — le
 * serveur ({@code server}) ne touche que cette façade.
 *
 * <p><b>Le relais de pression mémoire</b> : la coquille reçoit
 * {@code onTrimMemory(TRIM_MEMORY_RUNNING_LOW)} d'Android (elle est la
 * composante VISIBLE du processus), le traduit en trame
 * {@code MEMORY_PRESSURE} (protocole 13) vers le moteur — qui la relaie ici :
 * vidage des caches du travailleur, ou ARRÊT FRANC si la pression est
 * critique. Un travailleur mort redémarre paresseusement : la mémoire de
 * l'appareil ne se négocie pas (feuille de route, chantier 1).</p>
 */
public final class TravailleurChaud {

    private TravailleurChaud() {
        // Une méthode statique seulement.
    }

    /**
     * Signale la pression mémoire au travailleur chaud.
     *
     * @param critique {@code true} pour l'arrêt franc (le système est à
     *                 court — le travailleur redémarrera paresseusement à la
     *                 prochaine compilation), {@code false} pour le simple
     *                 vidage des caches.
     */
    public static void pressionMemoire(boolean critique) {
        CompilerWorker.pressionMemoire(critique);
    }
}
