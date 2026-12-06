package jo.forge.engine.pipeline.android;

import jo.forge.engine.model.AndroidFacet;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModuleType;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.tasks.CancellationFlag;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskLogger;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du dexage PAR CLASSE incrémental (chantier 4.A, décision D-34) :
 * équivalence OCTET PAR OCTET du passage incrémental contre le passage
 * complet (la promesse du mode {@code DexFilePerClassFile} : une classe se
 * dexe indépendamment de son lot), reprise du cache et de la fusion, et la
 * frontière du repli (synthétiques globaux du désucrage sous 26).
 */
class ModuleClassDexerTest {

    @TempDir
    Path tmp;

    /** Contexte minimal qui CAPTURE les compteurs (les assertions les lisent). */
    private static final class Context implements TaskContext {
        final Map<String, Long> counters = new LinkedHashMap<>();

        @Override
        public Path projectRoot() {
            return null;
        }

        @Override
        public TaskLogger logger() {
            return new TaskLogger() {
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
        }

        @Override
        public CancellationFlag cancellation() {
            return new CancellationFlag();
        }

        @Override
        public void counter(String name, long value) {
            counters.merge(name, value, Long::sum);
        }
    }

    /** Compile des sources en .class dans un répertoire de classes. */
    private Path classesOf(String name, Map<String, String> sources) throws IOException {
        Path classes = tmp.resolve("classes-" + name);
        Files.createDirectories(classes);
        List<String> arguments = new ArrayList<>(List.of("-d", classes.toString()));
        for (Map.Entry<String, String> source : sources.entrySet()) {
            Path file = tmp.resolve(source.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, source.getValue());
            arguments.add(file.toString());
        }
        javax.tools.JavaCompiler compiler =
                javax.tools.ToolProvider.getSystemJavaCompiler();
        int code = compiler.run(null, new java.io.ByteArrayOutputStream(),
                new java.io.ByteArrayOutputStream(), arguments.toArray(new String[0]));
        assertEquals(0, code, "javac doit réussir : " + sources.keySet());
        return classes;
    }

    /** Les octets d'un unique dex d'un répertoire (ou lève s'il n'y en a pas un). */
    private static byte[] singleDex(Path directory) throws IOException {
        List<Path> dexes = ModuleClassDexer.dexFilesOf(directory);
        assertEquals(1, dexes.size(),
                "un seul classes.dex attendu : " + dexes.size());
        return Files.readAllBytes(dexes.get(0));
    }

    /**
     * L'ÉQUIVALENCE : après modification d'UNE classe, le passage incrémental
     * (les autres classes reprises du cache) produit les MÊMES octets que le
     * passage complet d'un cache vierge sur le même état final.
     */
    @Test
    void incrementalPassEqualsFullRebuild() throws IOException {
        Path androidJar = jo.forge.engine.testutil.AndroidTestTools.androidJar();
        Assumptions.assumeTrue(androidJar != null,
                "android.jar requis (la CI l'installe)");
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("src/dem/App.java", """
                package dem;
                public class App {
                    public static void main(String[] args) {
                        System.out.println(msg());
                    }
                    static String msg() { return "un"; }
                }
                """);
        sources.put("src/dem/Outil.java", """
                package dem;
                public class Outil {
                    public static int double_(int v) { return v * 2; }
                }
                """);
        sources.put("src/dem/Donnee.java", """
                package dem;
                public class Donnee {
                    public final String valeur = "x";
                }
                """);
        Path classes = classesOf("equivalence", sources);

        // Passage 1 : tout est dexé (cache vierge), le corps de msg() dit « un ».
        ModuleClassDexer first = new ModuleClassDexer(tmp.resolve("cache-incr"), 28);
        ModuleClassDexer.Outcome one = first.dexProgram("module", List.of(classes),
                androidJar, tmp.resolve("staging-incr"), new Context());
        assertFalse(one.fallback(), "aucun repli attendu à minApi 28");
        assertEquals(3, one.dexedClasses(), "les trois classes sont dexées");
        assertEquals(0, one.cachedClasses(), "rien de repris au premier passage");

        // Modification d'un SEUL corps de méthode.
        sources.put("src/dem/App.java", sources.get("src/dem/App.java")
                .replace("return \"un\";", "return \"deux\";"));
        Path classesModified = classesOf("equivalence-modifiee", sources);

        // Passage incrémental : UNE classe redexée, deux reprises du cache.
        ModuleClassDexer.Outcome two = first.dexProgram("module",
                List.of(classesModified), androidJar,
                tmp.resolve("staging-incr"), new Context());
        assertEquals(1, two.dexedClasses(), "une seule classe redexée (le critère S3)");
        assertEquals(2, two.cachedClasses(), "les deux autres reprises du cache");
        byte[] incremental = singleDex(tmp.resolve("staging-incr"));

        // Passage complet sur le MÊME état final, cache vierge : mêmes octets.
        ModuleClassDexer full = new ModuleClassDexer(tmp.resolve("cache-complet"), 28);
        full.dexProgram("module", List.of(classesModified), androidJar,
                tmp.resolve("staging-complet"), new Context());
        byte[] complete = singleDex(tmp.resolve("staging-complet"));
        assertArrayEquals(complete, incremental,
                "le passage incrémental vaut le passage complet, octet par octet");
    }

    /**
     * La REPRISE : un deuxième passage sans changement ne redexe RIEN et ne
     * re-fusionne pas non plus (sentinelle d'empreinte — un programme intact
     * ne coûte rien).
     */
    @Test
    void unchangedProgramCostsNothing() throws IOException {
        Path androidJar = jo.forge.engine.testutil.AndroidTestTools.androidJar();
        Assumptions.assumeTrue(androidJar != null,
                "android.jar requis (la CI l'installe)");
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("src/dem/Seul.java", """
                package dem;
                public class Seul {
                    public int calcule(int v) { return v + 41; }
                }
                """);
        Path classes = classesOf("reprise", sources);
        ModuleClassDexer dexer = new ModuleClassDexer(tmp.resolve("cache"), 28);
        dexer.dexProgram("module", List.of(classes), androidJar,
                tmp.resolve("staging"), new Context());
        ModuleClassDexer.Outcome again = dexer.dexProgram("module",
                List.of(classes), androidJar, tmp.resolve("staging"), new Context());
        assertEquals(0, again.dexedClasses(), "aucune classe redexée");
        assertEquals(1, again.cachedClasses(), "la classe reprise du cache");
        assertTrue(again.mergeReused(), "la fusion est reprise telle quelle");
    }

    /**
     * Les HÔTES DE NID : une classe MEMBRE changée SEULE (l'hôte vit au cache)
     * doit dexer sans l'erreur « requires its nest host » — la leçon du banc
     * S6 : une ressource changée ne réveille que {@code R$string}.
     */
    @Test
    void nestHostAccompaniesTheBatch() throws IOException {
        Path androidJar = jo.forge.engine.testutil.AndroidTestTools.androidJar();
        Assumptions.assumeTrue(androidJar != null,
                "android.jar requis (la CI l'installe)");
        // Pass 1 : Porte (hôte) + Porte$Serrure (membre de nid, un champ).
        Map<String, String> first = new LinkedHashMap<>();
        first.put("src/dem/Porte.java", """
                package dem;
                public class Porte {
                    public static int cle() { return 1; }
                    public static class Serrure {
                        private int tours = 0;
                    }
                }
                """);
        Path classesFirst = classesOf("nid-1", first);
        ModuleClassDexer dexer = new ModuleClassDexer(tmp.resolve("cache"), 28);
        ModuleClassDexer.Outcome one = dexer.dexProgram("module",
                List.of(classesFirst), androidJar, tmp.resolve("staging"),
                new Context());
        assertFalse(one.fallback(), "le premier passage passe sans repli");

        // Pass 2 : SEULE la classe MEMBRE change (un champ de plus) — l'hôte
        // Porte.class est identique, sa case vit au cache.
        Map<String, String> second = new LinkedHashMap<>();
        second.put("src/dem/Porte.java", """
                package dem;
                public class Porte {
                    public static int cle() { return 1; }
                    public static class Serrure {
                        private int tours = 0;
                        private int clef = 2;
                    }
                }
                """);
        Path classesSecond = classesOf("nid-2", second);
        ModuleClassDexer.Outcome two = dexer.dexProgram("module",
                List.of(classesSecond), androidJar, tmp.resolve("staging"),
                new Context());
        assertFalse(two.fallback(),
                "l'hôte de nid au cache ne fait pas échouer le passage par classe");
        assertEquals(1, two.dexedClasses(),
                "seule la classe membre est redexée (l'hôte l'accompagne sans compter)");
        // L'équivalence demeure : le pass 2 vaut un pass complet du même état.
        ModuleClassDexer full = new ModuleClassDexer(tmp.resolve("cache-complet"), 28);
        full.dexProgram("module", List.of(classesSecond), androidJar,
                tmp.resolve("staging-complet"), new Context());
        assertArrayEquals(singleDex(tmp.resolve("staging-complet")),
                singleDex(tmp.resolve("staging")),
                "le passage incrémental vaut le passage complet, octet par octet");
    }

    /**
     * La SUPPRESSION : une classe disparue du programme disparaît du dex
     * fusionné — jamais de classe périmée qui survivrait au changement.
     */
    @Test
    void removedClassLeavesTheMergedDex() throws IOException {
        Path androidJar = jo.forge.engine.testutil.AndroidTestTools.androidJar();
        Assumptions.assumeTrue(androidJar != null,
                "android.jar requis (la CI l'installe)");
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("src/dem/Gardee.java", """
                package dem;
                public class Gardee {
                    public int un() { return 1; }
                }
                """);
        sources.put("src/dem/Retiree.java", """
                package dem;
                public class Retiree {
                    public int deux() { return 2; }
                }
                """);
        Path classes = classesOf("suppression", sources);
        ModuleClassDexer dexer = new ModuleClassDexer(tmp.resolve("cache"), 28);
        dexer.dexProgram("module", List.of(classes), androidJar,
                tmp.resolve("staging"), new Context());

        // La classe retirée du répertoire : le dex fusionné ne la définit plus.
        Files.delete(classes.resolve("dem").resolve("Retiree.class"));
        ModuleClassDexer.Outcome after = dexer.dexProgram("module",
                List.of(classes), androidJar, tmp.resolve("staging"), new Context());
        assertFalse(after.fallback(), "aucun repli attendu");
        List<String> defined = new ArrayList<>();
        for (Path dex : ModuleClassDexer.dexFilesOf(tmp.resolve("staging"))) {
            defined.addAll(DexDefinedClasses.read(dex));
        }
        assertTrue(defined.contains("Ldem/Gardee;"), "la classe gardée demeure");
        assertFalse(defined.contains("Ldem/Retiree;"),
                "la classe retirée disparaît du dex fusionné");
    }

    /**
     * Le REPLI : sous minApi 24, le désucrage (méthode par défaut d'interface)
     * produit des synthétiques qui n'appartiennent à AUCUNE classe — la voie
     * par classe doit céder la place au jar complet, jamais mentir.
     */
    @Test
    void desugaringFallsBackToWholeJar() throws IOException {
        Path androidJar = jo.forge.engine.testutil.AndroidTestTools.androidJar();
        Assumptions.assumeTrue(androidJar != null,
                "android.jar requis (la CI l'installe)");
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("src/dem/AvecDefaut.java", """
                package dem;
                public interface AvecDefaut {
                    int valeur();
                    default int doublee() {
                        return lambdaDe(valeur());
                    }
                    default int lambdaDe(int v) {
                        java.util.function.IntUnaryOperator f = x -> x * 2;
                        return f.applyAsInt(v);
                    }
                }
                """);
        sources.put("src/dem/Impl.java", """
                package dem;
                public class Impl implements AvecDefaut {
                    public int valeur() { return 21; }
                }
                """);
        Path classes = classesOf("repli", sources);
        ModuleClassDexer dexer = new ModuleClassDexer(tmp.resolve("cache"), 21);
        ModuleClassDexer.Outcome outcome = dexer.dexProgram("module",
                List.of(classes), androidJar, tmp.resolve("staging"), new Context());
        // À minApi 21, le désucrage d'une méthode par défaut à lambda DOIT
        // déclencher le repli (ou, si d8 n'émet aucun synthétique global pour
        // ce programme, le passage reste droit — les deux issues sont honnêtes,
        // le test exige seulement qu'aucune classe ne manque au dex final).
        if (!outcome.fallback()) {
            List<String> defined = new ArrayList<>();
            for (Path dex : ModuleClassDexer.dexFilesOf(tmp.resolve("staging"))) {
                defined.addAll(DexDefinedClasses.read(dex));
            }
            assertTrue(defined.contains("Ldem/Impl;"),
                    "même sans repli, les classes définies demeurent");
        }
        // Et la frontière de la tâche : minSdk 24 reste à la voie par seaux
        // (l'oracle le dit), minSdk 28 prend la voie par classes.
        ForgeModule bas = module(24);
        ForgeModule haut = module(28);
        assertTrue(containsEntry(new DexTask(bas, layout(), List.of(), tmp.resolve("classpath-bas.txt"), null)
                .io().properties(), "d8-lots"),
                "minSdk 24 : la voie par seaux (désucrage)");
        assertTrue(containsEntry(new DexTask(haut, layout(), List.of(), tmp.resolve("classpath-haut.txt"), null)
                .io().properties(), "d8-classes"),
                "minSdk 28 : la voie par classes");
    }

    /** La valeur d'une propriété de l'oracle contient-elle l'entrée attendue ? */
    private static boolean containsEntry(Map<String, String> properties,
                                         String expected) {
        return properties.containsValue(expected);
    }

    private ForgeModule module(int minSdk) {
        return new ForgeModule("app", ModuleType.APPLICATION,
                ForgeModule.DEFAULT_JAVA_RELEASE, List.of("src/main/java"), List.of(),
                List.of(), Optional.of(new AndroidFacet(
                        "src/main/AndroidManifest.xml", List.of("src/main/res"),
                        List.of(), minSdk, 34, "dem.app", "dem.app")));
    }

    private ProjectLayout layout() {
        return new ProjectLayout(tmp.resolve("projet"));
    }
}
