package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.awt.Toolkit} pour ART : la sonde EDT d'IntelliJ demande
 * la boîte à outils du système, puis sa file d'événements
 * ({@code EDT.isCurrentThreadEdt}) — sans tête, il y en a une, vide.
 */
public class Toolkit {

    /** La boîte à outils du shim : une seule, partagée. */
    private static final Toolkit INSTANCE = new Toolkit();

    /** La boîte à outils par défaut : le shim, toujours. */
    public static Toolkit getDefaultToolkit() {
        return INSTANCE;
    }

    /** La file d'événements du système : la file vide du shim. */
    public EventQueue getSystemEventQueue() {
        return EventQueue.instance();
    }
}
