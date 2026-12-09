package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.beans.PropertyChangeListener} pour ART : l'écouteur de
 * changements de propriétés ({@code DocumentImpl}) — aucune notification ne
 * part sans tête, l'interface reste un marqueur.
 */
public interface PropertyChangeListener {
}
