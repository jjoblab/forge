package jo.forge.engine.pipeline.java;

import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.testutil.AndroidTestTools;
import jo.forge.engine.text.Texts;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le contrat du lecteur de BYTECODE de la compilation incrémentale (chantier
 * 2) : les types référencés, les constantes de compilation et l'empreinte
 * d'ABI lus d'un {@code .class} RÉELLEMENT produit par ECJ — jamais d'une
 * fixture figée (la justesse du format est contre le compilateur du jour).
 */
class BytecodeAnalysisTest {

    /** Le numéro des montages (répertoires uniques). */
    private static final java.util.concurrent.atomic.AtomicLong NUMBER =
            new java.util.concurrent.atomic.AtomicLong();

    private final List<Diagnostic> diagnostics = new ArrayList<>();
    private Path plateforme;

    @BeforeEach
    void before() throws IOException {
        diagnostics.clear();
        plateforme = AndroidTestTools.androidJar();
        Assumptions.assumeTrue(plateforme != null,
                "android.jar indisponible — le test exige une bibliothèque"
                        + " de plate-forme");
    }

    /**
     * Les types référencés couvrent TOUTES les formes d'usage : superclasse,
     * interfaces, champ déclaré, paramètre et retour d'appel, annotation
     * RUNTIME (la classe ET la méthode), exception déclarée, argument
     * générique de signature, constante énumérée d'annotation, new.
     */
    @Test
    void typesReferencesDeToutesLesFormes(@TempDir Path temp) throws Exception {
        Path classes = compiler(temp, """
                package demo;

                public class Sujet extends java.util.ArrayList<String>
                        implements Runnable {

                    @java.lang.Deprecated
                    private final demo.Autre autre = new demo.Autre();

                    private java.util.Map<String, demo.Troisieme> carte;

                    @demo.AnnotationVue(personne = demo.Personne.MARIEE)
                    public int appeler(demo.Autre autre) throws java.io.IOException {
                        demo.Troisieme t = null;
                        return autre.valeur() + (t == null ? 0 : 1);
                    }

                    @Override
                    public void run() {
                    }
                }
                """, """
                package demo;

                public class Autre {
                    public int valeur() { return 1; }
                }
                """, """
                package demo;

                public class Troisieme {
                }
                """, """
                package demo;

                public enum Personne { MARIEE, CELIBATAIRE }
                """, """
                package demo;

                import java.lang.annotation.Retention;
                import java.lang.annotation.RetentionPolicy;

                @Retention(RetentionPolicy.RUNTIME)
                public @interface AnnotationVue {
                    Personne personne();
                }
                """);
        BytecodeAnalysis.Analysis analysis =
                BytecodeAnalysis.read(classes.resolve("demo/Sujet.class"));
        assertEquals("demo/Sujet", analysis.className());
        assertEquals("java/util/ArrayList", analysis.superclassName());
        // Les formes attendues — super, interface, champ, appel, annotation,
        // exception, générique de signature, enum de la valeur, new.
        assertTrue(analysis.typesReferences().contains("demo/Autre"),
                "le champ et l'appel référencent Autre : "
                        + analysis.typesReferences());
        assertTrue(analysis.typesReferences().contains("demo/Troisieme"),
                "l'argument générique de signature référence Troisieme : "
                        + analysis.typesReferences());
        assertTrue(analysis.typesReferences().contains("demo/AnnotationVue"),
                "l'annotation RUNTIME de méthode est référencée : "
                        + analysis.typesReferences());
        assertTrue(analysis.typesReferences().contains("demo/Personne"),
                "l'énumération de la valeur d'annotation est référencée : "
                        + analysis.typesReferences());
        assertTrue(analysis.typesReferences().contains("java/io/IOException"),
                "l'exception déclarée est référencée : "
                        + analysis.typesReferences());
        assertTrue(analysis.typesReferences().contains("java/lang/Runnable"),
                "l'interface est référencée : " + analysis.typesReferences());
        assertTrue(analysis.typesReferences().contains("java/util/Map"),
                "le type générique de base est référencé : "
                        + analysis.typesReferences());
        assertFalse(analysis.definesConstants(),
                "Sujet ne définit pas de constante de compilation");
    }

    /**
     * Une constante de compilation ({@code static final} avec
     * {@code ConstantValue}) est DÉTECTÉE — c'est le piège classique de la
     * feuille de route : ECJ l'inline dans les appelants, le bytecode de
     * l'appelant n'en porte aucune trace, la fermeture doit être
     * conservatrice sur les référenceurs du DÉFINISSEUR.
     */
    @Test
    void constanteDeCompilationDétectée(@TempDir Path temp) throws Exception {
        Path classes = compiler(temp, """
                package demo;

                public class Regle {
                    public static final int MAX = 42;
                    public static final String NOM = "forge";
                    public static final int[] TABLEAU = {1, 2};
                    private static int compteur = 0;
                }
                """);
        BytecodeAnalysis.Analysis analysis =
                BytecodeAnalysis.read(classes.resolve("demo/Regle.class"));
        assertTrue(analysis.definesConstants(),
                "MAX et NOM sont des constantes de compilation (ConstantValue)");
        // Le tableau n'est PAS inlinable (pas de ConstantValue), le compteur
        // n'est pas final : ils ne comptent pas — mais la PRÉSENCE d'au moins
        // une constante suffit à la fermeture conservatrice.
    }

    /**
     * L'empreinte d'ABI change quand une déclaration PUBLIQUE change
     * (méthode ajoutée, signature modifiée, annotation posée) et NE CHANGE
     * PAS quand seul un CORPS ou un membre PRIVÉ change — c'est l'amorce du
     * chantier 3 (l'ABI entre modules) et la fermeture limitée du chantier 2.
     */
    @Test
    void abiFingerprintChangesOnDédeclarationsOnly(@TempDir Path temp)
            throws Exception {
        String sourceBase = """
                package demo;

                public class Service {
                    public int calculer(int x) { return x * 2; }
                    private int secret(int x) { return x + 1; }
                }
                """;
        Path classes = compiler(temp, sourceBase);
        String baseAbi = BytecodeAnalysis.read(
                classes.resolve("demo/Service.class")).abiFingerprint();

        // Corps modifié : l'ABI ne change PAS.
        Path bodyClasses = compiler(temp, sourceBase.replace("x * 2", "x * 3"));
        assertEquals(baseAbi, BytecodeAnalysis.read(
                        bodyClasses.resolve("demo/Service.class")).abiFingerprint(),
                "un corps de méthode ne change pas l'ABI");

        // Méthode publique AJOUTÉE : l'ABI change.
        Path addedClasses = compiler(temp, sourceBase.replace("private int secret",
                "public int publie(int y) { return y; }\n    private int secret"));
        assertNotEquals(baseAbi, BytecodeAnalysis.read(
                        addedClasses.resolve("demo/Service.class")).abiFingerprint(),
                "une méthode publique ajoutée change l'ABI");

        // Méthode PRIVÉE modifiée : l'ABI ne change PAS.
        Path privateClasses = compiler(temp, sourceBase.replace("x + 1", "x + 2"));
        assertEquals(baseAbi, BytecodeAnalysis.read(
                        privateClasses.resolve("demo/Service.class")).abiFingerprint(),
                "un membre privé ne change pas l'ABI");

        // SIGNATURE publique modifiée : l'ABI change.
        Path signatureClasses = compiler(temp,
                sourceBase.replace("calculer(int x) { return x * 2; }",
                        "calculer(long x) { return (int) x; }"));
        assertNotEquals(baseAbi, BytecodeAnalysis.read(
                        signatureClasses.resolve("demo/Service.class")).abiFingerprint(),
                "une signature publique modifiée change l'ABI");

        // Annotation RUNTIME publique posée : l'ABI change (le consommateur
        // la voit à la compilation).
        Path annotatedClass = compiler(temp,
                sourceBase.replace("public int calculer",
                        "@java.lang.Deprecated public int calculer"));
        assertNotEquals(baseAbi, BytecodeAnalysis.read(
                        annotatedClass.resolve("demo/Service.class")).abiFingerprint(),
                "une annotation runtime posée sur une méthode publique change"
                        + " l'ABI");
    }

    /**
     * Les classes INTERNES et anonymes se lisent comme les autres (le
     * fichier A$1.class d'une classe anonyme est un .class ordinaire).
     */
    @Test
    void innerAndAnonymousClasses(@TempDir Path temp) throws Exception {
        Path classes = compiler(temp, """
                package demo;

                public class Contenant {
                    public class Interne {
                    }

                    public Runnable anonyme() {
                        return new Runnable() {
                            @Override
                            public void run() {
                            }
                        };
                    }
                }
                """);
        assertTrue(Files.isRegularFile(classes.resolve("demo/Contenant$Interne.class")),
                "la classe interne produit Contenant$Interne.class");
        BytecodeAnalysis.Analysis anonymous = BytecodeAnalysis.read(
                classes.resolve("demo/Contenant$1.class"));
        assertEquals("demo/Contenant$1", anonymous.className());
        assertTrue(analysisTypesContain(anonymous, "java/lang/Runnable"),
                "l'anonyme implémente Runnable : " + anonymous.typesReferences());
    }

    private static boolean analysisTypesContain(BytecodeAnalysis.Analysis analysis,
                                                   String type) {
        return analysis.typesReferences().contains(type);
    }

    // ---- Le montage ----------------------------------------------------------

    /** Compile des sources Java par le moteur (vrai bytecode ECJ). */
    private Path compiler(Path temp, String... sources) throws IOException {
        // Un répertoire PAR montage (compteur : jamais de collision de haché)
        // — le nom de fichier doit être celui de la classe publique qu'il
        // porte (exigence du compilateur).
        Path root = Files.createDirectories(temp.resolve(
                "src-" + Long.toHexString(NUMBER.incrementAndGet())));
        List<Path> files = new ArrayList<>();
        for (String source : sources) {
            Path file = root.resolve(nomDeClasse(source) + ".java");
            Files.writeString(file, source, StandardCharsets.UTF_8);
            files.add(file);
        }
        Path output = temp.resolve("classes-" + root.getFileName());
        EcjCompiler.CompileResult result = HeadlessCompiler.compiler(
                files, List.of(plateforme), output, 17,
                diagnostics::add, Texts.FRENCH, List.of(), null);
        assertTrue(result.success(),
                "le montage compile : " + result.consoleLines()
                        + " " + diagnostics);
        return output;
    }

    /** Le nom simple du PREMIER type du source (pour le fichier). */
    private static String nomDeClasse(String source) {
        for (String mot : new String[] {"class ", "@interface ", "interface ",
                "enum "}) {
            int position = source.indexOf(mot);
            if (position >= 0) {
                String reste = source.substring(position + mot.length()).trim();
                StringBuilder name = new StringBuilder();
                for (char charsère : reste.toCharArray()) {
                    if (Character.isJavaIdentifierPart(charsère)) {
                        name.append(charsère);
                    } else {
                        break;
                    }
                }
                if (!name.isEmpty()) {
                    return name.toString();
                }
            }
        }
        return "Anonyme" + Integer.toHexString(source.hashCode());
    }
}
