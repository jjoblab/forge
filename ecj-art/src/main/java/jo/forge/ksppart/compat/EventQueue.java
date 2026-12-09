package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.awt.EventQueue} pour ART : le frontal KSP2 embarque la
 * plateforme IntelliJ relocalisée ({@code ksp.com.intellij.*}), dont l'EDT
 * interroge la file d'événements ({@code EDT.isCurrentThreadEdt} — le crash
 * du rapport appareil du 2026-12-09 : {@code NoClassDefFoundError:
 * java/awt/EventQueue}).
 *
 * <p>Valeurs fidèles d'un environnement SANS tête : le fil courant n'est
 * JAMAIS sur l'EDT ({@code false}), la file est TOUJOURS vide ({@code null}),
 * et une demande d'exécution sur l'EDT se fait de façon SYNCHRONE (le geste
 * d'une plateforme IntelliJ headless : rien ne doit attendre une file qui
 * n'existe pas).</p>
 */
public class EventQueue {

    /** La seule file : il n'y a pas de file d'événements sans tête. */
    private static final EventQueue INSTANCE = new EventQueue();

    /** Le fil courant n'est jamais celui de distribution : faux. */
    public static boolean isDispatchThread() {
        return false;
    }

    /** Aucun événement en attente : la file est vide. */
    public AWTEvent peekEvent() {
        return null;
    }

    /** Aucun événement à prendre : la file est vide. */
    public AWTEvent getNextEvent() {
        return null;
    }

    /** Exécution différée sans file : synchrone, tout de suite. */
    public static void invokeLater(Runnable runnable) {
        runnable.run();
    }

    /** Exécution bloquante sans file : synchrone, tout de suite. */
    public static void invokeAndWait(Runnable runnable) {
        runnable.run();
    }

    /** La file partagée du shim (outils headless). */
    static EventQueue instance() {
        return INSTANCE;
    }
}
