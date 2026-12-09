package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.awt.Dialog} pour ART : une boîte de dialogue sans tête
 * n'est jamais modale et ne s'affiche jamais ({@code LaterInvocator} pose
 * ces questions en parcourant la pile de modalité).
 */
public class Dialog extends Window {

    /** Aucune boîte modale sans tête. */
    public boolean isModal() {
        return false;
    }

    /** Sans tête : l'affichage est sans effet, jamais bloquant. */
    public void setVisible(boolean visible) {
        // sans effet, volontairement.
    }
}
