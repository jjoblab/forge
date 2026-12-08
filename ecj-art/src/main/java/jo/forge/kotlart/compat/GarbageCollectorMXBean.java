package jo.forge.kotlart.compat;

/** Shim de {@code java.lang.management.GarbageCollectorMXBean} (méthodes citées par le compilateur). */
public interface GarbageCollectorMXBean {

    String getName();

    long getCollectionCount();

    long getCollectionTime();
}
