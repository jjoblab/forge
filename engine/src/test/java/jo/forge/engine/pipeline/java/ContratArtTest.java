package jo.forge.engine.pipeline.java;

import jo.forge.engine.testutil.AndroidTestTools;
import jo.forge.engine.testutil.ContratArt;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le banc du harnais « vrai mobile ART » (la demande du 2026-12-10 : que
 * le bac à sable JVM agisse comme l'appareil) — {@link ContratArt} contre
 * la fermeture du rapport : l'audit DIT l'absence du terrain AVANT le
 * correctif, se TAIT APRÈS le patch, et le code patché S'EXÉCUTE.
 *
 * <p>Le terrain : rapport appareil du 2026-12-10 18:43 (moteur 0.4.19,
 * SM-A235M Android 14, kotlin-hilt) — le frontal KSP mourait de
 * « No virtual method trySetAccessible()Z in java.lang.reflect.Constructor »
 * à {@code di:kspDebugKotlin}. La méthode existe depuis Java 9 : la JVM
 * du bac à sable ne voyait PAS le mur ; elle est ABSENTE de la
 * plate-forme Android (la référence publique ne la porte pas, l'android.jar
 * du SDK non plus). La leçon d'écriture : javap, pointé sur android.jar,
 * résout java.* depuis SON PROPRE JDK avant le classpath — seul un vidage
 * ASM des octets dit la vérité. Ce banc fait dire au bac à sable ce que
 * l'appareil a dit, en lisant les octets.</p>
 */
class ContratArtTest {

    @TempDir
    Path tmp;

    /** L'android.jar de la plate-forme (le terrain de l'audit) — sinon ignoré. */
    private Path androidJar() throws IOException {
        Path jar = AndroidTestTools.androidJar();
        Assumptions.assumeTrue(jar != null,
                "android.jar indisponible — harnais ignoré");
        return jar;
    }

    /** Compile les corps donnés en classes d'un paquet {@code demo}. */
    private Map<String, byte[]> compiler(String... corps) throws IOException {
        Path racine = Files.createDirectories(tmp.resolve("sources"));
        List<String> fichiers = new ArrayList<>();
        for (int i = 0; i < corps.length; i++) {
            Path fichier = racine.resolve("Classe" + i + ".java");
            Files.writeString(fichier, "package demo;\npublic final class "
                    + "Classe" + i + " {\n" + corps[i] + "\n}\n");
            fichiers.add(fichier.toString());
        }
        JavaCompiler compilateur = ToolProvider.getSystemJavaCompiler();
        ByteArrayOutputStream erreurs = new ByteArrayOutputStream();
        List<String> arguments = new ArrayList<>();
        arguments.add("-d");
        arguments.add(tmp.resolve("classes").toString());
        arguments.addAll(fichiers);
        compilateur.run(null, null, erreurs, arguments.toArray(new String[0]));
        assertEquals("", erreurs.toString(),
                "javac compile les classes d'aide : ");
        Map<String, byte[]> classes = new TreeMap<>();
        try (var parcourus = Files.walk(tmp.resolve("classes"))) {
            parcourus.filter(Files::isRegularFile)
                    .filter(f -> f.toString().endsWith(".class"))
                    .forEach(f -> {
                        try {
                            classes.put(tmp.resolve("classes").relativize(f)
                                            .toString().replace('\\', '/'),
                                    Files.readAllBytes(f));
                        } catch (IOException illisible) {
                            throw new IllegalStateException(illisible);
                        }
                    });
        }
        return classes;
    }

    /** Un jar des classes compilées. */
    private Path jar(Map<String, byte[]> classes) throws IOException {
        Path cible = Files.createTempFile(tmp, "jar-", ".jar");
        try (ZipOutputStream sortie = new ZipOutputStream(
                Files.newOutputStream(cible))) {
            for (Map.Entry<String, byte[]> classe : classes.entrySet()) {
                sortie.putNextEntry(new ZipEntry(classe.getKey()));
                sortie.write(classe.getValue());
                sortie.closeEntry();
            }
        }
        return cible;
    }

    @Test
    @Timeout(120)
    void lAuditDitLAbsenceDuTerrain() throws Exception {
        // LA classe du rapport : une invocation de trySetAccessible sur un
        // Constructor (le geste des typeVarName de la Room ombrée de
        // dagger-spi). javac l'accepte — Java 9 la porte — et c'est bien le
        // problème : la JVM du bac à sable est trop clémente.
        Map<String, byte[]> classes = compiler(
                "    public boolean essaie() throws Exception {\n"
                        + "        return demo.Classe0.class"
                        + ".getDeclaredConstructor().trySetAccessible();\n"
                        + "    }");
        List<ContratArt.Trouve> trouvées = ContratArt.auditer(
                List.of(jar(classes)),
                ContratArt.Surface.charger(androidJar()));

        assertEquals(1, trouvées.size(), "une seule référence, une seule"
                + " absence : " + ContratArt.lignes(trouvées));
        ContratArt.Trouve trouve = trouvées.get(0);
        assertEquals("trySetAccessible", trouve.nom(),
                "c'est LA méthode du rapport : " + trouve.référence());
        assertTrue(trouve.motif().contains("méthode absente"),
                "le motif dit la maladie du terrain (absente de la"
                        + " plate-forme Android) : " + trouve.motif());
    }

    @Test
    @Timeout(120)
    void lAuditPasseUneClassePropreEtDitLesAbsents() throws Exception {
        // La classe PROPRE : setAccessible est l'API publique niveau 1 —
        // la cale la sert, l'audit la voit servie.
        Map<String, byte[]> propre = compiler(
                "    public void pose() throws Exception {\n"
                        + "        demo.Classe0.class"
                        + ".getDeclaredConstructor().setAccessible(true);\n"
                        + "    }");
        // La classe ABSENTE : java.awt ne vit pas dans la surface du SDK.
        Map<String, byte[]> absent = compiler(
                "    public Object fait() {\n"
                        + "        return new java.awt.Frame();\n"
                        + "    }");
        List<ContratArt.Trouve> trouvées = ContratArt.auditer(
                List.of(jar(propre), jar(absent)),
                ContratArt.Surface.charger(androidJar()));

        assertEquals(1, trouvées.size(),
                "la classe propre passe, l'absente est dite : "
                        + ContratArt.lignes(trouvées));
        assertTrue(trouvées.get(0).propriétaire().startsWith("java/awt"),
                "l'absence constatée est la classe absente : "
                        + trouvées.get(0).référence());
        assertTrue(trouvées.get(0).motif().contains("classe absente"),
                "le motif nomme la classe absente : "
                        + trouvées.get(0).motif());
    }

    @Test
    @Timeout(120)
    void lePatchLèveLAbsenceEtLAuditSeTait() throws Exception {
        // La boucle complète du terrain : l'audit DIT (le mur du rapport),
        // le patcheur REDIRIGE (la cale d'API publique), l'audit se TAIT,
        // et la classe patchée S'EXÉCUTE — le même geste que le
        // chargeur dexé de l'appareil vivra.
        Map<String, byte[]> classes = compiler(
                "    public boolean essaie() throws Exception {\n"
                        + "        return demo.Classe0.class"
                        + ".getDeclaredConstructor().trySetAccessible();\n"
                        + "    }");
        Path fautif = jar(classes);
        assertTrue(PatchProcesseursArt.àPatcher(fautif),
                "le pré-tri par octets voit la classe du rapport");

        List<String> console = new ArrayList<>();
        Path patché = tmp.resolve("patche.jar");
        int patchées = PatchProcesseursArt.patcher(fautif, patché, console);

        assertEquals(1, patchées, "une classe réécrite : " + console);
        assertTrue(console.stream().anyMatch(ligne ->
                        ligne.contains("trySetAccessible redirigé")),
                "le changement se DIT en console : " + console);
        List<ContratArt.Trouve> après = ContratArt.auditer(List.of(patché),
                ContratArt.Surface.charger(androidJar()));
        assertTrue(après.isEmpty(), "après le patch, le harnais se tait : "
                + ContratArt.lignes(après));

        // La preuve d'exécution : la classe patchée, chargée par le banc,
        // appelle la cale et rend le même verdict que la méthode amont.
        try (URLClassLoader chargeur = new URLClassLoader(
                new URL[] {patché.toUri().toURL()},
                getClass().getClassLoader())) {
            Class<?> classe = chargeur.loadClass("demo.Classe0");
            Object instance = classe.getDeclaredConstructor().newInstance();
            Object verdict = classe.getMethod("essaie").invoke(instance);
            assertEquals(Boolean.TRUE, verdict,
                    "la redirection rend le vrai service (drapeau posé)");
        }
    }

    /**
     * La preuve sur la FERMETURE RÉELLE (le terrain de la demande) : les
     * jars résolus d'un projet — la propriété système
     * {@code forge.contrat.art.fermeture} pointe le répertoire (le bac à
     * sable local y pose les 25 jars de hilt-compiler 2.56.2). Sans la
     * propriété, le banc est ignoré : la CI n'a pas la fermeture au sol,
     * le terrain la porte.
     */
    @Test
    @Timeout(600)
    void laFermetureRéelleDUneDemande() throws Exception {
        String répertoire = System.getProperty("forge.contrat.art.fermeture",
                "");
        Assumptions.assumeTrue(!répertoire.isBlank() && Files.isDirectory(
                        Path.of(répertoire)),
                "forge.contrat.art.fermeture ne pointe pas de répertoire —"
                        + " fermeture réelle ignorée");
        List<Path> jars = new ArrayList<>();
        try (var parcourus = Files.list(Path.of(répertoire))) {
            parcourus.filter(f -> f.toString().endsWith(".jar"))
                    .sorted().forEach(jars::add);
        }
        Assumptions.assumeTrue(!jars.isEmpty(),
                "le répertoire ne porte aucun jar");
        ContratArt.Surface surface = ContratArt.Surface.charger(androidJar());

        // AVANT : l'audit dit l'absence du terrain (le trySetAccessible de
        // la Room ombrée de dagger-spi) — le bac à sable devient l'appareil.
        List<ContratArt.Trouve> avant = ContratArt.auditer(jars, surface);
        assertTrue(avant.stream().anyMatch(t ->
                        "trySetAccessible".equals(t.nom())),
                "l'absence du rapport est DITE sur la fermeture réelle : "
                        + ContratArt.lignes(avant));

        // Le patch de la fermeture : chaque jar fautif est redirigé, la
        // référence disparaît de l'audit — les AUTRES trouvées (les
        // chemins morts des bibliothèques, jamais exécutés par le
        // processeur) restent dites, pour l'œil du terrain.
        List<ContratArt.Trouve> restantes = new ArrayList<>();
        for (Path jar : jars) {
            if (!PatchProcesseursArt.àPatcher(jar)) {
                continue;
            }
            Path patché = tmp.resolve("patche-" + jar.getFileName());
            PatchProcesseursArt.patcher(jar, patché, new ArrayList<>());
            restantes.addAll(ContratArt.auditer(List.of(patché), surface));
        }
        assertTrue(restantes.stream().noneMatch(t ->
                        "trySetAccessible".equals(t.nom())),
                "après le patch, l'absence du terrain est LEVÉE : "
                        + ContratArt.lignes(restantes));
    }
}
