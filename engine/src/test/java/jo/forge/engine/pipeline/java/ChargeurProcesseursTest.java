package jo.forge.engine.pipeline.java;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le chargeur dexé des processeurs KSP (rapport du 2026-12-09, deuxième
 * session) : la fusion dédoublonnée et le jar dexé se testent sur la JVM — d8
 * y tourne in-process, exactement comme pour le dex des bibliothèques. La
 * branche {@code DexClassLoader} ne vit que sur ART (réflexion), comme tous
 * les gardes {@code onArt()} du moteur.
 */
class ChargeurProcesseursTest {

    @TempDir
    Path tmp;

    /** Un jar factice : entrées données telles quelles (la fusion ne parse pas). */
    private Path jar(Map<String, byte[]> entrées) throws IOException {
        Path cible = Files.createTempFile(tmp, "processeur-", ".jar");
        écrire(cible, entrées);
        return cible;
    }

    /** Écrit (ou réécrit) un jar avec les entrées données. */
    private static void écrire(Path cible, Map<String, byte[]> entrées)
            throws IOException {
        try (ZipOutputStream sortie = new ZipOutputStream(
                Files.newOutputStream(cible))) {
            for (Map.Entry<String, byte[]> entrée : entrées.entrySet()) {
                sortie.putNextEntry(new ZipEntry(entrée.getKey()));
                sortie.write(entrée.getValue());
                sortie.closeEntry();
            }
        }
    }

    /**
     * Les octets .class de classes du paquet {@code demo} réellement compilées
     * (javac du JDK, UNE invocation — les classes peuvent se référencer).
     * Retour : nom d'entrée de jar ({@code demo/X.class}) → octets.
     */
    private Map<String, byte[]> compiler(String... corps) throws IOException {
        Path racine = Files.createDirectories(tmp.resolve("sources"));
        List<String> fichiers = new ArrayList<>();
        for (int i = 0; i < corps.length; i++) {
            Path fichier = racine.resolve("Classe" + i + ".java");
            Files.writeString(fichier, code("Classe" + i, corps[i]));
            fichiers.add(fichier.toString());
        }
        JavaCompiler compilateur = ToolProvider.getSystemJavaCompiler();
        ByteArrayOutputStream erreurs = new ByteArrayOutputStream();
        List<String> arguments = new ArrayList<>();
        arguments.add("-d");
        arguments.add(tmp.resolve("classes").toString());
        arguments.addAll(fichiers);
        compilateur.run(null, null, erreurs, arguments.toArray(new String[0]));
        assertEquals("", erreurs.toString(), "javac compile les classes d'aide : ");
        Map<String, byte[]> classes = new LinkedHashMap<>();
        try (var parcourus = Files.walk(tmp.resolve("classes"))) {
            parcourus.filter(Files::isRegularFile)
                    .filter(f -> f.toString().endsWith(".class"))
                    .forEach(f -> {
                        try {
                            String nom = tmp.resolve("classes").relativize(f)
                                    .toString().replace('\\', '/');
                            classes.put(nom, Files.readAllBytes(f));
                        } catch (IOException illisible) {
                            throw new IllegalStateException(illisible);
                        }
                    });
        }
        return classes;
    }

    /** Le code d'une classe d'aide (paquet demo, corps donné). */
    private static String code(String nom, String corps) {
        return "package demo;\npublic final class " + nom + " {\n" + corps + "\n}\n";
    }

    @Test
    void fusionPremierGagneEtÉcarteModuleInfoEtMultiRelease() throws IOException {
        Map<String, byte[]> jarA = new LinkedHashMap<>();
        jarA.put("a/A.class", new byte[] {1, 2, 3});
        jarA.put("commun/Partage.class", new byte[] {9, 9});
        jarA.put("module-info.class", new byte[] {7});
        jarA.put("META-INF/versions/9/v/V.class", new byte[] {8});
        jarA.put("META-INF/services/x", new byte[] {0}); // ressource : ignorée
        Map<String, byte[]> jarB = new LinkedHashMap<>();
        jarB.put("b/B.class", new byte[] {4, 5, 6});
        jarB.put("commun/Partage.class", new byte[] {1, 1}); // AUTRES octets

        Path fusion = ChargeurProcesseurs.fusionDédoublonnée(
                List.of(jar(jarA), jar(jarB)),
                tmp.resolve("fusion").resolve("entree.jar"));

        Map<String, byte[]> fusionnées = new LinkedHashMap<>();
        try (ZipFile zip = new ZipFile(fusion.toFile())) {
            var entrées = zip.entries();
            while (entrées.hasMoreElements()) {
                ZipEntry entrée = entrées.nextElement();
                fusionnées.put(entrée.getName(),
                        zip.getInputStream(entrée).readAllBytes());
            }
        }
        assertEquals(Set.of("a/A.class", "b/B.class", "commun/Partage.class"),
                fusionnées.keySet(),
                "les classes une seule fois chacune, rien d'autre : " + fusionnées);
        assertArrayEquals(new byte[] {9, 9}, fusionnées.get("commun/Partage.class"),
                "le PREMIER gagne (octets du jar A) : " + fusionnées);
    }

    @Test
    void jarDexéProduitUnVraiDexEtSeCacheParSomme() throws IOException {
        // Classe0 = la dépendance partagée, Classe1 = le processeur qui la cite
        // (UNE invocation javac : Classe1 voit Classe0).
        Map<String, byte[]> classes = compiler(
                "    public static int un() { return 1; }",
                "    public static String salut() {\n"
                        + "        return Classe0.un() == 1 ? \"a\" : \"?\";\n"
                        + "    }");
        Map<String, byte[]> jarA = new LinkedHashMap<>();
        jarA.put("demo/Classe1.class", classes.get("demo/Classe1.class"));
        jarA.put("demo/Classe0.class", classes.get("demo/Classe0.class"));
        Map<String, byte[]> jarB = new LinkedHashMap<>();
        jarB.put("demo/Classe0.class", classes.get("demo/Classe0.class")); // DOUBLON

        Path jarUn = jar(jarA);
        Path jarDeux = jar(jarB);
        Path cache = tmp.resolve("ksp-processeurs");
        Path jarDexé = ChargeurProcesseurs.jarDexé(List.of(jarUn, jarDeux),
                cache, new ArrayList<>());

        assertTrue(Files.isRegularFile(jarDexé), "le jar dexé existe : " + jarDexé);
        assertFalse(jarDexé.toFile().canWrite(),
                "règle W^X : le jar porteur de code est en lecture seule");
        byte[] dex;
        try (ZipFile zip = new ZipFile(jarDexé.toFile())) {
            ZipEntry entrée = zip.getEntry("classes.dex");
            assertNotNull(entrée, "le jar porte un classes.dex");
            assertTrue(entrée.getSize() > 0, "le dex n'est pas vide");
            dex = zip.getInputStream(entrée).readAllBytes();
        }
        assertTrue(new String(dex, java.nio.charset.StandardCharsets.ISO_8859_1)
                        .contains("Classe1"),
                "le dex contient la classe du processeur (descripteur Ldemo/Classe1;)");
        // Cache : la MÊME fermeture re-demandée rend le MÊME jar (somme du
        // contenu), sans re-dexer.
        assertEquals(jarDexé, ChargeurProcesseurs.jarDexé(
                List.of(jarUn, jarDeux), cache, new ArrayList<>()),
                "cache par somme : chemin identique, re-dexage aucun");
    }

    @Test
    void chargeurJvmResteLeChargeurDUrls() throws Exception {
        Map<String, byte[]> classes = compiler(
                "    public static int deux() { return 2; }");
        Path jar = jar(Map.of("demo/Classe0.class", classes.get("demo/Classe0.class")));
        ClassLoader chargeur = ChargeurProcesseurs.chargeur("demo",
                List.of(jar), ClassLoader.getPlatformClassLoader(),
                tmp.resolve("ksp-processeurs"), new ArrayList<>(),
                jo.forge.engine.text.Texts.FRENCH);
        try {
            assertInstanceOf(java.net.URLClassLoader.class, chargeur,
                    "sur la JVM, le chargeur d'URLs historique");
            assertEquals("demo.Classe0", chargeur.loadClass("demo.Classe0").getName(),
                    "la classe du jar se charge normalement");
        } finally {
            if (chargeur instanceof java.net.URLClassLoader fermable) {
                fermable.close();
            }
        }
    }
}
