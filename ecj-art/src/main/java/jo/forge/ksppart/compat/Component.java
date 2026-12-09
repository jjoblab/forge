package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.awt.Component} pour ART : un composant sans tête n'est
 * ni affiché, ni léger, ni hiérarchique — les valeurs neutres de la
 * plateforme IntelliJ headless.
 */
public class Component {

    /** Aucun composant affichable sans tête. */
    public boolean isDisplayable() {
        return false;
    }

    /** Aucun composant léger sans tête. */
    public boolean isLightweight() {
        return false;
    }

    /** Aucun composant visible sans tête. */
    public boolean isVisible() {
        return false;
    }

    /** Aucun parent : la hiérarchie est vide. */
    public Container getParent() {
        return null;
    }

    /** Le nom par défaut d'un composant sans nom posé : null. */
    public String getName() {
        return null;
    }
}
