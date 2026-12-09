package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.lang.management.GarbageCollectorMXBean} pour ART : le
 * bean d'un ramasse-miettes — les métriques du frontal
 * ({@code PerformanceManager}) lisent compte, durée et nom.
 */
public interface GarbageCollectorMXBean {

    /** Non supporté sur ART : -1. */
    long getCollectionCount();

    /** Non supporté sur ART : -1. */
    long getCollectionTime();

    /** Aucun ramasse-miettes observable : vide. */
    String getName();
}
