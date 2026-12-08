package jo.forge.kotlart.compat;

import java.util.Collections;
import java.util.List;

/**
 * Shim de {@code java.lang.management.ManagementFactory} pour ART : mêmes
 * méthodes statiques, valeurs neutres (aucun bean réel n'existe sur ART).
 */
public final class ManagementFactory {

    private ManagementFactory() {
    }

    /** Aucun ramasse-miettes observable : liste vide (métriques GC absentes). */
    public static List<GarbageCollectorMXBean> getGarbageCollectorMXBeans() {
        return Collections.emptyList();
    }

    /** Bean mémoire neutre : l'écoutant de notifications ne reçoit jamais rien. */
    public static MemoryMXBean getMemoryMXBean() {
        return new MemoryMXBeanNeutre();
    }

    /** Aucun pool mémoire observable : liste vide (aucun seuil posé). */
    public static List<MemoryPoolMXBean> getMemoryPoolMXBeans() {
        return Collections.emptyList();
    }

    /** Bean de fils neutre : identifiants vides, temps « non supporté » (-1). */
    public static ThreadMXBean getThreadMXBean() {
        return new ThreadMXBeanNeutre();
    }

    /** Bean de compilation neutre : temps « non supporté » (-1). */
    public static CompilationMXBean getCompilationMXBean() {
        return new CompilationMXBeanNeutre();
    }

    /** Bean mémoire : aucune donnée, écoutant de notifications sans effet. */
    private static final class MemoryMXBeanNeutre implements MemoryMXBean, NotificationEmitter {
        @Override
        public void addNotificationListener(
                javax.management.NotificationListener listener,
                javax.management.NotificationFilter filter,
                Object handback) {
            // jamais de notification sur ART : sans effet, volontairement.
        }
    }

    /** Bean de fils neutre (conventions JDK : -1 = non supporté, tableaux vides). */
    private static final class ThreadMXBeanNeutre implements ThreadMXBean {
        @Override
        public ThreadInfo[] dumpAllThreads(boolean lockedMonitors, boolean lockedSynchronizers) {
            return new ThreadInfo[0];
        }

        @Override
        public long[] getAllThreadIds() {
            return new long[0];
        }

        @Override
        public long getCurrentThreadCpuTime() {
            return -1L;
        }

        @Override
        public long getCurrentThreadUserTime() {
            return -1L;
        }

        @Override
        public ThreadInfo[] getThreadInfo(long[] ids, int maxDepth) {
            return new ThreadInfo[0];
        }

        @Override
        public void setThreadCpuTimeEnabled(boolean enabled) {
            // non supporté sur ART : sans effet.
        }
    }

    /** Bean de compilation neutre. */
    private static final class CompilationMXBeanNeutre implements CompilationMXBean {
        @Override
        public long getTotalCompilationTime() {
            return -1L;
        }
    }
}
