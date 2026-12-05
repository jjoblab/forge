package jo.forge.engine.pipeline.java;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Écriture des résultats de test au format JUnit XML (constat D8 du rapport
 * d'analyse) : un fichier {@code TEST-<classe>.xml} par classe de test sous
 * {@code <module>/build/test-results/test/} — le format que lisent l'IDE
 * (panneau de tests, saut à l'échec) et la CI (Jenkins, GitHub Actions…),
 * comme Gradle l'écrit.
 *
 * <p>Granularité : une entrée {@code <testcase>} par méthode de test
 * découverte, l'échec attribué depuis l'en-tête du résumé du framework
 * ({@code méthode(Classe)}) ; les durées ne sont pas mesurées par méthode
 * (le lanceur exécute toutes les classes d'une requête) — le temps global
 * vit sur la suite, les méthodes portent zéro.</p>
 */
final class TestResultsXml {

    private TestResultsXml() {
        // Utilitaire : pas d'instanciation.
    }

    /**
     * Une méthode de test et son issue.
     *
     * @param name    le nom de la méthode.
     * @param failure le message d'échec (null : réussie).
     */
    static final class MethodTrial {
        final String name;
        String failure;

        MethodTrial(String name) {
            this.name = name;
        }
    }

    /**
     * Écrit les fichiers JUnit XML des classes de test.
     *
     * @param directory      le répertoire de résultats
     *                       ({@code <module>/build/test-results/test}).
     * @param perClass       les méthodes par classe, avec leurs échecs.
     * @param elapsedSeconds la durée totale de l'exécution des tests.
     * @throws IOException si l'écriture échoue.
     */
    static void write(Path directory, Map<String, List<MethodTrial>> perClass,
                      double elapsedSeconds) throws IOException {
        Files.createDirectories(directory);
        for (Map.Entry<String, List<MethodTrial>> entry : perClass.entrySet()) {
            List<MethodTrial> trials = entry.getValue();
            int failures = (int) trials.stream().filter(t -> t.failure != null).count();
            StringBuilder xml = new StringBuilder();
            xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
            xml.append("<testsuite name=\"").append(escape(entry.getKey()))
                    .append("\" tests=\"").append(trials.size())
                    .append("\" failures=\"").append(failures)
                    .append("\" errors=\"0\" skipped=\"0\" time=\"")
                    .append(String.format(java.util.Locale.ROOT, "%.3f", elapsedSeconds))
                    .append("\">\n");
            for (MethodTrial trial : trials) {
                xml.append("  <testcase name=\"").append(escape(trial.name))
                        .append("\" classname=\"").append(escape(entry.getKey()))
                        .append("\" time=\"0.000\"");
                if (trial.failure == null) {
                    xml.append("/>\n");
                } else {
                    xml.append(">\n    <failure message=\"")
                            .append(escape(trial.failure)).append("\"/>\n");
                    xml.append("  </testcase>\n");
                }
            }
            xml.append("</testsuite>\n");
            Files.writeString(directory.resolve("TEST-" + entry.getKey() + ".xml"),
                    xml.toString(), StandardCharsets.UTF_8);
        }
    }

    /** Échappe les caractères interdits dans un attribut ou un texte XML. */
    private static String escape(String text) {
        List<String> forbidden = List.of("&", "<", ">", "\"", "'");
        List<String> escaped = List.of("&amp;", "&lt;", "&gt;", "&quot;", "&apos;");
        StringBuilder result = new StringBuilder(text.length());
        outer:
        for (int i = 0; i < text.length(); i++) {
            for (int j = 0; j < forbidden.size(); j++) {
                if (text.charAt(i) == forbidden.get(j).charAt(0)) {
                    result.append(escaped.get(j));
                    continue outer;
                }
            }
            // Caractères de contrôle (interdits en XML, invisibles dans un nom) :
            if (Character.isISOControl(text.charAt(i))) {
                result.append(' ');
                continue;
            }
            result.append(text.charAt(i));
        }
        return result.toString();
    }

    /**
     * Attribue un échec à sa méthode dans le décompte par classe : l'en-tête
     * du framework ({@code méthode(Classe)} — JUnit 4 comme le nom hérité de
     * Jupiter) porte la classe entre parenthèses, la méthode devant ; un
     * en-tête déguisé (affichage paramétré) retombe sur la classe nommée
     * dans le texte, puis sur la première méthode sans échec — le récit
     * complet vit dans le diagnostic structuré.
     *
     * @param perClass le décompte par classe (mué en place).
     * @param header   l'en-tête de l'échec.
     * @param message  le message de l'échec (peut être null).
     */
    static void attribute(Map<String, List<MethodTrial>> perClass, String header,
                          String message) {
        List<MethodTrial> trials = null;
        int open = header.lastIndexOf('(');
        if (open >= 0 && header.endsWith(")")) {
            trials = perClass.get(header.substring(open + 1, header.length() - 1));
        }
        if (trials == null) {
            for (Map.Entry<String, List<MethodTrial>> entry : perClass.entrySet()) {
                if (header.contains(entry.getKey())) {
                    trials = entry.getValue();
                    break;
                }
            }
        }
        if (trials == null || trials.isEmpty()) {
            return;
        }
        String method = open > 0 ? header.substring(0, open).trim() : header;
        for (MethodTrial trial : trials) {
            if (trial.failure == null
                    && (trial.name.equals(method) || method.startsWith(trial.name))) {
                trial.failure = message == null ? "" : message;
                return;
            }
        }
        for (MethodTrial trial : trials) {
            if (trial.failure == null) {
                trial.failure = (message == null ? "" : message) + " (" + header + ")";
                return;
            }
        }
    }

    /** Les méthodes de test vides : pour le compte global des suites. */
    static List<MethodTrial> noTrials() {
        return new ArrayList<>();
    }
}
