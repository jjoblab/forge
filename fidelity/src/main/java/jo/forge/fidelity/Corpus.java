package jo.forge.fidelity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Le lecteur du {@code fidelity/corpus.yml} — un sous-ensemble STRICT du YAML
 * (celui que ce fichier utilise, et rien d'autre) : liste d'entrées à
 * attributs scalaires et liste en ligne. Le dépôt n'a pas de dépendance YAML
 * et n'en veut pas (le lecteur de catalogues TOML suit la même philosophie) :
 * un schéma figé, un parseur de soixante-dix lignes, une erreur claire dès
 * qu'une entrée sort du schéma.
 */
public final class Corpus {

    private Corpus() {
    }

    /**
     * Lit le corpus.
     *
     * @param fichier le chemin de corpus.yml.
     * @return les entrées, dans l'ordre du fichier.
     * @throws IOException si la lecture échoue.
     * @throws IllegalArgumentException si le schéma est violé (message citant
     *         la ligne — un corpus cassé doit se réparer, pas se deviner).
     */
    public static List<CorpusEntry> read(Path file) throws IOException {
        List<CorpusEntry> entries = new ArrayList<>();
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        boolean inCorpus = false;
        PendingEntry current = null;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String content = line.strip();
            if (content.isEmpty() || content.startsWith("#")) {
                continue;
            }
            if (!inCorpus) {
                if (content.equals("corpus:")) {
                    inCorpus = true;
                }
                continue;
            }
            if (content.startsWith("- name:") || content.startsWith("- nom :")) {
                if (current != null) {
                    entries.add(current.build(i));
                }
                current = new PendingEntry();
                current.name = scalar(content.substring(afterMarker(content)), i + 1);
                continue;
            }
            if (current == null) {
                throw new IllegalArgumentException("corpus.yml:" + (i + 1)
                        + " — attendu « - name: … » (une entrée par projet), lu : "
                        + content);
            }
            if (content.startsWith("name:")) {
                current.name = scalar(afterColon(content), i + 1);
            } else if (content.startsWith("url:")) {
                current.url = scalar(afterColon(content), i + 1);
            } else if (content.startsWith("commit:")) {
                current.commit = scalar(afterColon(content), i + 1);
            } else if (content.startsWith("directory:")) {
                current.directory = scalar(afterColon(content), i + 1);
            } else if (content.startsWith("module:")) {
                current.module = scalar(afterColon(content), i + 1);
            } else if (content.startsWith("categories:")) {
                current.categories = inlineList(afterColon(content), i + 1);
            } else {
                throw new IllegalArgumentException("corpus.yml:" + (i + 1)
                        + " — champ inconnu (nom, url, commit, repertoire, module,"
                        + " categories), lu : " + content);
            }
        }
        if (current != null) {
            entries.add(current.build(lines.size()));
        }
        return entries;
    }

    private static int afterMarker(String content) {
        int colon = content.indexOf(':');
        return colon + 1;
    }

    private static String afterColon(String content) {
        int colon = content.indexOf(':');
        return content.substring(colon + 1).strip();
    }

    private static String scalar(String value, int line) {
        String cleaned = value.strip();
        if (cleaned.isEmpty()) {
            throw new IllegalArgumentException("corpus.yml:" + line
                    + " — valeur vide");
        }
        return cleaned;
    }

    private static List<String> inlineList(String value, int line) {
        List<String> elements = new ArrayList<>();
        String body = value.strip();
        if (body.startsWith("[") && body.endsWith("]")) {
            body = body.substring(1, body.length() - 1);
        }
        for (String element : body.split(",")) {
            String cleaned = element.strip();
            if (!cleaned.isEmpty()) {
                elements.add(cleaned);
            }
        }
        return elements;
    }

    /** Le montage d'une entrée en cours de lecture. */
    private static final class PendingEntry {
        private String name;
        private String url;
        private String commit;
        private String directory = ".";
        private String module = "app";
        private List<String> categories = List.of();

        CorpusEntry build(int line) {
            if (name == null || url == null || commit == null) {
                throw new IllegalArgumentException("corpus.yml:" + line
                        + " — l'entrée « " + (name == null ? "?" : name)
                        + " » est incomplète (nom, url et commit obligatoires)");
            }
            return new CorpusEntry(name, url, commit, directory, module, categories);
        }
    }
}
