package jo.forge.engine.pipeline.android;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Les ressources Java d'un APK (constat C4 du rapport d'analyse) : tout ce qui
 * vit DANS les jars — {@code META-INF/services/*} (ServiceLoader !),
 * {@code *.properties}, {@code *.kotlin_builtins}, {@code publicsuffixes.gz}
 * d'OkHttp… — et dans les répertoires de ressources du module.
 * d8 ne transporte PAS ces fichiers : sans fusion, toute bibliothèque qui
 * s'appuie sur {@link java.util.ServiceLoader} échoue à l'exécution (le cas
 * type : {@code kotlinx-coroutines-android} et son « Module with the Main
 * dispatcher is missing »).
 *
 * <p><b>Règles de fusion d'AGP</b> : les signatures et manifestes de jar sont
 * exclus ({@code META-INF/*.SF|DSA|RSA|EC}, {@code META-INF/MANIFEST.MF},
 * {@code META-INF/INDEX.LIST} — insensibles à la casse), les classes sont
 * exclues ({@code *.class}, {@code module-info.class} : elles sont dexées),
 * les DOUBLONS suivent pickFirst (le premier gagne — l'ordre d'empaquetage du
 * dex : module, dépendances de projet, bibliothèques Maven) SAUF
 * {@code META-INF/services/**} qui FUSIONNE (contenus concaténés, un par
 * ligne — plusieurs bibliothèques déclarent le même service).</p>
 */
final class JavaResources {

    private JavaResources() {
    }

    /**
     * Fusionne les ressources Java du module et de ses jars d'exécution.
     *
     * @param resourceDirs répertoires de ressources du module (peuvent être absents).
     * @param jars         jars du classpath d'exécution (module, frères, Maven —
     *                     un AAR y contribue par son {@code classes.jar} et ses
     *                     {@code libs/*.jar}).
     * @return les entrées fusionnées, triées par nom (déterminisme).
     * @throws IOException si un jar est illisible.
     */
    static TreeMap<String, byte[]> merge(List<Path> resourceDirs, List<Path> jars)
            throws IOException {
        TreeMap<String, byte[]> merged = new TreeMap<>();
        // Le module D'ABORD : ses ressources ombragent celles des bibliothèques
        // (le même ordre que le dex — classes.dex parcouru le premier).
        for (Path dir : resourceDirs) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (var walk = Files.walk(dir)) {
                walk.filter(Files::isRegularFile).sorted().forEach(file -> {
                    String name = dir.relativize(file).toString()
                            .replace(java.io.File.separatorChar, '/');
                    try {
                        merged.put(name, Files.readAllBytes(file));
                    } catch (IOException unreadable) {
                        // Une ressource illisible n'entre pas — le build le dira
                        // si elle manque à l'exécution ; jamais un crash ici.
                    }
                });
            }
        }
        for (Path jar : jars) {
            if (!Files.isRegularFile(jar)) {
                continue;
            }
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                for (java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
                        entries.hasMoreElements(); ) {
                    ZipEntry entered = entries.nextElement();
                    if (entered.isDirectory() || excluded(entered.getName())) {
                        continue;
                    }
                    byte[] content = zip.getInputStream(entered).readAllBytes();
                    String name = entered.getName();
                    merged.merge(name, content,
                            (first, second) -> resolveConflict(name, first, second));
                }
            }
        }
        return merged;
    }

    /**
     * La règle de conflit d'AGP : {@code META-INF/services/**} FUSIONNE
     * (contenus concaténés, un par ligne — ServiceLoader lit les lignes) ;
     * tout autre doublon suit pickFirst (le premier gagne).
     */
    private static byte[] resolveConflict(String name, byte[] first, byte[] second) {
        if (name.startsWith("META-INF/services/")) {
            byte[] fused = new byte[first.length + 1 + second.length];
            System.arraycopy(first, 0, fused, 0, first.length);
            fused[first.length] = '\n';
            System.arraycopy(second, 0, fused, first.length + 1, second.length);
            return fused;
        }
        return first; // pickFirst : le premier gagne (l'ordre d'empaquetage).
    }

    /**
     * Les exclusions d'AGP : signatures et manifestes de jar, index, classes
     * (dexées) — insensible à la casse.
     */
    static boolean excluded(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".class")) {
            return true; // Dexées, jamais embarquées deux fois.
        }
        if (!lower.startsWith("meta-inf/")) {
            return false;
        }
        return lower.equals("meta-inf/manifest.mf")
                || lower.equals("meta-inf/index.list")
                || lower.endsWith(".sf")
                || lower.endsWith(".dsa")
                || lower.endsWith(".rsa")
                || lower.endsWith(".ec");
    }

    /**
     * Les entrées qui ne clashent pas avec l'APK de base (aapt2 en est le
     * maître : ressources, manifeste, arsc — une ressource Java de même nom
     * ne l'écrase JAMAIS).
     */
    static TreeMap<String, byte[]> withoutBase(TreeMap<String, byte[]> javaResources,
                                               Map<String, byte[]> baseEntries) {
        TreeMap<String, byte[]> kept = new TreeMap<>(javaResources);
        kept.keySet().removeAll(baseEntries.keySet());
        return kept;
    }
}
