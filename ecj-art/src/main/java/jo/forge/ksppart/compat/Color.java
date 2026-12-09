package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.awt.Color} pour ART : la valeur RGB seule suffit aux
 * usages constatés du frontal (les registres et la coloration d'IntelliJ
 * lisent et écrivent la forme entière).
 */
public class Color {

    /** La valeur RGB combinée, telle que {@link #getRGB()} la rend. */
    private final int rgb;

    public Color(int rgb) {
        this.rgb = rgb;
    }

    public Color(int red, int green, int blue) {
        this.rgb = (0xFF << 24) | (red << 16) | (green << 8) | blue;
    }

    public Color(int red, int green, int blue, int alpha) {
        this.rgb = (alpha << 24) | (red << 16) | (green << 8) | blue;
    }

    /** La valeur RGB — l'identité du shim. */
    public int getRGB() {
        return rgb;
    }

    @Override
    public int hashCode() {
        return rgb;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Color && ((Color) other).rgb == rgb;
    }
}
