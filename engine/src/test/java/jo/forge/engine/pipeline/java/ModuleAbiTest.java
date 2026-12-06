package jo.forge.engine.pipeline.java;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Les unités de l'empreinte d'ABI d'un module (chantier 3) : ce qui change
 * l'ABI des consommateurs (signatures, génériques, constantes, annotations
 * et leurs VALEURS, corps des méthodes publiques KOTLIN — les inline s'y
 * recopient chez l'appelant) et ce qui ne la change PAS (le corps d'une
 * méthode Java, un membre privé Java).
 */
class ModuleAbiTest {

    @TempDir
    Path tmp;

    /** Un corps de méthode Java touché : l'ABI ne change pas — le pacte du
     * chantier 3 (c'est LUI qui épargne les consommateurs). */
    @Test
    void javaBodyChangeKeepsTheAbi() throws Exception {
        compile("public class A { public int valeur() { return %d; } }", 1);
        String before = ModuleAbi.fingerprint(List.of(classes()));
        compile("public class A { public int valeur() { return %d; } }", 2);
        assertEquals(before, ModuleAbi.fingerprint(List.of(classes())),
                "un corps de méthode Java ne change pas l'ABI du module");
        // Le fichier ne doit PAS être réécrit : sa date est l'entrée des
        // oracles des consommateurs.
        ModuleAbi.writeIfChanged(abi(), List.of(classes()));
        String stamp = Files.getLastModifiedTime(abi()).toString();
        ModuleAbi.writeIfChanged(abi(), List.of(classes()));
        assertEquals(stamp, Files.getLastModifiedTime(abi()).toString(),
                "une ABI inchangée ne réécrit pas le fichier");
    }

    /** Une signature publique touchée, un générique resserré : l'ABI change. */
    @Test
    void signatureChangeChangesTheAbi() throws Exception {
        compile("public class A { public int valeur() { return 1; } }");
        String before = ModuleAbi.fingerprint(List.of(classes()));

        // Un paramètre ajouté.
        compile("public class A { public int valeur(int x) { return 1 + x; } }");
        assertNotEquals(before, ModuleAbi.fingerprint(List.of(classes())),
                "une signature publique changée change l'ABI");

        // Un générique resserré (la signature change, le descripteur non).
        compile("public class A { public java.util.List<String> noms() { return null; } }");
        String generic = ModuleAbi.fingerprint(List.of(classes()));
        compile("public class A { public java.util.List<Integer> noms() { return null; } }");
        assertNotEquals(generic, ModuleAbi.fingerprint(List.of(classes())),
                "un générique changé change l'ABI (l'effacement le cache, la signature non)");
    }

    /** La VALEUR d'une constante de compilation changée : l'ABI change (ECJ
     * inline la valeur chez les appelants — le piège mesuré du chantier 2.A). */
    @Test
    void constantValueChangeChangesTheAbi() throws Exception {
        compile("public class A { public static final int MAX = %d; }", 10);
        String before = ModuleAbi.fingerprint(List.of(classes()));
        compile("public class A { public static final int MAX = %d; }", 11);
        assertNotEquals(before, ModuleAbi.fingerprint(List.of(classes())),
                "la valeur d'une constante changée change l'ABI");
    }

    /** La VALEUR d'une annotation changée : l'ABI change (une annotation
     * visible à la compilation est son type ET ses arguments — chantier 3). */
    @Test
    void annotationValueChangeChangesTheAbi() throws Exception {
        compile("public class A { @Deprecated public int valeur() { return 1; } }");
        String before = ModuleAbi.fingerprint(List.of(classes()));
        compile("public class A { @SuppressWarnings(\"x\") public int valeur() { return 1; } }");
        assertNotEquals(before, ModuleAbi.fingerprint(List.of(classes())),
                "une annotation changée change l'ABI");
    }

    /** Un membre privé Java touché : l'ABI ne change pas (invisible à la
     * compilation des consommateurs). */
    @Test
    void javaPrivateMemberChangeKeepsTheAbi() throws Exception {
        compile("public class A { public int valeur() { return cache(); }"
                + " private int cache() { return %d; } }", 1);
        String before = ModuleAbi.fingerprint(List.of(classes()));
        compile("public class A { public int valeur() { return cache(); }"
                + " private int cache() { return %d; } }", 2);
        assertEquals(before, ModuleAbi.fingerprint(List.of(classes())),
                "un membre privé Java ne change pas l'ABI");
    }

    /** Une classe Kotlin : le corps d'une méthode publique change l'ABI —
     * les fonctions inline s'y recopient chez l'appelant (le critère EXPLICITE
     * du chantier 3) ; la lecture en est CONSERVATRICE (tout corps public
     * d'une classe Kotlin compte, délier l'inline du reste exigerait de
     * parser les métadonnées). Un membre privé non-inline, lui, ne compte
     * pas. */
    @Test
    void kotlinPublicBodyChangesTheAbi() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                KotlinCompiler.available(), "kotlinc absent du classpath");
        Path out = tmp.resolve("kt");
        compileKotlin(out, """
                package demo
                class A {
                    inline fun salut(): String = "corps"
                    fun autre(): String = prive()
                    private fun prive(): String = "x"
                }
                """);
        String before = ModuleAbi.fingerprint(List.of(out));

        // Le corps de l'INLINE changé : l'ABI change (le critère du chantier 3).
        compileKotlin(out, """
                package demo
                class A {
                    inline fun salut(): String = "corps autre"
                    fun autre(): String = prive()
                    private fun prive(): String = "x"
                }
                """);
        String inlineChange = ModuleAbi.fingerprint(List.of(out));
        assertNotEquals(before, inlineChange,
                "le corps d'une inline publique Kotlin change l'ABI");

        // Le corps d'une fonction PRIVÉE non-inline changé : les métadonnées
        // n'en portent pas le corps, le code privé ne se hash pas — l'ABI
        // reste (le conservatisme vise les membres PUBLICS).
        compileKotlin(out, """
                package demo
                class A {
                    inline fun salut(): String = "corps autre"
                    fun autre(): String = prive()
                    private fun prive(): String = "y"
                }
                """);
        assertEquals(inlineChange, ModuleAbi.fingerprint(List.of(out)),
                "le corps d'une fonction privée non-inline Kotlin ne change pas l'ABI");

        compileKotlin(out, """
                package demo
                class A {
                    inline fun salut(): String = "corps autre"
                    fun autre(): String = "z"
                    private fun prive(): String = "y"
                }
                """);
        assertNotEquals(inlineChange, ModuleAbi.fingerprint(List.of(out)),
                "le corps d'une fonction publique Kotlin change l'ABI (conservatisme assumé)");
    }

    /** La classe déplacée au sein du module sans changer de paquet : l'ABI
     * du module ne change pas (la clé est le NOM INTERNE de la classe). */
    @Test
    void sameContentSameAbi() throws Exception {
        compile("public class A { public int valeur() { return 1; } }");
        String first = ModuleAbi.fingerprint(List.of(classes()));
        compile("public class A { public int valeur() { return 1; } }");
        assertEquals(first, ModuleAbi.fingerprint(List.of(classes())),
                "même contenu : même empreinte");
        String vide = ModuleAbi.fingerprint(List.of());
        assertEquals(64, vide.length(),
                "le monde vide a une empreinte (le hash du vide)");
        assertNotEquals(first, vide,
                "l'empreinte du monde vide diffère de celle du module");
    }

    // ---- Harnais ---------------------------------------------------------------

    private Path classes() {
        return tmp.resolve("classes-java");
    }

    private Path abi() {
        return tmp.resolve("build/abi/fingerprint.txt");
    }

    /** Compile une source Java (javac de la machine) vers le répertoire. */
    private void compile(String source, Object... args) throws IOException {
        JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        Files.createDirectories(classes());
        Path file = tmp.resolve("A.java");
        Files.writeString(file, String.format(source, args));
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        assertEquals(0, compiler.run(null, errors, errors,
                "-d", classes().toString(), file.toString()),
                "la source compile : " + errors);
    }

    /** Compile une source Kotlin (le compilateur embarqué du moteur). */
    private void compileKotlin(Path output, String source) throws IOException {
        Files.createDirectories(tmp.resolve("kt-src"));
        Path file = tmp.resolve("kt-src/A.kt");
        Files.writeString(file, source);
        deleteContent(output);
        List<jo.forge.engine.diag.Diagnostic> diagnostics =
                new java.util.ArrayList<>();
        KotlinCompiler.CompileResult result = KotlinCompiler.compiler(
                List.of(file), List.of(), List.of(), List.of(), null,
                List.of(), output, 17, "demo", diagnostics::add,
                jo.forge.engine.text.Texts.FRENCH);
        assertTrue(result.success(), "la source Kotlin compile : " + diagnostics);
    }

    /** Vide un répertoire de sortie. */
    private static void deleteContent(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (var walk = Files.walk(directory)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                    .filter(path -> !path.equals(directory))
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException ignored) {
                            // Déjà mort.
                        }
                    });
        }
    }
}
