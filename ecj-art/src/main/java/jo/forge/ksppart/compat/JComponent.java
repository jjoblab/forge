package jo.forge.ksppart.compat;

/**
 * Shim de {@code javax.swing.JComponent} pour ART : un composant Swing sans
 * tête — les services d'accessibilité d'IntelliX le désactivent
 * ({@code DumbService.makeDumbAware}, {@code setEnabled(false)}), sans effet.
 */
public class JComponent extends Container {

    /** Sans tête : activer/désactiver est sans effet. */
    public void setEnabled(boolean enabled) {
        // sans effet, volontairement.
    }
}
