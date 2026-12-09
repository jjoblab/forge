package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.lang.management.CompilationMXBean} pour ART : le bean
 * de compilation — les métriques du frontal lisent le temps total.
 */
public interface CompilationMXBean {

    /** Non supporté sur ART : -1. */
    long getTotalCompilationTime();
}
