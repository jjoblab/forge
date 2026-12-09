package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.awt.HeadlessException} pour ART : l'exception d'un
 * environnement sans tête (JNA la déclare) — même parent que la vraie
 * ({@code IllegalStateException}).
 */
public class HeadlessException extends IllegalStateException {

    public HeadlessException(String message) {
        super(message);
    }
}
