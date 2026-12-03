package jo.forge.setup.download;

import jo.forge.setup.manifest.ComponentManifest;
import jo.forge.setup.util.Files2;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;

/**
 * Téléchargeur reprenable : écrit dans un {@code .part}, reprend par requête
 * {@code Range} quand le serveur le permet, vérifie la somme SHA-256 en fin de parcours.
 *
 * <p>Corrige les constats S-1 (aucune vérification d'intégrité) et P-4 (aucune reprise)
 * de la revue : un échec à 90 % repart de là où il s'est arrêté ; un contenu altéré est
 * rejeté net, jamais installé. HTTPS obligatoire — refus immédiat de toute autre
 * scheme (constat S-2).</p>
 *
 * <p>Thread-sûreté : une instance traite un téléchargement à la fois ; l'annulation se
 * fait par {@link CancellationToken} depuis un autre thread.</p>
 */
public final class Downloader {

    /** Délai de connexion en millisecondes. */
    private static final int CONNECT_TIMEOUT_MS = 10000;

    /** Délai de lecture en millisecondes. */
    private static final int READ_TIMEOUT_MS = 30000;

    /** Schémas acceptés par le constructeur public : HTTPS obligatoire (constat S-2). */
    private static final java.util.Set<String> HTTPS_SINGLE = java.util.Set.of("https");

    private final Path downloadsDir;
    private final java.util.Set<String> allowedSchemes;

    /**
     * Crée le téléchargeur pour le répertoire de téléchargements donné — HTTPS seul.
     *
     * @param downloadsDir répertoire des {@code .part} et archives complètes.
     */
    public Downloader(Path downloadsDir) {
        this(downloadsDir, HTTPS_SINGLE);
    }

    /**
     * Constructeur d'injection : schémas acceptés explicites. Réservé aux tests (serveur
     * HTTP local) et au câblage avancé — la production passe par le constructeur à un
     * argument (HTTPS strict) et le manifeste n'accepte que des URLs HTTPS.
     *
     * @param downloadsDir répertoire des téléchargements.
     * @param allowedSchemes schémas acceptés.
     */
    public Downloader(Path downloadsDir, java.util.Set<String> allowedSchemes) {
        this.downloadsDir = downloadsDir;
        this.allowedSchemes = java.util.Set.copyOf(allowedSchemes);
    }

    /**
     * Télécharge (ou reprend, ou réutilise) l'archive d'un composant.
     *
     * @param component composant à télécharger (somme et taille attendues).
     * @param progress  rapporteur de progression (octets reçus, total) ; peut être nul.
     * @param cancel    jeton d'annulation ; le partiel est conservé pour reprise.
     * @return le chemin de l'archive complète vérifiée.
     * @throws InstallCancelledException si annulation demandée.
     * @throws InstallException          en cas d'erreur réseau ou d'intégrité.
     */
    public Path download(ComponentManifest component, ProgressListener progress,
                         CancellationToken cancel) {
        try {
            Files.createDirectories(downloadsDir);
        } catch (IOException ioError) {
            throw new InstallException("Répertoire de téléchargement inaccessible : "
                    + ioError.getMessage());
        }
        Path target = downloadsDir.resolve(archiveName(component));
        Path partial = target.resolveSibling(target.getFileName() + ".part");

        // Archive déjà complète et valide : réutilisation (reprise après coupure globale).
        if (Files.exists(target)) {
            verify(target, component);
            return target;
        }

        long alreadyReceived = Files.exists(partial) ? sizeOf(partial) : 0;
        if (alreadyReceived > component.size()) {
            // Partiel incohérent (manifeste changé) : on repart de zéro.
            remove(partial);
            alreadyReceived = 0;
        }

        Exception lastError = null;
        for (String url : component.urls()) {
            cancel.check();
            try {
                downloadSince(url, partial, alreadyReceived, component, progress, cancel);
                verify(target, component);
                return target;
            } catch (InstallCancelledException cancellation) {
                throw cancellation;
            } catch (Exception errorMirror) {
                lastError = errorMirror;
                // Miroir suivant ; le partiel sert de point de reprise.
            }
        }
        throw new InstallException("Téléchargement de " + component.id()
                + " impossible après tous les miroirs : "
                + (lastError == null ? "aucune URL" : dernereMessage(lastError)),
                lastError);
    }

    /**
     * Télécharge depuis une URL, en reprenant si le serveur le permet.
     */
    private void downloadSince(String urlText, Path partial, long alreadyReceived,
                                   ComponentManifest component, ProgressListener progress,
                                   CancellationToken cancel) throws IOException {
        URL url = new URL(urlText);
        if (!allowedSchemes.contains(url.getProtocol())) {
            throw new InstallException("Schéma d'URL refusé pour " + component.id()
                    + " : " + url.getProtocol());
        }
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            if (alreadyReceived > 0) {
                connection.setRequestProperty("Range", "bytes=" + alreadyReceived + "-");
            }
            boolean resumeRequested = alreadyReceived > 0;
            int code = connection.getResponseCode();
            // Reprise acceptée seulement si on l'a demandée ET que le partiel existe
            // encore (un serveur fautif peut répondre 206 sans demande : téléchargement
            // complet déguisé, à traiter comme tel).
            boolean resume = code == HttpURLConnection.HTTP_PARTIAL
                    && resumeRequested && Files.exists(partial);
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                throw new IOException("HTTP " + code + " pour " + urlText);
            }
            long totalExpected = resume ? alreadyReceived + connection.getContentLengthLong()
                    : connection.getContentLengthLong();
            if (!resume && alreadyReceived > 0) {
                // Le serveur ignore Range (ou le partiel a disparu) : repart de zéro.
                remove(partial);
            }

            // CREATE avec APPEND : crée le partiel s'il a disparu, sinon ajoute à la suite.
            StandardOpenOption[] options = resume
                    ? new StandardOpenOption[]{StandardOpenOption.APPEND,
                            StandardOpenOption.WRITE, StandardOpenOption.CREATE}
                    : new StandardOpenOption[]{StandardOpenOption.CREATE,
                            StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING};
            try (InputStream entry = connection.getInputStream();
                 OutputStream exited = Files.newOutputStream(partial, options)) {
                byte[] buffer = new byte[64 * 1024];
                long received = resume ? alreadyReceived : 0;
                int read;
                while ((read = entry.read(buffer)) >= 0) {
                    cancel.check();
                    exited.write(buffer, 0, read);
                    received += read;
                    if (received > component.size()) {
                        throw new IOException("Archive plus grande que la taille annoncée");
                    }
                    if (progress != null) {
                        progress.onProgress(received, totalExpected > 0 ? totalExpected
                                : component.size());
                    }
                }
                exited.flush();
            }

            long sizeFinal = sizeOf(partial);
            if (sizeFinal != component.size()) {
                throw new IOException("Taille reçue " + sizeFinal
                        + " différente de l'annoncée " + component.size());
            }
            // Somme vérifiée sur le fichier complet (une reprise n'a lu que la fin).
            String sum = Files2.sha256(partial);
            if (!sum.equals(component.sha256())) {
                remove(partial);
                throw new IOException("SHA-256 invalide pour " + component.id());
            }
            Files.move(partial, partial.resolveSibling(
                    archiveName(component)), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } finally {
            connection.disconnect();
        }
    }

    /**
     * Vérifie somme et taille d'une archive déjà présente.
     */
    private void verify(Path archive, ComponentManifest component) {
        try {
            if (Files.size(archive) != component.size()) {
                throw new InstallException("Archive " + component.id()
                        + " de taille inattendue : re-téléchargement nécessaire");
            }
            if (!Files2.sha256(archive).equals(component.sha256())) {
                Files.deleteIfExists(archive);
                throw new InstallException("Archive " + component.id()
                        + " altérée : supprimée, re-téléchargement nécessaire");
            }
        } catch (IOException ioError) {
            throw new InstallException("Vérification de " + component.id()
                    + " impossible : " + ioError.getMessage(), ioError);
        }
    }

    /**
     * Nom de fichier canonique de l'archive d'un composant.
     */
    public static String archiveName(ComponentManifest component) {
        return component.id() + "-" + component.version() + ".zip";
    }

    private static long sizeOf(Path file) {
        try {
            return Files.size(file);
        } catch (IOException absent) {
            return 0;
        }
    }

    private static void remove(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // Si la suppression échoue, l'écrasement TRUNCATE s'en chargera.
        }
    }

    private static String dernereMessage(Exception error) {
        return error.getMessage() == null ? error.getClass().getSimpleName()
                : error.getMessage();
    }

    /** Rapporteur de progression de téléchargement. */
    @FunctionalInterface
    public interface ProgressListener {

        /**
         * Appelé régulièrement pendant le téléchargement.
         *
         * @param bytesReceived octets reçus au total (reprise incluse).
         * @param bytesTotal    total attendu (annoncé), -1 si inconnu.
         */
        void onProgress(long bytesReceived, long bytesTotal);
    }
}
