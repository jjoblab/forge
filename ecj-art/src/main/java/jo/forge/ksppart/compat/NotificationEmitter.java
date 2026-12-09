package jo.forge.ksppart.compat;

/**
 * Shim de {@code javax.management.NotificationEmitter} pour ART : le contrat
 * d'écoute du bean mémoire ({@code LowMemoryWatcherManager} caste le
 * {@code MemoryMXBean} vers cette interface et s'y enregistre) — les types
 * d'écouteur sont les shims de ce paquet, contrairement au shim du
 * compilateur Kotlin qui les laissait en {@code javax.*} (surface servie).
 */
public interface NotificationEmitter {

    /** Enregistrement : personne ne notifiera jamais. */
    void addNotificationListener(NotificationListener listener,
                                 NotificationFilter filter, Object handback);

    /** Désenregistrement : sans effet. */
    void removeNotificationListener(NotificationListener listener);
}
