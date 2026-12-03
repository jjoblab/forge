package jo.forge.engine.gradle;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Analyseur syntaxique TOLÉRANT des scripts Gradle (lot L1) — Groovy DSL et
 * KTS, la même grammaire de lecture.
 *
 * <p>Produit un arbre de nœuds : {@link Block} ({@code nom { … }} ou
 * {@code nom(args) { … }}), {@link Call} ({@code nom args} en Groovy ou
 * {@code nom(args)} — les deux DSL disent la même chose :
 * {@code implementation 'g:a:v'} ≡ {@code implementation("g:a:v")},
 * {@code namespace 'x'} ≡ {@code namespace = "x"}), {@link Assign}
 * ({@code clef = valeur} — y compris {@code val x = "…"} et
 * {@code def y = …}), et {@link Unknown} pour le reste — jamais jeté en
 * silence : chaque construction non comprise reste un nœud LOCALISÉ que le
 * constructeur du modèle signale dans le rapport.</p>
 *
 * <p>Les arguments : chaînes, nombres, identifiants (pointés compris :
 * {@code libs.okhttp}, {@code JavaVersion.VERSION_17}), listes, cartes
 * (littérales {@code [clef: "valeur"]} ou nommées
 * {@code implementation group: 'g', name: 'a', version: 'v'}), et appels
 * imbriqués ({@code implementation(project(":x"))},
 * {@code implementation(platform("g:a:v"))}). L'analyseur n'évalue JAMAIS
 * de code (limite assumée de l'import statique, décision D-24) : les
 * conditions, boucles et plugins maison restent des nœuds — signalés, pas
 * exécutés.</p>
 */
public final class GradleScriptParser {

    /** Un nœud de l'arbre d'un script. */
    public sealed interface Node permits Block, Call, Assign, Unknown {
    }

    /**
     * Un bloc nommé : {@code nom { enfants }} ou {@code nom(args) { enfants }}.
     *
     * @param name     nom du bloc (identifiant, pointé permis).
     * @param args     arguments de l'appel ouvrant (souvent vide).
     * @param children les nœuds enfants, dans l'ordre.
     * @param line     ligne du nom.
     * @param column   colonne du nom.
     */
    public record Block(String name, List<Arg> args, List<Node> children,
                        int line, int column) implements Node {
    }

    /**
     * Un appel : {@code nom(args)} ou sa forme Groovy sans parenthèses
     * {@code nom arg}.
     *
     * @param name   nom de l'appel.
     * @param args   les arguments (souvent un seul, en Groovy).
     * @param line   ligne.
     * @param column colonne.
     */
    public record Call(String name, List<Arg> args, int line, int column) implements Node {
    }

    /**
     * Une affectation : {@code clef = valeur} (KTS et Groovy), y compris la
     * forme locale {@code val x = "…"} / {@code def y = …} — la clef est alors
     * le NOM LOCAL et {@code declaration} porte le mot-clé ({@code val},
     * {@code def}, {@code var}).
     *
     * @param key         la clef (ou le nom local déclaré).
     * @param value       la valeur.
     * @param declaration le mot-clé de déclaration, ou null pour une affectation
     *                    de configuration.
     * @param line        ligne.
     * @param column      colonne.
     */
    public record Assign(String key, Arg value, String declaration, int line, int column)
            implements Node {
    }

    /**
     * Une construction non comprise : conservée LOCALISÉE, jamais jetée —
     * le constructeur du modèle la signale.
     *
     * @param text   le texte du jeton fautif.
     * @param line   ligne.
     * @param column colonne.
     */
    public record Unknown(String text, int line, int column) implements Node {
    }

    /** Un argument ou une valeur. */
    public sealed interface Arg permits StringArg, NumberArg, IdentArg, ListArg, MapArg,
            CallArg {
    }

    /** Une chaîne quotée, valeur décodée (interpolations brutes). */
    public record StringArg(String value, int line, int column) implements Arg {
    }

    /** Un nombre littéral (texte brut conservé : 34, 1.8). */
    public record NumberArg(String raw, int line, int column) implements Arg {
    }

    /** Un identifiant, pointé permis (libs.okhttp, JavaVersion.VERSION_17, true). */
    public record IdentArg(String name, int line, int column) implements Arg {
    }

    /** Une liste littérale [a, b, c]. */
    public record ListArg(List<Arg> items, int line, int column) implements Arg {
    }

    /** Une carte : littérale [clef: valeur] ou arguments nommés (clef: valeur, …). */
    public record MapArg(Map<String, Arg> entries, int line, int column) implements Arg {
    }

    /** Un appel imbriqué en position d'argument : project(":x"), platform("g:a:v"). */
    public record CallArg(String name, List<Arg> args, int line, int column) implements Arg {
    }

    private final List<GradleLexer.Token> tokens;
    private final String fileName;
    private final ImportReport report;
    private int position;

    private GradleScriptParser(List<GradleLexer.Token> tokens, String fileName,
                               ImportReport report) {
        this.tokens = tokens;
        this.fileName = fileName;
        this.report = report;
    }

    /**
     * Analyse un script en arbre de nœuds (tolérant : ne lève jamais).
     *
     * @param source   le texte du script.
     * @param fileName le nom du fichier (rapport).
     * @param report   le rapport d'import.
     * @return les nœuds de haut niveau, dans l'ordre du script.
     */
    public static List<Node> parse(String source, String fileName, ImportReport report) {
        GradleScriptParser parser = new GradleScriptParser(
                GradleLexer.lex(source, fileName, report), fileName, report);
        return parser.parseStatements();
    }

    private List<Node> parseStatements() {
        List<Node> nodes = new ArrayList<>();
        while (!atEnd()) {
            if (peek().type() == GradleLexer.TokenType.PUNCT && peek().text().equals("{")) {
                // Bloc anonyme (closure orpheline) : sauté, LOCALISÉ dans le rapport.
                report.info(fileName, peek().line(), peek().column(),
                        "bloc anonyme « { » inattendu — ignoré");
                advance();
                skipBalancedBraces();
                continue;
            }
            if (peek().type() == GradleLexer.TokenType.PUNCT && peek().text().equals("}")) {
                // Accolade fermante du niveau au-dessus : OBSERVÉE, jamais
                // consommée — c'est son parseNamed qui la prend (expectPunct).
                break;
            }
            Node node = parseStatement();
            if (node != null) {
                nodes.add(node);
            }
        }
        return nodes;
    }

    private Node parseStatement() {
        GradleLexer.Token token = peek();
        if (token.type() == GradleLexer.TokenType.IDENT) {
            return parseNamed();
        }
        if (token.type() == GradleLexer.TokenType.EOF) {
            return null;
        }
        // Invocation suffixe ({ … }(), foo()) ou expression parenthésée :
        // consommée équilibrée, notée au rapport — jamais un orphelin signalé.
        if (token.type() == GradleLexer.TokenType.PUNCT && token.text().equals("(")) {
            advance();
            skipBalancedParens();
            report.info(fileName, token.line(), token.column(),
                    "invocation ou expression parenthésée ignorée (import statique)");
            return null;
        }
        // Tout ce qui commence par une chaîne, un nombre ou une ponctuation :
        // construction non comprise — conservée localisée.
        advance();
        return new Unknown(token.text(), token.line(), token.column());
    }

    /**
     * Une instruction nommée : appel, appel avec bloc, ou affectation —
     * les deux DSL compris : {@code nom arg} ≡ {@code nom(arg)},
     * {@code clef = valeur} ≡ {@code clef valeur}.
     *
     * <p>Règle de ligne Groovy : l'argument SANS parenthèses ne continue
     * que sur la MÊME LIGNE que le nom (un statement complet comme
     * {@code mavenCentral()} ne dévore jamais la ligne suivante) ; une
     * virgule en fin de ligne continue l'instruction (include multi-lignes).
     * KTS/Groovy local : {@code val x = "…"} / {@code def y = …} → Assign.</p>
     */
    private Node parseNamed() {
        GradleLexer.Token nameToken = advance();
        String name = nameToken.value();
        int nameLine = nameToken.line();
        int nameColumn = nameToken.column();
        List<Arg> args = new ArrayList<>();
        boolean hadParens = false;
        if (matchPunct("(")) {
            args.addAll(parseArgs(")"));
            hadParens = true;
        }
        // Chaînage de méthodes : tasks.withType(JavaCompile).configureEach { … }
        // devient UN statement nommé « tasks.withType.configureEach » — les
        // préfixes hors périmètre (tasks., sourceSets., rootProject.) restent
        // silencieux au lieu de produire des orphelins non compris.
        while (peek().text().equals(".") && position + 1 < tokens.size()
                && tokens.get(position + 1).type() == GradleLexer.TokenType.IDENT) {
            advance();
            GradleLexer.Token following = advance();
            name = name + "." + following.value();
            if (matchPunct("(")) {
                args = new ArrayList<>(parseArgs(")"));
                hadParens = true;
            }
        }
        if (matchPunct("{")) {
            List<Node> children = parseStatements();
            expectPunct("}");
            return new Block(name, args, children, nameLine, nameColumn);
        }
        if (matchPunct("=")) {
            return new Assign(name, parseValue(), null, nameLine, nameColumn);
        }
        if (!hadParens && isValueStart(peek()) && peek().line() == nameLine) {
            Arg first = parseValue();
            // Groovy nommé sans parenthèses : apply from: 'x' → carte.
            if (first instanceof IdentArg ident && peek().text().equals(":")
                    && peek().line() == nameLine) {
                advance();
                Map<String, Arg> entries = new LinkedHashMap<>();
                entries.put(ident.name(), parseValue());
                while (matchPunct(",")) {
                    entries.putAll(parseMapEntry());
                }
                return new Call(name, List.of(new MapArg(entries,
                        ident.line(), ident.column())), nameLine, nameColumn);
            }
            // KTS/Groovy local : val x = "…" / def y = … → Assign(nom local).
            if (first instanceof IdentArg ident && peek().text().equals("=")
                    && peek().line() == nameLine) {
                advance();
                return new Assign(ident.name(), parseValue(), name,
                        ident.line(), ident.column());
            }
            args.add(first);
            while (matchPunct(",")) {
                args.add(parseValue());
            }
            // Indexation : extra["clef"] = valeur — l'affectation garde le nom.
            if (matchPunct("=")) {
                return new Assign(name, parseValue(), null, nameLine, nameColumn);
            }
            return new Call(name, args, nameLine, nameColumn);
        }
        return new Call(name, args, nameLine, nameColumn);
    }

    /**
     * Les arguments d'un appel : valeurs séparées par des virgules jusqu'à
     * la ponctuation fermante — les arguments NOMMÉS ({@code clef: valeur}
     * en Groovy, {@code clef = valeur} en KTS) deviennent une carte, comme
     * Gradle le fait.
     */
    private List<Arg> parseArgs(String closing) {
        List<Arg> args = new ArrayList<>();
        Map<String, Arg> named = new LinkedHashMap<>();
        boolean namedMode = false;
        while (!atEnd() && !peek().text().equals(closing)) {
            if (matchPunct(",")) {
                continue;
            }
            if (peek().text().equals(")")) {
                break;
            }
            // Argument nommé : IDENT ':' valeur (Groovy) ou IDENT '=' valeur (KTS).
            if (peek().type() == GradleLexer.TokenType.IDENT
                    && tokens.size() > position + 1
                    && (tokens.get(position + 1).text().equals(":")
                    || tokens.get(position + 1).text().equals("="))) {
                namedMode = true;
                GradleLexer.Token key = advance();
                advance(); // ':' ou '='
                named.put(key.value(), parseValue());
                continue;
            }
            Arg value = parseValue();
            if (namedMode) {
                report.info(fileName, peek().line(), peek().column(),
                        "argument positionnel après des arguments nommés — lu isolément");
            }
            args.add(value);
        }
        expectPunct(closing);
        if (namedMode) {
            List<Arg> mixed = new ArrayList<>();
            if (!named.isEmpty()) {
                mixed.add(new MapArg(named, peek().line(), peek().column()));
            }
            mixed.addAll(args);
            return mixed;
        }
        return args;
    }

    /** Une entrée nommée : {@code clef: valeur} (la clef peut être quotée). */
    private Map<String, Arg> parseMapEntry() {
        Map<String, Arg> entry = new LinkedHashMap<>();
        GradleLexer.Token key = advance();
        expectPunct(":");
        Arg value = parseValue();
        entry.put(key.value(), value);
        return entry;
    }

    /**
     * Une valeur : chaîne, nombre, identifiant, liste ou carte littérale,
     * appel imbriqué entre parenthèses, ou expression parenthésée.
     */
    private Arg parseValue() {
        GradleLexer.Token token = peek();
        switch (token.type()) {
            case STRING -> {
                advance();
                return new StringArg(token.value(), token.line(), token.column());
            }
            case NUMBER -> {
                advance();
                return new NumberArg(token.value(), token.line(), token.column());
            }
            case IDENT -> {
                advance();
                String name = token.value();
                // Appel imbriqué en position d'argument : project(':x'),
                // platform("g:a:v"), files(…), System.getenv(…).
                if (peek().text().equals("(") && peek().line() == token.line()) {
                    advance();
                    List<Arg> inner = parseArgs(")");
                    // mapOf("clé" to "valeur") — L'idiome carte du KTS : la
                    // paire (clé to valeur) devient une entrée de carte, comme
                    // le littéral Groovy [clé: valeur].
                    if (name.equals("mapOf")) {
                        Arg carte = carteKts(inner, token);
                        if (carte != null) {
                            return chainValue(carte);
                        }
                    }
                    return chainValue(new CallArg(name, inner,
                            token.line(), token.column()));
                }
                // Identifiant chaîné : layout.buildDirectory.dir.
                while (peek().text().equals(".") && position + 1 < tokens.size()
                        && tokens.get(position + 1).type() == GradleLexer.TokenType.IDENT
                        && peek().line() == token.line()) {
                    advance();
                    GradleLexer.Token following = advance();
                    name = name + "." + following.value();
                }
                return new IdentArg(name, token.line(), token.column());
            }
            case PUNCT -> {
                if (token.text().equals("[")) {
                    return chainValue(parseListOrMap());
                }
                if (token.text().equals("(")) {
                    // Expression parenthésée : la valeur interne seule.
                    advance();
                    Arg inner = parseValue();
                    expectPunct(")");
                    return chainValue(inner);
                }
                if (token.text().equals("{")) {
                    // Closure en position de valeur : le corps est hors
                    // périmètre, consommé équilibré, jamais évalué.
                    advance();
                    skipBalancedBraces();
                    report.info(fileName, token.line(), token.column(),
                            "closure ignorée (import statique)");
                    return new IdentArg("{ … }", token.line(), token.column());
                }
            }
            default -> {
            }
        }
        advance();
        report.info(fileName, token.line(), token.column(),
                "valeur non comprise, ignorée : " + token.text());
        return new IdentArg(token.text(), token.line(), token.column());
    }

    /**
     * Chaînage générique après une valeur : {@code configurations.x.find { }},
     * {@code dir('x').get().asFile}, {@code [...].collect { }} — chaque
     * « .méthode(args) » étend la valeur ; une closure d'argument est
     * consommée équilibrée (jamais évaluée). Sans ce chaînage, un script réel
     * se désynchronise et le reste du fichier devient orphelin.
     */
    private Arg chainValue(Arg base) {
        while (peek().type() == GradleLexer.TokenType.PUNCT
                && peek().text().equals(".")
                && position + 1 < tokens.size()
                && tokens.get(position + 1).type() == GradleLexer.TokenType.IDENT) {
            advance(); // le point
            GradleLexer.Token method = advance();
            List<Arg> received = List.of();
            if (matchPunct("(")) {
                received = parseArgs(")");
            }
            if (matchPunct("{")) {
                report.info(fileName, method.line(), method.column(),
                        "closure d'argument ignorée (import statique)");
                skipBalancedBraces();
            }
            base = new CallArg(method.value(), received, method.line(), method.column());
        }
        return base;
    }

    /**
     * mapOf(k to v, …) : les triplets (clé, to, valeur) deviennent une carte —
     * sinon null (pas une carte mapOf, appel imbriqué ordinaire).
     */
    private Arg carteKts(List<Arg> triplets, GradleLexer.Token token) {
        if (triplets.size() < 3 || triplets.size() % 3 != 0) {
            return null;
        }
        Map<String, Arg> entries = new LinkedHashMap<>();
        for (int i = 0; i < triplets.size(); i += 3) {
            if (!(triplets.get(i + 1) instanceof IdentArg separator)
                    || !"to".equals(separator.name())) {
                return null;
            }
            Arg key = triplets.get(i);
            String nameKey = key instanceof StringArg s ? s.value()
                    : key instanceof IdentArg id ? id.name() : null;
            if (nameKey == null) {
                return null;
            }
            entries.put(nameKey, triplets.get(i + 2));
        }
        return new MapArg(entries, token.line(), token.column());
    }

    /** Une liste littérale [a, b] ou une carte littérale [clef: valeur]. */
    private Arg parseListOrMap() {
        GradleLexer.Token opening = advance();
        if (peek().text().equals("]")) {
            advance();
            return new ListArg(List.of(), opening.line(), opening.column());
        }
        boolean mapMode = (peek().type() == GradleLexer.TokenType.IDENT
                || peek().type() == GradleLexer.TokenType.STRING)
                && tokens.size() > position + 1
                && tokens.get(position + 1).text().equals(":");
        if (!mapMode) {
            List<Arg> items = new ArrayList<>();
            while (!atEnd() && !peek().text().equals("]")) {
                if (matchPunct(",")) {
                    continue;
                }
                items.add(parseValue());
            }
            expectPunct("]");
            return new ListArg(items, opening.line(), opening.column());
        }
        Map<String, Arg> entries = new LinkedHashMap<>();
        while (!atEnd() && !peek().text().equals("]")) {
            if (matchPunct(",")) {
                continue;
            }
            entries.putAll(parseMapEntry());
        }
        expectPunct("]");
        return new MapArg(entries, opening.line(), opening.column());
    }

    private boolean isValueStart(GradleLexer.Token token) {
        return token.type() == GradleLexer.TokenType.STRING
                || token.type() == GradleLexer.TokenType.NUMBER
                || token.type() == GradleLexer.TokenType.IDENT
                || (token.type() == GradleLexer.TokenType.PUNCT
                && (token.text().equals("[") || token.text().equals("(")));
    }

    /** Consomme des parenthèses équilibrées (le contenu est ignoré). */
    private void skipBalancedParens() {
        int depth = 1;
        while (depth > 0 && !atEnd()) {
            GradleLexer.Token token = advance();
            if (token.type() == GradleLexer.TokenType.PUNCT) {
                if (token.text().equals("(")) {
                    depth++;
                } else if (token.text().equals(")")) {
                    depth--;
                }
            }
        }
    }

    /** Consomme des accolades équilibrées (le contenu est ignoré). */
    private void skipBalancedBraces() {
        int depth = 1;
        while (depth > 0 && !atEnd()) {
            GradleLexer.Token token = advance();
            if (token.type() == GradleLexer.TokenType.PUNCT) {
                if (token.text().equals("{")) {
                    depth++;
                } else if (token.text().equals("}")) {
                    depth--;
                }
            }
        }
    }

    private boolean atEnd() {
        return peek().type() == GradleLexer.TokenType.EOF;
    }

    private GradleLexer.Token peek() {
        return tokens.get(position);
    }

    private GradleLexer.Token advance() {
        GradleLexer.Token token = tokens.get(position);
        if (token.type() != GradleLexer.TokenType.EOF) {
            position++;
        }
        return token;
    }

    private boolean matchPunct(String punct) {
        if (peek().type() == GradleLexer.TokenType.PUNCT && peek().text().equals(punct)) {
            advance();
            return true;
        }
        return false;
    }

    private void expectPunct(String punct) {
        if (!matchPunct(punct) && !atEnd()) {
            GradleLexer.Token token = peek();
            report.info(fileName, token.line(), token.column(),
                    "« " + punct + " » attendu, trouvé « " + token.text() + " »");
        }
    }
}
