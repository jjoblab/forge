package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.lang.management.MemoryMXBean} pour ART : le bean
 * mémoire que le watcher d'IntelliJ écoute — muet, écoutable sans effet.
 */
public interface MemoryMXBean extends NotificationEmitter {
}
