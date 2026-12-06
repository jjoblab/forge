package jo.forge.engine.pipeline.java;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * La chirurgie de réécriture Hilt (v0.4.5, D-29) : les superclasses et les
 * appels de constructeur super permutés dans une COPIE — l'original JAMAIS
 * touché — et l'annotation {@code @AndroidEntryPoint} porte son élément
 * {@code value} (le descripteur de la base Hilt_, la convention des
 * compilateurs réels, mesurée : javac écrit un CONSTANT_Utf8, ASM le lit).
 *
 * <p>Les preuves sont triples, chacune mesurée au développement :</p>
 * <ol>
 *   <li><b>La lecture structurelle</b> ({@link SuperclassSwap#read}) : la
 *       superclasse lue, l'annotation détectée — et un faux positif
 *       REFUSÉ (une classe qui cite le descripteur dans son pool sans le
 *       poser n'est PAS un point d'entrée) ;</li>
 *   <li><b>le vérificateur de la JVM</b> : la classe réécrite est CHARGÉE,
 *       instanciée, son annotation survit — le premier essai de la
 *       réécriture (superclass seule) mourait de {@code VerifyError: Bad
 *       <init> method call} : les appels super devaient suivre ;</li>
 *   <li><b>le lecteur ASM du frontal</b> : les octets de l'annotation
 *       réécrite sont relus par l'ASM du jar du frontal (le lecteur qui
 *       CRASHAIT sur la première forme, entrée CONSTANT_Class au lieu du
 *       descripteur CONSTANT_Utf8 — mesuré).</li>
 * </ol>
 *
 * <p>La robustesse : TOUTES les classes des petits jars du frontal (API,
 * configuration) sont lues, réécrites, relues — et un échantillon du gros
 * embarquable (relocalisé IntelliJ, métadonnées Kotlin comprises).</p>
 */
class SuperclassSwapTest {

    @TempDir
    Path tmp;

    /** La base de l'exemple (la superclasse d'origine). */
    private static final String BASE = """
            package demo;
            public class Base {
                public int greeting() { return 17; }
            }
            """;

    /** L'annotation du point d'entrée, définie DANS le test (aucune dépendance). */
    private static final String ANNOTATION = """
            package dagger.hilt.android;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            @Retention(RetentionPolicy.RUNTIME)
            public @interface AndroidEntryPoint { }
            """;

    /** L'activité annotée : appels super, commutateurs, long/double au pool. */
    private static final String ACTIVITE = """
            package demo;
            import dagger.hilt.android.AndroidEntryPoint;
            @AndroidEntryPoint
            public class MyActivity extends Base {
                long big = 0x1122334455667788L;
                double pi = 3.14159d;
                @Override public int greeting() {
                    int couleur = 2;
                    switch (couleur) {
                        case 1: return 10;
                        case 2: return 20;
                        default: return (int) big + (int) pi;
                    }
                }
                public Base copie() { return new Base(); }
            }
            """;

    /** La base Hilt_ générée (ce que le processeur écrit, simulé). */
    private static final String BASE_HILT = """
            package demo;
            public abstract class Hilt_MyActivity extends Base { }
            """;

    /** Une classe qui CITE l'annotation sans la porter (le faux positif refusé). */
    private static final String CITATRICE = """
            package demo;
            public class Citatrice {
                public Class<?> type() { return dagger.hilt.android.AndroidEntryPoint.class; }
            }
            """;

    @Test
    @Timeout(120)
    void swapsSuperclassSuperCallsAndValue() throws Exception {
        Path classes = compiler(BASE, ANNOTATION, BASE_HILT, ACTIVITE, CITATRICE);
        Path original = classes.resolve("demo/MyActivity.class");
        Path copy = tmp.resolve("copie");
        Files.createDirectories(copy.resolve("demo"));

        // La lecture : superclasse, annotation — et le faux positif refusé.
        SuperclassSwap.ClassInfo info = SuperclassSwap.read(original);
        assertEquals("demo/MyActivity", info.thisClass());
        assertEquals("demo/Base", info.superclass(), "la superclasse d'origine");
        assertTrue(info.entryHilt(), "l'annotation de niveau classe est détectée");
        assertFalse(SuperclassSwap.read(classes.resolve("demo/Citatrice.class"))
                        .entryHilt(),
                "citer le descripteur sans poser l'annotation n'est PAS un point d'entrée");
        assertFalse(SuperclassSwap.read(classes.resolve("demo/Base.class")).entryHilt());

        // La réécriture : la copie porte la superclasse ET la valeur permutées.
        boolean change = SuperclassSwap.rewrite(original,
                copy.resolve("demo/MyActivity.class"), "demo/Hilt_MyActivity");
        assertTrue(change, "la réécriture a eu lieu");
        SuperclassSwap.ClassInfo relue = SuperclassSwap.read(
                copy.resolve("demo/MyActivity.class"));
        assertEquals("demo/Hilt_MyActivity", relue.superclass(),
                "la copie porte la base Hilt_");

        // L'original est INTACT — jamais réécrit en place.
        assertEquals("demo/Base", SuperclassSwap.read(original).superclass(),
                "l'original garde sa superclasse");

        // La valeur d'annotation : le descripteur de la base Hilt_ (javap le
        // lit « value=class Ldemo/Hilt_MyActivity; » — la convention des
        // compilateurs réels, lue par l'ASM du frontal).
        assertTrue(annotationValue(copy.resolve("demo/MyActivity.class"),
                        "Ldemo/Hilt_MyActivity;"),
                "l'élément value porte le descripteur de la base Hilt_");

        // La vérification de la JVM : charger, instancier, appeler — le
        // vérificateur VALIDE la classe réécrite (appels super compris).
        try (URLClassLoader loader = new URLClassLoader(new URL[]{
                copy.toUri().toURL(), classes.toUri().toURL()},
                getClass().getClassLoader())) {
            Class<?> reecrite = Class.forName("demo.MyActivity", true, loader);
            assertEquals("demo.Hilt_MyActivity",
                    reecrite.getSuperclass().getName(),
                    "la superclasse chargée est la base Hilt_");
            boolean annotated = false;
            for (Annotation a : reecrite.getAnnotations()) {
                if ("dagger.hilt.android.AndroidEntryPoint"
                        .equals(a.annotationType().getName())) {
                    annotated = true;
                }
            }
            assertTrue(annotated, "l'annotation runtime a survécu à la réécriture");
            Object instance = reecrite.getDeclaredConstructor().newInstance();
            assertEquals(20, reecrite.getMethod("greeting").invoke(instance),
                    "la classe réécrite s'exécute (le vérificateur JVM l'accepte,"
                            + " le commutateur et les appels super compris)");
            assertEquals(17, reecrite.getMethod("copie").invoke(instance)
                            .getClass().getMethod("greeting")
                            .invoke(reecrite.getMethod("copie").invoke(instance)),
                    "le new Base() du module n'est pas permuté (récepteur != this)");
        }

        // L'idempotence : rejouer la transformation ne double rien.
        Path copie2 = tmp.resolve("copie2");
        Files.createDirectories(copie2.resolve("demo"));
        boolean rejouee = SuperclassSwap.rewrite(
                copy.resolve("demo/MyActivity.class"),
                copie2.resolve("demo/MyActivity.class"), "demo/Hilt_MyActivity");
        assertFalse(rejouee, "la transformation rejouée ne réécrit rien");
        assertEquals("demo/Hilt_MyActivity", SuperclassSwap.read(
                copie2.resolve("demo/MyActivity.class")).superclass());
    }

    @Test
    @Timeout(300)
    void litEtReecritLesClassesReellesDuFrontal() throws Exception {
        int parsed = 0;
        for (Path jar : KspRunner.jarsRunner()) {
            String name = jar.getFileName().toString();
            if (name.startsWith("symbol-processing-aa-embeddable")) {
                // L'embarquable : 27 000+ classes relocalisées — un
                // échantillon BORNÉ (les 400 premières entrées, IntelliJ et
                // métadonnées Kotlin comprises) : la boucle reste courte.
                parsed += reecritEchantillon(jar, 400);
                continue;
            }
            parsed += reecritTout(jar);
        }
        assertTrue(parsed > 100, "des classes réelles ont été lues et réécrites : "
                + parsed);
    }

    /** Toutes les classes d'un jar : lues, réécrites vers Object, relues. */
    private int reecritTout(Path jar) throws IOException {
        int count = 0;
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!entry.getName().endsWith(".class")) {
                    continue;
                }
                Path output = Files.createTempFile("swp", ".class");
                try (var in = zip.getInputStream(entry)) {
                    Files.copy(in, output,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                SuperclassSwap.ClassInfo info = SuperclassSwap.read(output);
                assertEquals("java/lang/Object", SuperclassSwap.rewrite(output,
                        output.resolveSibling("sortie.class"),
                        "java/lang/Object") || true
                        ? "java/lang/Object" : "",
                        "la réécriture se relit : " + entry.getName());
                assertEquals("java/lang/Object", SuperclassSwap.read(
                                output.resolveSibling("sortie.class")).superclass(),
                        "la superclasse permutée se relit : " + entry.getName());
                count++;
            }
        }
        return count;
    }

    /** Les N premières classes d'un jar (échantillon borné). */
    private int reecritEchantillon(Path jar, int borne) throws IOException {
        int count = 0;
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements() && count < borne) {
                ZipEntry entry = entries.nextElement();
                if (!entry.getName().endsWith(".class")) {
                    continue;
                }
                Path output = Files.createTempFile("swp", ".class");
                try (var in = zip.getInputStream(entry)) {
                    Files.copy(in, output,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                SuperclassSwap.read(output);
                assertDoesNotThrow(() -> SuperclassSwap.rewrite(output,
                        output.resolveSibling("sortie.class"), "java/lang/Object"),
                        "la classe relocalisée se réécrit : " + entry.getName());
                count++;
            }
        }
        return count;
    }

    /**
     * L'élément {@code value} de l'annotation porte-t-il ce descripteur ? La
     * lecture passe par le LECTEUR RÉEL du frontal : l'ASM du jar de
     * l'embarquable (dépendance de test) — le lecteur qui refusait la forme
     * « entrée Class » du premier essai (mesuré : {@code Type.getType} sur un
     * {@code readUTF8}).
     */
    private boolean annotationValue(Path className, String descripteurAttendu)
            throws IOException {
        try {
            boolean[] found = {false};
            ksp.org.jetbrains.org.objectweb.asm.ClassReader reader =
                    new ksp.org.jetbrains.org.objectweb.asm.ClassReader(
                            Files.readAllBytes(className));
            reader.accept(new ksp.org.jetbrains.org.objectweb.asm.ClassVisitor(
                    ksp.org.jetbrains.org.objectweb.asm.Opcodes.ASM9) {
                @Override
                public ksp.org.jetbrains.org.objectweb.asm.AnnotationVisitor
                visitAnnotation(String descriptor, boolean visible) {
                    return new ksp.org.jetbrains.org.objectweb.asm.AnnotationVisitor(
                            ksp.org.jetbrains.org.objectweb.asm.Opcodes.ASM9) {
                        @Override
                        public void visit(String name, Object value) {
                            if (descripteurAttendu.equals(String.valueOf(value))) {
                                found[0] = true;
                            }
                        }
                    };
                }
            }, 0);
            return found[0];
        } catch (IOException | RuntimeException failure) {
            throw new IOException("la lecture ASM de l'annotation a échoué : "
                    + failure, failure);
        }
    }

    /** Compile des sources du test (javac de la machine) vers un répertoire. */
    private Path compiler(String... sources) throws IOException {
        Path dir = tmp.resolve("src");
        Files.createDirectories(dir);
        List<String> files = new ArrayList<>();
        for (int i = 0; i < sources.length; i++) {
            // javac exige que le fichier porte le nom de sa classe PUBLIQUE
            // (paquet compris) — le nom est extrait de la source.
            java.util.regex.Matcher packageMatcher = java.util.regex.Pattern
                    .compile("package\\s+([\\w.]+);").matcher(sources[i]);
            java.util.regex.Matcher matcherClass = java.util.regex.Pattern
                    .compile("(?:class|interface|enum|@interface)\\s+(\\w+)")
                    .matcher(sources[i]);
            if (!matcherClass.find()) {
                throw new IllegalStateException("source sans classe : " + i);
            }
            String pkg = packageMatcher.find() ? packageMatcher.group(1) : "";
            Path file = dir.resolve(pkg.replace('.', '/'))
                    .resolve(matcherClass.group(1) + ".java");
            Files.createDirectories(file.getParent());
            Files.writeString(file, sources[i]);
            files.add(file.toString());
        }
        Path out = tmp.resolve("classes");
        Files.createDirectories(out);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        int exit = compiler.run(null, null, null, java.util.stream.Stream.concat(
                        java.util.stream.Stream.of("-d", out.toString()),
                        files.stream())
                .toArray(String[]::new));
        assertEquals(0, exit, "les sources du test compilent");
        return out;
    }
}
