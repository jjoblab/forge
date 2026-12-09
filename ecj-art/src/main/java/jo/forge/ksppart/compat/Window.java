package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.awt.Window} pour ART : une fenêtre sans tête n'a
 * aucun propriétaire.
 */
public class Window extends Container {

    /** Aucune fenêtre propriétaire : la hiérarchie est vide. */
    public Window getOwner() {
        return null;
    }
}
