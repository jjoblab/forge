package jo.forge.kotlart.compat;

/** Shim de {@code java.lang.management.CompilationMXBean} (méthode citée par le compilateur). */
public interface CompilationMXBean {

    long getTotalCompilationTime();
}
