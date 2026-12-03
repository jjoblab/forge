package jo.forge.engine.gradle;

import java.util.ArrayList;
import java.util.List;

/**
 * Analyseur lexical des scripts Gradle (lot L1) — Groovy DSL et KTS.
 *
 * <p>Jetons produits : identifiants (y compris pointés :
 * {@code tasks.register}, {@code rootProject.name}), chaînes simples
 * ({@code '…'}, {@code "…"}) et triples ({@code '''…'''},
 * {@code """…"""}), nombres, ponctuation ({@code { } ( ) [ ] , ; : =}),
 * fin de fichier. Chaque jeton porte sa LIGNE et sa COLONNE (1-based) — la
 * base des avertissements localisés du rapport (ImportReport).</p>
 *
 * <p>Les commentaires ({@code //} et {@code /* … *&#47;}) sont retirés ici :
 * plus jamais d'avertissement parasite sur du commentaire (constat F-8).
 * Les échappements des chaînes doubles sont décodés ({@code \"} → {@code "}) ;
 * les interpolations {@code ${v}} et {@code $v} restent dans la VALEUR du
 * jeton, brutes — leur résolution est le lot L2, jamais une perte (F-2).
 * L'analyse ne lève JAMAIS : une chaîne non fermée devient un jeton au bout
 * du texte et une entrée du rapport — l'import reste tolérant.</p>
 */
public final class GradleLexer {

    /** Type d'un jeton. */
    public enum TokenType {
        /** Identifiant (lettres, chiffres, souligné, point, $). */
        IDENT,
        /** Chaîne quotée (simple, double, triple) — valeur décodée. */
        STRING,
        /** Nombre littéral. */
        NUMBER,
        /** Ponctuation et opérateurs (un caractère par jeton). */
        PUNCT,
        /** Fin du fichier. */
        EOF
    }

    /**
     * Un jeton.
     *
     * @param type   le type.
     * @param text   le texte brut (quotes incluses pour STRING).
     * @param value  la valeur décodée (identique au texte hors STRING).
     * @param line   ligne (1-based).
     * @param column colonne (1-based).
     */
    public record Token(TokenType type, String text, String value, int line, int column) {
    }

    private GradleLexer() {
    }

    /**
     * Analyse un script en jetons.
     *
     * @param source   le texte du script.
     * @param fileName le nom du fichier (pour le rapport, en cas d'erreur).
     * @param report   le rapport d'import (erreurs lexicales tolérées).
     * @return les jetons, terminés par un jeton {@code EOF}.
     */
    public static List<Token> lex(String source, String fileName, ImportReport report) {
        List<Token> tokens = new ArrayList<>();
        int i = 0;
        int line = 1;
        int column = 1;
        int length = source.length();
        while (i < length) {
            char c = source.charAt(i);
            if (c == '\n') {
                i++;
                line++;
                column = 1;
                continue;
            }
            if (Character.isWhitespace(c)) {
                i++;
                column++;
                continue;
            }
            // Commentaires : retirés avant tout, jamais signalés (F-8).
            if (c == '/' && i + 1 < length && source.charAt(i + 1) == '/') {
                while (i < length && source.charAt(i) != '\n') {
                    i++;
                    column++;
                }
                continue;
            }
            if (c == '/' && i + 1 < length && source.charAt(i + 1) == '*') {
                int startLine = line;
                int startColumn = column;
                i += 2;
                column += 2;
                boolean fermé = false;
                while (i < length) {
                    if (source.charAt(i) == '*' && i + 1 < length
                            && source.charAt(i + 1) == '/') {
                        i += 2;
                        column += 2;
                        fermé = true;
                        break;
                    }
                    if (source.charAt(i) == '\n') {
                        line++;
                        column = 1;
                    } else {
                        column++;
                    }
                    i++;
                }
                if (!fermé) {
                    report.warn(fileName, startLine, startColumn,
                            "commentaire de bloc non fermé — fin de fichier atteinte");
                }
                continue;
            }
            int startLine = line;
            int startColumn = column;
            // Identifiants (y compris pointés) et mots-clés du langage.
            if (Character.isJavaIdentifierStart(c) || c == '_' || c == '$') {
                int start = i;
                while (i < length && (Character.isJavaIdentifierPart(source.charAt(i))
                        || source.charAt(i) == '.')) {
                    i++;
                    column++;
                }
                String text = source.substring(start, i);
                tokens.add(new Token(TokenType.IDENT, text, text, startLine, startColumn));
                continue;
            }
            // Nombres (y compris 1.8) : chiffres et point.
            if (Character.isDigit(c)) {
                int start = i;
                while (i < length && (Character.isDigit(source.charAt(i))
                        || source.charAt(i) == '.')) {
                    i++;
                    column++;
                }
                String text = source.substring(start, i);
                tokens.add(new Token(TokenType.NUMBER, text, text, startLine, startColumn));
                continue;
            }
            // Chaînes : simples, doubles (échappements décodés), triples
            // (multi-lignes). Les interpolations restent brutes dans la valeur.
            if (c == '\'' || c == '"') {
                StringBuilder value = new StringBuilder();
                boolean triple = i + 2 < length && source.charAt(i + 1) == c
                        && source.charAt(i + 2) == c;
                boolean échappements = c == '"';
                i += triple ? 3 : 1;
                column += triple ? 3 : 1;
                boolean fermée = false;
                while (i < length) {
                    char sc = source.charAt(i);
                    if (!triple && sc == '\\' && échappements && i + 1 < length) {
                        value.append(source.charAt(i + 1));
                        i += 2;
                        column += 2;
                        continue;
                    }
                    if (sc == c) {
                        if (!triple) {
                            i++;
                            column++;
                            fermée = true;
                            break;
                        }
                        if (i + 2 < length && source.charAt(i + 1) == c
                                && source.charAt(i + 2) == c) {
                            i += 3;
                            column += 3;
                            fermée = true;
                            break;
                        }
                        value.append(sc);
                        i++;
                        column++;
                        continue;
                    }
                    if (sc == '\n') {
                        if (!triple) {
                            // Une chaîne simple ne survit pas au saut de ligne :
                            // jeton au bout du texte, rapport, l'import continue.
                            break;
                        }
                        line++;
                        column = 1;
                    } else {
                        column++;
                    }
                    value.append(sc);
                    i++;
                }
                if (!fermée) {
                    report.warn(fileName, startLine, startColumn,
                            "chaîne non fermée — jeton au bout du texte");
                }
                String text = c + value.toString() + (fermée ? String.valueOf(c) : "");
                tokens.add(new Token(TokenType.STRING, text, value.toString(),
                        startLine, startColumn));
                continue;
            }
            // Ponctuation : un caractère par jeton.
            tokens.add(new Token(TokenType.PUNCT, String.valueOf(c), String.valueOf(c),
                    startLine, startColumn));
            i++;
            column++;
        }
        tokens.add(new Token(TokenType.EOF, "", "", line, column));
        return tokens;
    }
}
