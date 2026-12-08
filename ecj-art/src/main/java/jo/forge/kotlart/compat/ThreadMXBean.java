package jo.forge.kotlart.compat;

/** Shim de {@code java.lang.management.ThreadMXBean} (méthodes citées par le compilateur). */
public interface ThreadMXBean {

    ThreadInfo[] dumpAllThreads(boolean lockedMonitors, boolean lockedSynchronizers);

    long[] getAllThreadIds();

    long getCurrentThreadCpuTime();

    long getCurrentThreadUserTime();

    ThreadInfo[] getThreadInfo(long[] ids, int maxDepth);

    void setThreadCpuTimeEnabled(boolean enabled);
}
