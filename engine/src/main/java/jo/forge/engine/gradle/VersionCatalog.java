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
        VersionCatalog catalogue = new VersionCatalog();
        try {
            catalogue.parse(Files.readString(file));
        } catch (IOException illisible) {
            return Optional.of(catalogue); // vide : les alias diront leur absence
        }
        return Optional.of(catalogue);
    }

    private void parse(String contenu) {
        String section = "";
        int ligne = 0;
        for (String ligneBrute : contenu.split("\n", -1)) {
            ligne++;
            String texte = sansCommentaire(ligneBrute.trim());
            if (texte.isEmpty()) {
                continue;
            }
            if (texte.startsWith("[") && texte.endsWith("]")) {
                section = texte.substring(1, texte.length() - 1).trim();
                continue;
            }
            int égale = texte.indexOf('=');
            if (égale < 0) {
                continue;
            }
            String clef = texte.substring(0, égale).trim();
            String valeur = texte.substring(égale + 1).trim();
            switch (section) {
                case "versions" -> {
                    String résolue = valeurChaîne(valeur);
                    if (résolue != null) {
                        versions.put(clef, résolue);
                    }
                }
                case "libraries" -> bibliothèque(clef, valeur, ligne);
                case "plugins" -> plugin(clef, valeur, ligne);
                default -> {
                    // [bundles] et tables inconnues : hors périmètre documenté.
                }
            }
        }
    }

    private void bibliothèque(String clef, String valeur, int ligne) {
        // Forme courte : "g:a:v" ou "g:a".
        if (valeur.startsWith("\"") || valeur.startsWith("'")) {
            String coordonnée = valeurChaîne(valeur);
            if (coordonnée != null) {
                String[] parties = coordonnée.split(":");
                if (parties.length >= 2) {
                    libraries.put(clef, new Library(parties[0], parties[1],
                            parties.length >= 3 ? parties[2] : null, ligne, 1));
                }
            }
            return;
        }
        // Table en ligne : { module = "g:a", version = "1.0" | version.ref = "v" }.
        Map<String, String> table = tableEnLigne(valeur);
        if (table == null) {
            return;
        }
        String module = table.get("module");
        String group = table.get("group");
        String name = table.get("name");
        if (module != null && module.contains(":")) {
            String[] parties = module.split(":", 2);
            libraries.put(clef, new Library(parties[0], parties[1],
                    versionTable(table), ligne, 1));
        } else if (group != null && name != null) {
            libraries.put(clef, new Library(group, name,
                    versionTable(table), ligne, 1));
        }
    }

    private void plugin(String clef, String valeur, int ligne) {
        Map<String, String> table = tableEnLigne(valeur);
        if (table == null) {
            return;
        }
        String id = table.get("id");
        if (id != null) {
            plugins.put(clef, new Plugin(id, versionTable(table), ligne, 1));
        }
    }

    /** version = "1.0" ou version.ref = "clef" (résolue dans [versions]). */
    private String versionTable(Map<String, String> table) {
        String directe = table.get("version");
        if (directe != null) {
            return directe;
        }
        String référence = table.get("version.ref");
        return référence != null ? versions.get(référence) : null;
    }

    /** Retire le commentaire # hors chaîne. */
    private static String sansCommentaire(String ligne) {
        boolean dansChaîne = false;
        char quote = 0;
        for (int i = 0; i < ligne.length(); i++) {
            char c = ligne.charAt(i);
            if (dansChaîne) {
                if (c == quote) {
                    dansChaîne = false;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
                dansChaîne = true;
            } else if (c == '#') {
                return ligne.substring(0, i).trim();
            }
        }
        return ligne;
    }

    /** Une valeur chaîne TOML ("…" ou '…'), sinon null. */
    private static String valeurChaîne(String valeur) {
        if (valeur.length() >= 2
                && ((valeur.startsWith("\"") && valeur.endsWith("\""))
                || (valeur.startsWith("'") && valeur.endsWith("'")))) {
            return valeur.substring(1, valeur.length() - 1);
        }
        return null;
    }

    /** Une table en ligne { k = "v", … } — clefs composées (version.ref) gardées plates. */
    private static Map<String, String> tableEnLigne(String valeur) {
        if (!valeur.startsWith("{") || !valeur.endsWith("}")) {
            return null;
        }
        Map<String, String> table = new LinkedHashMap<>();
        String corps = valeur.substring(1, valeur.length() - 1);
        for (String entrée : corps.split(",")) {
            int égale = entrée.indexOf('=');
            if (égale < 0) {
                continue;
            }
            String clef = entrée.substring(0, égale).trim();
            String texte = entrée.substring(égale + 1).trim();
            String chaîne = valeurChaîne(texte);
            table.put(clef, chaîne != null ? chaîne : texte);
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
