package jo.forge.ksppart.compat;

/**
 * Shim de {@code javax.swing.text.html.HTMLEditorKit$ParserCallback} pour
 * ART : la base des analyseurs HTML du décapage d'IntelliJ
 * ({@code StringUtil$MyHtml2Text} l'étend). Sans analyse réelle, chaque
 * appel reste sans effet.
 */
public class ParserCallback {

    /** Fin d'analyse : sans effet. */
    public void flush() {
        // sans effet, volontairement.
    }

    /** Texte rencontré : sans effet. */
    public void handleText(char[] text) {
        // sans effet, volontairement.
    }
}
