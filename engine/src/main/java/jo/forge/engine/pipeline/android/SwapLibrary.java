package jo.forge.engine.pipeline.android;

import com.android.tools.r8.CompilationFailedException;
import com.android.tools.r8.D8;
import com.android.tools.r8.D8Command;
import com.android.tools.r8.OutputMode;
import jo.forge.engine.tasks.TaskContext;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/**
 * La bibliothèque d'échange à chaud EMBARQUÉE dans le jar du moteur (chantier
 * 9, étape 2, décision D-40) : {@code /swap/classes.jar} (les classes que
 * {@link PackageApkTask} dexé en fin de séquence multidex des APK debug) et
 * {@code /swap/native/<abi>.so} (l'agent {@code libforgeswap.so}).
 *
 * <p>Le motif de {@code /apt-runner.jar} : la bibliothèque vit en RESSOURCE
 * du classpath du moteur, lue sans fichier intermédiaire — elle est CONSTANTE
 * pour une version du moteur (l'empaquetage la recopie brute d'un build à
 * l'autre, la mise à jour sur place de D-34 s'applique à elle comme aux
 * autres entrées).</p>
 *
 * <p>Honnêteté : un moteur construit SANS la ressource (publication
 * {@code forge.jvmOnly}, JitPack) dégrade proprement — {@link #available()}
 * dit non, l'empaquetage debug n'injecte RIEN et le message le dit ; jamais
 * un APK cassé, jamais un fournisseur fantôme au manifeste.</p>
 */
final class SwapLibrary {

    /** La ressource des classes de la bibliothèque injectée. */
    static final String RESOURCE_CLASSES = "/swap/classes.jar";

    /** Le préfixe des ressources natives (une par ABI). */
    private static final String RESOURCE_NATIVE = "/swap/native/";

    /**
     * Les ABI portées par la ressource — l'APK les embarque TOUTES (une
     * trentaine de kilooctets au total) : la coquille ne connaît pas l'ABI
     * de l'appareil cible au moment du build.
     */
    static final List<String> ABIS = List.of(
            "arm64-v8a", "armeabi-v7a", "x86_64", "x86");

    /** Le plancher d'API du dex de la bibliothèque (multidex natif). */
    private static final int MIN_API_FLOOR = 21;

    private SwapLibrary() {
        // Utilitaire statique : pas d'instanciation.
    }

    /**
     * La bibliothèque est-elle embarquée dans CE moteur ?
     *
     * @return vrai si {@code /swap/classes.jar} est au classpath.
     */
    static boolean available() {
        return SwapLibrary.class.getResourceAsStream(RESOURCE_CLASSES) != null;
    }

    /**
     * L'empreinte SHA-256 de la ressource classes.jar — la propriété d'oracle
     * de l'empaquetage debug : un moteur dont la bibliothèque change (version
     * du moteur) y invalide l'empaquetage, jamais un APK périmé.
     *
     * @return l'empreinte hexadécimale, ou {@code absent} sans ressource.
     */
    static String fingerprint() {
        byte[] jar = readResource(RESOURCE_CLASSES);
        return jar == null ? "absent" : sha256(jar);
    }

    /**
     * Le dex de la bibliothèque, mis en cache par empreinte du jar : le
     * contenu est CONSTANT pour une version du moteur, le dex l'est aussi —
     * un fichier {@code <sha>.dex} dans les intermédiaires, écrit une fois.
     *
     * @param cacheDirectory le répertoire de cache (intermédiaires du module).
     * @param androidJar     la bibliothèque de référence pour d8.
     * @param context        le contexte (diagnostics d8, progression).
     * @return les octets du dex (un seul {@code classes.dex} en sortie).
     * @throws IOException le dexage échoue (bibliothèque corrompue).
     */
    static byte[] dexCached(Path cacheDirectory, Path androidJar,
                            TaskContext context) throws IOException {
        byte[] jar = readResource(RESOURCE_CLASSES);
        if (jar == null) {
            throw new IOException("ressource " + RESOURCE_CLASSES
                    + " absente du classpath du moteur");
        }
        Path cached = cacheDirectory.resolve(sha256(jar) + ".dex");
        if (Files.isRegularFile(cached)) {
            return Files.readAllBytes(cached);
        }
        Files.createDirectories(cacheDirectory);
        // Le jar en fichier temporaire (d8 lit des chemins), le dex en sortie
        // indexée — la bibliothèque est minuscule, un seul classes.dex. Le
        // provisoire vit DANS le cache du module : le java.io.tmpdir par
        // défaut (/tmp) n'existe pas pour un processus applicatif Android
        // (rapport appareil v0.4.9 : NoSuchFileException /tmp/forge-swap-…
        // à packageApk sur l'exemple application-android).
        Path staging = Files.createTempDirectory(cacheDirectory, "forge-swap-");
        try {
            Path jarFile = staging.resolve("swap.jar");
            Files.write(jarFile, jar);
            D8Command.Builder command = D8Command.builder(
                            new LibraryDexTask.DiagnosticsToSink(context))
                    .addProgramFiles(jarFile)
                    .setMinApiLevel(MIN_API_FLOOR)
                    .setOutput(staging, OutputMode.DexIndexed);
            if (androidJar != null) {
                // La bibliothèque de référence est FACULTATIVE : la
                // bibliothèque d'échange ne référence que java.lang (des
                // avertissements d8 au pire) et des pipelines de test dexent
                // sans android.jar — jamais un NPE pour une référence absente.
                command.addLibraryFiles(androidJar);
            }
            try {
                D8.run(command.build());
            } catch (CompilationFailedException failure) {
                throw new IOException("le dexage de la bibliothèque d'échange"
                        + " a échoué", failure);
            }
            Path dex = staging.resolve("classes.dex");
            if (!Files.isRegularFile(dex)) {
                throw new IOException("le dexage de la bibliothèque d'échange"
                        + " n'a produit aucun dex");
            }
            byte[] content = Files.readAllBytes(dex);
            Path temporary = cached.resolveSibling(
                    cached.getFileName() + ".part");
            Files.write(temporary, content);
            try {
                Files.move(temporary, cached, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException stepAtomic) {
                Files.move(temporary, cached,
                        StandardCopyOption.REPLACE_EXISTING);
            }
            return content;
        } finally {
            try {
                Files.walk(staging).sorted(java.util.Comparator.reverseOrder())
                        .forEach(path -> {
                            try {
                                Files.deleteIfExists(path);
                            } catch (IOException ignored) {
                                // Un nettoyage raté ne doit rien casser.
                            }
                        });
            } catch (IOException ignored) {
                // Le répertoire temporaire vit dans le cache du module : il
                // part avec les intermédiaires du build.
            }
        }
    }

    /**
     * Les octets d'une native de l'agent, par ABI.
     *
     * @param abi l'ABI (celles de {@link #ABIS}).
     * @return les octets du {@code .so}.
     * @throws IOException la ressource native manque (moteur incohérent).
     */
    static byte[] nativeOf(String abi) throws IOException {
        byte[] so = readResource(RESOURCE_NATIVE + abi + ".so");
        if (so == null) {
            throw new IOException("ressource " + RESOURCE_NATIVE + abi
                    + ".so absente du classpath du moteur");
        }
        return so;
    }

    /** Lit une ressource du classpath (null si absente). */
    private static byte[] readResource(String name) {
        try (InputStream raw = SwapLibrary.class.getResourceAsStream(name)) {
            return raw == null ? null : raw.readAllBytes();
        } catch (IOException unreadable) {
            return null; // Absente ou illisible : la dégradation honnête.
        }
    }

    /** Le SHA-256 hexadécimal (le même geste que ModuleClassDexer). */
    private static String sha256(byte[] content) {
        try {
            byte[] hashed = MessageDigest.getInstance("SHA-256")
                    .digest(content);
            StringBuilder hex = new StringBuilder(hashed.length * 2);
            for (byte one : hashed) {
                hex.append(Character.forDigit((one >> 4) & 0xF, 16));
                hex.append(Character.forDigit(one & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 absent de la JVM",
                    impossible);
        }
    }
}
