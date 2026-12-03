package jo.forge.engine;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Audit des REGEX du moteur contre la sémantique d'ICU (correctif v0.2.19).
 *
 * <p><b>Constat à l'origine</b> (rapport appareil v0.2.18, régression) :
 * {@code FusionManifestes} compilait {@code "\$\{([^}]+)}"} — l'accolade
 * fermante finale NON ÉCHAPPÉE. Les tests JVM passaient : OpenJDK tient
 * l'accolade orpheline hors classe pour un LITTÉRAL. Mais ART compile ses
 * expressions rationnelles par ICU NATIF
 * ({@code PatternNative.create} — la façade {@code java.util.regex} d'Android
 * délègue la compilation à ICU4C), et ICU la REFUSE : dans sa table d'états
 * (regexcst.txt), l'état {@code term} n'a aucune transition pour une accolade
 * fermante isolée — l'ensemble des caractères littéraux est le COMPLÉMENT de
 * {@code *?+[()&#123;&#125;^$|&#92;.} (regexst.cpp) — et l'accolade retombe dans
 * {@code default → errorDeath doRuleError} ({@code U_REGEX_RULE_SYNTAX}).
 * Résultat sur appareil : {@code PatternSyntaxException} dans l'initialiseur
 * statique, donc {@code ExceptionInInitializerError} au premier chargement de
 * la classe — {@code processResources} mourait sans un mot après « ressources
 * compilées », sur les trois exemples.</p>
 *
 * <p><b>La garde</b> : les regex du code qui s'exécute sur l'appareil
 * (mêmes unités que {@link SurfaceArtTest} — le composant engine-core) sont
 * extraites de leurs LITTÉRAUX Java et vérifiées : hors classe de caractères,
 * toute accolade doit être échappée ou former un quantificateur valide
 * {@code \{n\}}, {@code \{n,\}}, {@code \{n,m\}} (acceptés par ICU). La même
 * famille de divergence (JVM de bureau tolérante, ART/ICU strict) que StAX
 * (v0.2.13), ProcessHandle (v0.2.15) et disallow-doctype-decl (v0.2.17) —
 * mais celle-ci est ATTRAPABLE sur JVM, alors elle est attrapée.</p>
 *
 * <p><b>Limites assumées</b> : seules les regex LITTÉRALES sont auditées (une
 * regex construite à l'exécution est construite par du code audité) ; le
 * petit scanneur de classes ({@code [}…{@code ]}) ne connaît pas les classes
 * POSIX imbriquées — aucune regex du moteur n'en utilise. Les AUTRES écarts
 * connus d'ICU (intersections {@code &&} des classes, réflexion arrière de
 * longueur variable…) restent hors garde : ils exigeraient un vrai compileur
 * ICU sur JVM ; la règle des accolades couvre la divergence constatée.</p>
 */
class SurfaceRegexIcuTest {

    /** Les quatre modules du composant engine-core (même périmètre que SurfaceArtTest). */
    private static final List<String> MODULES = List.of(
            "engine", "api", "json", "client");

    /** Plancher de sites audités : si le scanneur ne trouve plus rien, la garde doit crier. */
    /**
     * Lot L1 : l'import Gradle a perdu ses regex (l'analyseur lexical et
     * syntaxique les remplacent) — le plancher suit le nombre de sites
     * RÉELS, il n'est qu'une garde contre un remaniement qui casserait le
     * scanneur (plus bas que 8 : inquiétant, plus haut : rien à corriger).
     */
    private static final int SITES_MINIMAUX = 8;

    @Test
    void RegexOfEngineAreCompatiblesIcu() throws IOException {
        Path root = rootRepository();
        List<String> missing = new ArrayList<>();
        int sites = 0;
        for (String module : MODULES) {
            Path sources = root.resolve(module).resolve("src/main/java");
            if (!Files.isDirectory(sources)) {
                missing.add(module + " : " + sources + " introuvable");
                continue;
            }
            try (Stream<Path> walk = Files.walk(sources)) {
                for (Path file : walk
                        .filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".java"))
                        .sorted().toList()) {
                    sites += audit(root, file, missing);
                }
            }
        }
        assertTrue(missing.isEmpty(), () -> String.join("\n", missing));
        assertTrue(sites >= SITES_MINIMAUX,
                "Le scanneur n'a trouvé que " + sites + " site(s) Pattern.compile — "
                        + "la garde est probablement cassée par un remaniement "
                        + "(seuil plancher " + SITES_MINIMAUX + ")");
    }

    /**
     * Audite un fichier source : chaque appel {@code Pattern.compile("…")}
     * dont l'argument est un littéral (ou une concaténation de littéraux)
     * donne une regex décodée, vérifiée contre la règle des accolades.
     *
     * @return le nombre de sites à argument littéral rencontrés.
     */
    private static int audit(Path root, Path file, List<String> missing)
            throws IOException {
        String text = Files.readString(file);
        int sites = 0;
        int position = 0;
        while (true) {
            int call = text.indexOf("Pattern.compile", position);
            if (call < 0) {
                return sites;
            }
            position = call + "Pattern.compile".length();
            int parenthesis = text.indexOf('(', position);
            if (parenthesis < 0) {
                return sites;
            }
            int start = firstCharacter(text, parenthesis + 1);
            if (text.charAt(start) != '"') {
                continue; // Argument dynamique (variable, constante externe) : non auditable.
            }
            String regex = literalsConcatenated(text, start);
            if (regex == null) {
                continue; // Bloc de texte ou autre forme exotique : non auditable.
            }
            sites++;
            String provenance = root.relativize(file).toString();
            for (String problem : accoladesICU(regex)) {
                missing.add(provenance + " — " + problem);
            }
        }
    }

    /**
     * La règle ICU : hors classe de caractères, une accolade non échappée
     * doit former un quantificateur valide — l'accolade FERMANTE seule n'a
     * AUCUN état qui l'accepte (elle n'est jamais un littéral hors classe).
     *
     * @return la liste des problèmes (vide = compatible ICU).
     */
    static List<String> accoladesICU(String regex) {
        List<String> problems = new ArrayList<>();
        boolean escaping = false;
        boolean clazz = false;
        for (int i = 0; i < regex.length(); i++) {
            char c = regex.charAt(i);
            if (escaping) {
                escaping = false;
                continue;
            }
            if (c == '\\') {
                escaping = true;
                continue;
            }
            if (clazz) {
                if (c == ']') {
                    clazz = false;
                }
                continue; // En classe, { et } sont des littéraux pour ICU comme pour OpenJDK.
            }
            if (c == '[') {
                clazz = true;
                continue;
            }
            if (c == '{') {
                int end = endQuantificateur(regex, i);
                if (end < 0) {
                    problems.add("accolade OUVRANTE non quantificateur à l'index "
                            + i + " (ICU : U_REGEX_RULE_SYNTAX — échappez-la) : « "
                            + extract(regex, i) + " »");
                } else {
                    i = end; // Quantificateur {n}/{n,}/{n,m} : valide pour ICU, sa fermeture est consommée.
                }
                continue;
            }
            if (c == '}') {
                problems.add("accolade FERMANTE orpheline à l'index " + i
                        + " (OpenJDK la tient pour un littéral, ICU la REFUSE — "
                        + "régression v0.2.18 : ExceptionInInitializerError sur "
                        + "appareil ; échappez-la en \\}) : « "
                        + extract(regex, i) + " »");
            }
        }
        return problems;
    }

    /**
     * La fin d'un quantificateur valide démarrant à {@code début}
     * ({@code {n}}, {@code {n,}}, {@code {n,m}}), ou -1 si l'accolade
     * n'en forme pas un.
     */
    private static int endQuantificateur(String regex, int start) {
        int i = start + 1;
        int digitsMin = 0;
        while (i < regex.length() && Character.isDigit(regex.charAt(i))) {
            i++;
            digitsMin++;
        }
        if (digitsMin == 0) {
            return -1;
        }
        if (i < regex.length() && regex.charAt(i) == ',') {
            i++;
            while (i < regex.length() && Character.isDigit(regex.charAt(i))) {
                i++;
            }
        }
        return i < regex.length() && regex.charAt(i) == '}' ? i : -1;
    }

    /** Un extrait court autour d'un index, pour nommer le coupable. */
    private static String extract(String regex, int index) {
        int start = Math.max(0, index - 8);
        int end = Math.min(regex.length(), index + 12);
        return (start > 0 ? "…" : "") + regex.substring(start, end)
                + (end < regex.length() ? "…" : "");
    }

    /** Le premier indice d'un caractère non blanc. */
    private static int firstCharacter(String text, int since) {
        int i = since;
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
            i++;
        }
        return i;
    }

    /**
     * Décode un littéral Java, PUIS les concaténations de littéraux qui
     * suivent ({@code "a" + "b"}). Retourne null si la suite n'est pas une
     * simple suite de littéraux (bloc de texte {@code """} ou expression).
     */
    private static String literalsConcatenated(String text, int startLiteral) {
        StringBuilder value = new StringBuilder();
        int i = startLiteral;
        while (true) {
            if (i + 2 < text.length() && text.startsWith("\"\"\"", i)) {
                return null; // Bloc de texte : hors périmètre du décodeur.
            }
            if (i >= text.length() || text.charAt(i) != '"') {
                return null;
            }
            int end = literalSimple(text, i, value);
            if (end < 0) {
                return null;
            }
            int next = firstCharacter(text, end);
            if (next < text.length() && text.charAt(next) == '+') {
                i = firstCharacter(text, next + 1);
                continue;
            }
            return value.toString();
        }
    }

    /**
     * Décode le littéral démarrant à {@code ouverture} dans {@code valeur} ;
     * retourne l'indice JUSTE après le guillemet fermant, ou -1 si non
     * décodable.
     */
    private static int literalSimple(String text, int opening,
                                      StringBuilder value) {
        for (int i = opening + 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < text.length()) {
                char following = text.charAt(i + 1);
                switch (following) {
                    case 'n' -> value.append('\n');
                    case 'r' -> value.append('\r');
                    case 't' -> value.append('\t');
                    case 'f' -> value.append('\f');
                    case 'b' -> value.append('\b');
                    case '0' -> value.append('\0');
                    case '\\' -> value.append('\\');
                    case '"' -> value.append('"');
                    case '\'' -> value.append('\'');
                    case 'u' -> {
                        if (i + 5 >= text.length()) {
                            return -1;
                        }
                        try {
                            value.append((char) Integer.parseInt(
                                    text.substring(i + 2, i + 6), 16));
                        } catch (NumberFormatException hexaInvalid) {
                            return -1;
                        }
                        i += 4;
                    }
                    default -> { // \d, \w, \$… : l'échappement passe tel quel à la regex.
                        value.append('\\').append(following);
                    }
                }
                i++;
                continue;
            }
            if (c == '"') {
                return i + 1;
            }
            value.append(c);
        }
        return -1;
    }

    /**
     * La racine du dépôt : remonte depuis le répertoire de travail (le module
     * engine sous Gradle, la racine sous un IDE) jusqu'au répertoire portant
     * settings.gradle ET les sources du moteur.
     */
    private static Path rootRepository() throws IOException {
        Path here = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (Path candidate = here; candidate != null; candidate = candidate.getParent()) {
            if (Files.isRegularFile(candidate.resolve("settings.gradle"))
                    && Files.isDirectory(candidate.resolve("engine/src/main/java"))) {
                return candidate;
            }
        }
        throw new IOException("racine du dépôt introuvable depuis " + here
                + " — le test doit tourner depuis le dépôt (Gradle ou IDE)");
    }
}
