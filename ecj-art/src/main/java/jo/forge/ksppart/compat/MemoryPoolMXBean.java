package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.lang.management.MemoryPoolMXBean} pour ART : le bean
 * d'un pool mémoire — le watcher y pose des seuils (toujours vides : la
 * liste des pools est vide).
 */
public interface MemoryPoolMXBean {

    /** Le type du pool : tas (valeur neutre, jamais lue). */
    MemoryType getType();

    /** L'usage du pool : bornes non supportées (-1). */
    MemoryUsage getUsage();

    /** Seuils non supportés sur ART. */
    boolean isUsageThresholdSupported();

    /** Seuils de collecte non supportés sur ART. */
    boolean isCollectionUsageThresholdSupported();

    /** Sans effet : aucun pool n'est observé. */
    void setUsageThreshold(long threshold);

    /** Sans effet : aucun pool n'est observé. */
    void setCollectionUsageThreshold(long threshold);
}
