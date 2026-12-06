package jo.forge.engine.deps;

import jo.forge.api.BuildEvent;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.json.Json;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Le cache distant EN LECTURE SEULE de bibliothèques précompilées (chantier 6,
 * décision D-36) — les seaux de dex des bibliothèques ({@link LibraryDexTask})
 * servis par une branche dédiée du dépôt, SANS jamais faire confiance au
 * réseau :
 *
 * <ul>
 *   <li>chaque paquet porte une SIGNATURE Ed25519 de l'éditeur du cache (la
 *       clé publique est EMBARQUÉE dans le moteur — {@link #PUBLIC_KEY_HEX}) ;</li>
 *   <li>le manifeste signé porte l'empreinte SHA-256 COMPLÈTE de l'artefact
 *       source (le jar assaini qui a été dexé) — le moteur RECALCULE celle du
 *       jar qu'il a de toute façon téléchargé depuis Maven : un paquet qui ne
 *       correspond pas à SA source est rejeté ;</li>
 *   <li>chaque fichier du paquet est vérifié contre l'empreinte du
 *       manifeste ;</li>
 *   <li>toute anomalie (signature, empreinte, réseau, format) vaut un calcul
 *       LOCAL, signalé en WARN — jamais un résultat faux, jamais un build
 *       bloqué.</li>
 * </ul>
 *
 * <p>Le cache négatif mémoire : une clé absente (404) n'est pas re-sondée
 * pendant le processus — la consultation d'un cache partiellement rempli ne
 * paie pas son silence à chaque build.</p>
 *
 * <p>Le mode hors ligne ({@code BuildOptions.offline}) coupe la consultation
 * avant toute requête ; {@code BuildOptions.remoteCache=false} la coupe aussi
 * (l'option de la feuille de route). L'URL suit
 * {@code forge.cacheDistant}/{@code FORGE_CACHE_DISTANT}, sinon le défaut du
 * projet ; la clé publique suit {@code forge.cacheCle} (les tests y mettent
 * la leur).</p>
 */
public final class RemoteDerivedCache {

    /** L'URL par défaut : la branche dédiée du dépôt (cache-précompilé). */
    private static final String URL_DEFAULT =
            "https://raw.githubusercontent.com/jjoblab/forge/cache-precompile/main";

    /**
     * La clé publique Ed25519 de l'éditeur du cache (DER X.509, hexadécimal) —
     * la clé privée vit dans les secrets de la CI qui ALIMENTE la branche,
     * jamais dans le dépôt.
     */
    private static final String PUBLIC_KEY_HEX =
            "302a300506032b657003210082a0a9ac9f46dad6b2764b752276eb31705e00e748d1df00bdd776d0a64c7809";

    /** La nature de fichier des événements de téléchargement (protocole 14). */
    private static final String FILE_KIND_PREDEX = "PREDEX";

    /** L'URL de base du cache (sans barre finale). */
    private final String urlBase;

    /** La clé publique de vérification. */
    private final PublicKey key;

    /** Les clés déjà sondees et absentes (404) — le cache négatif mémoire. */
    private final Set<String> absent = ConcurrentHashMap.newKeySet();

    /** Le compteur d'identifiants de téléchargement (protocole 9). */
    private long downloadIds = System.nanoTime() % 1_000_000;

    private RemoteDerivedCache(String urlBase, PublicKey key) {
        this.urlBase = urlBase.endsWith("/")
                ? urlBase.substring(0, urlBase.length() - 1) : urlBase;
        this.key = key;
    }

    /**
     * Résout le cache pour un build : {@code null} quand la consultation est
     * coupée (options, hors ligne, clé illisible — repli franc, jamais un
     * cache à moitié configuré).
     *
     * @param remoteCache l'option du build ({@code false} coupe tout).
     * @param offline     le mode hors ligne (coupe tout aussi).
     * @return le cache, ou {@code null}.
     */
    public static RemoteDerivedCache of(boolean remoteCache, boolean offline) {
        if (!remoteCache || offline) {
            return null;
        }
        String url = System.getProperty("forge.cacheDistant",
                System.getenv().getOrDefault("FORGE_CACHE_DISTANT", URL_DEFAULT));
        String keyHex = System.getProperty("forge.cacheCle",
                System.getenv().getOrDefault("FORGE_CACHE_CLE", PUBLIC_KEY_HEX));
        if (url == null || url.isBlank() || keyHex == null || keyHex.isBlank()) {
            return null;
        }
        try {
            byte[] der = hexOf(keyHex.trim());
            PublicKey key = KeyFactory.getInstance("Ed25519")
                    .generatePublic(new X509EncodedKeySpec(der));
            return new RemoteDerivedCache(url.trim(), key);
        } catch (Exception unreadable) {
            return null; // Clé illisible : repli franc, le build continue local.
        }
    }

    /** La clé publique effective (les tests de signature y accèdent). */
    PublicKey verificationKey() {
        return key;
    }

    /**
     * Rapporte un seau de dex du cache distant : téléchargé, VÉRIFIÉ (signature
     * Ed25519 du manifeste, empreinte de l'artefact source, empreinte de chaque
     * fichier) et dépaqueté dans le répertoire du seau — la sentinelle de
     * complétude fait partie du paquet.
     *
     * @param key        la clé du seau ({@code minApi<N>-final-v1/<sha24>}).
     * @param bucket     le répertoire LOCAL du seau (vide ou absent).
     * @param sourceSha256 l'empreinte SHA-256 COMPLÈTE (64 hex) du jar assaini
     *                    que le moteur a téléchargé de Maven.
     * @param context     le contexte (événements de téléchargement, journal).
     * @return {@code true} si le seau est servi et complet ; {@code false}
     *         (avec WARN) pour toute anomalie — l'appelant calcule localement.
     * @throws IOException si l'écriture locale échoue (le disque, pas le réseau).
     */
    public boolean fetchDexBucket(String key, Path bucket, String sourceSha256,
                                  TaskContext context) throws IOException {
        if (absent.contains(key)) {
            return false;
        }
        String asset = "dex/" + key + ".zip";
        Path downloaded;
        try {
            downloaded = download(asset, context);
        } catch (IOException unreachable) {
            // Le réseau a dit NON : rien à signaler au-delà du DEBUG — un cache
            // distant absent est une configuration comme une autre.
            context.logger().debug("cache distant : " + unreachable.getMessage());
            return false;
        }
        if (downloaded == null) {
            absent.add(key);
            return false;
        }
        try {
            unpackVerified(downloaded, key, "dex", sourceSha256, bucket);
            return true;
        } catch (IOException rejected) {
            // Anomalie DÉTECTÉE : le rejet est DIT, puis le calcul local reprend.
            context.logger().warn(context.texts().remoteCacheRejected(
                    key, rejected.getMessage()));
            removeTree(bucket); // Un seau à moitié dépaqueté est un cadavre.
            return false;
        } finally {
            Files.deleteIfExists(downloaded);
        }
    }

    /**
     * Télécharge un paquet du cache : {@code null} sur 404 (absence légitime),
     * {@link IOException} sur toute autre défaillance réseau.
     */
    private Path download(String asset, TaskContext context) throws IOException {
        HttpURLConnection connection = (HttpURLConnection)
                new URL(urlBase + "/" + asset).openConnection();
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(60_000);
        int status = connection.getResponseCode();
        if (status == 404) {
            connection.disconnect();
            return null;
        }
        if (status != 200) {
            connection.disconnect();
            throw new IOException("HTTP " + status + " sur " + asset);
        }
        long total = connection.getContentLengthLong();
        long id = ++downloadIds;
        String name = asset.substring(asset.lastIndexOf('/') + 1);
        java.util.function.Consumer<BuildEvent.DownloadEvent> events =
                context.downloads();
        events.accept(new BuildEvent.DownloadEvent(context.buildId(),
                System.currentTimeMillis(), name, 0, total, false, id,
                "cache distant", "", false, FILE_KIND_PREDEX));
        Path temporary = Files.createTempFile("forge-predex-", ".zip");
        try {
            try (var in = connection.getInputStream();
                 var out = Files.newOutputStream(temporary)) {
                byte[] buffer = new byte[64 * 1024];
                long done = 0;
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    out.write(buffer, 0, read);
                    done += read;
                }
                events.accept(new BuildEvent.DownloadEvent(context.buildId(),
                        System.currentTimeMillis(), name, done, total, true, id,
                        "cache distant", "", false, FILE_KIND_PREDEX));
            }
        } catch (IOException failure) {
            Files.deleteIfExists(temporary);
            events.accept(new BuildEvent.DownloadEvent(context.buildId(),
                    System.currentTimeMillis(), name, 0, total, true, id,
                    "cache distant", "", true, FILE_KIND_PREDEX));
            throw failure;
        } finally {
            connection.disconnect();
        }
        return temporary;
    }

    /**
     * Dépaquette un paquet VÉRIFIÉ : signature du manifeste, cohérence de la
     * clé et de l'artefact source, empreinte de chaque fichier. Le paquet se
     * dépose dans un provisoire puis REMPLACE la cible — un dépaquetage
     * interrompu ne laisse jamais un demi-seau lisible.
     */
    private void unpackVerified(Path pack, String key, String kind,
                                String sourceSha256, Path target)
            throws IOException {
        byte[] manifestBytes;
        byte[] signature;
        Map<String, Object> manifest;
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(pack.toFile())) {
            var manifestEntry = zip.getEntry("manifest.json");
            var signatureEntry = zip.getEntry("manifest.sig");
            if (manifestEntry == null || signatureEntry == null) {
                throw new IOException("paquet sans manifeste signé");
            }
            manifestBytes = zip.getInputStream(manifestEntry).readAllBytes();
            signature = zip.getInputStream(signatureEntry).readAllBytes();
            manifest = asMap(Json.parse(
                    new String(manifestBytes, StandardCharsets.UTF_8)));
        }
        // 1. La SIGNATURE du manifeste (Ed25519 de l'éditeur — clé embarquée).
        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(this.key);
            verifier.update(manifestBytes);
            if (!verifier.verify(signature)) {
                throw new IOException("signature Ed25519 invalide");
            }
        } catch (IOException invalid) {
            throw invalid;
        } catch (Exception broken) {
            throw new IOException("vérification de signature impossible : "
                    + broken.getMessage());
        }
        // 2. La COHÉRENCE du paquet : la clé demandée, le genre, l'empreinte
        //    de l'ARTEFACT SOURCE (celle du jar assaini que le moteur a).
        if (!key.equals(manifest.get("key"))
                || !kind.equals(manifest.get("kind"))) {
            throw new IOException("paquet d'une autre clé ou d'un autre genre");
        }
        if (!sourceSha256.equals(manifest.get("source"))) {
            throw new IOException("le paquet ne correspond pas à l'artefact source");
        }
        // 3. Les FICHIERS : chaque empreinte du manifeste, chaque octet dépaqueté.
        Map<String, Object> files = asMap(manifest.get("files"));
        Files.createDirectories(target.getParent());
        Path staging = Files.createTempDirectory(target.getParent(),
                "predex-");
        try {
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(pack.toFile())) {
                for (Map.Entry<String, Object> file : files.entrySet()) {
                    String name = file.getKey();
                    if (name.contains("..") || name.startsWith("/")
                            || name.contains("\\") || name.contains("\0")) {
                        throw new IOException("chemin de paquet interdit : " + name);
                    }
                    var entry = zip.getEntry(name);
                    if (entry == null) {
                        throw new IOException("fichier du manifeste absent : " + name);
                    }
                    Path out = staging.resolve(name);
                    Files.createDirectories(out.getParent());
                    try (var in = zip.getInputStream(entry);
                         var writer = Files.newOutputStream(out)) {
                        in.transferTo(writer);
                    }
                    String sha = sha256(Files.readAllBytes(out));
                    if (!sha.equals(file.getValue())) {
                        throw new IOException("empreinte de fichier invalide : " + name);
                    }
                }
            }
            // Le dépôt final : la cible REMPLACÉE d'un bloc, sentinelle comprise.
            removeTree(target);
            Files.createDirectories(target.getParent());
            try {
                Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException stepAtomic) {
                copyTree(staging, target);
            }
        } finally {
            removeTree(staging);
        }
    }

    /** Une valeur JSON doit être un objet — sinon le paquet est malformé. */
    private static Map<String, Object> asMap(Object value) throws IOException {
        if (value instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> cast = (Map<String, Object>) map;
            return cast;
        }
        throw new IOException("manifeste malformé");
    }

    /** SHA-256 d'octets, 64 hexadécimaux (l'empreinte COMPLÈTE des paquets). */
    public static String sha256(byte[] content) {
        try {
            StringBuilder hex = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(content)) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 absent de la plate-forme",
                    impossible);
        }
    }

    /** Les octets d'une chaîne hexadécimale. */
    private static byte[] hexOf(String hex) {
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return bytes;
    }

    /** Copie récursive (le repli du déplacement atomique). */
    private static void copyTree(Path source, Path target) throws IOException {
        try (var walk = Files.walk(source)) {
            for (Path file : walk.toList()) {
                Path to = target.resolve(source.relativize(file).toString());
                if (Files.isDirectory(file)) {
                    Files.createDirectories(to);
                } else {
                    Files.createDirectories(to.getParent());
                    Files.copy(file, to, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /** Supprime un répertoire entier (silencieux si absent). */
    private static void removeTree(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (var walk = Files.walk(directory)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                    .forEach(file -> {
                        try {
                            Files.deleteIfExists(file);
                        } catch (IOException unreadable) {
                            // Un reste indélégable ne doit pas bloquer le repli.
                        }
                    });
        }
    }
}
