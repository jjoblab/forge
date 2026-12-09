package jo.forge.ksppart.compat;

/**
 * Shim de {@code javax.swing.JFrame} pour ART : une fenêtre Swing sans tête
 * — référencée par la pile de modalité ({@code LaterInvocator}), jamais
 * affichée.
 */
public class JFrame extends Window {
}
