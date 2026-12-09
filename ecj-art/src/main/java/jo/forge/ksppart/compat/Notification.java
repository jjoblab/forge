package jo.forge.ksppart.compat;

/**
 * Shim de {@code javax.management.Notification} pour ART : la notification
 * du watcher mémoire d'IntelliJ ({@code LowMemoryWatcherManager}) — son type
 * est interrogé, aucun n'arrive jamais.
 */
public class Notification {

    /** Le type de la notification. */
    private final String type;

    public Notification(String type) {
        this.type = type == null ? "" : type;
    }

    /** Le type porté (vide par défaut). */
    public String getType() {
        return type;
    }
}
