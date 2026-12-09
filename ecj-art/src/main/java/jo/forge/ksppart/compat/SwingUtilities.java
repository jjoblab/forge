package jo.forge.ksppart.compat;

/**
 * Shim de {@code javax.swing.SwingUtilities} pour ART : l'interrogation de
 * l'EDT et l'exécution différée — même réponse que la file d'événements :
 * jamais sur l'EDT, exécution synchrone.
 */
public final class SwingUtilities {

    private SwingUtilities() {
    }

    /** Jamais sur l'EDT sans tête. */
    public static boolean isEventDispatchThread() {
        return false;
    }

    /** Sans file d'événements : synchrone, tout de suite. */
    public static void invokeLater(Runnable runnable) {
        runnable.run();
    }

    /** Sans file d'événements : synchrone, tout de suite. */
    public static void invokeAndWait(Runnable runnable) {
        runnable.run();
    }
}
