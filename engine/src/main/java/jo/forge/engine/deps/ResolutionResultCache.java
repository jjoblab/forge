package jo.forge.engine.deps;

import jo.forge.json.Json;
import jo.forge.json.JsonException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Cache du <strong>résultat</strong> de résolution, par module : le pendant du
 * « metadata cache » de Gradle. La réplique Maven ({@link ResolverCache}) évite de
 * re-télécharger les FICHIERS ; ce cache évite de re-MARCHER le graphe — des centaines
 * de lectures de POM et de métadonnées, chacune potentiellement réseau, pour un
 * projet Compose.
 *
 * <p>Clé : une empreinte SHA-256 de TOUT ce qui influe sur la résolution — racines
 * (coordonnées ET portées, ordre compris), dépôts, cible Android, niveau d'API,
 * politique de médiation, version du format. Une lecture ne vaut QUE si tous les
 * artefacts mémorisés existent toujours dans la réplique Maven (sinon : échec de
 * cache silencieux, la marche réparera).</p>
 *
 * <p>Sémantique des versions (parité Gradle, décision D-13) : une version STATIQUE
 * est crue indéfiniment — zéro requête, même pas de validation ; une racine
 * {@code -SNAPSHOT} est volatile : elle ne lit ni n'écrit JAMAIS ce cache (le moteur
 * de référence revalide les modules changeants toutes les 24 h ; Forge, qui n'a pas
 * d'horloge de build par défaut, choisit la prudence — consigné).</p>
 *
 * <p>Disposition : {@code <projet>/.forge/résolutions/<hex(module)>.json}, un fichier
 * par module, écriture atomique (temporaire + renommage). Un fichier illisible est
 * un échec de cache, jamais un échec de build.</p>
 */
public final class ResolutionResultCache {

    /** Version du format (toute évolution incrémente ET change l'empreinte). */
    private static final long VERSION_FORMAT = 1;

    private final Path directory;

    /** Une coordonnée mémorisée et son empaquetage. */
    public record EnteredCached(Coordinate coordinate, String packaging) {
    }

    /** Un résultat de résolution mémorisé. */
    public record Memory(List<EnteredCached> compile, List<EnteredCached> runtime) {
    }

    /**
     * Crée le cache.
     *
     * @param répertoire répertoire {@code .forge/résolutions} (créé s'il manque).
     */
    public ResolutionResultCache(Path directory) {
        this.directory = directory;
    }

    /**
     * Indique si les racines sont mémorisables : aucune version {@code -SNAPSHOT}.
     *
     * @param racines les dépendances racines du module.
     * @return {@code true} si le cache s'applique.
     */
    public static boolean cacheable(List<DependencyResolver.RootDependency> roots) {
        for (DependencyResolver.RootDependency root : roots) {
            if (root.coordinate().version().contains("-SNAPSHOT")) {
                return false;
            }
        }
        return true;
    }

    /**
     * Empreinte des entrées d'une résolution : SHA-256 de la sérialisation canonique
     * (racines ordonnées, dépôts, cible, médiation, version du format).
     *
     * @param racines      dépendances racines (l'ordre compte).
     * @param dépôts       URLs des dépôts.
     * @param cibleAndroid cible Android du module.
     * @param apiCible     niveau d'API de compilation (négatif : sans borne).
     * @param politique    politique de médiation.
     * @return l'empreinte hexadécimale.
     */
    public static String fingerprint(List<DependencyResolver.RootDependency> roots,
                                   List<String> repositories, boolean targetAndroid,
                                   int apiTarget, ConflictPolicy policy) {
        StringBuilder canonical = new StringBuilder("v").append(VERSION_FORMAT);
        canonical.append("|android=").append(targetAndroid)
                .append("|api=").append(apiTarget)
                .append("|médiation=").append(policy);
        for (String repository : repositories) {
            canonical.append("|d=").append(repository);
        }
        for (DependencyResolver.RootDependency root : roots) {
            canonical.append("|r=").append(root.coordinate())
                    .append(':').append(root.scope().wireName());
        }
        return hex(digest(canonical.toString()));
    }

    /**
     * Lit le résultat mémorisé d'un module pour une empreinte donnée.
     *
     * @param module    nom du module (partie de la clé du fichier).
     * @param empreinte empreinte des entrées actuelles (l'autre partie — le cache
     *                  étant partagé entre projets depuis D-18, deux projets au
     *                  même nom de module et à des entrées différentes doivent
     *                  coexister sans s'écraser).
     * @return le résultat, ou vide si absent/périmé/illisible.
     */
    public Optional<Memory> read(String module, String fingerprint) {
        Path file = fileOf(module, fingerprint);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            Map<?, ?> root = (Map<?, ?>) Json.parse(
                    Files.readString(file, StandardCharsets.UTF_8));
            if (!Long.toString(VERSION_FORMAT).equals(text(root.get("version")))
                    || !fingerprint.equals(text(root.get("empreinte")))) {
                return Optional.empty();
            }
            List<EnteredCached> compile = entries(root.get("compile"));
            List<EnteredCached> runtime = entries(root.get("runtime"));
            if (compile == null || runtime == null) {
                return Optional.empty();
            }
            return Optional.of(new Memory(compile, runtime));
        } catch (IOException | JsonException | ClassCastException | NumberFormatException unreadable) {
            return Optional.empty(); // Échec de cache, pas de build.
        }
    }

    /**
     * Mémorise le résultat de résolution d'un module (atomique).
     *
     * @param module    nom du module.
     * @param empreinte empreinte des entrées.
     * @param compile   classpath de compilation mémorisé.
     * @param runtime   classpath d'exécution mémorisé.
     */
    public void write(String module, String fingerprint,
                       List<EnteredCached> compile, List<EnteredCached> runtime) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", VERSION_FORMAT);
        root.put("module", module);
        root.put("empreinte", fingerprint);
        root.put("compile", jsonOf(compile));
        root.put("runtime", jsonOf(runtime));
        try {
            Files.createDirectories(directory);
            Path target = fileOf(module, fingerprint);
            // Correctif v0.4.2 : temporaire unique par écriture (deux modules aux
            // mêmes racines peuvent écrire en parallèle — voir HttpTransport).
            Path temporary = Files.createTempFile(directory,
                    target.getFileName().toString(), ".part");
            Files.writeString(temporary, Json.write(root), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException stepAtomic) {
                Files.move(temporary, target,
                        StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException failureWriting) {
            // Le cache de résolution est une optimisation : son échec d'écriture
            // ne doit jamais faire échouer un build réussi.
        }
    }

    /** Sérialise une liste d'entrées mémorisées. */
    private static List<Object> jsonOf(List<EnteredCached> entries) {
        List<Object> list = new ArrayList<>();
        for (EnteredCached entered : entries) {
            Map<String, Object> object = new LinkedHashMap<>();
            object.put("g", entered.coordinate().group());
            object.put("a", entered.coordinate().artifact());
            object.put("v", entered.coordinate().version());
            object.put("packaging", entered.packaging());
            list.add(object);
        }
        return list;
    }

    /** Lit une liste d'entrées mémorisées (null si malformée). */
    private static List<EnteredCached> entries(Object value) {
        if (!(value instanceof List<?> list)) {
            return null;
        }
        List<EnteredCached> result = new ArrayList<>();
        for (Object element : list) {
            if (!(element instanceof Map<?, ?> object)) {
                return null;
            }
            String groupe = text(object.get("g"));
            String artefact = text(object.get("a"));
            String version = text(object.get("v"));
            String packaging = text(object.get("packaging"));
            if (groupe == null || artefact == null || version == null
                    || packaging == null) {
                return null;
            }
            result.add(new EnteredCached(
                    new Coordinate(groupe, artefact, version), packaging));
        }
        return result;
    }

    /** Texte d'une valeur JSON (null si absent). */
    private static String text(Object value) {
        return value == null ? null : value.toString();
    }

    /** Fichier d'une résolution : hexadécimal injectif du nom de module (constat
     * C-3), PRÉFIXÉ par l'empreinte des entrées — le cache étant partagé entre
     * projets (D-18), deux projets au même nom de module et à des entrées
     * différentes coexistent au lieu de s'écraser à chaque build. */
    private Path fileOf(String module, String fingerprint) {
        StringBuilder hex = new StringBuilder();
        for (byte octet : module.getBytes(StandardCharsets.UTF_8)) {
            hex.append(Character.forDigit((octet >> 4) & 0xF, 16));
            hex.append(Character.forDigit(octet & 0xF, 16));
        }
        return directory.resolve(fingerprint.substring(0,
                Math.min(12, fingerprint.length())) + "-" + hex + ".json");
    }

    private static byte[] digest(String text) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (Exception impossible) {
            throw new IllegalStateException("SHA-256 absent de la plate-forme",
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
}
