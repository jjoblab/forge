package jo.forge.engine.gradle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Propriétés statiques d'un projet Gradle (lot L2) : la source des valeurs
 * interpolées {@code ${v}} et {@code $v}.
 *
 * <p>Sources lues, par ordre (les dernières gagnent, comme Gradle —
 * périmètre simplifié documenté : les déclarations de script sont
 * project-scoped chez Gradle, l'import statique les collecte toutes) :</p>
 * <ol>
 *   <li>{@code gradle.properties} à la racine du projet ;</li>
 *   <li>les blocs {@code ext { }} / {@code extra { }} des scripts ;</li>
 *   <li>les valeurs locales {@code val x = "…"} / {@code def y = '…'}
 *       (chaînes seules — une valeur de script calculée reste hors périmètre,
 *       jamais évaluée : décision D-24).</li>
 * </ol>
 *
 * <p>Une valeur NON RÉSOLUE ne disparaît jamais : la résolution retourne
 * {@code null} et l'appelant signale {@code fichier:ligne:colonne} dans le
 * rapport (rapport §6.4 — jamais une perte silencieuse, jamais un avertissement
 * sans position).</p>
 */
public final class GradleProperties {

    private final Map<String, String> values = new LinkedHashMap<>();

    /** Crée des propriétés vides. */
    public GradleProperties() {
    }

    /**
     * Lit {@code gradle.properties} à la racine (s'il existe).
     *
     * @param projectRoot la racine du projet.
     */
    public void loadPropertiesFile(Path projectRoot) {
        Path file = projectRoot.resolve("gradle.properties");
        if (!Files.isRegularFile(file)) {
            return;
        }
        Properties properties = new Properties();
        try {
            try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
        } catch (IOException unreadable) {
            // Un gradle.properties illisible vaut zéro propriété : les
            // interpolations le diront, localisées — jamais une exception ici.
            return;
        }
        for (String key : properties.stringPropertyNames()) {
            values.put(key, properties.getProperty(key));
        }
    }

    /**
     * Collecte les déclarations STATIQUES d'un script : blocs {@code ext { }} /
     * {@code extra { }} et valeurs locales {@code val x = "…"} /
     * {@code def y = '…'} — chaînes et nombres seuls.
     *
     * @param nodes les nœuds de haut niveau du script.
     */
    public void collectScript(List<GradleScriptParser.Node> nodes) {
        for (GradleScriptParser.Node node : nodes) {
            if (node instanceof GradleScriptParser.Block block
                    && (block.name().equals("ext") || block.name().equals("extra"))) {
                for (GradleScriptParser.Node child : block.children()) {
                    collectAssign(child);
                }
                continue;
            }
            // Banc de fidélité (chantier 5, corpus — markor) : le style classique
            // pose ses valeurs AU MILIEU du bloc qui les consomme
            // (dependencies { ext.version_x = "…" ; implementation "g:a:${version_x}" })
            // — Gradle exécute ces affectations à la portée du projet, elles
            // sont donc visibles ; la collecte descend dans TOUS les blocs,
            // sauf buildscript/pluginManagement (chez Gradle, l'ext du
            // buildscript est SÉPARÉ de celui du projet).
            if (node instanceof GradleScriptParser.Block block
                    && !block.name().equals("buildscript")
                    && !block.name().equals("pluginManagement")) {
                collectScript(block.children());
            }
            collectAssign(node);
        }
    }

    /** Une affectation : clef = chaîne/nombre (les ext à l'ancienne : ext.x = 'y'). */
    private void collectAssign(GradleScriptParser.Node node) {
        if (!(node instanceof GradleScriptParser.Assign assign)) {
            return;
        }
        String key = assign.key();
        if (key.startsWith("ext.")) {
            key = key.substring("ext.".length());
        }
        if (key.startsWith("rootProject.ext.")) {
            key = key.substring("rootProject.ext.".length());
        }
        if (assign.value() instanceof GradleScriptParser.StringArg string) {
            values.put(key, string.value());
        } else if (assign.value() instanceof GradleScriptParser.NumberArg count) {
            values.put(key, count.raw());
        }
    }

    /**
     * Résout les interpolations {@code ${v}} et {@code $v} d'un texte.
     *
     * @param raw le texte brut (coordonnée, version, numéro…).
     * @return le texte résolu, ou {@code null} si UNE valeur manque — jamais
     *         un texte à moitié résolu.
     */
    public String resolve(String raw) {
        if (raw == null || !raw.contains("$")) {
            return raw;
        }
        StringBuilder resolved = new StringBuilder();
        int i = 0;
        while (i < raw.length()) {
            char c = raw.charAt(i);
            if (c != '$') {
                resolved.append(c);
                i++;
                continue;
            }
            if (i + 1 < raw.length() && raw.charAt(i + 1) == '{') {
                int closing = raw.indexOf('}', i + 2);
                if (closing < 0) {
                    return null; // ${ sans fermeture : non résoluble
                }
                String name = raw.substring(i + 2, closing);
                String value = values.get(name);
                if (value == null) {
                    return null;
                }
                resolved.append(value);
                i = closing + 1;
                continue;
            }
            int end = i + 1;
            while (end < raw.length()
                    && (Character.isLetterOrDigit(raw.charAt(end)) || raw.charAt(end) == '_')) {
                end++;
            }
            if (end == i + 1) {
                resolved.append(c); // un $ isolé : littéral
                i++;
                continue;
            }
            String value = values.get(raw.substring(i + 1, end));
            if (value == null) {
                return null;
            }
            resolved.append(value);
            i = end;
        }
        return resolved.toString();
    }

    /**
     * La valeur d'une propriété, telle quelle.
     *
     * @param name le nom.
     * @return la valeur, ou null si absente.
     */
    public String get(String name) {
        return values.get(name);
    }

    /**
     * Les noms des propriétés collectées (documentation et tests).
     *
     * @return les noms, dans l'ordre de collecte.
     */
    public List<String> names() {
        return List.copyOf(values.keySet());
    }
}
