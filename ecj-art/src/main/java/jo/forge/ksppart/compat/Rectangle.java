package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.awt.Rectangle} pour ART : géométrie de quatre entiers
 * (JDOM, JNA, la sérialisation des réglages IntelliJ).
 */
public class Rectangle {

    /** L'abscisse. */
    public int x;

    /** L'ordonnée. */
    public int y;

    /** La largeur. */
    public int width;

    /** La hauteur. */
    public int height;

    public Rectangle(int x, int y, int width, int height) {
        this.x = x;
        this.y = y;
        this.width = width;
        this.height = height;
    }
}
