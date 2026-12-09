package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.lang.management.ManagementFactory} pour ART : mêmes
 * méthodes statiques que le shim du compilateur Kotlin
 * ({@code jo.forge.kotlart.compat}), MAIS sans AUCUNE référence
 * {@code javax.*} — le composant KSP n'a pas de surface javax, tout doit
 * vivre dans ce paquet (valeurs neutres : aucun bean réel n'existe sur ART).
 */
public final class ManagementFactory {

    private ManagementFactory() {
    }

    /** Aucun ramasse-miettes observable : liste vide. */
    public static java.util.List<GarbageCollectorMXBean> getGarbageCollectorMXBeans() {
        return java.util.Collections.emptyList();
    }

    /** Bean mémoire neutre : l'écoute de notifications reste muet. */
    public static MemoryMXBean getMemoryMXBean() {
        return new MemoryMXBeanNeutre();
    }

    /** Aucun pool mémoire observable : liste vide (aucun seuil posé). */
    public static java.util.List<MemoryPoolMXBean> getMemoryPoolMXBeans() {
        return java.util.Collections.emptyList();
    }

    /** Bean de fils neutre : identifiants vides, temps non supportés (-1). */
    public static ThreadMXBean getThreadMXBean() {
        return new ThreadMXBeanNeutre();
    }

    /** Bean de compilation neutre : temps non supporté (-1). */
    public static CompilationMXBean getCompilationMXBean() {
        return new CompilationMXBeanNeutre();
    }

    /** Bean mémoire muet. */
    private static final class MemoryMXBeanNeutre
            implements MemoryMXBean, NotificationEmitter {
        @Override
        public void addNotificationListener(NotificationListener listener,
                                             NotificationFilter filter,
                                             Object handback) {
            // jamais de notification sur ART : sans effet.
        }

        @Override
        public void removeNotificationListener(NotificationListener listener) {
            // sans effet.
        }
    }

    /** Bean de fils neutre (conventions JDK : -1 = non supporté). */
    private static final class ThreadMXBeanNeutre implements ThreadMXBean {
        @Override
        public ThreadInfo[] dumpAllThreads(boolean lockedMonitors,
                                            boolean lockedSynchronizers) {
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
