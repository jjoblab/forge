package jo.forge.engine.deps;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Transport des dépôts Maven : HTTP(S) strict, temporisations obligatoires, sommes
 * vérifiées, téléchargement en flux (jamais en mémoire).
 *
 * <p>Règles de sécurité (le moteur de référence accepte HTTP partout — constat
 * consigné dans la revue ; nous refusons) : une URL de dépôt doit être en
 * <strong>HTTPS</strong>, à l'exception de la boucle locale (développement et tests) ;
 * les redirections ne sont pas suivies automatiquement (pas de dégradation de
 * protocole).</p>
 *
 * <p>Intégrité : le fichier d'empreinte {@code .sha1} publié à côté de la ressource
 * est systématiquement téléchargé et comparé au flux reçu ; s'il est absent, un
 * avertissement est émis (politique consignée : refuser aurait exclu des dépôts réels
 * sans sommes) — les artefacts du MOTEUR, eux, exigent TOUJOURS une somme signée
 * (installateur, manifeste ECDSA).</p>
 *
 * <p><b>Progression et annulation</b> (v0.2.21) : chaque transfert observable
 * ({@link ProgressionTéléchargement} — début, avancement borné, fin) et annulable
 * ({@link Annulée} levée au premier tampon après la demande) : une résolution Compose
 * interrompue ne reste pas bloquée sur une lecture réseau longue, et l'utilisateur
 * voit chaque fichier qui passe au lieu d'un silence de plusieurs minutes.</p>
 */
public final class HttpTransport {

    /** Temps d'attente maximal à l'établissement d'une connexion. */
    static final Duration TIMEOUT_CONNECTION = Duration.ofSeconds(10);

    /** Temps d'attente maximal entre deux lectures. */
    static final Duration TIMEOUT_READ = Duration.ofSeconds(30);

    /** Taille maximale acceptée pour un fichier d'empreinte (défense). */
    private static final int SIZE_SUM_MAX = 1024;

    /** Taille de la mémoire tampon de flux. */
    private static final int SIZE_BUFFER = 64 * 1024;

    /** Écart minimal entre deux émissions d'avancement (128 Kio). */
    private static final long THRESHOLD_AVANCEMENT = 128 * 1024;

    private final Consumer<String> warnings;
    private final BooleanSupplier cancellation;
    private final DownloadProgress progress;

    /**
     * Crée le transport.
     *
     * @param avertissements consommateur d'avertissements (journal du build).
     */
    public HttpTransport(Consumer<String> warnings) {
        this(warnings, null, null);
    }

    /**
     * Crée le transport avec observation et annulation.
     *
     * @param avertissements consommateur d'avertissements (journal du build).
     * @param annulation     fournisseur d'annulation (null : jamais annulé) ; testé
     *                       avant chaque connexion et à chaque tampon reçu.
     * @param progression    observateur des transferts (null : silencieux).
     */
    public HttpTransport(Consumer<String> warnings, BooleanSupplier cancellation,
                         DownloadProgress progress) {
        this.warnings = warnings == null ? message -> { } : warnings;
        this.cancellation = cancellation;
        this.progress = progress == null ? new DownloadProgress() { } : progress;
    }

    /**
     * Valide l'URL d'un dépôt : HTTPS exigé, boucle locale tolérée.
     *
     * @param url l'URL du dépôt.
     * @throws ResolverException si le protocole est refusé.
     */
    public static void verifyUrlRepository(String url) {
        try {
            URI uri = URI.create(url);
            String schema = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
            String host = uri.getHost() == null ? "" : uri.getHost();
            boolean loopLocale = host.equals("localhost") || host.equals("127.0.0.1")
                    || host.equals("::1") || host.equals("[::1]");
            if (!"https".equals(schema) && !("http".equals(schema) && loopLocale)) {
                throw new ResolverException("Dépôt refusé (HTTPS exigé, HTTP toléré "
                        + "uniquement en boucle locale) : " + url);
            }
        } catch (ResolverException e) {
            throw e;
        } catch (Exception e) {
            throw new ResolverException("URL de dépôt invalide : " + url, e);
        }
    }

    /**
     * Télécharge une ressource vers un fichier, en flux, avec vérification de somme.
     *
     * @param url           URL complète de la ressource.
     * @param destination   fichier de destination (écrasé).
     * @param urlSomme      URL du fichier {@code .sha1} (ou null : aucune somme
     *                      publiée).
     * @return le digest SHA-256 du contenu reçu (pour la trace de build).
     * @throws IOException       erreur réseau ou d'écriture.
     * @throws ResolverException si la somme publiée ne correspond pas au contenu reçu.
     */
    public String downloadToFile(String url, Path destination, String urlSum)
            throws IOException {
        verifyCancellation(url);
        // Constat B-5 : la somme la plus FORTE publiée gagne — .sha256 d'abord
        // (de plus en plus de dépôts le publient), .sha1 (Maven classique) ensuite.
        // Vérifier sur la même origine protège de la corruption ; une somme plus
        // longue protège en plus des collisions construites du SHA-1.
        String sum256 = downloadSum(url + ".sha256", 64);
        String sumExpected = urlSum == null ? null : downloadSum(urlSum, 40);
        String resource = nameShort(url);
        byte[] buffer = new byte[SIZE_BUFFER];
        MessageDigest sha1 = digest("SHA-1");
        MessageDigest sha256 = digest("SHA-256");
        HttpURLConnection connection = open(url);
        int code = connection.getResponseCode();
        if (code == HttpURLConnection.HTTP_NOT_FOUND || code == 410) {
            throw new Introuvable(url);
        }
        if (code != HttpURLConnection.HTTP_OK) {
            throw new IOException("HTTP " + code + " pour " + url);
        }
        long total = connection.getContentLengthLong();
        Files.createDirectories(destination.getParent());
        // Correctif v0.4.2 (téléchargements parallèles d'une même coordonnée) : le
        // temporaire est UNIQUE par téléchargement — deux tâches peuvent vouloir la
        // MÊME coordonnée en parallèle (ex. la stdlib d'une bibliothèque et la
        // fermeture runtime de sa consommatrice) ; un temporaire partagé
        // (« <cible>.part ») faisait s'entrelacer les deux flux : somme invalide,
        // échec d'un téléchargement pourtant publié. Chaque écriture vit seule ;
        // le renommage atomique reste le seul moment exposé, et le perdant de la
        // course écrase avec le même contenu.
        Path temporary = Files.createTempFile(destination.getParent(),
                destination.getFileName().toString(), ".part");
        long read = 0;
        long lastAvancement = 0;
        progress.start(resource, total);
        try (InputStream entered = connection.getInputStream();
             OutputStream exited = Files.newOutputStream(temporary)) {
            int readBuffer;
            while ((readBuffer = entered.read(buffer)) >= 0) {
                if (cancellation != null && cancellation.getAsBoolean()) {
                    throw new Cancelled(url);
                }
                sha1.update(buffer, 0, readBuffer);
                sha256.update(buffer, 0, readBuffer);
                exited.write(buffer, 0, readBuffer);
                read += readBuffer;
                if (read - lastAvancement >= THRESHOLD_AVANCEMENT || (total >= 0
                        && read == total)) {
                    lastAvancement = read;
                    progress.ahead(read, total);
                }
            }
        } catch (IOException failure) {
            Files.deleteIfExists(temporary);
            throw failure;
        }
        if (sum256 != null) {
            String sumComputed = hex(sha256.digest());
            if (!sum256.equalsIgnoreCase(sumComputed)) {
                Files.deleteIfExists(temporary);
                throw new ResolverException("Intégrité refusée pour " + url
                        + " : sha256 attendu " + sum256 + ", calculé "
                        + sumComputed);
            }
        } else if (sumExpected != null) {
            String sumComputed = hex(sha1.digest());
            if (!sumExpected.equalsIgnoreCase(sumComputed)) {
                Files.deleteIfExists(temporary);
                throw new ResolverException("Intégrité refusée pour " + url
                        + " : sha1 attendu " + sumExpected + ", calculé "
                        + sumComputed);
            }
        } else {
            warnings.accept("aucune somme publiée pour " + url
                    + " — intégrité assurée par HTTPS seul");
        }
        try {
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException stepAtomic) {
            Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
        }
        progress.end(resource, read);
        return hex(sha256.digest());
    }

    /** Le fichier court d'une URL (dernier segment — lisible dans une console). */
    private static String nameShort(String url) {
        int bar = url.lastIndexOf('/');
        return bar >= 0 && bar < url.length() - 1
                ? url.substring(bar + 1) : url;
    }

    /** Lève avant toute connexion si l'annulation est déjà demandée. */
    private void verifyCancellation(String url) throws Cancelled {
        if (cancellation != null && cancellation.getAsBoolean()) {
            throw new Cancelled(url);
        }
    }

    /**
     * Lit le fichier de somme publié à côté de la ressource, borné et validé :
     * le texte doit être une empreinte hexadécimale de la longueur attendue (40
     * pour SHA-1, 64 pour SHA-256) — une page d'erreur servie avec un code 200
     * ne doit jamais passer pour une somme (constat B-5).
     */
    private String downloadSum(String urlSum, int lengthExpected) {
        try {
            HttpURLConnection connection = open(urlSum);
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                return null;
            }
            if (connection.getContentLengthLong() > SIZE_SUM_MAX) {
                return null;
            }
            try (InputStream entered = connection.getInputStream()) {
                byte[] bytes = entered.readNBytes(SIZE_SUM_MAX);
                String text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
                        .trim();
                // Format Maven : "somme" ou "somme  nom-du-fichier".
                int espace = text.indexOf(' ');
                String sum = espace > 0 ? text.substring(0, espace) : text;
                if (sum.length() != lengthExpected
                        || !sum.matches("[0-9a-fA-F]+")) {
                    return null; // Pas une empreinte de l'algorithme attendu.
                }
                return sum;
            }
        } catch (IOException | RuntimeException e) {
            warnings.accept("somme illisible pour " + urlSum
                    + " (" + e.getMessage() + ") — téléchargement non vérifié");
            return null;
        }
    }

    /**
     * Ouvre une connexion avec temporisations et sans suivi de redirection.
     */
    private static HttpURLConnection open(String url) throws IOException {
        URL target = new URL(url);
        HttpURLConnection connection = (HttpURLConnection) target.openConnection();
        connection.setConnectTimeout((int) TIMEOUT_CONNECTION.toMillis());
        connection.setReadTimeout((int) TIMEOUT_READ.toMillis());
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("User-Agent", "Forge-moteur/0.2");
        return connection;
    }

    private static MessageDigest digest(String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (Exception impossible) {
            throw new IllegalStateException(algorithm + " absent de la plate-forme",
                    impossible);
        }
    }

    private static String hex(byte[] sum) {
        StringBuilder text = new StringBuilder(sum.length * 2);
        for (byte octet : sum) {
            text.append(Character.forDigit((octet >> 4) & 0xF, 16));
            text.append(Character.forDigit(octet & 0xF, 16));
        }
        return text.toString();
    }

    /** Signal d'absence définitive (à mémoriser dans le cache négatif). */
    static final class Introuvable extends IOException {

        private static final long serialVersionUID = 1L;

        Introuvable(String url) {
            super("introuvable : " + url);
        }
    }

    /** Signal d'annulation demandée pendant un transfert (jamais une erreur réseau). */
    static final class Cancelled extends IOException {

        private static final long serialVersionUID = 1L;

        Cancelled(String url) {
            super("téléchargement annulé : " + url);
        }
    }
}
