package jo.forge.engine.state;

import jo.forge.engine.tasks.TaskIO;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Calcul des empreintes de tâches (décision D-12) : SHA-256 sur la version du code de
 * la tâche, les propriétés, et le <em>contenu</em> de chaque entrée.
 *
 * <p>Corrige les constats de la revue : l'empreinte d'un classpath ou d'une sortie
 * sœurs inclut un digest de contenu, pas seulement le chemin (C-6, C-18) ; une erreur
 * de lecture invalide au lieu de hacher silencieusement vide (C-4) ; les liens
 * symboliques sont refusés avec diagnostic plutôt qu'ignorés (C-12) ; les répertoires
 * sont hachés en flux avec ordre déterministe (tri par chemin relatif).</p>
 */
public final class TaskFingerprints {

    private TaskFingerprints() {
        // Utilitaire statique : pas d'instanciation.
    }

    /**
     * Une SECTION d'empreinte (constat §5 du rapport d'analyse) : la version du
     * code de la tâche, chaque propriété, chaque entrée — chacune digée
     * SEULE, l'empreinte globale les replie toutes. La comparaison section
     * par section donne la RAISON d'une ré-exécution (« entrée modifiée —
     * src/Foo.java », « propriété modifiée — dépôts »), l'oracle ne dit plus
     * juste « non ».
     *
     * @param label  l'étiquette ({@code version}, {@code prop:<clé>},
     *               {@code file:<chemin>}, {@code dir:<chemin>}).
     * @param digest l'empreinte SHA-256 de la section.
     */
    public record Section(String label, String digest) {
    }

    /**
     * Les sections d'empreinte d'une tâche : version, propriétés triées,
     * fichiers puis répertoires d'entrée — l'ordre est DÉTERMINISTE (la
     * comparaison et le repli donnent toujours le même résultat).
     *
     * @param io          déclaration (entrées, propriétés, version).
     * @param projectRoot racine servant à normaliser les chemins relatifs.
     * @return les sections, triées par étiquette.
     * @throws IllegalStateException si une entrée est illisible.
     */
    public static List<Section> sections(TaskIO io, Path projectRoot) {
        Map<String, String> digestPerLabel = new TreeMap<>();
        digestPerLabel.put("version", digestOf(io.taskVersion()));
        for (Map.Entry<String, String> entry : new TreeMap<>(io.properties()).entrySet()) {
            digestPerLabel.put("prop:" + entry.getKey(), digestOf(entry.getValue()));
        }
        for (Path file : io.inputFiles()) {
            MessageDigest digest = newDigest();
            hashFile(digest, "file", resolve(file, projectRoot));
            digestPerLabel.put("file:" + normalize(resolve(file, projectRoot)),
                    hex(digest.digest()));
        }
        for (Path directory : io.inputDirs()) {
            MessageDigest digest = newDigest();
            hashDirectory(digest, resolve(directory, projectRoot));
            digestPerLabel.put("dir:" + normalize(resolve(directory, projectRoot)),
                    hex(digest.digest()));
        }
        List<Section> sections = new ArrayList<>(digestPerLabel.size());
        for (Map.Entry<String, String> entry : digestPerLabel.entrySet()) {
            sections.add(new Section(entry.getKey(), entry.getValue()));
        }
        return sections;
    }

    /**
     * Calcule l'empreinte d'une tâche à partir de sa déclaration : le repli
     * (ordre déterministe) de toutes ses sections.
     *
     * @param io           déclaration (entrées, propriétés, version).
     * @param projectRoot  racine servant à normaliser les chemins relatifs.
     * @return l'empreinte en hexadécimal minuscule.
     * @throws IllegalStateException si une entrée est illisible (le magasin doit alors
     *                               traiter la tâche comme périmée — jamais l'inverse).
     */
    public static String compute(TaskIO io, Path projectRoot) {
        MessageDigest digest = newDigest();
        for (Section section : sections(io, projectRoot)) {
            uppercase(digest, section.label(), section.digest());
        }
        return hex(digest.digest());
    }

    /**
     * Vérifie que les sorties déclarées existent toujours (oracle up-to-date).
     *
     * @param io          déclaration de la tâche.
     * @param projectRoot racine de normalisation.
     * @return {@code true} si toutes les sorties existent (ou aucune déclarée).
     */
    public static boolean outputsExist(TaskIO io, Path projectRoot) {
        for (Path exited : io.outputPaths()) {
            if (!Files.exists(resolve(kind(exited), projectRoot))) {
                return false;
            }
        }
        return true;
    }

    private static Path kind(Path exited) {
        return exited;
    }

    private static void hashFile(MessageDigest digest, String prefix, Path file) {
        if (Files.isSymbolicLink(file)) {
            throw new IllegalStateException(
                    "Lien symbolique refusé dans les entrées : " + file
                            + " (remplacez-le par un fichier réel)");
        }
        if (!Files.exists(file)) {
            // Entrée absente : empreinte du vide — la tâche reste valide (fichier
            // optionnel) mais l'ajout du fichier changera l'empreinte.
            uppercase(digest, prefix + ":" + normalize(file), "\u0000absent");
            return;
        }
        if (Files.isDirectory(file)) {
            // Répertoire déclaré comme fichier (rapport appareil v0.2.22 :
            // « Entrée non régulière » sur le répertoire de dex de packageApk) :
            // haché RÉCURSIVEMENT plutôt que refusé — une mauvaise déclaration ne
            // doit pas priver la tâche de son statut À JOUR.
            hashDirectory(digest, file);
            return;
        }
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("Entrée non régulière : " + file);
        }
        uppercase(digest, prefix + ":" + normalize(file), digestFile(file));
    }

    private static void hashDirectory(MessageDigest digest, Path directory) {
        if (!Files.exists(directory)) {
            uppercase(digest, "dir:" + normalize(directory), "\u0000absent");
            return;
        }
        List<Path> files = new ArrayList<>();
        try (var paths = Files.walk(directory)) {
            paths.filter(Files::isRegularFile).forEach(files::add);
        } catch (IOException ioError) {
            throw new IllegalStateException("Répertoire d'entrée illisible : "
                    + directory + " (" + ioError.getMessage() + ")");
        }
        // Ordre déterministe : tri par chemin relatif.
        files.sort((a, b) -> directory.relativize(a).toString()
                .compareTo(directory.relativize(b).toString()));
        for (Path file : files) {
            if (Files.isSymbolicLink(file)) {
                throw new IllegalStateException(
                        "Lien symbolique refusé dans les entrées : " + file);
            }
            uppercase(digest, "dir:" + normalize(directory),
                    directory.relativize(file) + ":" + digestFile(file));
        }
    }

    private static String digestFile(Path file) {
        try {
            MessageDigest digest = newDigest();
            try (var entry = Files.newInputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = entry.read(buffer)) >= 0) {
                    digest.update(buffer, 0, read);
                }
            }
            return hex(digest.digest());
        } catch (IOException unreadable) {
            // Constat C-4 : jamais de digest silencieusement vide sur erreur de lecture.
            throw new IllegalStateException("Fichier d'entrée illisible : " + file
                    + " (" + unreadable.getMessage() + ")");
        }
    }

    /** L'empreinte SHA-256 d'une valeur textuelle (une propriété, la version). */
    private static String digestOf(String value) {
        MessageDigest digest = newDigest();
        digest.update(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return hex(digest.digest());
    }

    private static Path resolve(Path path, Path projectRoot) {
        return path.isAbsolute() ? path : projectRoot.resolve(path);
    }

    private static String normalize(Path path) {
        return path.toString().replace('\\', '/');
    }

    private static void uppercase(MessageDigest digest, String key, String value) {
        digest.update(key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        digest.update((byte) 0x1F);
        digest.update(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        digest.update((byte) 0x1E);
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 absent de la plate-forme", impossible);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte octet : bytes) {
            text.append(Character.forDigit((octet >> 4) & 0xF, 16));
            text.append(Character.forDigit(octet & 0xF, 16));
        }
        return text.toString();
    }
}
