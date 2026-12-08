package jo.forge.kotlart.compat;

/**
 * Shim de {@code java.lang.management.MemoryUsage} : seule {@link #getMax()}
 * est citée par le compilateur (pose de seuils, jamais atteinte : les listes
 * de pools sont vides).
 */
public final class MemoryUsage {

    private final long max;

    public MemoryUsage(long init, long used, long committed, long max) {
        this.max = max;
    }

    public long getMax() {
        return max;
    }
}
