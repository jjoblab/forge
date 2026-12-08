package jo.forge.kotlart.compat;

/** Shim de {@code java.lang.management.MemoryPoolMXBean} (méthodes citées par le compilateur). */
public interface MemoryPoolMXBean {

    MemoryType getType();

    MemoryUsage getUsage();

    boolean isCollectionUsageThresholdSupported();

    boolean isUsageThresholdSupported();

    void setCollectionUsageThreshold(long threshold);

    void setUsageThreshold(long threshold);
}
