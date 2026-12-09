package jo.forge.engine.testutil;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jo.forge.engine.deps.Coordinate;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

/**
 * Dépôt Maven local de test : sert des POM et des jars publiés à la volée sur la
 * boucle locale (seul HTTP toléré par le transport).
 */
public final class LocalRepository implements AutoCloseable {

    private final HttpServer server;
    private final java.util.concurrent.ExecutorService pool =
            java.util.concurrent.Executors.newFixedThreadPool(8);
    private final Map<String, byte[]> resources = new HashMap<>();
    // Rapport appareil v0.4.12 : la marche du résolveur interroge le dépôt
    // depuis PLUSIEURS fils (vagues parallèles) — le compteur de requêtes est
    // concurrent, le serveur sert sur un bassin de fils (l'exécuteur PAR DÉFAUT
    // de HttpServer est un fil unique : il sérialisait tout).
    private final Map<String, Integer> requests = new java.util.concurrent.ConcurrentHashMap<>();
    /** Redirections : chemin → cible Location. */
    private final Map<String, String> redirects = new HashMap<>();
    /** Réponses d'erreur AVANT de servir (tentative, code) — test B11. */
    private final Map<String, int[]> failuresFirst = new HashMap<>();
    /** Barrières de concurrence (chemin → verrou) : la preuve des vagues. */
    private final Map<String, java.util.concurrent.CountDownLatch> gates =
            new java.util.concurrent.ConcurrentHashMap<>();

    private LocalRepository(HttpServer server) {
        this.server = server;
    }

    /**
     * Démarre le dépôt sur un port libre de la boucle locale.
     *
     * @return le dépôt prêt à publier.
     * @throws IOException si le démarrage échoue.
     */
    public static LocalRepository start() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        LocalRepository repository = new LocalRepository(server);
        server.setExecutor(repository.pool);
        server.createContext("/", repository::serve);
        server.start();
        return repository;
    }

    /**
     * Publie un POM (avec sa somme) pour une coordonnée.
     *
     * @param coordonnée la coordonnée.
     * @param pomXml     le contenu du POM.
     */
    public void publishPom(Coordinate coordinate, String pomXml) {
        publish(path(coordinate, ".pom"),
                pomXml.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Publie un jar (avec sa somme) pour une coordonnée.
     *
     * @param coordonnée la coordonnée.
     * @param jar        le contenu binaire.
     */
    public void publishJar(Coordinate coordinate, byte[] jar) {
        publish(path(coordinate, ".jar"), jar);
    }

    /**
     * Publie un AAR (avec sa somme) pour une coordonnée.
     *
     * @param coordonnée la coordonnée.
     * @param aar        le contenu binaire.
     */
    public void publishAar(Coordinate coordinate, byte[] aar) {
        publish(path(coordinate, ".aar"), aar);
    }

    /**
     * Publie des métadonnées de module Gradle ({@code .module}) pour une
     * coordonnée.
     *
     * @param coordonnée la coordonnée.
     * @param json       le contenu JSON.
     */
    public void publishModule(Coordinate coordinate, String json) {
        publish(path(coordinate, ".module"), json.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Publie un fichier arbitraire à un chemin de dépôt (fichier de variante
     * Gradle, ex. {@code demo/lib-android/1.0/lib-release.aar}).
     *
     * @param chemin   chemin absolu dans le dépôt (avec barre initiale).
     * @param contenu  le contenu binaire.
     */
    public void publishFile(String path, byte[] content) {
        publish(path, content);
    }

    /**
     * Publie une somme FAUSSE pour l'artefact d'une coordonnée (test de rejet).
     *
     * @param coordonnée la coordonnée.
     */
    public void corrompreSumJar(Coordinate coordinate) {
        resources.put(path(coordinate, ".jar") + ".sha1",
                "0000000000000000000000000000000000000000".getBytes());
    }

    /**
     * Publie une REDIRECTION (constat B9) : le chemin répond {@code code}
     * avec {@code Location} — absolue ou relative à la racine du dépôt.
     *
     * @param path     chemin redirigé (avec barre initiale).
     * @param location la cible (chemin de dépôt ou URL absolue).
     * @param code     301, 302, 303, 307 ou 308.
     */
    public void publishRedirect(String path, String location, int code) {
        redirects.put(path, location + "\u0000" + code);
    }

    /**
     * Sert {@code count} réponses {@code code} AVANT la vraie ressource
     * (constat B11 : une coupure transitoire se réessaie).
     *
     * @param path  le chemin qui échoue d'abord.
     * @param count le nombre d'échecs à servir.
     * @param code  le code HTTP des échecs (ex. 503).
     */
    public void failFirst(String path, int count, int code) {
        failuresFirst.put(path, new int[] {count, code});
    }

    /**
     * Publie explicitement l'absence de somme (404 sur le .sha1).
     *
     * @param coordonnée la coordonnée.
     */
    public void withoutSumJar(Coordinate coordinate) {
        resources.remove(path(coordinate, ".jar") + ".sha1");
    }

    /**
     * URL racine du dépôt.
     *
     * @return l'URL (boucle locale, HTTP toléré).
     */
    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    /**
     * Nombre de requêtes reçues pour un chemin (cache négatif, etc.).
     *
     * @param chemin le chemin (celui de {@link #chemin}).
     * @return le nombre de requêtes.
     */
    public int requestsFor(String path) {
        return requests.getOrDefault(path, 0);
    }

    /**
     * Chemin de ressource Maven d'une coordonnée (clé publique du dépôt).
     *
     * @param coordonnée la coordonnée.
     * @param suffixe    {@code ".pom"} ou {@code ".jar"}.
     * @return le chemin.
     */
    public static String path(Coordinate coordinate, String suffixed) {
        return "/" + coordinate.group().replace('.', '/') + "/" + coordinate.artifact()
                + "/" + coordinate.version() + "/" + coordinate.artifact() + "-"
                + coordinate.version() + suffixed;
    }

    private void publish(String path, byte[] content) {
        resources.put(path, content);
        resources.put(path + ".sha1", sha1(content).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Exige que {@code parties} requêtes sur les chemins donnés arrivent EN
     * MÊME TEMPS avant d'être servies : la preuve du test des vagues parallèles
     * (une marche séquentielle laisse la première requête seule devant la
     * barrière, elle expire ; des vagues parallèles les jumellent aussitôt).
     *
     * @param chemins les chemins soumis à la barrière (avec barre initiale).
     * @param parties le nombre de requêtes qui doivent coïncider.
     */
    public void gateOn(java.util.List<String> chemins, int parties) {
        java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(parties);
        for (String chemin : chemins) {
            gates.put(chemin, latch);
        }
    }

    private void serve(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        requests.merge(path, 1, Integer::sum);
        java.util.concurrent.CountDownLatch gate = gates.get(path);
        if (gate != null) {
            gate.countDown();
            try {
                if (!gate.await(20, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new IOException("concurrence absente : la requête " + path
                            + " n'a jamais été jumelée (marche séquentielle ?)");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("barrière interrompue : " + path, interrupted);
            }
        }
        String redirect = redirects.get(path);
        if (redirect != null) {
            int separator = redirect.lastIndexOf('\u0000');
            String location = redirect.substring(0, separator);
            int code = Integer.parseInt(redirect.substring(separator + 1));
            exchange.getResponseHeaders().add("Location", location.startsWith("http")
                    ? location : url() + location.substring(1));
            exchange.sendResponseHeaders(code, -1);
            exchange.close();
            return;
        }
        int[] failure = failuresFirst.get(path);
        if (failure != null && failure[0] > 0) {
            // Le décompte d'échecs est atomique : le serveur sert désormais
            // sur plusieurs fils.
            synchronized (failure) {
                if (failure[0] > 0) {
                    failure[0]--;
                    exchange.sendResponseHeaders(failure[1], -1);
                    exchange.close();
                    return;
                }
            }
        }
        byte[] content = resources.get(path);
        if (content == null) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
        }
        exchange.sendResponseHeaders(200, content.length);
        try (OutputStream exited = exchange.getResponseBody()) {
            exited.write(content);
        }
    }

    private static String sha1(byte[] bytes) {
        try {
            byte[] sum = MessageDigest.getInstance("SHA-1").digest(bytes);
            StringBuilder hex = new StringBuilder(sum.length * 2);
            for (byte b : sum) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        pool.shutdownNow();
    }
}
