package jo.forge.engine.gradle;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Catalogue de versions Gradle ({@code gradle/libs.versions.toml}, lot L2) —
 * lecteur minimal du sous-ensemble utilisé par les catalogues réels :
 * tables {@code [versions]}, {@code [libraries]} et {@code [plugins]} ;
 * valeurs chaînes, nombres, et tables en ligne
 * ({@code module = "g:a", version.ref = "v"}).
 *
 * <p>Accès par alias : {@code libs.androidx.core} (dépendances) et
 * {@code libs.plugins.android.application} (plugins) — l'alias est la clef
 * TOML avec des tirets ({@code androidx-core}, {@code android-application}),
 * les points de l'accesseur redeviennent des tirets. La référence
 * {@code version.ref = "clef"} se résout dans {@code [versions]} ; une
 * référence inconnue rend un alias SANS version — signalé par l'appelant,
 * jamais silencieux.</p>
 *
 * <p>La réimplémentation du lecteur (le moteur de référence en avait une,
 * écartée par son périmètre) est STRICTE sur le sous-ensemble lu : toute
 * ligne non comprise est ignorée SANS exception — le catalogue est
 * optionnel, sa mauvaise santé se voit aux alias non résolus, signalés
 * localisés par le constructeur du modèle.</p>
 */
public final class VersionCatalog {

    /** Une bibliothèque du catalogue. */
    public record Library(String group, String artifact, String version,
                          int line, int column) {

        /** La coordonnée {@code g:a[:v]} — sans version si elle manque. */
        public String coordinate() {
            return version == null ? group + ":" + artifact
                    : group + ":" + artifact + ":" + version;
        }
    }

    /** Un plugin du catalogue. */
    public record Plugin(String id, String version, int line, int column) {
    }

    private final Map<String, Library> libraries = new LinkedHashMap<>();
    private final Map<String, Plugin> plugins = new LinkedHashMap<>();
    private final Map<String, String> versions = new LinkedHashMap<>();

    private VersionCatalog() {
    }

    /**
     * Charge le catalogue du projet ({@code gradle/libs.versions.toml}).
     *
     * @param projectRoot la racine du projet.
     * @return le catalogue, ou {@code Optional.empty()} si le fichier
     *         n'existe pas.
     */
    public static Optional<VersionCatalog> load(Path projectRoot) {
        Path file = projectRoot.resolve("gradle").resolve("libs.versions.toml");
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        VersionCatalog catalog = new VersionCatalog();
        try {
            catalog.parse(Files.readString(file));
        } catch (IOException unreadable) {
            return Optional.of(catalog); // vide : les alias diront leur absence
        }
        return Optional.of(catalog);
    }

    private void parse(String contenu) {
        String section = "";
        int line = 0;
        for (String lineRaw : contenu.split("\n", -1)) {
            line++;
            String text = withoutComment(lineRaw.trim());
            if (text.isEmpty()) {
                continue;
            }
            if (text.startsWith("[") && text.endsWith("]")) {
                section = text.substring(1, text.length() - 1).trim();
                continue;
            }
            int equals = text.indexOf('=');
            if (equals < 0) {
                continue;
            }
            String key = text.substring(0, equals).trim();
            String value = text.substring(equals + 1).trim();
            switch (section) {
                case "versions" -> {
                    String resolved = valueString(value);
                    if (resolved != null) {
                        versions.put(key, resolved);
                    }
                }
                case "libraries" -> library(key, value, line);
                case "plugins" -> plugin(key, value, line);
                default -> {
                    // [bundles] et tables inconnues : hors périmètre documenté.
                }
            }
        }
    }

    private void library(String key, String value, int line) {
        // Forme courte : "g:a:v" ou "g:a".
        if (value.startsWith("\"") || value.startsWith("'")) {
            String coordinate = valueString(value);
            if (coordinate != null) {
                String[] parties = coordinate.split(":");
                if (parties.length >= 2) {
                    libraries.put(key, new Library(parties[0], parties[1],
                            parties.length >= 3 ? parties[2] : null, line, 1));
                }
            }
            return;
        }
        // Table en ligne : { module = "g:a", version = "1.0" | version.ref = "v" }.
        Map<String, String> table = tableInLine(value);
        if (table == null) {
            return;
        }
        String module = table.get("module");
        String group = table.get("group");
        String name = table.get("name");
        if (module != null && module.contains(":")) {
            String[] parties = module.split(":", 2);
            libraries.put(key, new Library(parties[0], parties[1],
                    versionTable(table), line, 1));
        } else if (group != null && name != null) {
            libraries.put(key, new Library(group, name,
                    versionTable(table), line, 1));
        }
    }

    private void plugin(String key, String value, int line) {
        Map<String, String> table = tableInLine(value);
        if (table == null) {
            return;
        }
        String id = table.get("id");
        if (id != null) {
            plugins.put(key, new Plugin(id, versionTable(table), line, 1));
        }
    }

    /** version = "1.0" ou version.ref = "clef" (résolue dans [versions]). */
    private String versionTable(Map<String, String> table) {
        String direct = table.get("version");
        if (direct != null) {
            return direct;
        }
        String reference = table.get("version.ref");
        return reference != null ? versions.get(reference) : null;
    }

    /** Retire le commentaire # hors chaîne. */
    private static String withoutComment(String line) {
        boolean inString = false;
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inString) {
                if (c == quote) {
                    inString = false;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
                inString = true;
            } else if (c == '#') {
                return line.substring(0, i).trim();
            }
        }
        return line;
    }

    /** Une valeur chaîne TOML ("…" ou '…'), sinon null. */
    private static String valueString(String value) {
        if (value.length() >= 2
                && ((value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("'") && value.endsWith("'")))) {
            return value.substring(1, value.length() - 1);
        }
        return null;
    }

    /** Une table en ligne { k = "v", … } — clefs composées (version.ref) gardées plates. */
    private static Map<String, String> tableInLine(String value) {
        if (!value.startsWith("{") || !value.endsWith("}")) {
            return null;
        }
        Map<String, String> table = new LinkedHashMap<>();
        String body = value.substring(1, value.length() - 1);
        for (String entered : body.split(",")) {
            int equals = entered.indexOf('=');
            if (equals < 0) {
                continue;
            }
            String key = entered.substring(0, equals).trim();
            String text = entered.substring(equals + 1).trim();
            String string = valueString(text);
            table.put(key, string != null ? string : text);
        }
        return table;
    }

    /**
     * Une bibliothèque par accesseur : {@code libs.androidx.core} → l'alias
     * {@code androidx-core}.
     *
     * @param accessor l'accesseur SANS le préfixe {@code libs.}
     *                  (ex. {@code androidx.core}).
     * @return la bibliothèque, si l'alias existe.
     */
    public Optional<Library> library(String accessor) {
        return Optional.ofNullable(libraries.get(accessor.replace('.', '-')));
    }

    /**
     * Un plugin par accesseur : {@code libs.plugins.android.application} →
     * l'alias {@code android-application}.
     *
     * @param accessor l'accesseur SANS le préfixe {@code libs.plugins.}
     *                  (ex. {@code android.application}).
     * @return le plugin, si l'alias existe.
     */
    public Optional<Plugin> plugin(String accessor) {
        return Optional.ofNullable(plugins.get(accessor.replace('.', '-')));
    }

    /**
     * Les alias de bibliothèques (documentation et tests).
     *
     * @return les alias, dans l'ordre du fichier.
     */
    public java.util.List<String> libraryAliases() {
        return java.util.List.copyOf(libraries.keySet());
    }
}
