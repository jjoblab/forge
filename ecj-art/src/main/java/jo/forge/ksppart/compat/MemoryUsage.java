package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.lang.management.MemoryUsage} pour ART : l'usage d'un
 * pool — la borne maximale est interrogée (pose de seuils).
 */
public final class MemoryUsage {

    private final long max;

    public MemoryUsage(long init, long used, long committed, long max) {
        this.max = max;
    }

    /** Non supporté sur ART : -1. */
    public long getMax() {
        return max;
    }
}
