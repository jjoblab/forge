package jo.forge.ksppart.compat;

/**
 * Shim de {@code javax.swing.Icon} pour ART : l'icône d'une interface qui
 * n'existe pas — la plateforme IntelliJ la référence dans ses types de
 * retour (toujours {@code null} sans tête) ; la peinture n'y a aucun sens.
 */
public interface Icon {

    /** Largeur nulle : rien à peindre. */
    int getIconWidth();

    /** Hauteur nulle : rien à peindre. */
    int getIconHeight();
}
