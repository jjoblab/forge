package jo.forge.setup.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Utilitaires de fichiers de l'installateur : sommes SHA-256, écritures atomiques,
 * suppressions récursives sûres.
 *
 * <p>Écriture atomique : le contenu part dans un fichier temporaire voisin, est forcé
 * sur disque ({@code force}), puis renommé — un observateur ne voit jamais un état à
 * moitié écrit, et un écroulement laisse au pire un temporaire, jamais l'état corrompu
 * (engagement D-12 / constats C-2 et C-13 de la revue).</p>
 */
public final class Files2 {

    private Files2() {
        // Utilitaire statique : pas d'instanciation.
    }

    /**
     * Calcule la somme SHA-256 d'un fichier, en flux (aucun chargement complet).
     *
     * @param fichier fichier à hacher.
     * @return la somme en hexadécimal minuscule.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static String sha256(Path file) throws IOException {
        MessageDigest digest = newDigest();
        try (InputStream entry = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = entry.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
        }
        return hex(digest.digest());
    }

    /**
     * Calcule la somme SHA-256 d'un flux (aucun chargement complet — entrée zip
     * d'archive de composant, par exemple).
     *
     * @param entree flux à hacher (fermé par l'appelant).
     * @return la somme en hexadécimal minuscule.
     * @throws IOException en cas d'erreur de lecture.
     */
    public static String sha256(InputStream entry) throws IOException {
        MessageDigest digest = newDigest();
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = entry.read(buffer)) >= 0) {
            digest.update(buffer, 0, read);
        }
        return hex(digest.digest());
    }

    /**
     * Calcule la somme SHA-256 d'octets en mémoire (textes canoniques, empreintes
     * de contenu).
     *
     * @param octets octets à hacher.
     * @return la somme en hexadécimal minuscule.
     */
    public static String sha256(byte[] bytes) {
        return hex(newDigest().digest(bytes));
    }

    /**
     * Calcule la somme SHA-256 en échouant bruyamment : un fichier momentanément
     * illisible est une erreur, jamais un hachage silencieusement vide (leçon du
     * constat C-4 de la revue — pas de digest vide sur erreur d'E/S).
     *
     * @param fichier fichier à hacher.
     * @return la somme en hexadécimal minuscule.
     * @throws IllegalStateException si la lecture échoue.
     */
    public static String sha256Strict(Path file) {
        try {
            return sha256(file);
        } catch (IOException unreadable) {
            throw new IllegalStateException(
                    "Fichier illisible pendant le hachage : " + file, unreadable);
        }
    }

    /**
     * Écrit un fichier de façon atomique (temporaire voisin + renommage).
     *
     * @param cible   fichier final voulu.
     * @param contenu octets à écrire.
     * @throws IOException en cas d'erreur d'écriture ou de renommage.
     */
    public static void writeAtomic(Path target, byte[] contenu) throws IOException {
        Path temporary = target.resolveSibling(target.getFileName() + ".tmp-"
                + Long.toHexString(System.nanoTime()));
        try {
            java.io.OutputStream exited = Files.newOutputStream(temporary);
            try (java.io.OutputStream stream = exited) {
                stream.write(contenu);
                stream.flush();
            }
            // Force sur disque avant le renommage : l'état survit à une coupure brutale.
            try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                    temporary, java.nio.file.StandardOpenOption.READ)) {
                channel.force(true);
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * Supprime un répertoire entier, récursivement (les échecs individuels sont
     * tolérés et consignés par l'appelant via la valeur de retour).
     *
     * @param repertoire répertoire à supprimer.
     * @return {@code true} si tout a été supprimé.
     */
    public static boolean removeRecursivement(Path directory) {
        if (directory == null || !Files.exists(directory)) {
            return true;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Fichier occupé : la suppression du parent échouera et remontera.
                }
            });
        } catch (IOException failure) {
            return false;
        }
        return !Files.exists(directory);
    }

    /**
     * Crée un nouveau moteur de SHA-256.
     *
     * @return le moteur de hachage.
     */
    public static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 absent de la plate-forme", impossible);
        }
    }

    /**
     * Encode des octets en hexadécimal minuscule.
     *
     * @param octets octets à encoder.
     * @return la représentation hexadécimale.
     */
    public static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte octet : bytes) {
            text.append(Character.forDigit((octet >> 4) & 0xF, 16));
            text.append(Character.forDigit(octet & 0xF, 16));
        }
        return text.toString();
    }
}
