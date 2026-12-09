package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.awt.Dimension} pour ART : géométrie de deux entiers
 * (désérialisation des réglages IntelliJ, JDOM).
 */
public class Dimension {

    /** La largeur. */
    public int width;

    /** La hauteur. */
    public int height;

    public Dimension(int width, int height) {
        this.width = width;
        this.height = height;
    }
}
