package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.awt.Point} pour ART : géométrie de deux entiers
 * (désérialisation des réglages IntelliJ, JDOM).
 */
public class Point {

    /** L'abscisse. */
    public int x;

    /** L'ordonnée. */
    public int y;

    public Point(int x, int y) {
        this.x = x;
        this.y = y;
    }
}
