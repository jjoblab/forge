package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.lang.management.ThreadMXBean} pour ART : le bean des
 * fils ({@code ThreadDumper}, les métriques du frontal) — mêmes conventions
 * que le shim du compilateur Kotlin : -1 = non supporté, tableaux vides.
 */
public interface ThreadMXBean {

    /** Aucun fil observable : vide. */
    ThreadInfo[] dumpAllThreads(boolean lockedMonitors, boolean lockedSynchronizers);

    /** Aucun identifiant : vide. */
    long[] getAllThreadIds();

    /** Non supporté sur ART : -1. */
    long getCurrentThreadCpuTime();

    /** Non supporté sur ART : -1. */
    long getCurrentThreadUserTime();

    /** Aucun état de fil : vide. */
    ThreadInfo[] getThreadInfo(long[] ids, int maxDepth);

    /** Non supporté sur ART : sans effet. */
    void setThreadCpuTimeEnabled(boolean enabled);
}
