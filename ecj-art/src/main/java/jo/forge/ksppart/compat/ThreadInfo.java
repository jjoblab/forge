package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.lang.management.ThreadInfo} pour ART : l'état d'un fil
 * ({@code ThreadDumper} du frontal) — les vidages sont vides, les méthodes
 * restent neutres pour la liaison.
 */
public final class ThreadInfo {

    /** Aucun nom : null. */
    public String getThreadName() {
        return null;
    }

    /** L'état par défaut d'un fil inconnu : nouveau. */
    public Thread.State getThreadState() {
        return Thread.State.NEW;
    }

    /** Aucun verrou : null. */
    public String getLockName() {
        return null;
    }

    /** Aucun propriétaire : -1. */
    public long getLockOwnerId() {
        return -1L;
    }

    /** Aucun propriétaire : null. */
    public String getLockOwnerName() {
        return null;
    }

    /** Aucune pile : vide. */
    public StackTraceElement[] getStackTrace() {
        return new StackTraceElement[0];
    }

    /** Faux : aucun fil observé. */
    public boolean isInNative() {
        return false;
    }

    /** Faux : aucun fil observé. */
    public boolean isSuspended() {
        return false;
    }
}
