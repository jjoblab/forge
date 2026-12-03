package jo.forge.engine.deps;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Un AAR explosé dans le cache de résolution : les parties qu'un moteur de build
 * Android consomme séparément — {@code classes.jar} (compilation ET dexage),
 * {@code libs/*.jar} (jars imbriqués des vieilles bibliothèques), {@code res/}
 * (fusion aapt2), {@code assets/} (empaquetage), {@code AndroidManifest.xml}
 * (fusion de manifeste + paquet pour {@code --extra-packages}) et
 * {@code aar-metadata.properties} (borne {@code minCompileSdk} d'AGP).
 *
 * <p><b>Explosion atomique</b> (motif du moteur de référence, constat REF-128) :
 * l'archive est déroulée dans un répertoire provisoire frère UNIQUE, puis le répertoire
 * est renommé d'un bloc ; le marqueur {@value #MARQUEUR} est posé EN DERNIER.
 * Un répertoire cible sans marqueur (explosion interrompue) est purgé et refait.</p>
 * <b>Garde zip-slip</b> : toute entrée dont le chemin normalisé sortirait du
 * répertoire cible est rejetée nommément — jamais {@code ../} en aveugle.</p>
 *
 * <p>Un AAR sans {@code classes.jar} reçoit un jar VIDE (archive de 22 octets —
 * le classpath d'ART refuse un zip sans entrée, et d8 veut un fichier). Ses
 * autres parties restent servies telles quelles.</p>
 */
public final class ExplodedAar {

    /** Marqueur d'explosion complète, posé en dernier (voir classe). */
    static final String MARKER = ".forge-exploded";

    /** Chemin de l'API AAR dans le zip. */
    private static final String PATH_CLASSES = "classes.jar";

    /** Préfixe des jars imbriqués (vieilles bibliothèques). */
    private static final String PATH_LIBS = "libs/";

    /** Chemins des parties consommées. */
    private static final String PATH_MANIFEST = "AndroidManifest.xml";
    private static final String PATH_RES = "res";
    private static final String PATH_ASSETS = "assets";
    private static final String PATH_METADATA =
            "META-INF/com/android/build/gradle/aar-metadata.properties";

    /** Attribut {@code package} du manifeste (texte binaire compressé, mais lisible). */
    private static final Pattern PACKAGE_MANIFEST = Pattern.compile(
            "<manifest\\b[^>]*\\bpackage\\s*=\\s*\"([^\"]+)\"");

    /** Ligne {@code minCompileSdk=N} des métadonnées AAR. */
    private static final Pattern MIN_COMPILE_SDK = Pattern.compile(
            "minCompileSdk\\s*=\\s*(\\d+)");

    /**
     * Verrous par répertoire cible (correctif v0.2.16) : les tâches de modules
     * frères s'exécutent en PARALLÈLE et peuvent résoudre la MÊME coordonnée —
     * deux explosions simultanées du même AAR se sérialisent ici, la seconde
     * relit l'œuvre complète de la première au lieu de la défaire. Un verrou
     * in-process suffit : la coquille arrête les moteurs successifs avant
     * chaque build (un seul processus touche le cache).
     */
    private static final java.util.concurrent.ConcurrentHashMap<Path, Object> VERROUS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private final Path directory;
    private final Path classesJar;
    private final List<Path> jarsLibraries;
    private final boolean aManifest;

    private ExplodedAar(Path directory, Path classesJar, List<Path> jarsLibraries,
                       boolean aManifest) {
        this.directory = directory;
        this.classesJar = classesJar;
        this.jarsLibraries = jarsLibraries;
        this.aManifest = aManifest;
    }

    /**
     * Explose (ou relit) un AAR dans un répertoire du cache.
     *
     * @param aar        fichier {@code .aar} (doit exister).
     * @param répertoire répertoire d'explosion (frère de l'archive dans le cache).
     * @return l'AAR explosé.
     * @throws IOException si l'archive est illisible, traverse la cible (zip-slip)
     *                     ou que l'explosion échoue.
     */
    public static ExplodedAar explode(Path aar, Path directory) throws IOException {
        Object lock = VERROUS.computeIfAbsent(
                directory.toAbsolutePath(), p -> new Object());
        synchronized (lock) {
            return explodeUnderLock(aar, directory);
        }
    }

    private static ExplodedAar explodeUnderLock(Path aar, Path directory)
            throws IOException {
        if (Files.isRegularFile(directory.resolve(MARKER))) {
            return relire(directory);
        }
        // Explosion interrompue : un répertoire sans marqueur est un cadavre.
        remove(directory);
        // Provisoire frère UNIQUE PAR APPEL (createTempDirectory, API 26+
        // d'Android — disponible sur ART comme sur JVM). JAMAIS
        // java.lang.ProcessHandle : cette API de bureau (Java 9) est absente
        // d'ART et le rapport appareil v0.2.15 est mort au premier AAR explosé
        // de « Failed resolution of: Ljava/lang/ProcessHandle; » — de plus, un
        // pid est CONSTANT dans un processus : il n'aurait de toute façon pas
        // distingué deux appels concurrents.
        Path parent = directory.getParent();
        if (parent == null) {
            throw new IOException("répertoire d'explosion sans parent : " + directory);
        }
        Files.createDirectories(parent);
        Path temporary = Files.createTempDirectory(
                parent, directory.getFileName() + ".part-");
        List<Path> jarsLibs = new ArrayList<>();
        boolean aClasses = false;
        boolean aManifest = false;
        try (ZipFile zip = new ZipFile(aar.toFile())) {
            for (java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
                 entries.hasMoreElements(); ) {
                ZipEntry entered = entries.nextElement();
                if (entered.isDirectory()) {
                    continue;
                }
                String name = entered.getName();
                Path target = targetSafe(temporary, name);
                if (name.equals(PATH_CLASSES)) {
                    Files.createDirectories(target.getParent());
                    copy(zip, entered, target);
                    aClasses = true;
                } else if (name.startsWith(PATH_LIBS) && name.endsWith(".jar")) {
                    Files.createDirectories(target.getParent());
                    copy(zip, entered, target);
                    jarsLibs.add(target);
                } else if (name.equals(PATH_MANIFEST)) {
                    Files.createDirectories(target.getParent());
                    copy(zip, entered, target);
                    aManifest = true;
                } else if (name.startsWith(PATH_RES + "/") || name.startsWith(PATH_ASSETS + "/")
                        || name.equals(PATH_METADATA)) {
                    Files.createDirectories(target.getParent());
                    copy(zip, entered, target);
                }
                // Le reste (proguard.txt, lint.jar, inspector.jar, baseline-prof,
                // R.txt…) n'est pas consommé en v1 — écart consigné.
            }
        }
        if (!aClasses) {
            // Le classpath exige un jar VALIDE même vide (d8 comme ART).
            writeJarEmpty(temporary.resolve(PATH_CLASSES));
        }
        Files.writeString(temporary.resolve(MARKER), "ok");
        try {
            Files.move(temporary, directory, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException stepAtomic) {
            // Système de fichiers sans renommage atomique de répertoire : la
            // cible est déjà purgée, un renommage simple suffit.
            Files.move(temporary, directory, StandardCopyOption.REPLACE_EXISTING);
        }
        // Les chemins des jars imbriqués ont été bâtis sous le provisoire : les
        // re-bâtir sous le répertoire FINAL (celui qui vit en cache), triés.
        List<Path> libsFinal = new ArrayList<>();
        for (Path jar : jarsLibs) {
            libsFinal.add(directory.resolve(temporary.relativize(jar)));
        }
        libsFinal.sort(Comparator.comparing(Path::toString));
        return new ExplodedAar(directory, directory.resolve(PATH_CLASSES),
                List.copyOf(libsFinal), aManifest);
    }

    /** Relit une explosion complète déjà en cache. */
    private static ExplodedAar relire(Path directory) {
        List<Path> jarsLibs = new ArrayList<>();
        Path libs = directory.resolve(PATH_LIBS);
        if (Files.isDirectory(libs)) {
            try (var walk = Files.list(libs)) {
                walk.filter(file -> file.toString().endsWith(".jar"))
                        .forEach(jarsLibs::add);
            } catch (IOException unreadable) {
                jarsLibs.clear();
            }
        }
        jarsLibs.sort(Comparator.comparing(Path::toString));
        return new ExplodedAar(directory, directory.resolve(PATH_CLASSES),
                List.copyOf(jarsLibs),
                Files.isRegularFile(directory.resolve(PATH_MANIFEST)));
    }

    /**
     * Cible d'une entrée de zip, refusée si elle sort du répertoire d'explosion
     * (zip-slip) ou traverse un lien.
     */
    private static Path targetSafe(Path root, String name) throws IOException {
        Path target = root.resolve(name).normalize();
        if (!target.startsWith(root) || Files.exists(target)
                && !Files.isRegularFile(target)) {
            throw new IOException("entrée d'AAR malveillante ou invalide : " + name);
        }
        return target;
    }

    private static void copy(ZipFile zip, ZipEntry entered, Path target)
            throws IOException {
        try (var entrant = zip.getInputStream(entered);
             var sortant = Files.newOutputStream(target)) {
            entrant.transferTo(sortant);
        }
    }

    /** Un jar vide mais VALIDE (22 octets, zéro entrée). */
    private static void writeJarEmpty(Path target) throws IOException {
        Files.createDirectories(target.getParent());
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(target))) {
            zip.finish();
        }
    }

    private static void remove(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (var walk = Files.walk(directory)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException impossible) {
                    // La réécriture écrasera ce qui reste.
                }
            });
        }
    }

    /**
     * Le jar de classes de la bibliothèque (jamais absent : un AAR sans classes
     * reçoit un jar vide).
     *
     * @return {@code <répertoire>/classes.jar}.
     */
    public Path classesJar() {
        return classesJar;
    }

    /**
     * Les jars imbriqués {@code libs/*.jar} (triés, déterminisme des classpaths).
     *
     * @return la liste (vide pour un AAR moderne).
     */
    public List<Path> jarsLibraries() {
        return jarsLibraries;
    }

    /**
     * Répertoire de ressources de la bibliothèque, à fusionner par aapt2.
     *
     * @return le répertoire s'il existe.
     */
    public Optional<Path> resDir() {
        return directoryShared(PATH_RES);
    }

    /**
     * Répertoire d'assets de la bibliothèque, à empaqueter.
     *
     * @return le répertoire s'il existe.
     */
    public Optional<Path> assetsDir() {
        return directoryShared(PATH_ASSETS);
    }

    /**
     * Manifeste Android de la bibliothèque (fusion + paquet).
     *
     * @return le fichier s'il existe.
     */
    public Optional<Path> manifest() {
        return aManifest ? Optional.of(directory.resolve(PATH_MANIFEST))
                : Optional.empty();
    }

    /**
     * Attribut {@code package} du manifeste de la bibliothèque : c'est lui qui
     * devient une entrée {@code --extra-packages} de la liaison aapt2 (les classes
     * de la bibliothèque référencent leur {@code R} propre, régénéré par l'app).
     *
     * @return le paquet, ou vide si le manifeste est absent ou muet.
     */
    public Optional<String> packageOfManifest() {
        return manifest().flatMap(ExplodedAar::readPackage);
    }

    /**
     * La borne {@code minCompileSdk} des métadonnées AAG d'AGP : la bibliothèque
     * exige ce niveau d'API À LA COMPILATION (un compose 1.7 réclame 34) — la
     * dépasser côté application est une erreur de build, pas d'exécution.
     *
     * @return la borne si les métadonnées la déclarent.
     */
    public OptionalInt minCompileSdk() {
        Path metadata = directory.resolve(PATH_METADATA);
        if (!Files.isRegularFile(metadata)) {
            return OptionalInt.empty();
        }
        try {
            Matcher finder = MIN_COMPILE_SDK.matcher(
                    Files.readString(metadata, StandardCharsets.UTF_8));
            return finder.find() ? OptionalInt.of(Integer.parseInt(finder.group(1)))
                    : OptionalInt.empty();
        } catch (IOException unreadable) {
            return OptionalInt.empty();
        }
    }

    private Optional<Path> directoryShared(String name) {
        Path dir = directory.resolve(name);
        return Files.isDirectory(dir) ? Optional.of(dir) : Optional.empty();
    }

    private static Optional<String> readPackage(Path manifest) {
        try {
            Matcher finder = PACKAGE_MANIFEST.matcher(
                    Files.readString(manifest, StandardCharsets.UTF_8));
            return finder.find() ? Optional.of(finder.group(1)) : Optional.empty();
        } catch (IOException unreadable) {
            return Optional.empty();
        }
    }
}
