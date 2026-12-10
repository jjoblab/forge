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
import static org.junit.jupiter.api.Assertions.assertThrows;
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
        // Les octets .class factices font AU MOINS 8 octets (un en-tête de
        // classfile) : la fusion écarte les classfiles VIDES et TRONQUÉS
        // (v0.4.18, rapport coquille du 2026-12-10) — les marqueurs de
        // moins de 8 octets ne sont pas des classes.
        byte[] enTête = {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0, 0, 52};
        Map<String, byte[]> jarA = new LinkedHashMap<>();
        jarA.put("a/A.class", enTête);
        jarA.put("commun/Partage.class", new byte[] {(byte) 0xCA, (byte) 0xFE,
            (byte) 0xBA, (byte) 0xBE, 9, 9, 9, 9, 9});
        jarA.put("module-info.class", enTête);                 // écarté par le NOM
        jarA.put("META-INF/versions/9/v/V.class", enTête);     // écarté par le NOM
        jarA.put("META-INF/services/x", new byte[] {0}); // ressource : ignorée
        jarA.put("vide/ListenableFuture.class", new byte[0]);  // marqueur Maven : VIDE
        jarA.put("trois/TroisOctets.class", new byte[] {1, 2, 3}); // tronqué : < 8
        Map<String, byte[]> jarB = new LinkedHashMap<>();
        jarB.put("b/B.class", new byte[] {(byte) 0xCA, (byte) 0xFE,
            (byte) 0xBA, (byte) 0xBE, 4, 5, 6, 7});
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
                "les classes une seule fois chacune, rien d'autre (le marqueur"
                        + " VIDE et le tronqué partent) : " + fusionnées);
        assertArrayEquals(new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA,
                (byte) 0xBE, 9, 9, 9, 9, 9}, fusionnées.get("commun/Partage.class"),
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
    void fusionÉcarteLesClassfilesVides() throws IOException {
        // Le marqueur de conflit Maven (listenablefuture-1.0) : un
        // ListenableFuture.class de ZÉRO octet — d8 y meurt de
        // « Invalid empty classfile » (rapport coquille du 2026-12-10,
        // kotlin-hilt, di:kspDebugKotlin).
        Map<String, byte[]> jarMarqueur = new LinkedHashMap<>();
        jarMarqueur.put("com/google/common/util/concurrent/ListenableFuture.class",
                new byte[0]);
        jarMarqueur.put("com/google/common/other/TroisOctets.class", new byte[] {1, 2, 3});
        Map<String, byte[]> classes = compiler(
                "    public static int trois() { return 3; }");
        jarMarqueur.put("demo/Classe0.class", classes.get("demo/Classe0.class"));

        Path fusion = ChargeurProcesseurs.fusionDédoublonnée(
                List.of(jar(jarMarqueur)),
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
        assertEquals(Set.of("demo/Classe0.class"), fusionnées.keySet(),
                "le marqueur VIDE et le tronqué partent, la vraie classe reste : "
                        + fusionnées);
    }

    @Test
    void jarDexéSurvitAuMarqueurVideDeMaven() throws IOException {
        // LA régression du rapport coquille du 2026-12-10 (moteur 0.4.17,
        // kotlin-hilt) : le dexage des processeurs mourrait de
        // « d8 (processeurs) : Invalid empty classfile » AVANT la fusion
        // écartée — le build n'arrivait jamais à :di:kspDebugKotlin.
        Map<String, byte[]> classes = compiler(
                "    public static int quatre() { return 4; }");
        Map<String, byte[]> jarProcesseur = new LinkedHashMap<>();
        jarProcesseur.put("demo/Classe0.class", classes.get("demo/Classe0.class"));
        jarProcesseur.put("com/google/common/util/concurrent/ListenableFuture.class",
                new byte[0]);

        Path jarDexé = ChargeurProcesseurs.jarDexé(
                List.of(jar(jarProcesseur)), tmp.resolve("ksp-processeurs"),
                new ArrayList<>());

        assertTrue(Files.isRegularFile(jarDexé), "le jar dexé existe : " + jarDexé);
        try (ZipFile zip = new ZipFile(jarDexé.toFile())) {
            ZipEntry entrée = zip.getEntry("classes.dex");
            assertNotNull(entrée, "le jar porte un classes.dex malgré le marqueur vide");
            assertTrue(entrée.getSize() > 0, "le dex n'est pas vide");
            byte[] dex = zip.getInputStream(entrée).readAllBytes();
            assertTrue(new String(dex, java.nio.charset.StandardCharsets.ISO_8859_1)
                            .contains("Classe0"),
                    "le dex contient la vraie classe du processeur");
        }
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

    @Test
    void cheminDexéBornéDexeChaqueJarSeulEtCacheParJar() throws IOException {
        // Rapport appareil du 2026-12-10 (moteur 0.4.18) : la fermeture
        // Hilt ENTIÈRE passait en UN dexage monolithique dans le tas du
        // moteur — 335 minutes de ramasse-miettes à di:kspDebugKotlin. Le
        // chemin borné dexe CHAQUE jar seul : le pic de mémoire devient
        // celui du plus gros jar, et le cache PAR JAR survit à un processeur
        // ajouté.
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
        String chemin = ChargeurProcesseurs.cheminDexéBorné(
                List.of(jarUn, jarDeux), cache, new ArrayList<>());

        String[] composants = chemin.split(java.util.regex.Pattern.quote(
                String.valueOf(java.io.File.pathSeparatorChar)));
        assertEquals(2, composants.length,
                "chaque jar vit dans SON jar dexé, joints par le séparateur : "
                        + chemin);
        for (String composant : composants) {
            Path dexé = Path.of(composant);
            assertTrue(Files.isRegularFile(dexé), "le jar dexé existe : " + dexé);
            assertFalse(dexé.toFile().canWrite(),
                    "règle W^X : le jar porteur de code est en lecture seule");
            try (ZipFile zip = new ZipFile(dexé.toFile())) {
                assertNotNull(zip.getEntry("classes.dex"),
                        "le jar dexé porte un vrai dex : " + dexé);
            }
        }
        // Cache PAR JAR : la même fermeture rend le MÊME chemin, sans re-dexer.
        assertEquals(chemin, ChargeurProcesseurs.cheminDexéBorné(
                List.of(jarUn, jarDeux), cache, new ArrayList<>()),
                "cache par jar : chemins identiques, re-dexage aucun");
        // Un processeur S'AJOUTE : les jars déjà dexés sont INTACTS en tête
        // du chemin élargi — seul le nouveau jar a été dexé.
        Map<String, byte[]> jarC = new LinkedHashMap<>();
        jarC.put("demo/ClasseC.class", classes.get("demo/Classe0.class"));
        Path jarTrois = jar(jarC);
        String cheminÉlargi = ChargeurProcesseurs.cheminDexéBorné(
                List.of(jarUn, jarDeux, jarTrois), cache, new ArrayList<>());
        assertTrue(cheminÉlargi.startsWith(chemin),
                "la fermeture élargie réutilise les jars déjà dexés : "
                        + cheminÉlargi);
    }

    @Test
    void cheminDexéBornéÉcarteLeJarDeMarqueursSansRepli() throws IOException {
        // Le jar de marqueurs du rapport coquille du 2026-12-10
        // (listenablefuture-1.0 : un ListenableFuture.class VIDE de conflit
        // Maven et RIEN d'autre) : assaini, il ne porte AUCUNE classe — il
        // ne se dexe pas ET il ne fait pas tomber la fermeture dans le
        // repli monolithique (le geste qui rendait le build interminable).
        Map<String, byte[]> jarMarqueur = new LinkedHashMap<>();
        jarMarqueur.put("com/google/common/util/concurrent/ListenableFuture.class",
                new byte[0]);
        Map<String, byte[]> classes = compiler(
                "    public static int quatre() { return 4; }");
        Map<String, byte[]> jarBonne = new LinkedHashMap<>();
        jarBonne.put("demo/Classe0.class", classes.get("demo/Classe0.class"));

        List<String> console = new ArrayList<>();
        String chemin = ChargeurProcesseurs.cheminDexéBorné(
                List.of(jar(jarMarqueur), jar(jarBonne)),
                tmp.resolve("ksp-processeurs"), console);

        assertEquals(1, chemin.split(java.util.regex.Pattern.quote(
                        String.valueOf(java.io.File.pathSeparatorChar))).length,
                "seul le jar de CLASSES est chargé, le marqueur est écarté : "
                        + chemin);
        assertTrue(console.stream().noneMatch(ligne -> ligne.contains("repli")),
                "aucun repli monolithique : " + console);
    }

    @Test
    void cheminDexéBornéReplieFranchemQuandUnJarRefuseSeul() throws IOException {
        // Une classe MORTE (magie CAFEBABE puis des octets qui ne veulent
        // rien dire — HUIT octets, elle passe le filtre des vides) : d8 la
        // refuse SEULE, la fusion la porte telle quelle et d8 la refuse
        // AUSSI — le repli s'engage, se DIT en console, et l'échec reste
        // FRANC (d8 reste l'autorité, jamais un résultat faux).
        byte[] morte = {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE,
                0, 0, 99, 99};
        Map<String, byte[]> jarMort = new LinkedHashMap<>();
        jarMort.put("demo/Morte.class", morte);
        Map<String, byte[]> classes = compiler(
                "    public static int cinq() { return 5; }");
        Map<String, byte[]> jarBonne = new LinkedHashMap<>();
        jarBonne.put("demo/Classe0.class", classes.get("demo/Classe0.class"));

        List<String> console = new ArrayList<>();
        assertThrows(IOException.class, () ->
                ChargeurProcesseurs.cheminDexéBorné(
                        List.of(jar(jarBonne), jar(jarMort)),
                        tmp.resolve("ksp-processeurs"), console),
                "d8 reste l'autorité : le refus franc traverse le repli");
        assertTrue(console.stream().anyMatch(ligne ->
                        ligne.contains("refuse le passage seul")
                                && ligne.contains("repli sur la fusion")),
                "le repli s'engage et se DIT : " + console);
    }
}
