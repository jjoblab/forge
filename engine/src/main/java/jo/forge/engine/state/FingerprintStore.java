package jo.forge.engine.state;

import jo.forge.engine.exec.UpToDateOracle;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskIO;

import jo.forge.engine.text.Texts;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Magasin persistant des empreintes de tâches : un fichier par tâche sous
 * {@code state/tasks/}, nom <em>injectif</em> (hexadécimal du nom — constat C-3),
 * écriture atomique (temporaire + renommage — constats C-2 et C-13), en-tête magique
 * + version + somme de contrôle de la charge utile.
 *
 * <p>Corruption : un enregistrement illisible (magic, version inconnue, somme
 * invalide) est traité comme <em>périmé</em> — la tâche est ré-exécutée, jamais
 * déclarée à jour sur la foi d'un fichier douteux ; un avertissement est journalisé
 * via le consommateur fourni au constructeur.</p>
 */
public final class FingerprintStore implements UpToDateOracle {

    /** Magie d'en-tête des enregistrements. */
    private static final int MAGIC = 0x46525354; // "FRST"

    /** Version courante du format d'enregistrement. */
    private static final int FORMAT_VERSION = 1;

    private final Path tasksDir;
    private final Path projectRoot;
    private final WarningListener warnings;
    private final Texts texts;

    /** Consommateur d'avertissements (corruption, réinitialisation). */
    public interface WarningListener {

        /**
         * Appelé pour un avertissement non fatal du magasin.
         *
         * @param message l'avertissement.
         */
        void warn(String message);
    }

    /**
     * Crée le magasin.
     *
     * @param stateDir    répertoire d'état ({@code state/}) ; les enregistrements vont
     *                    dans {@code state/tasks/}.
     * @param projectRoot racine du projet (normalisation des chemins d'entrées).
     * @param warnings    consommateur d'avertissements (peut être nul).
     */
    public FingerprintStore(Path stateDir, Path projectRoot, WarningListener warnings) {
        this(stateDir, projectRoot, warnings, Texts.FRENCH);
    }

    /**
     * Crée le magasin dans la langue du build (protocole 8 — les
     * avertissements partent sur le canal, dans la langue demandée).
     *
     * @param stateDir    répertoire d'état ({@code state/}).
     * @param projectRoot racine du projet (normalisation des chemins d'entrées).
     * @param warnings    consommateur d'avertissements (peut être nul).
     * @param texts       le catalogue de la langue du build.
     */
    public FingerprintStore(Path stateDir, Path projectRoot, WarningListener warnings,
                            Texts texts) {
        this.tasksDir = stateDir.resolve("tasks");
        this.projectRoot = projectRoot;
        this.warnings = warnings == null ? message -> { } : warnings;
        this.texts = java.util.Objects.requireNonNull(texts, "texts");
    }

    @Override
    public boolean isUpToDate(Task task) {
        Path rec = fileOf(task.name());
        if (!Files.exists(rec)) {
            return false;
        }
        Enregistrement read = read(rec, task.name());
        if (read == null) {
            return false; // Corrompu : périmé par sécurité.
        }
        String current;
        try {
            current = TaskFingerprints.compute(task.io(), projectRoot);
        } catch (IllegalStateException unreadable) {
            warnings.warn(texts.fingerprintUnreadable(task.name(),
                    unreadable.getMessage()));
            return false;
        }
        if (!read.fingerprint.equals(current)) {
            return false;
        }
        if (!TaskFingerprints.outputsExist(task.io(), projectRoot)) {
            warnings.warn(texts.fingerprintOutputsMissing(task.name()));
            return false;
        }
        return true;
    }

    @Override
    public void recordSuccess(Task task) {
        String fingerprint;
        try {
            fingerprint = TaskFingerprints.compute(task.io(), projectRoot);
        } catch (IllegalStateException unreadable) {
            // Le succès est enregistré sans empreinte exploitable : prochain passage
            // ré-exécuté (sûr, jamais faux up-to-date).
            warnings.warn(texts.fingerprintImpossible(task.name(),
                    unreadable.getMessage()));
            return;
        }
        List<String> outputs = new ArrayList<>();
        task.io().outputPaths().forEach(exited ->
                outputs.add(exited.toString().replace('\\', '/')));
        write(fileOf(task.name()), new Enregistrement(fingerprint, outputs));
    }

    /**
     * Chemin d'enregistrement d'une tâche : encodage injectif du nom (hexadécimal),
     * deux noms distincts ne partagent jamais leur fichier (constat C-3).
     */
    private Path fileOf(String nameTask) {
        StringBuilder hex = new StringBuilder();
        for (byte octet : nameTask.getBytes(StandardCharsets.UTF_8)) {
            hex.append(String.format("%02x", octet));
        }
        return tasksDir.resolve(hex + ".state");
    }

    /**
     * Lit un enregistrement ; {@code null} si corrompu (avec avertissement).
     */
    private Enregistrement read(Path file, String nameTask) {
        try {
            byte[] contenu = Files.readAllBytes(file);
            DataInputStream in = new DataInputStream(
                    new ByteArrayInputStream(contenu));
            if (in.readInt() != MAGIC) {
                warnings.warn(texts.fingerprintCorrupted(nameTask));
                return null;
            }
            if (in.readInt() != FORMAT_VERSION) {
                warnings.warn(texts.fingerprintUnknownFormat(nameTask));
                return null;
            }
            int length = in.readInt();
            if (length < 0 || length > contenu.length) {
                warnings.warn(texts.fingerprintCorruptedLength(nameTask));
                return null;
            }
            byte[] load = new byte[length];
            in.readFully(load);
            String sum = hex(digest(load));
            String expected = in.readUTF();
            if (!sum.equals(expected)) {
                warnings.warn(texts.fingerprintCorruptedDigest(nameTask));
                return null;
            }
            DataInputStream loadIn = new DataInputStream(
                    new ByteArrayInputStream(load));
            return new Enregistrement(loadIn.readUTF(), readList(loadIn));
        } catch (IOException | RuntimeException failure) {
            warnings.warn(texts.fingerprintUnreadableRecord(nameTask,
                    failure.getClass().getSimpleName()));
            return null;
        }
    }

    /**
     * Écrit un enregistrement atomiquement : sérialisation, somme, temporaire voisin,
     * renommage.
     */
    private void write(Path file, Enregistrement rec) {
        try {
            ByteArrayOutputStream load = new ByteArrayOutputStream();
            DataOutputStream loadOut = new DataOutputStream(load);
            loadOut.writeUTF(rec.fingerprint);
            loadOut.writeInt(rec.outputs.size());
            for (String exited : rec.outputs) {
                loadOut.writeUTF(exited);
            }
            byte[] bytes = load.toByteArray();

            Files.createDirectories(tasksDir);
            ByteArrayOutputStream complete = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(complete);
            out.writeInt(MAGIC);
            out.writeInt(FORMAT_VERSION);
            out.writeInt(bytes.length);
            out.write(bytes);
            out.writeUTF(hex(digest(bytes)));

            Path temporary = file.resolveSibling(
                    file.getFileName() + ".tmp-" + Long.toHexString(System.nanoTime()));
            Files.write(temporary, complete.toByteArray());
            Files.move(temporary, file,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException failure) {
            warnings.warn(texts.fingerprintUnwritable(failure.getMessage()));
        }
    }

    private static List<String> readList(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > 100000) {
            throw new IOException("taille de liste invalide : " + size);
        }
        List<String> values = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            values.add(in.readUTF());
        }
        return values;
    }

    private static byte[] digest(byte[] bytes) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 absent", impossible);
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

    /** Enregistrement sérialisé d'un passage réussi. */
    private record Enregistrement(String fingerprint, List<String> outputs) {
    }
}
