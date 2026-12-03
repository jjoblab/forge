package jo.forge.setup.install;

import jo.forge.setup.download.InstallException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Extraction d'archives ZIP avec garde anti-traversée de chemin (zip-slip) et plafond
 * de taille (protection contre les bombes zip).
 *
 * <p>Chaque nom d'entrée est validé : refus des chemins absolus, des segments
 * {@code ..}, des composants vides ou « disque » ; la cible canonisée doit rester sous
 * le répertoire d'extraction. Un plafond de taille totale protège contre les archives
 * explosives. L'extraction est en flux : aucun chargement complet en mémoire
 * (engagement de sobriété mémoire du cahier des charges).</p>
 */
public final class ArchiveExtractor {

    /** Plafond par défaut de taille totale décompressée : 512 Mo. */
    public static final long DEFAULT_MAX_TOTAL_BYTES = 512L * 1024 * 1024;

    /** Plafond par défaut du nombre d'entrées d'une archive (constat B-3). */
    public static final int DEFAULT_MAX_ENTRIES = 100000;

    private final long maxTotalBytes;

    /** Plafond effectif du nombre d'entrées (raccourci par les tests). */
    private final int maxEntries;

    /**
     * Crée un extracteur avec le plafond par défaut.
     */
    public ArchiveExtractor() {
        this(DEFAULT_MAX_TOTAL_BYTES);
    }

    /**
     * Crée un extracteur avec un plafond explicite.
     *
     * @param maxTotalBytes taille totale décompressée maximale acceptée.
     */
    public ArchiveExtractor(long maxTotalBytes) {
        this(maxTotalBytes, DEFAULT_MAX_ENTRIES);
    }

    /**
     * Crée un extracteur avec plafonds explicites (tests : des plafonds courts
     * rendent les bombes observables sans mégaoctets).
     *
     * @param maxTotalBytes taille totale décompressée maximale acceptée.
     * @param maxEntrées    nombre maximal d'entrées acceptées.
     */
    ArchiveExtractor(long maxTotalBytes, int maxEntries) {
        this.maxTotalBytes = maxTotalBytes;
        this.maxEntries = maxEntries;
    }

    /**
     * Extrait une archive ZIP dans un répertoire cible (créé s'il n'existe pas).
     *
     * @param archive  fichier ZIP à extraire.
     * @param cible    répertoire de destination.
     * @throws InstallException si une entrée tente de sortir du répertoire cible
     *                          (zip-slip), si le plafond de taille est dépassé ou en cas
     *                          d'erreur d'entrée/sortie.
     */
    public void extract(Path archive, Path target) {
        long total = 0;
        int entries = 0;
        try {
            Files.createDirectories(target);
            try (InputStream file = Files.newInputStream(archive);
                 ZipInputStream zip = new ZipInputStream(file)) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    if (++entries > maxEntries) {
                        throw new InstallException("Archive à trop d'entrées (plafond "
                                + maxEntries + ") — bombe probable");
                    }
                    Path destination = validateEntry(entry, target);
                    if (entry.isDirectory()) {
                        Files.createDirectories(destination);
                    } else {
                        Files.createDirectories(destination.getParent());
                        // Constat B-3 : le plafond est contrôlé DANS la copie — une
                        // seule entrée « bombe » pouvait auparavant écrire bien au-delà
                        // du plafond sur le disque avant d'être détectée après coup.
                        total += copy(zip, destination, maxTotalBytes - total);
                    }
                    zip.closeEntry();
                }
            }
        } catch (IOException ioError) {
            throw new InstallException("Extraction impossible : " + ioError.getMessage(),
                    ioError);
        }
    }

    /**
     * Valide le nom d'une entrée et retourne sa destination sûre.
     */
    private Path validateEntry(ZipEntry entry, Path target) {
        String name = entry.getName();
        if (name == null || name.isEmpty()) {
            throw new InstallException("Entrée d'archive sans nom");
        }
        if (name.startsWith("/") || name.contains(":") || name.startsWith("\\")) {
            throw new InstallException("Chemin d'entrée absolu refusé : " + name);
        }
        Path relative = Path.of(name.replace('\\', '/'));
        for (Path segment : relative) {
            String text = segment.toString();
            if (text.isEmpty() || text.equals("..")) {
                throw new InstallException("Traversée de chemin refusée dans l'archive : "
                        + name);
            }
        }
        Path destination = target.resolve(relative).normalize();
        if (!destination.startsWith(target.normalize())) {
            throw new InstallException("Entrée d'archive hors cible refusée : " + name);
        }
        return destination;
    }

    /**
     * Copie le flux courant vers sa destination, en refusant de dépasser le plafond
     * RESTANT : l'exception part au premier octet de trop, PENDANT la copie (constat
     * B-3) — l'entrée fautive est interrompue, pas écrite en entier d'abord.
     */
    private long copy(ZipInputStream zip, Path destination, long reste)
            throws IOException {
        long copies = 0;
        try (java.io.OutputStream exited = Files.newOutputStream(destination)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = zip.read(buffer)) >= 0) {
                copies += read;
                if (copies > reste) {
                    throw new InstallException("Archive trop volumineuse après "
                            + "décompression (plafond " + maxTotalBytes
                            + " octets) — entrée interrompue à " + copies + " octets");
                }
                exited.write(buffer, 0, read);
            }
        }
        return copies;
    }
}
