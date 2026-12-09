package jo.forge.ksppart.compat;

/**
 * Shim de {@code javax.swing.text.html.HTML$Tag} pour ART : une balise du
 * décapage HTML ({@code StringUtil$MyHtml2Text} interroge
 * {@code breaksFlow()} et {@code toString()}). Sans analyse réelle, une
 * balise neutre suffit : elle ne coupe jamais le flux.
 */
public class HtmlTag {

    /** Le nom de la balise. */
    private final String name;

    public HtmlTag(String name) {
        this.name = name;
    }

    /** Sans sémantique de flux : neutre. */
    public boolean breaksFlow() {
        return false;
    }

    @Override
    public String toString() {
        return name;
    }
}
