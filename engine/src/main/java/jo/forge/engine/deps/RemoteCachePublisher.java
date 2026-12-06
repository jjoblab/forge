package jo.forge.engine.deps;

import jo.forge.json.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * L'ÉDITEUR du cache distant de bibliothèques précompilées (chantier 6, D-36) —
 * l'outil de la CI qui alimente la branche {@code cache-precompile} :
 *
 * <pre>
 *   --list &lt;fichier de coordonnées g:a:v&gt; --out &lt;répertoire&gt;
 *   --key &lt;clé privée Ed25519, hexadécimal PKCS8&gt;
 *   --android-jar &lt;jar de la plate-forme&gt; [--min-api 26,28,30,33] [--repo url]
 * </pre>
 *
 * <p>Pour chaque coordonnée : résolution Maven (le MÊME résolveur que le
 * moteur), explosion des AAR (le MÊME extracteur), dexage de chaque jar à
 * chaque niveau d'API demandé (la MÊME voie finale D-19 que le moteur, via
 * {@code LibraryDexTask.bucketForPublication}) — puis PAQUETAGE SIGNÉ : le
 * paquet {@code dex/minApi&lt;N&gt;-final-v1/&lt;sha24&gt;.zip} porte
 * {@code manifest.json} (clé, empreinte SHA-256 COMPLÈTE du jar assaini,
 * empreinte de chaque fichier) et {@code manifest.sig} (Ed25519 du manifeste,
 * la clé publique correspondante est EMBARQUÉE dans le moteur).</p>
 *
 * <p>La clé privée vit dans les SECRETS de la CI ({@code FORGE_CACHE_ED25519})
 * — jamais dans le dépôt, jamais sur la ligne de commande d'un run local sans
 * que son auteur le décide.</p>
 */
public final class RemoteCachePublisher {

    private final Path out;
    private final PrivateKey key;
    private final Path androidJar;
    private final List<Integer> minApis;
    private final List<String> repositories;

    private RemoteCachePublisher(Path out, PrivateKey key, Path androidJar,
                                 List<Integer> minApis, List<String> repositories) {
        this.out = out;
        this.key = key;
        this.androidJar = androidJar;
        this.minApis = List.copyOf(minApis);
        this.repositories = List.copyOf(repositories);
    }

    /**
     * Le point d'entrée de la CI.
     *
     * @param arguments la ligne de commande (voir la classe).
     * @throws IOException si la résolution, le dexage ou l'écriture échoue.
     */
    public static void main(String[] arguments) throws IOException {
        Path list = null;
        Path out = null;
        String keyHex = null;
        Path androidJar = null;
        List<Integer> minApis = new ArrayList<>(List.of(26, 28, 30, 33));
        List<String> repositories = new ArrayList<>(List.of(
                "https://repo1.maven.org/maven2",
                "https://dl.google.com/dl/android/maven2"));
        for (int i = 0; i < arguments.length; i++) {
            switch (arguments[i]) {
                case "--list" -> list = Path.of(value(arguments, ++i));
                case "--out" -> out = Path.of(value(arguments, ++i));
                case "--key" -> keyHex = value(arguments, ++i);
                case "--android-jar" -> androidJar = Path.of(value(arguments, ++i));
                case "--min-api" -> {
                    minApis.clear();
                    for (String api : value(arguments, ++i).split(",")) {
                        minApis.add(Integer.parseInt(api.trim()));
                    }
                }
                case "--repo" -> repositories.add(value(arguments, ++i));
                default -> throw new IllegalArgumentException(
                        "argument inconnu : " + arguments[i]);
            }
        }
        if (list == null || out == null || keyHex == null || androidJar == null) {
            System.err.println("""
                    usage : RemoteCachePublisher --list <g:a:v par ligne> \
                    --out <dir> --key <hex PKCS8 Ed25519> --android-jar <jar> \
                    [--min-api 26,28,30,33] [--repo url]…""");
            System.exit(3);
            return;
        }
        PrivateKey key;
        try {
            byte[] der = new byte[keyHex.trim().length() / 2];
            for (int i = 0; i < der.length; i++) {
                der[i] = (byte) Integer.parseInt(
                        keyHex.trim().substring(2 * i, 2 * i + 2), 16);
            }
            key = KeyFactory.getInstance("Ed25519")
                    .generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (Exception unreadable) {
            throw new IOException("clé privée Ed25519 illisible", unreadable);
        }
        new RemoteCachePublisher(out, key, androidJar, minApis, repositories)
                .publish(list);
    }

    private static String value(String[] arguments, int index) {
        if (index >= arguments.length) {
            throw new IllegalArgumentException("valeur manquante");
        }
        return arguments[index];
    }

    /**
     * Publie les paquets signés des coordonnées de la liste.
     *
     * @param list le fichier des coordonnées ({@code g:a:v} par ligne, #
     *             pour un commentaire).
     * @throws IOException si quoi que ce soit échoue (franc : la CI doit le voir).
     */
    private void publish(Path list) throws IOException {
        List<String> coordinates = new ArrayList<>();
        for (String line : Files.readAllLines(list, StandardCharsets.UTF_8)) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                coordinates.add(trimmed);
            }
        }
        System.out.println("publication de " + coordinates.size()
                + " bibliothèques à minApi " + minApis + " vers " + out);
        // Le MÊME résolveur que le moteur (Central + Google, cache frais) —
        // CIBLE ANDROID et API 34 : la sélection de variantes des métadonnées
        // Gradle doit tomber sur LES MÊMES artefacts que le projet (les
        // variantes -android des bibliothèques Compose, par exemple).
        Path work = Files.createTempDirectory("forge-publication-");
        DependencyResolver resolver = new DependencyResolver(
                repositories, new ResolverCache(work.resolve("cache")),
                false, message -> System.err.println("  avertissement : " + message),
                true, 34);
        int published = 0;
        for (String gav : coordinates) {
            String[] parts = gav.split(":");
            if (parts.length != 3) {
                throw new IOException("coordonnée illisible : " + gav);
            }
            System.out.println("  " + gav + "…");
            List<Path> jars = jarsOf(resolver,
                    new Coordinate(parts[0], parts[1], parts[2]), work);
            for (Path jar : jars) {
                for (int minApi : minApis) {
                    published += publishJar(jar, minApi, work);
                }
            }
        }
        System.out.println(published + " paquets signés dans " + out);
    }

    /**
     * Les jars à dexer d'une coordonnée : sa fermeture RUNTIME ENTIÈRE (les
     * transitives comprises — une bibliothèque partagée par deux racines y
     * écrit le MÊME paquet : la clé est le contenu, l'écriture est idempotente).
     */
    private static List<Path> jarsOf(DependencyResolver resolver, Coordinate coordinate,
                                     Path work) throws IOException {
        var result = resolver.resolve(
                List.of(new DependencyResolver.RootDependency(
                        coordinate, jo.forge.engine.model.DependencyScope.IMPLEMENTATION)),
                jo.forge.engine.deps.ConflictPolicy.NEWEST);
        List<Path> jars = new ArrayList<>();
        for (DependencyResolver.ResolvedJar resolved : result.runtimeClasspath()) {
            jars.add(resolved.jar());
            if (resolved.exploded() != null) {
                try (DirectoryStream<Path> libs = Files.newDirectoryStream(
                        resolved.exploded().resolve("libs"), "*.jar")) {
                    libs.forEach(jars::add);
                } catch (IOException noLibs) {
                    // Un AAR sans libs/ : seul classes.jar compte.
                }
            }
        }
        return jars;
    }

    /** Dexe un jar à un niveau d'API et pose son paquet signé. */
    private int publishJar(Path jar, int minApi, Path work) throws IOException {
        Path bucket = jo.forge.engine.pipeline.android.DexTask
                .bucketForPublication(jar, minApi, work.resolve("buckets"),
                        androidJar, new Silence(work));
        String bucketKey = bucket.getParent().getFileName() + "/"
                + bucket.getFileName();
        // Le jar assaini : la MÊME règle que le moteur (module-info écarté) —
        // son SHA-256 complet lie le paquet à SA source.
        Path sanitized = sanitize(jar, work);
        Path pack = out.resolve("dex").resolve(bucketKey + ".zip");
        Files.createDirectories(pack.getParent());
        packBucket(bucket, bucketKey, sanitized, pack, key);
        System.out.println("    " + pack.getFileName());
        return 1;
    }

    /**
     * Paquette un seau complet en PAQUET SIGNÉ (le format que
     * {@link RemoteDerivedCache} vérifie) : {@code manifest.json} (clé, empreinte
     * SHA-256 complète de l'artefact source assaini, empreinte de chaque
     * fichier) + {@code manifest.sig} (Ed25519 du manifeste) + les fichiers.
     *
     * @param bucket    le seau complet (sentinelle comprise).
     * @param bucketKey la clé du seau ({@code minApi<N>-final-v1/<sha24>}).
     * @param sanitized le jar ASSAINI qui a été dexé (l'artefact source).
     * @param pack      le paquet zip à écrire.
     * @param key       la clé privée de signature.
     * @throws IOException si l'écriture ou la signature échoue.
     */
    public static void packBucket(Path bucket, String bucketKey, Path sanitized,
                                  Path pack, PrivateKey key) throws IOException {
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("format", 1);
        manifest.put("kind", "dex");
        manifest.put("key", bucketKey);
        manifest.put("source",
                RemoteDerivedCache.sha256(Files.readAllBytes(sanitized)));
        Map<String, Object> files = new TreeMap<>();
        List<Path> entries = new ArrayList<>();
        try (var walk = Files.walk(bucket)) {
            walk.filter(Files::isRegularFile).sorted().forEach(entries::add);
        }
        for (Path file : entries) {
            String name = bucket.relativize(file).toString().replace('\\', '/');
            files.put(name, RemoteDerivedCache.sha256(Files.readAllBytes(file)));
        }
        manifest.put("files", files);
        byte[] manifestBytes = Json.write(manifest)
                .getBytes(StandardCharsets.UTF_8);
        byte[] signature;
        try {
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(key);
            signer.update(manifestBytes);
            signature = signer.sign();
        } catch (Exception broken) {
            throw new IOException("signature impossible", broken);
        }
        Path temporary = Files.createTempFile(pack.getParent(), "paquet-", ".part");
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(temporary))) {
            entry(zip, "manifest.json", manifestBytes);
            entry(zip, "manifest.sig", signature);
            for (Path file : entries) {
                entry(zip, bucket.relativize(file).toString().replace('\\', '/'),
                        Files.readAllBytes(file));
            }
        }
        Files.move(temporary, pack, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    /** Le jar assaini (module-info écarté) — la règle du moteur, reproduite. */
    private static Path sanitize(Path jar, Path work) throws IOException {
        boolean toClean;
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile())) {
            toClean = zip.stream().anyMatch(entry ->
                    entry.getName().endsWith("module-info.class"));
        }
        if (!toClean) {
            return jar;
        }
        Path target = work.resolve("assainis").resolve(
                jar.getFileName() + "-nettoye.jar");
        Files.createDirectories(target.getParent());
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile());
             java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(
                     Files.newOutputStream(target))) {
            for (java.util.zip.ZipEntry entered : zip.stream()
                    .filter(e -> !e.isDirectory())
                    .filter(e -> !e.getName().endsWith("module-info.class"))
                    .sorted(java.util.Comparator.comparing(
                            java.util.zip.ZipEntry::getName))
                    .toList()) {
                java.util.zip.ZipEntry copy = new java.util.zip.ZipEntry(
                        entered.getName());
                copy.setTime(315532800000L);
                out.putNextEntry(copy);
                zip.getInputStream(entered).transferTo(out);
                out.closeEntry();
            }
        }
        return target;
    }

    private static void entry(java.util.zip.ZipOutputStream zip, String name,
                              byte[] content) throws IOException {
        java.util.zip.ZipEntry entered = new java.util.zip.ZipEntry(name);
        entered.setTime(315532800000L);
        zip.putNextEntry(entered);
        zip.write(content);
        zip.closeEntry();
    }

    /** Le contexte muet de la publication (aucune console attendue). */
    private record Silence(Path root) implements jo.forge.engine.tasks.TaskContext {
        private static final jo.forge.engine.tasks.TaskLogger QUIET =
                new jo.forge.engine.tasks.TaskLogger() {
                    @Override
                    public void debug(String message) {
                    }

                    @Override
                    public void info(String message) {
                    }

                    @Override
                    public void warn(String message) {
                    }

                    @Override
                    public void error(String message) {
                    }
                };

        @Override
        public Path projectRoot() {
            return root; // Les copies assainies y vivent (assainir y écrit).
        }

        @Override
        public jo.forge.engine.tasks.TaskLogger logger() {
            return QUIET;
        }

        @Override
        public jo.forge.engine.tasks.CancellationFlag cancellation() {
            return new jo.forge.engine.tasks.CancellationFlag();
        }
    }
}
