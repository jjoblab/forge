package jo.forge.engine.deps;

import jo.forge.engine.EngineVersion;
import jo.forge.engine.text.Texts;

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
 * les redirections sont suivies MANUELLEMENT et bornées (constat B9) — toute
 * dégradation de protocole (HTTPS → HTTP hors boucle locale) est refusée avec
 * un message qui la nomme, et une chaîne trop longue s'épuise vite.</p>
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

    /**
     * Période minimale entre deux émissions d'avancement (constat B5 : la
     * cadence est calée sur le TEMPS, pas sur les octets — à 20 Ko/s un seuil
     * d'octets laisse l'application paraître figée, à 10 Mo/s il inonde le
     * canal d'environ 80 événements par seconde et par fichier).
     */
    static final long PERIOD_AVANCEMENT_MS = 250;

    /**
     * Nombre maximal de redirections suivies (constat B9) — la limite de
     * curl par défaut, assez pour tout dépôt réel, assez courte pour qu'une
     * boucle s'épuise VITE avec un message clair.
     */
    private static final int REDIRECTS_MAX = 5;

    /**
     * Tentatives totales d'un téléchargement (constat B11) : une coupure
     * transitoire (délai, 5xx, DNS) ne fait plus échouer le build — Gradle
     * réessaie, nous aussi. Trois essais, dosés par un repos croissant.
     */
    private static final int ATTEMPTS_MAX = 3;

    /** Repos avant chaque nouvelle tentative (croissant : 500 ms, 1 s). */
    private static final long[] BACKOFFS_MS = {500, 1000};

    /** Séquence des identifiants de téléchargement (unique par processus). */
    private static final java.util.concurrent.atomic.AtomicLong SEQUENCE =
            new java.util.concurrent.atomic.AtomicLong();

    private final Consumer<String> warnings;
    private final BooleanSupplier cancellation;
    private final DownloadProgress progress;
    /** La langue des messages (constat §6 : plus de français codé en dur). */
    private final Texts texts;

    /**
     * Crée le transport.
     *
     * @param avertissements consommateur d'avertissements (journal du build).
     */
    public HttpTransport(Consumer<String> warnings) {
        this(warnings, null, null);
    }

    /**
     * Crée le transport dans la LANGUE du build (constat §6).
     *
     * @param avertissements consommateur d'avertissements (journal du build).
     * @param annulation     fournisseur d'annulation (null : jamais annulé).
     * @param progression    observateur des transferts (null : silencieux).
     * @param texts          le catalogue de la langue du build.
     */
    public HttpTransport(Consumer<String> warnings, BooleanSupplier cancellation,
                         DownloadProgress progress, Texts texts) {
        this.warnings = warnings == null ? message -> { } : warnings;
        this.cancellation = cancellation;
        this.progress = progress == null ? new DownloadProgress() { } : progress;
        this.texts = texts == null ? Texts.FRENCH : texts;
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
        this(warnings, cancellation, progress, Texts.FRENCH);
    }

    /**
     * Valide l'URL d'un dépôt : HTTPS exigé, boucle locale tolérée.
     *
     * @param url l'URL du dépôt.
     * @throws ResolverException si le protocole est refusé.
     */
    public void verifyUrlRepository(String url) {
        try {
            URI uri = URI.create(url);
            String schema = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
            String host = uri.getHost() == null ? "" : uri.getHost();
            boolean loopLocale = host.equals("localhost") || host.equals("127.0.0.1")
                    || host.equals("::1") || host.equals("[::1]");
            if (!"https".equals(schema) && !("http".equals(schema) && loopLocale)) {
                throw new ResolverException(texts.repositoryRefused(url));
            }
        } catch (ResolverException e) {
            throw e;
        } catch (Exception e) {
            throw new ResolverException(texts.repositoryUrlInvalid(url), e);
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
        return downloadToFile(url, destination, urlSum, "", "");
    }

    /**
     * Télécharge une ressource vers un fichier, avec SON CONTEXTE (constats
     * B1-B3) : la coordonnée Maven et le dépôt d'origine accompagnent chaque
     * événement de progression — l'application peut dire « depuis dl.google.com »
     * et rattacher chaque avancement à son fichier. Tout téléchargement DÉBUTÉ
     * a exactement une issue — {@code end} en succès, {@code failed} sinon.
     *
     * @param url           URL complète de la ressource.
     * @param destination   fichier de destination (écrasé).
     * @param urlSomme      URL du fichier {@code .sha1} (ou null : aucune somme
     *                      publiée).
     * @param coordonnée    coordonnée Maven ({@code g:a:v}), ou chaîne vide.
     * @param dépôt         dépôt d'origine (URL), ou chaîne vide.
     * @return le digest SHA-256 du contenu reçu (pour la trace de build).
     * @throws IOException       erreur réseau ou d'écriture.
     * @throws ResolverException si la somme publiée ne correspond pas au contenu reçu.
     */
    public String downloadToFile(String url, Path destination, String urlSum,
                                 String coordinate, String repository)
            throws IOException {
        verifyCancellation(url);
        // Constat B11 : une erreur TRANSITOIRE (délai de connexion ou de lecture,
        // DNS, 5xx) se réessaie — une seule coupure de réseau mobile ne fait plus
        // échouer le build. L'annulation, l'absence définitive (404/410) et le
        // refus d'intégrité ne se réessaient JAMAIS (ils sont déterministes).
        IOException lastFailure = null;
        for (int attempt = 1; attempt <= ATTEMPTS_MAX; attempt++) {
            try {
                return downloadToFileOnce(url, destination, urlSum,
                        coordinate, repository);
            } catch (Cancelled | NotFound interruption) {
                throw interruption;
            } catch (IOException failure) {
                if (!isTransient(failure) || attempt == ATTEMPTS_MAX) {
                    throw failure;
                }
                lastFailure = failure;
                warnings.accept(texts.retryAttempt(attempt, ATTEMPTS_MAX,
                        nameShort(url), causeReadable(failure)));
                sleepBackoff(url, attempt);
            }
        }
        throw lastFailure == null ? new IOException("téléchargement impossible : " + url)
                : lastFailure;
    }

    /** Un échec est-il TRANSITOIRE (réessayable) ? Délais, DNS, connexion, 5xx. */
    private static boolean isTransient(IOException failure) {
        if (failure instanceof java.net.SocketTimeoutException
                || failure instanceof java.net.ConnectException
                || failure instanceof java.net.UnknownHostException) {
            return true;
        }
        // HTTP 5xx : le serveur est en peine — réessayer peut suffire (un dépôt
        // saturé refuse puis sert).
        String message = String.valueOf(failure.getMessage());
        return message.startsWith("HTTP 5");
    }

    /** Repose avant la nouvelle tentative — l'annulation coupe l'attente. */
    private void sleepBackoff(String url, int attempt) throws IOException {
        long rest = BACKOFFS_MS[Math.min(attempt - 1, BACKOFFS_MS.length - 1)];
        long end = System.currentTimeMillis() + rest;
        while (System.currentTimeMillis() < end) {
            if (cancellation != null && cancellation.getAsBoolean()) {
                throw new Cancelled(url);
            }
            try {
                Thread.sleep(Math.min(50, Math.max(1, end - System.currentTimeMillis())));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new Cancelled(url);
            }
        }
    }

    /** Le corps d'un téléchargement : UNE tentative, sommes puis transfert. */
    private String downloadToFileOnce(String url, Path destination, String urlSum,
                                      String coordinate, String repository)
            throws IOException {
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
            drain(connection);
            throw new NotFound(url);
        }
        if (code != HttpURLConnection.HTTP_OK) {
            drain(connection);
            throw new IOException(texts.httpCode(code, url));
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
        // Constat B1-B3 : le téléchargement est IDENTIFIÉ (id unique, ressource
        // remplie, coordonnée et dépôt portés) et son issue est GARANTIE — end
        // en succès, failed en échec, jamais un orphelin « en cours ».
        DownloadProgress.Download download = new DownloadProgress.Download(
                SEQUENCE.incrementAndGet(), coordinate, repository, resource, total);
        progress.start(download);
        try {
            transfer(connection, temporary, download, buffer, sha1, sha256);
            read = Files.size(temporary);
            verifySum(url, sum256, sumExpected, sha1, sha256);
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException stepAtomic) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | ResolverException failure) {
            Files.deleteIfExists(temporary);
            // Constat B3 : l'échec EST un événement — l'application ferme la
            // barre, le message dit pourquoi (annulation, réseau, intégrité).
            progress.failed(download, read, causeReadable(failure));
            throw failure;
        }
        progress.end(download, read);
        return hex(sha256.digest());
    }

    /** Lit le flux vers le temporaire : avancement cadencé dans le temps (B5). */
    private void transfer(HttpURLConnection connection, Path temporary,
                          DownloadProgress.Download download, byte[] buffer,
                          MessageDigest sha1, MessageDigest sha256) throws IOException {
        long lastEmission = 0;
        long read = 0;
        try (InputStream entered = connection.getInputStream();
             OutputStream exited = Files.newOutputStream(temporary)) {
            int readBuffer;
            while ((readBuffer = entered.read(buffer)) >= 0) {
                if (cancellation != null && cancellation.getAsBoolean()) {
                    throw new Cancelled(download.resource());
                }
                sha1.update(buffer, 0, readBuffer);
                sha256.update(buffer, 0, readBuffer);
                exited.write(buffer, 0, readBuffer);
                read += readBuffer;
                // Cadence TEMPORELLE (B5) : au plus un événement tous les 250 ms,
                // toujours le DERNIER octet (l'issue arrive complète) — plus
                // jamais 80 événements/s sur un lien rapide, plus jamais 6 s
                // de silence sur un lien lent.
                long now = System.currentTimeMillis();
                if (read == download.totalExpected()
                        || now - lastEmission >= PERIOD_AVANCEMENT_MS) {
                    lastEmission = now;
                    progress.ahead(download, read);
                }
            }
        }
    }

    /** Vérifie la somme publiée contre le contenu reçu (refus = échec, B3). */
    private void verifySum(String url, String sum256, String sumExpected,
                           MessageDigest sha1, MessageDigest sha256) {
        if (sum256 != null) {
            String sumComputed = hex(sha256.digest());
            if (!sum256.equalsIgnoreCase(sumComputed)) {
                throw new ResolverException(texts.integrityRefused(url, "sha256",
                        sum256, sumComputed));
            }
        } else if (sumExpected != null) {
            String sumComputed = hex(sha1.digest());
            if (!sumExpected.equalsIgnoreCase(sumComputed)) {
                throw new ResolverException(texts.integrityRefused(url, "sha1",
                        sumExpected, sumComputed));
            }
        } else {
            warnings.accept(texts.noChecksumPublished(url));
        }
    }

    /** La cause lisible d'un échec de téléchargement (B3 : le message dit pourquoi). */
    private static String causeReadable(Exception failure) {
        if (failure instanceof Cancelled) {
            return "annulé";
        }
        return failure.getMessage() == null
                ? failure.getClass().getSimpleName() : failure.getMessage();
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
                // Épuiser le flux d'erreur : sans lui la connexion ne REJOINT
                // PAS le bassin de réutilisation — chaque sonde de somme
                // absente (404 du .sha256, la quasi-totalité des dépôts)
                // coûtait une poignée de main TLS complète (rapport appareil
                // v0.4.12 : les minutes de résolution vivaient aussi là).
                drain(connection);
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
            warnings.accept(texts.checksumUnreadable(urlSum,
                    String.valueOf(e.getMessage())));
            return null;
        }
    }

    /**
     * Épuise le flux d'erreur d'une réponse non consommée : c'est la condition
     * de {@link HttpURLConnection} pour replacer la connexion dans son bassin
     * de réutilisation — une sonde de somme absente ne coûte plus de poignée
     * de main TLS.
     */
    private static void drain(HttpURLConnection connection) {
        try (InputStream error = connection.getErrorStream()) {
            if (error != null) {
                byte[] buffer = new byte[1024];
                while (error.read(buffer) >= 0) {
                    // Épuiser, rien d'autre.
                }
            }
        } catch (IOException ignored) {
            // La connexion sera simplement fermée : sans conséquence.
        }
    }

    /**
     * La somme PUBLIÉE pour une ressource (constat C2, {@code
     * --refresh-dependencies}) : la plus forte d'abord — {@code .sha256} puis
     * {@code .sha1} — ou {@code null} quand le dépôt n'en publie aucune (le
     * cache tient alors, comme au téléchargement : HTTPS seul).
     *
     * @param url URL complète de la ressource (SANS suffixe de somme).
     * @return l'empreinte hexadécimale publiée, ou {@code null}.
     */
    public String sumPublished(String url) {
        String sum256 = downloadSum(url + ".sha256", 64);
        return sum256 != null ? sum256 : downloadSum(url + ".sha1", 40);
    }

    /**
     * Ouvre une connexion avec temporisations et SUIVI EXPLICITE des
     * redirections (constat B9) : un dépôt saisi tel quel qui redirige
     * (ex. {@code https://maven.google.com} → {@code https://dl.google.com/…})
     * échouait sur « HTTP 302 » sans explication. Le suivi est MANUEL pour
     * refuser ce que le suivi automatique accepterait en silence : une
     * DÉGRADATION HTTPS → HTTP (le transport exige HTTPS hors boucle locale).
     * Les redirections relatives se résolvent contre l'URL courante.
     */
    private HttpURLConnection open(String url) throws IOException {
        String target = url;
        for (int redirect = 0; redirect <= REDIRECTS_MAX; redirect++) {
            HttpURLConnection connection = connect(target);
            int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_MOVED_PERM
                    && code != HttpURLConnection.HTTP_MOVED_TEMP
                    && code != HttpURLConnection.HTTP_SEE_OTHER
                    && code != 307 && code != 308) {
                return connection;
            }
            String location = connection.getHeaderField("Location");
            if (location == null || location.isBlank()) {
                connection.disconnect();
                throw new IOException(texts.redirectWithoutLocation(target, code));
            }
            String next = resolveRedirect(target, location);
            connection.disconnect();
            if (redirect == REDIRECTS_MAX) {
                throw new IOException(texts.tooManyRedirects(url, next));
            }
            target = next;
        }
        throw new IOException(texts.tooManyRedirects(url, url));
    }

    /** Résout une redirection (absolue ou relative) et refuse la dégradation. */
    private String resolveRedirect(String from, String location)
            throws IOException {
        String next;
        try {
            next = URI.create(from).resolve(location).toString();
        } catch (Exception unreadable) {
            throw new IOException(texts.redirectUnreadable(from, location));
        }
        String schema;
        String host;
        try {
            URI uri = URI.create(next);
            schema = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
            host = uri.getHost() == null ? "" : uri.getHost();
        } catch (Exception unreadable) {
            throw new IOException(texts.redirectUnreadable(from, next));
        }
        boolean loopLocale = host.equals("localhost") || host.equals("127.0.0.1")
                || host.equals("::1") || host.equals("[::1]");
        if (!"https".equals(schema) && !("http".equals(schema) && loopLocale)) {
            throw new IOException(texts.redirectRefused(from, next));
        }
        return next;
    }

    /** La connexion nue : temporisations et identité du moteur (constat B10). */
    private HttpURLConnection connect(String url) throws IOException {
        URL target = new URL(url);
        HttpURLConnection connection = (HttpURLConnection) target.openConnection();
        connection.setConnectTimeout((int) TIMEOUT_CONNECTION.toMillis());
        connection.setReadTimeout((int) TIMEOUT_READ.toMillis());
        connection.setInstanceFollowRedirects(false);
        // Constat B10 : l'identité suit la version du moteur — « 0.2 » figé
        // mentait sur TOUT depuis la v0.2 (statistiques de dépôt faussées,
        // débogage impossible).
        connection.setRequestProperty("User-Agent",
                "Forge-moteur/" + EngineVersion.CURRENT);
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
        for (byte b : sum) {
            text.append(Character.forDigit((b >> 4) & 0xF, 16));
            text.append(Character.forDigit(b & 0xF, 16));
        }
        return text.toString();
    }

    /** Signal d'absence définitive (à mémoriser dans le cache négatif). */
    static final class NotFound extends IOException {

        private static final long serialVersionUID = 1L;

        NotFound(String url) {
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
