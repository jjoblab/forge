package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.beans.PropertyChangeSupport} pour ART : le diffuseur
 * de changements de propriétés du document ({@code DocumentImpl}) — sans
 * tête, personne n'écoute, chaque appel reste sans effet.
 */
public class PropertyChangeSupport {

    public PropertyChangeSupport(Object source) {
        // la source n'a pas de rôle : personne n'écoute.
    }

    /** Personne n'écoute : sans effet. */
    public void addPropertyChangeListener(PropertyChangeListener listener) {
        // sans effet, volontairement.
    }

    /** Personne n'écoute : sans effet. */
    public void removePropertyChangeListener(PropertyChangeListener listener) {
        // sans effet, volontairement.
    }

    /** Personne n'écoute : sans effet. */
    public void firePropertyChange(String property, boolean was, boolean now) {
        // sans effet, volontairement.
    }

    /** Personne n'écoute : sans effet. */
    public void firePropertyChange(String property, Object was, Object now) {
        // sans effet, volontairement.
    }
}
