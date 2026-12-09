package jo.forge.ksppart.compat;

import java.io.Reader;

/**
 * Shim de {@code javax.swing.text.html.parser.ParserDelegator} pour ART :
 * l'entrée de l'analyse HTML du décapage d'IntelliJ.
 *
 * <p><b>Limite assumée</b> (consignée dans la liste de shims) : l'analyse
 * ne lit RIEN — {@code stripHtml} sur l'appareil rend une chaîne vide plutôt
 * qu'un texte décapé. Ce chemin n'est pas celui d'une génération KSP ; un
 * vrai décapeur ne justifierait pas l'embarquement de l'analyseur HTML de
 * Swing.</p>
 */
public class ParserDelegator {

    public ParserDelegator() {
    }

    /** Sans analyse : le document lu est vide, les rappels ne partent pas. */
    public void parse(Reader reader, ParserCallback callback, boolean ignoreCharSet) {
        // sans effet, volontairement : la limite est documentée.
    }
}
