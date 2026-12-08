package jo.forge.kotlart.compat;

/**
 * Shim de {@code javax.management.NotificationEmitter} : le watcher mémoire du
 * compilateur y caste le {@code MemoryMXBean} puis s'y enregistre — l'appel
 * n'a jamais d'effet sur ART. Les types d'écouteur restent {@code javax.*}
 * (livrés dans le composant par la surface javax du packager).
 */
public interface NotificationEmitter {

    void addNotificationListener(
            javax.management.NotificationListener listener,
            javax.management.NotificationFilter filter,
            Object handback);
}
