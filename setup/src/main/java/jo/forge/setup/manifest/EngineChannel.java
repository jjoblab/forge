package jo.forge.setup.manifest;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * Canal de distribution du moteur : récupère le manifeste signé et sa signature depuis
 * une URL de canal, vérifie l'authenticité (clé publique épinglée par la coquille) puis
 * décode le manifeste.
 *
 * <p>Convention de la signature : l'URL de la signature se déduit de celle du manifeste —
 * un manifeste {@code …/manifest.json} a sa signature en {@code …/manifest.sig}
 * (le suffixe {@code .json} est remplacé) ; toute autre terminaison est simplement
 * prolongée de {@code .sig}. Les deux fichiers sont publiés côte à côte (version
 * GitHub, miroir).</p>
 *
 * <p>HTTPS obligatoire en production (constat S-2 : un canal en clair permet la
 * coupure sélective des mises à jour) ; le constructeur d'injection ouvre les schémas
 * aux tests sur boucle locale. Plafonds de taille : un manifeste honnête tient en
 * quelques dizaines de kilo-octets, une signature DER en quelques centaines d'octets.</p>
 */
public final class EngineChannel {

    /** Plafond du manifeste téléchargé (1 Mo — très au-delà du raisonnable). */
    static final int CAP_MANIFEST = 1024 * 1024;

    /** Plafond de la signature téléchargée (64 Ko). */
    static final int CAP_SIGNATURE = 64 * 1024;

    /** Délai de connexion en millisecondes. */
    private static final int CONNECT_TIMEOUT_MS = 10000;

    /** Délai de lecture en millisecondes. */
    private static final int READ_TIMEOUT_MS = 30000;

    /** Schémas acceptés en production : HTTPS seul. */
    private static final Set<String> HTTPS_SINGLE = Set.of("https");

    private final String keyPublicBase64;

    /** Clé de rotation (constat M-2) : vide = aucune — sinon la signature peut venir
     * d'elle AUSSI, le temps de migrer toute la flotte vers la clé courante. */
    private final String keyFollowingBase64;

    private final Set<String> schemas;

    /**
     * Crée le canal de production : HTTPS strict, vérification contre la clé publique
     * épinglée par la coquille.
     *
     * @param clePubliqueBase64 clé publique ECDSA P-256 (X.509, base64) épinglée.
     */
    public EngineChannel(String keyPublicBase64) {
        this(keyPublicBase64, "");
    }

    /**
     * Crée le canal de production AVEC clé de rotation (constat M-2) : un manifeste
     * signé par la clé COURANTE ou par la clé SUIVANTE est accepté — la cohabitation
     * des deux rend possible le remplacement d'une clé compromise sans orphaner les
     * coquilles déjà installées. La clé suivante vide désactive le mécanisme.
     *
     * @param clePubliqueBase64 clé publique épinglée (base64 X.509).
     * @param cleSuivanteBase64 clé publique de rotation (base64 X.509, "" = aucune).
     */
    public EngineChannel(String keyPublicBase64, String keyFollowingBase64) {
        this(keyPublicBase64, keyFollowingBase64, HTTPS_SINGLE);
    }

    /**
     * Constructeur d'injection : schémas acceptés explicites (tests sur boucle locale).
     *
     * @param clePubliqueBase64 clé publique épinglée (base64 X.509).
     * @param schemas           schémas d'URL acceptés (ex. {@code http} pour les tests).
     */
    public EngineChannel(String keyPublicBase64, Set<String> schemas) {
        this(keyPublicBase64, "", schemas);
    }

    /**
     * Constructeur complet (clé de rotation + schémas explicites).
     *
     * @param clePubliqueBase64 clé publique épinglée (base64 X.509).
     * @param cleSuivanteBase64 clé publique de rotation (base64 X.509, "" = aucune).
     * @param schemas           schémas d'URL acceptés.
     */
    public EngineChannel(String keyPublicBase64, String keyFollowingBase64,
                       Set<String> schemas) {
        this.keyPublicBase64 = keyPublicBase64;
        this.keyFollowingBase64 = keyFollowingBase64 == null ? "" : keyFollowingBase64.trim();
        this.schemas = Set.copyOf(schemas);
    }

    /**
     * Télécharge, vérifie et décode le manifeste d'un canal.
     *
     * @param urlManifeste URL du manifeste (ex. {@code …/manifest.json}).
     * @return le manifeste vérifié, ses octets exacts et la signature.
     * @throws ManifestException si le schéma est refusé, le téléchargement échoue,
     *                           la taille dépasse le plafond, la signature est
     *                           INVALIDE ou le manifeste est illisible.
     */
    public ManifestSign download(String urlManifest) {
        byte[] bytes = read(urlManifest, CAP_MANIFEST, "manifeste");
        String signature = new String(read(urlSignature(urlManifest), CAP_SIGNATURE,
                "signature"), StandardCharsets.UTF_8).trim();
        // Clé courante d'abord, clé de rotation ensuite (constat M-2) : un échec de
        // la première n'est PAS une erreur — il est simplement temps d'essayer
        // l'autre. Seule l'échec des DEUX signe le refus.
        boolean authentic = new ManifestVerifier(keyPublicBase64).verify(bytes, signature);
        if (!authentic && !keyFollowingBase64.isEmpty()) {
            authentic = new ManifestVerifier(keyFollowingBase64).verify(bytes, signature);
        }
        if (!authentic) {
            throw new ManifestException("Signature du manifeste INVALIDE pour "
                    + urlManifest + " — canal compromis ou clé publique obsolète :"
                    + " refusez l'installation");
        }
        EngineManifest manifest;
        try {
            manifest = ManifestCodec.parse(new String(bytes, StandardCharsets.UTF_8));
        } catch (ManifestException unreadable) {
            throw new ManifestException("Manifeste signé mais illisible : "
                    + messageOf(unreadable), unreadable);
        }
        return new ManifestSign(manifest, bytes, signature);
    }

    /**
     * Manifeste vérifié avec ses octets exacts et sa signature (export de diagnostic).
     *
     * @param manifeste   manifeste décodé et validé.
     * @param octets      octets exacts du fichier téléchargé (la signature les couvre).
     * @param signatureBase64 signature DER en base64.
     */
    public record ManifestSign(EngineManifest manifest, byte[] bytes,
                                 String signatureBase64) {
    }

    /**
     * URL de la signature compagnon d'un manifeste (convention de publication).
     *
     * @param urlManifeste URL du manifeste.
     * @return l'URL de la signature.
     */
    static String urlSignature(String urlManifest) {
        return urlManifest.endsWith(".json")
                ? urlManifest.substring(0, urlManifest.length() - ".json".length())
                        + ".sig"
                : urlManifest + ".sig";
    }

    /**
     * Télécharge une petite ressource texte avec plafond de taille.
     */
    private byte[] read(String urlText, int cap, String role) {
        String schema;
        try {
            URL url = new URL(urlText);
            schema = url.getProtocol();
        } catch (IOException malformed) {
            throw new ManifestException("URL de " + role + " invalide : " + urlText);
        }
        if (!schemas.contains(schema)) {
            throw new ManifestException("Schéma " + schema + " refusé pour le canal ("
                    + role + ") : HTTPS exigé — " + urlText);
        }
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(urlText).openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new ManifestException("HTTP " + code + " pour le " + role
                        + " du canal : " + urlText);
            }
            try (InputStream entry = connection.getInputStream()) {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] block = new byte[8192];
                int read;
                while ((read = entry.read(block)) > 0) {
                    if (buffer.size() + read > cap) {
                        throw new ManifestException(role + " du canal trop volumineux ("
                                + "plafond " + cap + " octets) : " + urlText);
                    }
                    buffer.write(block, 0, read);
                }
                return buffer.toByteArray();
            }
        } catch (IOException network) {
            throw new ManifestException("Téléchargement du " + role + " impossible ("
                    + network.getClass().getSimpleName()
                    + (network.getMessage() == null ? "" : " : " + network.getMessage())
                    + ") : " + urlText, network);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    /**
     * Message d'une exception sans le préfixe redondant du type.
     */
    private static String messageOf(ManifestException failure) {
        return failure.getMessage() == null ? "format invalide" : failure.getMessage();
    }
}
