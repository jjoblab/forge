package jo.forge.engine.diag;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rédaction des secrets dans les messages qui traversent le canal de contrôle
 * (décision D-09) : aucun secret ne doit apparaître dans un journal, un diagnostic
 * ou une trace.
 *
 * <p>Motifs couverts : affectations étiquetées {@code password=…} /
 * {@code storePassword=…} / {@code token: …} / {@code *_secret=…} (l'étiquette
 * CONTIENT un mot-clé de secret — les composés comme {@code storePassword},
 * {@code keyPassword} ou {@code access_token} sont couverts ; le séparateur
 * {@code =} ou {@code :} est conservé, AUCUN caractère de la valeur ne l'est),
 * jetons {@code Bearer …}, longues chaînes hexadécimales ou base64 étiquetées
 * comme clé/jeton, et identifiants intégrés aux URL
 * ({@code https://utilisateur:motdepasse@hôte/…} devient
 * {@code https://[rédigé]@hôte/…}). Les valeurs quotées ("…" / '…') sont rédigées
 * en conservant leurs quotes : un message JSON reste un JSON valide. La rédaction
 * se fait au point de sortie du moteur : les messages d'outils sont nettoyés AVANT
 * d'atteindre la coquille ou le disque (trace).</p>
 *
 * <p>Limite assumée (consignée) : la détection est heuristique — un secret porté par
 * un message sans mot étiqueteur passe. La règle forte reste « ne jamais mettre de
 * secret dans une commande d'outil » (le signeur de production exigera un magasin
 * hors journal).</p>
 */
public final class SecretRedactor {

    /** Marque substituée aux secrets. */
    public static final String MARQUE = "[rédigé]";

    /**
     * Mots-clés de secret qu'une étiquette d'affectation peut contenir (casse
     * indifférente, français et anglais usuels). La forme « clé secrète » est
     * couverte à part : une étiquette À MOT CLÉ seul ({@code clé}, {@code cle})
     * doit rester un mot entier pour ne pas rédiger des mots ordinaires qui la
     * contiennent.
     */
    private static final String LABEL_KEYWORDS =
            "password|passwd|passphrase|mot[_-]?de[_-]?passe|secret|secr[eè]te|"
                    + "token|jeton|api[_-]?key";

    /**
     * Affectations étiquetées : l'étiquette (groupe 1) contient un mot-clé de
     * secret ou est la forme « clé secrète », le séparateur (groupe 2) est
     * conservé tel quel, la valeur (groupe 3) — quotée ou nue — est intégralement
     * remplacée par la marque.
     */
    private static final Pattern ASSIGNMENT = Pattern.compile(
            "(?i)(\\S*(?:" + LABEL_KEYWORDS + ")\\S*"
                    + "|\\bcl[ée]{1,2}(?:[_ -]secr[eè]te)?)"
                    + "(\\s*[=:]\\s*)"
                    + "(\"[^\"]*\"|'[^']*'|[^\\s,;)\\]}]+)");

    /** Jetons Bearer des en-têtes HTTP (l'étiquette Bearer et l'espace sont conservés). */
    private static final Pattern BEARER = Pattern.compile(
            "(?i)\\b(bearer)(\\s+)(\"[^\"]*\"|'[^']*'|[^\\s,;)\\]}]+)");

    /** Longues valeurs hexadécimales ou base64 après un mot de secret. */
    private static final Pattern LONG_VALUE = Pattern.compile(
            "(?i)\\b(secret|secr[eè]te|token|jeton|cl[ée]{1,2})(\\s+)(\\S{24,})");

    /**
     * Identifiants intégrés à une URL : {@code schéma://utilisateur:motdepasse@}
     * — l'utilisateur ET le mot de passe sont rédigés (aucun caractère révélé),
     * le schéma et l'arobase restent pour que l'URL demeure lisible.
     */
    private static final Pattern URL_CREDENTIALS = Pattern.compile(
            "(?i)(\\b[a-z][a-z0-9+.-]*://)([^\\s/:@\"']+):([^\\s/@\"']+)(@)");

    private SecretRedactor() {
    }

    /**
     * Rédige les secrets d'un message.
     *
     * @param message le message d'origine (jamais nul).
     * @return le message nettoyé (étiquettes et séparateurs conservés, valeurs
     *         intégralement remplacées par la marque).
     */
    public static String rédiger(String message) {
        String result = replaceLabeled(ASSIGNMENT, message);
        result = replaceLabeled(BEARER, result);
        result = replaceLabeled(LONG_VALUE, result);
        return replaceUrlCredentials(result);
    }

    /**
     * Applique un motif « étiquette + séparateur + valeur » : l'étiquette
     * (groupe 1) et le séparateur (groupe 2) sont conservés tels quels, la
     * valeur (groupe 3) est remplacée par la marque — en reprenant ses quotes
     * si elle en avait (un JSON nettoyé reste un JSON).
     */
    private static String replaceLabeled(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String replacement = Matcher.quoteReplacement(
                    matcher.group(1) + matcher.group(2)
                            + redactedValue(matcher.group(3)));
            matcher.appendReplacement(result, replacement);
        }
        matcher.appendTail(result);
        return result.toString();
    }

    /**
     * La marque prend la forme de la valeur remplacée : entre double quotes,
     * entre quotes simples, ou nue.
     */
    private static String redactedValue(String value) {
        if (value.length() >= 2 && value.charAt(0) == '"'
                && value.charAt(value.length() - 1) == '"') {
            return "\"" + MARQUE + "\"";
        }
        if (value.length() >= 2 && value.charAt(0) == '\''
                && value.charAt(value.length() - 1) == '\'') {
            return "'" + MARQUE + "'";
        }
        return MARQUE;
    }

    /**
     * Réduit {@code schéma://utilisateur:motdepasse@} à
     * {@code schéma://[rédigé]@} — le reste de l'URL est conservé.
     */
    private static String replaceUrlCredentials(String text) {
        Matcher matcher = URL_CREDENTIALS.matcher(text);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(result, Matcher.quoteReplacement(
                    matcher.group(1) + MARQUE + matcher.group(4)));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    /**
     * Liste des familles de motifs couvertes (documentation et tests).
     *
     * @return les noms des familles.
     */
    public static List<String> familles() {
        return List.of("affectation", "porteur", "valeur-longue", "url-identifiants");
    }
}
