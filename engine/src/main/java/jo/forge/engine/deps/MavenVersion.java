package jo.forge.engine.deps;

/**
 * Ordre de versions aligné sur la sémantique Maven (ComparableVersion), testé sur la
 * suite des cas connus.
 *
 * <p>Règles : découpage en jetons numériques et qualificatifs (séparateurs
 * {@code . - _ +}) ; un numéro présent domine un qualificatif ({@code 1.0.1 >
 * 1.0.1-rc}) ; un jeton ABSENT vaut 0 face à un numéro ({@code 1.0 == 1.0.0}) et
 * le qualificatif vide face à un qualificatif ({@code 1.0-rc < 1.0 < 1.0-sp <
 * 1.0-xyz}) ; les alias se ramènent à leur forme canonique ({@code a ≡ alpha},
 * {@code b ≡ beta}, {@code m ≡ milestone}, {@code cr ≡ rc},
 * {@code ga/final/release ≡ publication}) ; les qualificatifs connus suivent
 * l'ordre Maven {@code alpha < beta < milestone < rc < snapshot < (publication) < sp}
 * et un qualificatif INCONNU se classe après la publication (bizarrerie Maven
 * assumée), entre lui-même par ordre lexicographique.</p>
 *
 * <p>Écart avec le moteur de référence assumé et voulu : son comparateur diverge de
 * Maven sur plusieurs de ces cas (voir le registre des références, entrée du
 * résolveur) ; le nôtre vise la compatibilité Maven, car c'est ce que les POM du
 * monde réel supposent.</p>
 */
public final class MavenVersion implements java.util.Comparator<String> {

    /** Instance partagée. */
    public static final MavenVersion INSTANCE = new MavenVersion();

    private MavenVersion() {
    }

    /**
     * Compare deux versions.
     *
     * @param a première version.
     * @param b seconde version.
     * @return négatif, zéro ou positif selon l'ordre.
     */
    @Override
    public int compare(String a, String b) {
        Token[] ta = cut(a);
        Token[] tb = cut(b);
        int n = Math.max(ta.length, tb.length);
        for (int i = 0; i < n; i++) {
            Token x = i < ta.length ? ta[i] : null;
            Token y = i < tb.length ? tb[i] : null;
            int c = compare(x, y);
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }

    /**
     * Compare deux jetons, dont l'un peut être ABSENT (liste épuisée) : l'absent
     * vaut 0 face à un nombre, le qualificatif vide face à un qualificatif.
     */
    private static int compare(Token a, Token b) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            if (b instanceof Count count) {
                return Long.compare(0, count.value());
            }
            return Qualifier.EMPTY.compareTo((Qualifier) b);
        }
        if (b == null) {
            if (a instanceof Count count) {
                return Long.compare(count.value(), 0);
            }
            return ((Qualifier) a).compareTo(Qualifier.EMPTY);
        }
        return a.compareTo(b);
    }

    /**
     * La plus récente d'un ensemble de versions.
     *
     * @param versions les versions candidates.
     * @return la plus récente, ou {@code null} si vide.
     */
    public static String plusRecent(java.util.Collection<String> versions) {
        String best = null;
        for (String version : versions) {
            if (best == null || INSTANCE.compare(version, best) > 0) {
                best = version;
            }
        }
        return best;
    }

    /** Un jeton de version : nombre ou qualificatif. */
    private sealed interface Token permits Count, Qualifier {

        int compareTo(Token other);
    }

    /** Jeton numérique. */
    private record Count(long value) implements Token {

        @Override
        public int compareTo(Token other) {
            if (other instanceof Count count) {
                return Long.compare(value, count.value);
            }
            return 1; // un nombre domine un qualificatif : 1.0 > 1.0-rc
        }
    }

    /** Jeton qualificatif (alpha, rc, sp, xyz…). */
    private record Qualifier(String text) implements Token {

        /** Le qualificatif vide (valeur d'un jeton absent face à un qualificatif). */
        static final Qualifier EMPTY = new Qualifier("");

        @Override
        public int compareTo(Token other) {
            if (other instanceof Count) {
                return -1;
            }
            Qualifier otherQual = (Qualifier) other;
            int ra = rank(canonical(text));
            int rb = rank(canonical(otherQual.text));
            if (ra != rb) {
                return Integer.compare(ra, rb);
            }
            return canonical(text).compareTo(canonical(otherQual.text));
        }

        /** Alias Maven ramenés à leur forme canonique. */
        private static String canonical(String text) {
            return switch (text.toLowerCase(java.util.Locale.ROOT)) {
                case "a" -> "alpha";
                case "b" -> "beta";
                case "m" -> "milestone";
                case "cr" -> "rc";
                case "ga", "final", "release" -> "";
                default -> text.toLowerCase(java.util.Locale.ROOT);
            };
        }

        /** Rang Maven d'un qualificatif canonique ; l'inconnu après la publication. */
        private static int rank(String canonical) {
            return switch (canonical) {
                case "alpha" -> 0;
                case "beta" -> 1;
                case "milestone" -> 2;
                case "rc" -> 3;
                case "snapshot" -> 4;
                case "" -> 5;
                case "sp" -> 6;
                default -> 7;
            };
        }
    }

    /**
     * Découpe une version en jetons (nombres et qualificatifs alternés).
     */
    private static Token[] cut(String version) {
        java.util.List<Token> tokens = new java.util.ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        Boolean digits = null;
        int length = version.length();
        for (int i = 0; i < length; i++) {
            char character = version.charAt(i);
            if (character == '.' || character == '-' || character == '_'
                    || character == '+') {
                clear(buffer, digits, tokens);
                digits = null;
            } else if (Character.isDigit(character)) {
                if (Boolean.FALSE.equals(digits)) {
                    clear(buffer, digits, tokens);
                }
                buffer.append(character);
                digits = true;
            } else {
                if (Boolean.TRUE.equals(digits)) {
                    clear(buffer, digits, tokens);
                }
                buffer.append(character);
                digits = false;
            }
        }
        clear(buffer, digits, tokens);
        return tokens.toArray(new Token[0]);
    }

    /** Vide le tampon dans les jetons selon son type. */
    private static void clear(StringBuilder buffer, Boolean digits,
                              java.util.List<Token> tokens) {
        if (buffer.isEmpty()) {
            return;
        }
        String text = buffer.toString();
        if (Boolean.TRUE.equals(digits)) {
            try {
                tokens.add(new Count(Long.parseLong(text)));
            } catch (NumberFormatException tooLarge) {
                tokens.add(new Qualifier(text));
            }
        } else {
            tokens.add(new Qualifier(text));
        }
        buffer.setLength(0);
    }
}
