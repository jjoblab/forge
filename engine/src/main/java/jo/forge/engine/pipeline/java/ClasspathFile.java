package jo.forge.engine.pipeline.java;

import jo.forge.json.Json;
import jo.forge.json.JsonException;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fichier de classpath résolu d'un module : la sortie de la tâche de résolution et
 * l'entrée des tâches de compilation.
 *
 * <p>Format JSON versionné : liste ordonnée de coordonnées et de chemins de jars, pour
 * les classpaths de compilation et d'exécution. Son contenu sert d'empreinte à la
 * compilation : toute variation de résolution invalide la tâche aval — c'est le
 * mécanisme d'incrémentalité de la résolution (la résolution elle-même n'a que ce
 * fichier comme sortie déclarée).</p>
 *
 * <p><b>Format v2</b> (v0.2.15, AAR/Compose) : chaque entrée porte son
 * {@code packaging} ({@code jar} par défaut — v1 lu tel quel) et, pour un AAR, le
 * répertoire {@code exploded} où la résolution a déroulé l'archive. La lecture des
 * JARS d'un AAR y ajoute son {@code classes.jar} ET ses {@code libs/*.jar} ; les
 * tâches Android (ressources, manifestes) consomment le répertoire explosé.
 * L'entrée d'un AAR pointe le {@code classes.jar} : un lecteur qui ne connaît que
 * les jars fonctionne sans changement.</p>
 */
public final class ClasspathFile {

    /** Version du format. */
    private static final long VERSION_FORMAT = 2;

    private ClasspathFile() {
    }

    /**
     * Écrit le fichier de classpath de façon atomique.
     *
     * @param cible    chemin du fichier.
     * @param compile  entrées du classpath de compilation (coordonnée + jar).
     * @param runtime  entrées du classpath d'exécution.
     * @throws IOException si l'écriture échoue.
     */
    public static void write(Path target, List<Entered> compile, List<Entered> runtime)
            throws IOException {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", VERSION_FORMAT);
        root.put("compile", entriesToJson(compile));
        root.put("runtime", entriesToJson(runtime));
        Files.createDirectories(target.getParent());
        Path temporary = target.resolveSibling(target.getFileName() + ".part");
        Files.writeString(temporary, Json.write(root));
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException stepAtomic) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Lit les entrées du classpath de compilation (jars ET parties AAR).
     *
     * @param fichier chemin du fichier de classpath.
     * @return les entrées complètes, ordonnées.
     * @throws IOException si la lecture échoue.
     */
    public static List<Entered> readEntriesCompilation(Path file) throws IOException {
        return readEntries(file, "compile");
    }

    /**
     * Lit les entrées du classpath d'exécution (jars ET parties AAR).
     *
     * @param fichier chemin du fichier de classpath.
     * @return les entrées complètes, ordonnées.
     * @throws IOException si la lecture échoue.
     */
    public static List<Entered> readEntriesExecution(Path file) throws IOException {
        return readEntries(file, "runtime");
    }

    /**
     * Lit les jars du classpath de compilation.
     *
     * @param fichier chemin du fichier de classpath.
     * @return les chemins de jars, ordonnés (un AAR y contribue par son
     *         {@code classes.jar} et ses {@code libs/*.jar}).
     * @throws IOException si la lecture échoue.
     */
    public static List<Path> readJarsCompilation(Path file) throws IOException {
        return readJars(file, "compile");
    }

    /**
     * Lit les jars du classpath d'exécution.
     *
     * @param fichier chemin du fichier de classpath.
     * @return les chemins de jars, ordonnés (un AAR y contribue par son
     *         {@code classes.jar} et ses {@code libs/*.jar}).
     * @throws IOException si la lecture échoue.
     */
    public static List<Path> readJarsExecution(Path file) throws IOException {
        return readJars(file, "runtime");
    }

    /**
     * Les jars d'une entrée : elle-même, plus les {@code libs/*.jar} d'un AAR
     * explosé (triés — déterminisme des classpaths et du dexage).
     */
    private static List<Path> jarsOf(Entered entered) {
        List<Path> jars = new ArrayList<>();
        jars.add(entered.jar());
        if (entered.exploded() != null) {
          Path libs = entered.exploded().resolve("libs");
            if (Files.isDirectory(libs)) {
                try (DirectoryStream<Path> walk =
                        Files.newDirectoryStream(libs, "*.jar")) {
                    List<Path> nested = new ArrayList<>();
                    walk.forEach(nested::add);
                    nested.sort(Path::compareTo);
                    jars.addAll(nested);
                } catch (IOException unreadable) {
                    // Les jars imbriqués sont absents des AAR modernes.
                }
            }
        }
        return jars;
    }

    @SuppressWarnings("unchecked")
    private static List<Entered> readEntries(Path file, String field)
            throws IOException {
        Map<String, Object> root;
        try {
            root = (Map<String, Object>) Json.parse(Files.readString(file));
        } catch (JsonException e) {
            throw new IOException("fichier de classpath illisible : " + file
                    + " (" + e.getMessage() + ")", e);
        }
        List<Entered> entries = new ArrayList<>();
        Object list = root.get(field);
        if (list instanceof List<?> elements) {
            for (Object element : elements) {
                if (element instanceof Map<?, ?> carte
                        && carte.get("jar") instanceof String jar) {
                    String coordinate = carte.get("coordinate") instanceof String c
                            ? c : "";
                    String sha256 = carte.get("sha256") instanceof String s ? s : null;
                    String packaging = carte.get("packaging") instanceof String p
                            ? p : "jar";
                    Path exploded = carte.get("exploded") instanceof String e
                            ? Path.of(e) : null;
                    entries.add(new Entered(coordinate, Path.of(jar), sha256,
                            packaging, exploded));
                }
            }
        }
        return entries;
    }

    private static List<Path> readJars(Path file, String field) throws IOException {
        List<Path> jars = new ArrayList<>();
        for (Entered entered : readEntries(file, field)) {
            jars.addAll(jarsOf(entered));
        }
        return jars;
    }

    private static List<Object> entriesToJson(List<Entered> entries) {
        List<Object> list = new ArrayList<>();
        for (Entered entered : entries) {
            Map<String, Object> carte = new LinkedHashMap<>();
            carte.put("coordinate", entered.coordinate());
            carte.put("jar", entered.jar().toString());
            if (entered.sha256() != null) {
                carte.put("sha256", entered.sha256());
            }
            if (!"jar".equals(entered.packaging())) {
                carte.put("packaging", entered.packaging());
            }
            if (entered.exploded() != null) {
                carte.put("exploded", entered.exploded().toString());
            }
            list.add(carte);
        }
        return list;
    }

    /**
     * Une entrée de classpath résolue.
     *
     * @param coordonnée identité Maven (déjà résolue, après relogement).
     * @param jar        jar de classpath ({@code classes.jar} pour un AAR).
     * @param sha256     somme de contenu (facultative).
     * @param packaging  {@code jar} (défaut) ou {@code aar}.
     * @param exploded   répertoire d'explosion de l'AAR (null pour un jar).
     */
    public record Entered(String coordinate, Path jar, String sha256,
                         String packaging, Path exploded) {

        /** Forme jar simple (compatibilité historique). */
        public Entered(String coordinate, Path jar, String sha256) {
            this(coordinate, jar, sha256, "jar", null);
        }

        /** Un AAR ? (parties res/assets/manifeste dans {@link #exploded}). */
        public boolean isAar() {
            return "aar".equals(packaging) && exploded != null;
        }
    }
}
