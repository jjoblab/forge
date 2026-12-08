package jo.forge.kotlart.compat;

/** Shim de {@code java.lang.management.ThreadInfo} (méthodes citées par le compilateur). */
public interface ThreadInfo {

    String getLockName();

    long getLockOwnerId();

    String getLockOwnerName();

    StackTraceElement[] getStackTrace();

    String getThreadName();

    Thread.State getThreadState();

    boolean isInNative();

    boolean isSuspended();
}
