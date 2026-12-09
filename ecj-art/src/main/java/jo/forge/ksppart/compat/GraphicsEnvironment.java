package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.awt.GraphicsEnvironment} pour ART : la question posée
 * est toujours « est-on sans tête ? » — sur un téléphone, oui. C'est ce
 * constat qui écarte les chemins fenêtres/boîtes de dialogue du frontal.
 */
public final class GraphicsEnvironment {

    private GraphicsEnvironment() {
    }

    /** Sans tête, toujours : le moteur tourne sur l'ART d'un téléphone. */
    public static boolean isHeadless() {
        return true;
    }
}
