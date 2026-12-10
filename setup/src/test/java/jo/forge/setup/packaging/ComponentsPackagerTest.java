package jo.forge.setup.packaging;

import jo.forge.setup.manifest.ComponentManifest;
import jo.forge.setup.manifest.ContentFingerprint;
import jo.forge.setup.packaging.fixtures.ApiReferencingClass;
import jo.forge.setup.util.Files2;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tests du layout des composants publiés : chaque entrée d'archive doit être posée à
 * son chemin de destination lors de l'installation (convention des étapes 3-4) — le
 * cœur en {@code engine.jar}, les compagnons dexés en {@code lib/&lt;id&gt;.jar}, les
 * outils en {@code components/&lt;id&gt;/…} (chemins attendus par la session de la coquille
 * et par le localisateur d'outils du moteur).
 *
 * <p>Correctif v0.2.4 : les jars dexés doivent aussi porter les <b>ressources</b> des
 * jars sources ({@code messages.properties} d'ECJ, tables {@code .rsc} du parseur) —
 * sur ART, c'est par les entrées zip du classpath que le classloader les sert, et leur
 * perte tuait la compilation sur l'appareil ({@code Can't find bundle for base name
 * …batch.messages}).</p>
 *
 * <p>Correctif v0.2.6 : le composant {@code java-compiler} embarque l'API
 * {@code java.compiler} (absente d'ART, 63 références côté ECJ) extraite du module
 * de la JVM d'assemblage, avec {@code javax.lang.model.SourceVersion} RÉÉCRIT —
 * l'original lit {@code Runtime.version()} dans son initialiseur, classe absente
 * d'ART et non redéfinissable ({@code java.*} interdit dans un dex). Le garde-fou
 * de l'assemblage vérifie que toute classe de l'API référencée par le compilateur
 * est servie par le jar produit.</p>
 */
class ComponentsPackagerTest {

    /** Horodatage fixe des entrées (déterminisme) — même constante que le packager. */
    private static final long TIMESTAMP_FIXED = 315532800000L;

    @TempDir
    Path temporary;

    /** Compteur pour des noms de fichiers uniques entre les tests. */
    private int counter;

    @Test
    void jarDexedPlacedASonPathOfDestinationWithClassesDex() throws IOException {
        Path dex = temporary.resolve("classes.dex");
        byte[] bytesDex = "dex factice".getBytes(StandardCharsets.UTF_8);
        Files.write(dex, bytesDex);
        Path archive = temporary.resolve("java-compiler-0.2.0.zip");

        ComponentsPackager.packJarDexed(List.of(dex), archive, "lib/java-compiler.jar", List.of());

        byte[] jarPacked = enteredUnique(archive, "lib/java-compiler.jar");
        // Le jar interne sans sources est un zip à entrée unique classes.dex, octets identiques.
        try (ZipInputStream jar = new ZipInputStream(
                new ByteArrayInputStream(jarPacked))) {
            ZipEntry entry = jar.getNextEntry();
            assertNotNull(entry, "le jar interne doit contenir classes.dex");
            assertEquals("classes.dex", entry.getName());
            assertEquals("dex factice",
                    new String(jar.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void resourcesOfJarsKeptAtSideOfDex() throws IOException {
        // Un jar source façonné comme ECJ : messages localisés, tables du parseur,
        // notice de licence, services — mais aussi classes, manifeste, signatures et
        // répertoires qui ne doivent PAS traverser le dexage.
        Path jarSource = jarOf(Map.ofEntries(
                Map.entry("org/eclipse/jdt/internal/compiler/batch/messages.properties",
                        "compile.ok=oui"),
                Map.entry("org/eclipse/jdt/internal/compiler/parser/tables.rsc",
                        "TABLES"),
                Map.entry("about.html", "EPL-2.0 — notice"),
                Map.entry("META-INF/services/javax.tools.JavaCompiler",
                        "org.eclipse.jdt.internal.compiler.tool.EclipseCompiler"),
                Map.entry("a/b/C.class", "CAFE BABE"),
                Map.entry("META-INF/MANIFEST.MF", "Manifest-Version: 1.0"),
                Map.entry("META-INF/ECLIPSE_.SF", "SIGNATURE"),
                Map.entry("META-INF/ECLIPSE_.RSA", "SIGNATURE"),
                Map.entry("org/", "")));
        Path dex = temporary.resolve("classes.dex");
        Files.write(dex, "dex factice".getBytes(StandardCharsets.UTF_8));
        Path archive = temporary.resolve("java-compiler-0.2.4.zip");

        ComponentsPackager.packJarDexed(List.of(dex), archive, "lib/java-compiler.jar",
                List.of(jarSource));

        try (ZipFile jar = new ZipFile(jarInternal(archive).toFile())) {
            List<String> names = jar.stream().map(ZipEntry::getName).toList();
            // classes.dex d'abord, puis les ressources dans l'ordre alphabétique :
            // le jar produit est déterministe, entrée pour entrée.
            assertEquals(List.of(
                    "classes.dex",
                    "META-INF/services/javax.tools.JavaCompiler",
                    "about.html",
                    "org/eclipse/jdt/internal/compiler/batch/messages.properties",
                    "org/eclipse/jdt/internal/compiler/parser/tables.rsc"),
                    names, "ordre attendu : classes.dex puis ressources triées");
            assertEquals("compile.ok=oui",
                    text(jar, "org/eclipse/jdt/internal/compiler/batch/messages.properties"));
            assertEquals("TABLES",
                    text(jar, "org/eclipse/jdt/internal/compiler/parser/tables.rsc"));
            // Les classes sont dans le dex, pas en doublon ; manifeste et signatures du
            // jar d'origine ne signent plus rien une fois fusionnés ; les répertoires
            // sont recréés à l'extraction.
            assertFalse(names.contains("a/b/C.class"),
                    "les .class sont déjà dans le dex");
            assertFalse(names.contains("META-INF/MANIFEST.MF"),
                    "le manifeste d'origine ne doit pas être fusionné");
            assertFalse(names.contains("META-INF/ECLIPSE_.SF"),
                    "les signatures d'origine doivent être écartées");
            assertFalse(names.contains("META-INF/ECLIPSE_.RSA"),
                    "les signatures d'origine doivent être écartées");
            assertFalse(names.contains("org/"), "les répertoires ne doivent pas être copiés");
            jar.stream().forEach(entered ->
                    assertEquals(TIMESTAMP_FIXED, entered.getTime(),
                            "horodatage fixe exigé (déterminisme) : " + entered.getName()));
        }
    }

    @Test
    void resourcesIdenticalDeduplicatedConflictRefused() throws IOException {
        Path first = jarOf(Map.of("commun.txt", "MÊME", "premier.txt", "A"));
        Path secondIdentical = jarOf(Map.of("commun.txt", "MÊME", "second.txt", "B"));
        Path dex = temporary.resolve("classes.dex");
        Files.write(dex, "dex factice".getBytes(StandardCharsets.UTF_8));
        Path archive = temporary.resolve("engine-core-0.2.4.zip");

        ComponentsPackager.packJarDexed(List.of(dex), archive, "engine.jar",
                List.of(first, secondIdentical));

        try (ZipFile jar = new ZipFile(jarInternal(archive).toFile())) {
            List<String> names = jar.stream().map(ZipEntry::getName).toList();
            assertEquals(1, names.stream().filter("commun.txt"::equals).count(),
                    "une ressource identique portée par deux jars n'est écrite qu'une fois");
            assertTrue(names.containsAll(List.of("premier.txt", "second.txt")));
        }

        Path conflict = jarOf(Map.of("commun.txt", "CONTENU DIFFÉRENT"));
        Path otherArchive = temporary.resolve("engine-core-conflit-0.2.4.zip");
        IOException refused = assertThrows(IOException.class,
                () -> ComponentsPackager.packJarDexed(List.of(dex), otherArchive,
                        "engine.jar", List.of(first, conflict)));
        assertTrue(refused.getMessage().contains("commun.txt"),
                "le message doit nommer la ressource en conflit : " + refused.getMessage());
    }

    @Test
    void metadataKotlinModuleInConflictFirstJarWinner() throws IOException {
        // Constat v0.2.9 (composant kotlin-compiler) : la distribution Kotlin livre
        // les mêmes META-INF/*.kotlin_module dans plusieurs jars — kotlin-reflect
        // rebundle la désérialisation du compilateur (11 chemins en conflit mesurés
        // sur l'ensemble 2.0.21/1.6.10). La fusion garde la copie du PREMIER jar de
        // l'ordre passé (l'embarquable avant ses dépendances — même gagnant qu'un
        // classpath de bureau) au lieu de refuser ; tout autre conflit reste refusé.
        Path compiler = jarOf(Map.of(
                "META-INF/compiler.common.jvm.kotlin_module", "CARTE DU COMPILATEUR",
                "messages/compilateur.properties", "messages"));
        Path reflect = jarOf(Map.of(
                "META-INF/compiler.common.jvm.kotlin_module", "CARTE DU REFLECT",
                "messages/reflect.properties", "messages"));
        Path dex = temporary.resolve("classes.dex");
        Files.write(dex, "dex factice".getBytes(StandardCharsets.UTF_8));
        Path archive = temporary.resolve("kotlin-compiler-0.2.9.zip");

        ComponentsPackager.packJarDexed(List.of(dex), archive,
                "lib/kotlin-compiler.jar", List.of(compiler, reflect));

        try (ZipFile jar = new ZipFile(
                jarInternal(archive, "lib/kotlin-compiler.jar").toFile())) {
            byte[] map = jar.getInputStream(
                    jar.getEntry("META-INF/compiler.common.jvm.kotlin_module"))
                    .readAllBytes();
            assertEquals("CARTE DU COMPILATEUR",
                    new String(map, StandardCharsets.UTF_8),
                    "la copie du PREMIER jar gagne (ordre passé = classpath de bureau)");
            assertNotNull(jar.getEntry("messages/compilateur.properties"));
            assertNotNull(jar.getEntry("messages/reflect.properties"),
                    "les ressources propres à chaque jar sont conservées");
        }
    }

    @Test
    void noticeAdditionalPlacedInJarDexed() throws IOException {
        // LGPL-2.1 (trove4j du composant kotlin-compiler) : le jar Maven n'embarque
        // AUCUNE notice — la redistribution exige la licence et l'offre de source,
        // l'assembleur les pose dans le jar du composant (distribution.md §7).
        Path jar = jarOf(Map.of("messages/compilateur.properties", "messages"));
        Path dex = temporary.resolve("classes.dex");
        Files.write(dex, "dex factice".getBytes(StandardCharsets.UTF_8));
        Path archive = temporary.resolve("kotlin-compiler-0.2.9.zip");

        ComponentsPackager.packJarDexed(List.of(dex), archive,
                "lib/kotlin-compiler.jar", List.of(jar),
                Map.of("META-INF/notice-trove4j.txt", "LGPL-2.1 — voir source amont"));

        try (ZipFile internal = new ZipFile(
                jarInternal(archive, "lib/kotlin-compiler.jar").toFile())) {
            assertEquals("LGPL-2.1 — voir source amont",
                    text(internal, "META-INF/notice-trove4j.txt"),
                    "la notice supplémentaire est posée dans le jar du composant");
        }
    }

    @Test
    void licensesDivergentKeptUnderPathOfJar() throws IOException {
        // Constat v0.2.14 (jars StAX du composant kotlin-compiler) : aalto porte
        // un META-INF/LICENSE Apache-2.0 et stax2 un BSD 2-clauses — contenus
        // LÉGITIMEMENT divergents. Refuser la fusion ne protège rien et casse
        // la chaîne ; la copie du premier jar reste au chemin canonique et
        // chaque copie divergente vit sous META-INF/licenses/<jar>/… : aucune
        // notice de licence n'est perdue, aucune n'en écrase une autre.
        Path aalto = jarNamed("aalto-xml-1.3.0.jar",
                Map.of("META-INF/LICENSE", "Apache-2.0 (aalto)"));
        Path stax2 = jarNamed("stax2-api-4.2.1.jar",
                Map.of("META-INF/LICENSE", "BSD 2-clauses (stax2)"));
        Path dex = temporary.resolve("classes.dex");
        Files.write(dex, "dex factice".getBytes(StandardCharsets.UTF_8));
        Path archive = temporary.resolve("kotlin-compiler-0.2.14.zip");

        ComponentsPackager.packJarDexed(List.of(dex), archive,
                "lib/kotlin-compiler.jar", List.of(aalto, stax2));

        try (ZipFile jar = new ZipFile(
                jarInternal(archive, "lib/kotlin-compiler.jar").toFile())) {
            assertEquals("Apache-2.0 (aalto)", text(jar, "META-INF/LICENSE"),
                    "la copie du PREMIER jar gagne le chemin canonique");
            assertEquals("BSD 2-clauses (stax2)",
                    text(jar, "META-INF/licenses/stax2-api-4.2.1/LICENSE"),
                    "la copie divergente est conservée sous son chemin de jar");
        }
    }

    @Test
    void pathsOfDestinationOfComponents() {
        assertEquals("engine.jar", ComponentsPackager.pathDexed("engine-core"));
        assertEquals("lib/java-compiler.jar",
                ComponentsPackager.pathDexed("java-compiler"));
        assertEquals("lib/dexeur.jar", ComponentsPackager.pathDexed("dexeur"));
        assertEquals("lib/signeur.jar", ComponentsPackager.pathDexed("signeur"));
        assertEquals("lib/kotlin-compiler.jar",
                ComponentsPackager.pathDexed("kotlin-compiler"));
        // v0.4.5 (D-29) : le frontal KSP dexé — le chemin de la convention du
        // moteur (KspRunner y localise le frontal de l'appareil installé).
        assertEquals("lib/ksp.jar", ComponentsPackager.pathDexed("ksp"));
        assertEquals("components/aapt2-arm64-v8a/aapt2",
                ComponentsPackager.pathTool("aapt2-arm64-v8a"));
        assertEquals("components/platform-34/android.jar",
                ComponentsPackager.pathTool("platform-34"));
    }

    /**
     * Les MARQUEURS DE RESSOURCE du frontal KSP (rapport appareil du 2026-12-09,
     * 19:01) : sur ART le composant est dexé, ses entrées {@code .class} ont
     * disparu — le frontal meurt en localisant son plugin par
     * {@code getResource("/ksp/.../CompilerSystemProperties.class")}. Les deux
     * entrées vides posées à côté du dex rendent la ressource localisable sans
     * charger une classe ; le jar doit les porter, vides, après le dex.
     */
    @Test
    void marqueursRessourcesKspPosesACoteDuDex() throws IOException {
        Path dex = temporary.resolve("classes.dex");
        Files.write(dex, "dex factice".getBytes(StandardCharsets.UTF_8));
        Path archive = temporary.resolve("ksp-0.4.16.zip");
        Map<String, byte[]> marqueurs = Map.of(
                "ksp/org/jetbrains/kotlin/cli/common/CompilerSystemProperties.class",
                new byte[0],
                "ksp/org/jetbrains/kotlin/utils/PathUtil.class", new byte[0]);

        ComponentsPackager.packJarDexed(List.of(dex), archive, "lib/ksp.jar",
                List.of(), Map.of(), Map.of(), marqueurs);

        try (ZipFile jar = new ZipFile(
                jarInternal(archive, "lib/ksp.jar").toFile())) {
            ZipEntry compiler = jar.getEntry(
                    "ksp/org/jetbrains/kotlin/cli/common/CompilerSystemProperties.class");
            ZipEntry pathUtil = jar.getEntry(
                    "ksp/org/jetbrains/kotlin/utils/PathUtil.class");
            assertNotNull(compiler, "le marqueur CompilerSystemProperties doit exister");
            assertNotNull(pathUtil, "le marqueur PathUtil doit exister");
            assertEquals(0, compiler.getSize(), "le marqueur est vide — ressource, pas classe");
            assertEquals(0, pathUtil.getSize(), "le marqueur est vide — ressource, pas classe");
        }
    }

    // --- Plugin compilateur Compose (v0.2.15) -------------------------------------------

    /** Un jar de plugin façon compose-compiler : registrar + descripteurs de services. */
    private Path jarPluginComposed() throws IOException {
        // La disposition du plugin 2.2.10 (celle du compilateur embarqué) :
        // découverte -Xplugin par le couple de SPI MODERNES — l'hérité
        // ComponentRegistrar a été retiré du jar (correctif v0.4.9 : la
        // publication du 2026-12-07 est morte sur la garde qui l'exigeait
        // encore).
        return jarOf(Map.of(
                "androidx/compose/compiler/plugins/kotlin/ComposePluginRegistrar.class",
                "CAFE BABE",
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar",
                "androidx.compose.compiler.plugins.kotlin.ComposePluginRegistrar",
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor",
                "androidx.compose.compiler.plugins.kotlin.ComposeCommandLineProcessor",
                "META-INF/compiler-hosted.kotlin_module",
                "METADATA"));
    }

    /**
     * La disposition d'avant la montée 2.2 (v0.4.8 : plugin 2.0.21) — le SPI
     * hérité portait seul la découverte. La garde l'accepte encore : rouler
     * le compilateur embarqué en arrière ne casse pas la publication.
     */
    private Path jarPluginComposedLegacy() throws IOException {
        return jarOf(Map.of(
                "androidx/compose/compiler/plugins/kotlin/ComposePluginRegistrar.class",
                "CAFE BABE",
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin.ComponentRegistrar",
                "androidx.compose.compiler.plugins.kotlin.ComposePluginRegistrar",
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor",
                "androidx.compose.compiler.plugins.kotlin.ComposeCommandLineProcessor"));
    }

    @Test
    void guardCrazyOfPluginComposed() throws IOException {
        // Bien formé (SPI moderne, plugin 2.2.10) : passe.
        ComponentsPackager.verifyPluginComposed(jarPluginComposed());

        // Bien formé aussi à l'ANCIENNE (plugin 2.0.x, v0.4.8) : la garde
        // accepte les deux générations de descripteurs.
        ComponentsPackager.verifyPluginComposed(jarPluginComposedLegacy());

        // Sans registrar : la chaîne de publication casse ICI, pas sur l'appareil.
        Path withoutRegistrar = jarOf(Map.of(
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar",
                "androidx.compose.compiler.plugins.kotlin.ComposePluginRegistrar"));
        IOException refusal1 = assertThrows(IOException.class,
                () -> ComponentsPackager.verifyPluginComposed(withoutRegistrar));
        assertTrue(refusal1.getMessage().contains("ComposePluginRegistrar"),
                "le message nomme la classe manquante : " + refusal1.getMessage());

        // Sans descripteur de services : kotlinc ne pourrait pas découvrir le
        // plugin par -Xplugin.
        Path withoutDescriptor = jarOf(Map.of(
                "androidx/compose/compiler/plugins/kotlin/ComposePluginRegistrar.class",
                "CAFE BABE"));
        IOException refusal2 = assertThrows(IOException.class,
                () -> ComponentsPackager.verifyPluginComposed(withoutDescriptor));
        assertTrue(refusal2.getMessage().contains("META-INF/services"),
                "le message nomme le descripteur manquant : " + refusal2.getMessage());

        // Sans processeur de ligne de commande (couple du registrar depuis
        // Kotlin 2.0) : les options -P plugin:… ne seraient pas lues.
        Path withoutProcessor = jarOf(Map.of(
                "androidx/compose/compiler/plugins/kotlin/ComposePluginRegistrar.class",
                "CAFE BABE",
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar",
                "androidx.compose.compiler.plugins.kotlin.ComposePluginRegistrar"));
        IOException refusal3 = assertThrows(IOException.class,
                () -> ComponentsPackager.verifyPluginComposed(withoutProcessor));
        assertTrue(refusal3.getMessage().contains("CommandLineProcessor"),
                "le message nomme le processeur manquant : " + refusal3.getMessage());

        // Descripteur MODERNE muet (présent mais citant autre chose) : la
        // garde ne doit pas s'en contenter — ni lui, ni l'hérité, ne citent.
        Path descriptorMuet = jarOf(Map.of(
                "androidx/compose/compiler/plugins/kotlin/ComposePluginRegistrar.class",
                "CAFE BABE",
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar",
                "autre.Chose"));
        IOException refusal4 = assertThrows(IOException.class,
                () -> ComponentsPackager.verifyPluginComposed(descriptorMuet));
        assertTrue(refusal4.getMessage().contains("CompilerPluginRegistrar"),
                "le message nomme les descripteurs muets : " + refusal4.getMessage());
    }

    // --- Plugins compilateur serialization et parcelize (chantier 10) ------------------

    /**
     * Un jar de plugin façon serialization/parcelize : registrar + les DEUX
     * descripteurs de services (couple moderne du compilateur embarqué).
     */
    private Path jarPluginLivre(String classeRegistrar) throws IOException {
        return jarOf(java.util.Map.of(
                classeRegistrar + ".class", "CAFE BABE",
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin"
                        + ".CompilerPluginRegistrar",
                classeRegistrar.replace('/', '.'),
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin"
                        + ".CommandLineProcessor",
                "org.exemple.Processeur"));
    }

    /** Un jar PORTANT UN MANIFESTE (version d'implémentation). */
    private Path jarWithManifest(String version) throws IOException {
        Path jar = temporary.resolve("manifeste-" + counter++ + ".jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            zip.write(("Manifest-Version: 1.0\n"
                    + "Implementation-Title: plugin-de-test\n"
                    + "Implementation-Version: " + version + "\n").getBytes(
                    StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return jar;
    }

    /**
     * Les gardes des plugins LIVRÉS (chantier 10) : le registrar cité par le
     * descripteur moderne (l'hérité accepté en repli), le processeur exigé —
     * et les refus nommés.
     */
    @Test
    void guardCompilerPluginsChantier10() throws IOException {
        // Serialization : registrar + couple de SPI — passe.
        ComponentsPackager.verifyCompilerPlugin(jarPluginLivre(
                        "org/jetbrains/kotlinx/serialization/compiler/extensions/"
                                + "SerializationComponentRegistrar"),
                "org/jetbrains/kotlinx/serialization/compiler/extensions/"
                        + "SerializationComponentRegistrar",
                "plugin serialization");
        // Parcelize : idem — passe.
        ComponentsPackager.verifyCompilerPlugin(jarPluginLivre(
                        "org/jetbrains/kotlin/parcelize/ParcelizeComponentRegistrar"),
                "org/jetbrains/kotlin/parcelize/ParcelizeComponentRegistrar",
                "plugin parcelize");

        // Sans registrar : la chaîne de publication casse ICI (le message
        // nomme la classe ET le plugin).
        Path sansRegistrar = jarOf(java.util.Map.of(
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin"
                        + ".CompilerPluginRegistrar",
                "autre.Chose",
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin"
                        + ".CommandLineProcessor",
                "org.exemple.Processeur"));
        IOException refusal1 = assertThrows(IOException.class,
                () -> ComponentsPackager.verifyCompilerPlugin(sansRegistrar,
                        "org/jetbrains/kotlinx/serialization/compiler/extensions/"
                                + "SerializationComponentRegistrar",
                        "plugin serialization"));
        assertTrue(refusal1.getMessage().contains("SerializationComponentRegistrar")
                        && refusal1.getMessage().contains("serialization"),
                "le message nomme le plugin et sa classe : "
                        + refusal1.getMessage());

        // Sans descripteur de processeur : refus nommé.
        Path sansProcesseur = jarOf(java.util.Map.of(
                "org/jetbrains/kotlin/parcelize/ParcelizeComponentRegistrar.class",
                "CAFE BABE",
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin"
                        + ".CompilerPluginRegistrar",
                "org.jetbrains.kotlin.parcelize.ParcelizeComponentRegistrar"));
        IOException refusal2 = assertThrows(IOException.class,
                () -> ComponentsPackager.verifyCompilerPlugin(sansProcesseur,
                        "org/jetbrains/kotlin/parcelize/ParcelizeComponentRegistrar",
                        "plugin parcelize"));
        assertTrue(refusal2.getMessage().contains("CommandLineProcessor"),
                "le message nomme le processeur manquant : "
                        + refusal2.getMessage());
    }

    /**
     * L'ALIGNEMENT des versions (critère du chantier 10) : le manifeste du
     * plugin doit coïncider EXACTEMENT avec celui du compilateur embarqué —
     * une divergence casse l'assemblage, jamais un plugin chargé
     * silencieusement désaligné.
     */
    @Test
    void guardAlignmentOfCompilerPlugins() throws IOException {
        // Aligné : passe.
        ComponentsPackager.verifyAlignmentCompiler(
                jarWithManifest("2.2.10-release-430"),
                "2.2.10-release-430", "plugin serialization");

        // Désaligné : refus nommé, les DEUX versions citées.
        IOException refusal = assertThrows(IOException.class,
                () -> ComponentsPackager.verifyAlignmentCompiler(
                        jarWithManifest("2.1.0-release-9"),
                        "2.2.10-release-430", "plugin parcelize"));
        assertTrue(refusal.getMessage().contains("2.1.0-release-9")
                        && refusal.getMessage().contains("2.2.10-release-430"),
                "le message cite les deux versions : " + refusal.getMessage());

        // Manifeste absent : l'alignement ne peut pas être PROUVÉ — refus
        // (jamais un silence).
        IOException unprouvable = assertThrows(IOException.class,
                () -> ComponentsPackager.verifyAlignmentCompiler(
                        jarOf(java.util.Map.of("une/classe.class", "CAFE BABE")),
                        "2.2.10-release-430", "plugin serialization"));
        assertTrue(unprouvable.getMessage().contains("manifeste"),
                "le message dit le manifeste illisible : "
                        + unprouvable.getMessage());
    }

    /**
     * Le RUNTIME parcelize : l'annotation {@code @Parcelize} doit y vivre —
     * un jar inattendu casse l'assemblage.
     */
    @Test
    void guardParcelizeRuntimeCarriesTheAnnotation() throws IOException {
        ComponentsPackager.verifyParcelizeRuntime(jarOf(java.util.Map.of(
                "kotlinx/parcelize/Parcelize.class", "CAFE BABE")));
        IOException refusal = assertThrows(IOException.class,
                () -> ComponentsPackager.verifyParcelizeRuntime(
                        jarOf(java.util.Map.of("autre/Chose.class", "CAFE BABE"))));
        assertTrue(refusal.getMessage().contains("Parcelize"),
                "le message nomme l'annotation attendue : "
                        + refusal.getMessage());
    }

    /** La lecture de version d'implémentation : par titre, ou premier lisible. */
    @Test
    void implementationVersionReadByTitle() throws IOException {
        assertEquals("2.2.10-release-430",
                ComponentsPackager.versionImplementation(
                        java.util.List.of(jarWithManifest("2.2.10-release-430")),
                        "plugin-de-test"));
        assertNull(ComponentsPackager.versionImplementation(
                        java.util.List.of(jarWithManifest("2.2.10-release-430")),
                        "autre-titre"),
                "un titre qui ne correspond pas n'est pas lu");
        assertEquals("1.2.3",
                ComponentsPackager.versionImplementation(
                        java.util.List.of(jarWithManifest("1.2.3")), null),
                "sans titre attendu : le premier jar lisible");
    }

    @Test
    void jarDexedOfPluginComposedGuardDescriptorsOfServices() throws IOException {
        // Le jar dexé passé à -Xplugin doit porter les descripteurs : c'est EUX
        // que le compilateur lit dans le fichier (sur ART, les classes viennent
        // du classpath du moteur par délégation parente).
        Path plugin = jarPluginComposed();
        Path dex = temporary.resolve("classes.dex");
        Files.write(dex, "dex du plugin".getBytes(StandardCharsets.UTF_8));
        Path archive = temporary.resolve("kotlin-compiler-0.2.15.zip");

        ComponentsPackager.packJarDexed(List.of(dex), archive,
                "lib/compose-compiler.jar", List.of(plugin), Map.of(
                        "META-INF/notice-compose-compiler.txt", "Apache-2.0"));

        try (ZipFile jar = new ZipFile(
                jarInternal(archive, "lib/compose-compiler.jar").toFile())) {
            assertEquals("dex du plugin", text(jar, "classes.dex"),
                    "le dex du plugin est dans le jar");
            assertEquals("androidx.compose.compiler.plugins.kotlin"
                            + ".ComposePluginRegistrar",
                    text(jar, "META-INF/services/org.jetbrains.kotlin.compiler.plugin"
                            + ".CompilerPluginRegistrar"),
                    "le descripteur du registrar traverse le dexage");
            assertNotNull(jar.getEntry("META-INF/services/org.jetbrains.kotlin.compiler"
                    + ".plugin.CommandLineProcessor"),
                    "le descripteur du processeur de ligne de commande traverse");
            assertNotNull(jar.getEntry("META-INF/notice-compose-compiler.txt"),
                    "la notice de licence est embarquée");
            assertTrue(jar.getEntry("androidx/compose/compiler/plugins/kotlin/"
                    + "ComposePluginRegistrar.class") == null,
                    "les .class ne doublonnent pas le dex");
        }
    }

    @Test
    void manifestDescribesArchivePublishedWithPluginComposed() throws IOException {
        // Régression v0.2.20 (rapport appareil v0.2.19) : l'entrée de manifeste du
        // composant kotlin-compiler décrivait l'archive SANS lib/compose-compiler.jar
        // — calculée AVANT l'ajout tardif du plugin à l'archive. Sur l'appareil,
        // l'empreinte périmée faisait servir le cache au contenu sans plugin (le
        // bouton Réparer avec) ; une installation fraîche échouait sur la somme de
        // l'archive publiée. L'entrée de manifeste doit décrire l'archive FINALE,
        // plugin compris — taille, somme ET empreinte de contenu.
        Path dex = temporary.resolve("classes.dex");
        Files.write(dex, "dex du compilateur".getBytes(StandardCharsets.UTF_8));
        Path dexPlugin = temporary.resolve("plugin-classes.dex");
        Files.write(dexPlugin, "dex du plugin".getBytes(StandardCharsets.UTF_8));
        Path jarPlugin = temporary.resolve("compose-compiler.jar");
        ComponentsPackager.writeJarDexed(List.of(dexPlugin), List.of(jarPluginComposed()),
                Map.of("META-INF/notice-compose-compiler.txt", "Apache-2.0"),
                jarPlugin);
        Path archive = temporary.resolve("kotlin-compiler-0.2.20.zip");

        ComponentsPackager.packJarDexed(List.of(dex), archive,
                "lib/kotlin-compiler.jar", List.of(),
                Map.of("META-INF/notice-trove4j.txt", "LGPL-2.1"),
                Map.of("lib/compose-compiler.jar", jarPlugin));

        // L'archive publiée porte les DEUX jars.
        try (ZipFile published = new ZipFile(archive.toFile())) {
            assertNotNull(published.getEntry("lib/kotlin-compiler.jar"),
                    "le jar du compilateur est dans l'archive");
            assertNotNull(published.getEntry("lib/compose-compiler.jar"),
                    "le plugin est dans l'archive publiée");
        }

        // L'entrée de manifeste décrit CETTE archive-là, octet pour octet.
        ComponentManifest entered = ComponentsPackager.manifestOf(archive, "0.2.20",
                List.of("all"), List.of("engine-core"), null);
        assertEquals(Files.size(archive), entered.size(),
                "taille du manifeste = taille de l'archive publiée");
        assertEquals(Files2.sha256(archive), entered.sha256(),
                "somme du manifeste = somme de l'archive publiée");
        assertEquals(ContentFingerprint.ofArchive(archive), entered.fingerprint(),
                "l'empreinte couvre l'archive publiée, plugin compris");

        // Et PAS le contenu sans plugin — la valeur que le bug publiait (preuve
        // du rapport v0.2.19 : l'empreinte du manifeste égalait exactement
        // celle de l'archive sans le plugin).
        Map<String, String> withoutPlugin = new TreeMap<>();
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            for (ZipEntry e : zip.stream().toList()) {
                if (!e.isDirectory()
                        && !e.getName().equals("lib/compose-compiler.jar")) {
                    withoutPlugin.put(e.getName(), Files2.sha256(zip.getInputStream(e)));
                }
            }
        }
        assertNotEquals(ContentFingerprint.ofCarte(withoutPlugin), entered.fingerprint(),
                "le manifeste ne décrit plus le contenu sans plugin");
    }

    @Test
    void multiDexAllSuitesInJar() throws IOException {
        // Un composant qui dépasse 64K méthodes : d8 écrit classes.dex,
        // classes2.dex, classes3.dex… — toutes doivent rejoindre le jar, dans
        // l'ordre, sinon seules les premières classes chargeront sur l'appareil.
        Path dex1 = temporary.resolve("classes.dex");
        Path dex2 = temporary.resolve("classes2.dex");
        Path dex3 = temporary.resolve("classes3.dex");
        Files.write(dex1, "un".getBytes(StandardCharsets.UTF_8));
        Files.write(dex2, "deux".getBytes(StandardCharsets.UTF_8));
        Files.write(dex3, "trois".getBytes(StandardCharsets.UTF_8));
        Path archive = temporary.resolve("kotlin-compiler-0.2.9.zip");

        ComponentsPackager.packJarDexed(List.of(dex1, dex2, dex3), archive,
                "lib/kotlin-compiler.jar", List.of());

        byte[] bytes = enteredUnique(archive, "lib/kotlin-compiler.jar");
        Path internal = temporary.resolve("interne-multidex.jar");
        Files.write(internal, bytes);
        try (ZipFile jar = new ZipFile(internal.toFile())) {
            assertEquals(List.of("classes.dex", "classes2.dex", "classes3.dex"),
                    jar.stream().map(ZipEntry::getName).toList(),
                    "toutes les suites multi-dex, dans l'ordre");
        }
    }

    @Test
    void fingerprintOfContentIndependentOfContainer() throws IOException {
        // Deux archives différentes (nom, horodatage d'écriture) portant les MÊMES
        // entrées : même empreinte — c'est elle qui rend le composant réutilisable
        // d'une publication à l'autre malgré un re-zippage.
        Path binary = temporary.resolve("aapt2");
        Files.write(binary, "binaire identique".getBytes(StandardCharsets.UTF_8));
        Path first = temporary.resolve("a.zip");
        Path second = temporary.resolve("b.zip");
        zipWithTimestamp(first, binary, TIMESTAMP_FIXED);
        zipWithTimestamp(second, binary, TIMESTAMP_FIXED + 86400_000L);

        assertEquals(jo.forge.setup.manifest.ContentFingerprint.ofArchive(first),
                jo.forge.setup.manifest.ContentFingerprint.ofArchive(second),
                "l'empreinte ne dépend pas de l'archive, seulement des fichiers");
        // Une entrée différente : empreinte différente.
        Path other = temporary.resolve("autre-aapt2");
        Files.write(other, "binaire différent".getBytes(StandardCharsets.UTF_8));
        Path third = temporary.resolve("c.zip");
        zipWithTimestamp(third, other, TIMESTAMP_FIXED);
        assertNotEquals(jo.forge.setup.manifest.ContentFingerprint.ofArchive(first),
                jo.forge.setup.manifest.ContentFingerprint.ofArchive(third));
    }

    /** Zip d'un fichier unique sous un nom interne, horodatage paramétrable. */
    private static void zipWithTimestamp(Path archive, Path file, long timestamp)
            throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            ZipEntry entered = new ZipEntry("components/aapt2-arm64-v8a/aapt2");
            entered.setTime(timestamp);
            zip.putNextEntry(entered);
            Files.copy(file, zip);
            zip.closeEntry();
        }
    }

    @Test
    void apiJavaCompilerExtraiteOfJrtWithoutModuleInfo() throws IOException {
        // L'extraction brute du module java.compiler : les trois paquets, sans
        // module-info (d8 ne doit pas le voir), avant remplacement du SourceVersion.
        SortedMap<String, byte[]> classes = ComponentsPackager.classesApiSinceJrt();
        assertTrue(classes.size() > 100,
                "l'API complète du module, pas un échantillon : " + classes.size());
        assertTrue(classes.containsKey("javax/lang/model/SourceVersion.class"));
        assertTrue(classes.containsKey("javax/annotation/processing/Processor.class"));
        assertTrue(classes.containsKey("javax/tools/JavaCompiler.class"));
        classes.keySet().forEach(name -> assertTrue(name.startsWith("javax/"),
                "seule l'API javax du module est extraite : " + name));
        assertFalse(classes.containsKey("module-info.class"));
    }

    @Test
    void guardCrazyApiFailsInNommantClassesMissing() throws IOException {
        // La fixture (compilée par javac) référence SourceVersion, JavaCompiler et
        // Processor : le garde-fou doit les nommer TOUTES quand rien n'est servi.
        Path jarReferencer = jarOfClazzCompiled(ApiReferencingClass.class);

        IOException failure = assertThrows(IOException.class,
                () -> ComponentsPackager.verifyReferencesApi(jarReferencer, Set.of()));
        for (String expected : List.of("javax/lang/model/SourceVersion",
                "javax/annotation/processing/Processor", "javax/tools/JavaCompiler")) {
            assertTrue(failure.getMessage().contains(expected),
                    expected + " doit être nommée : " + failure.getMessage());
        }

        // Tout est servi : le garde-fou se tait (références couvertes = assemblage OK).
        ComponentsPackager.verifyReferencesApi(jarReferencer, Set.of(
                "javax/lang/model/SourceVersion.class",
                "javax/annotation/processing/Processor.class",
                "javax/tools/JavaCompiler.class"));
    }

    @Test
    void sourceVersionRewrittenIsArtSafe() throws Exception {
        // Assemblage COMPLET du jar API avec le vrai ECJ et un vrai android.jar
        // (chemin d'amorçage de la compilation) : ignoré si l'un manque — la CI
        // les a tous deux. Correctif v0.4.9 : le binôme ECJ + stdlib accomplice,
        // exactement comme la tâche « composants » du moteur — à l'époque
        // l'artefact avait changé de nom de jar et ce test restait IGNORÉ en
        // silence pendant que la publication v0.4.9 mourait du
        // NoClassDefFoundError que ce binôme corrige (décision D-42 : depuis,
        // le jar patché est produit par :ecj-art et s'appelle « ecj-… »).
        List<Path> jarsEcj = jarsEcjOfClasspath();
        Path androidJar = androidJarOfTest();
        assumeTrue(!jarsEcj.isEmpty() && androidJar != null,
                "ECJ + stdlib (class de test) et android.jar (SDK ou copie locale) requis");

        Path jarApi = ComponentsPackager.assembleApiCompiler(jarsEcj, androidJar,
                Path.of("src", "compatArt", "java"));

        try (ZipFile jar = new ZipFile(jarApi.toFile())) {
            // Le SourceVersion du jar est NOTRE réécriture : Java 8 (52, dexable
            // partout), AUCUNE référence à Runtime$Version, gamme complète.
            byte[] sourceVersion = jar.getInputStream(
                    jar.getEntry("javax/lang/model/SourceVersion.class")).readAllBytes();
            assertEquals(52, majeur(sourceVersion),
                    "compilé par ECJ en -1.8");
            String content = new String(sourceVersion, StandardCharsets.ISO_8859_1);
            assertFalse(content.contains("Runtime$Version"),
                    "l'original du JDK lit Runtime.version() dans son initialiseur —"
                            + " absent d'ART, et java.* est interdit dans un dex");
            assertTrue(content.contains("RELEASE_21"),
                    "la gamme de constantes doit couvrir ce qu'ECJ sait énumérer");
            assertTrue(content.contains("latestSupported"));
            // L'API complète est servie à côté, notice OpenJDK comprise ; le
            // garde-fou a déjà validé toutes les références d'ECJ avant l'écriture.
            assertNotNull(jar.getEntry("javax/tools/JavaCompiler.class"));
            assertNotNull(jar.getEntry("javax/annotation/processing/Processor.class"));
            assertNotNull(jar.getEntry("about-openjdk-java-compiler.txt"));
            assertNull(jar.getEntry("module-info.class"));
        }
    }

    /**
     * Emballe les octets compilés d'une classe de test en jar (le garde-fou lit
     * des jars, pas des classes isolées).
     */
    private Path jarOfClazzCompiled(Class<?> clazz) throws IOException {
        byte[] bytes;
        try (java.io.InputStream stream = clazz.getResourceAsStream(
                clazz.getSimpleName() + ".class")) {
            assertNotNull(stream, "octets de " + clazz.getName());
            bytes = stream.readAllBytes();
        }
        Path jar = temporary.resolve("classe-" + counter++ + ".jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            ZipEntry entered = new ZipEntry(
                    clazz.getName().replace('.', '/') + ".class");
            entered.setTime(TIMESTAMP_FIXED);
            zip.putNextEntry(entered);
            zip.write(bytes);
            zip.closeEntry();
        }
        return jar;
    }

    /**
     * Le binôme compilateur du chemin de classe de test : le jar ECJ (pur
     * {@code ecj-…} historique OU l'ecj-art du chantier 8.3) ET sa stdlib
     * accomplice — le MÊME binôme que la tâche « composants » du moteur
     * passe à l'assembleur. Correctif v0.4.9 : la recherche par le seul préfixe
     * {@code ecj-} laissait ce test ignoré silencieusement depuis le renommage
     * ecj-art.
     *
     * @return la paire [jar ECJ, stdlib], vide si l'un manque.
     */
    private static List<Path> jarsEcjOfClasspath() {
        Path jarEcj = null;
        Path jarStdlib = null;
        for (String entered : System.getProperty("java.class.path")
                .split(java.io.File.pathSeparator)) {
            Path jar = Path.of(entered);
            if (!Files.isRegularFile(jar)) {
                continue;
            }
            String name = jar.getFileName().toString();
            // ecj-<chiffre> : jamais confondre avec le jar du MODULE ecj-art
            // (ecj-art-<version>.jar, les classes du patcheur — décision D-42).
            if (jarEcj == null && name.matches("ecj-[0-9].*")) {
                jarEcj = jar;
            }
            if (jarStdlib == null && name.startsWith("kotlin-stdlib-")) {
                jarStdlib = jar;
            }
        }
        if (jarEcj == null || jarStdlib == null) {
            return List.of();
        }
        return List.of(jarEcj, jarStdlib);
    }

    /** Localise un android.jar réel (même convention que les tests du moteur). */
    private static Path androidJarOfTest() {
        String property = System.getProperty("forge.androidJar");
        if (property != null && Files.isRegularFile(Path.of(property))) {
            return Path.of(property);
        }
        Path locale = Path.of("/home/z/my-project/.jdk/android-34.jar");
        if (Files.isRegularFile(locale)) {
            return locale;
        }
        for (String variable : new String[]{"ANDROID_HOME", "ANDROID_SDK_ROOT"}) {
            String root = System.getenv(variable);
            if (root == null) {
                continue;
            }
            for (int api = 34; api >= 28; api--) {
                Path jar = Path.of(root, "platforms", "android-" + api,
                        "android.jar");
                if (Files.isRegularFile(jar)) {
                    return jar;
                }
            }
        }
        return null;
    }

    /** Version majeure d'un fichier de classe (octets 6-7, gros-boutiste). */
    private static int majeur(byte[] clazz) {
        return ((clazz[6] & 0xFF) << 8) | (clazz[7] & 0xFF);
    }

    /**
     * Écrit un jar de test : chaque entrée textuelle en UTF-8 (répertoire si le nom
     * finit par une barre oblique — contenu ignoré).
     */
    private Path jarOf(Map<String, String> entries) throws IOException {
        return jarNamed("source-" + counter++ + ".jar", entries);
    }

    /**
     * Écrit un jar de test NOMMÉ (le nom compte : les notices de licence
     * divergentes sont relocalisées sous {@code META-INF/licenses/<jar>/…}).
     */
    private Path jarNamed(String name, Map<String, String> entries) throws IOException {
        Path jar = temporary.resolve(name);
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            for (Map.Entry<String, String> entered : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entered.getKey()));
                if (!entered.getKey().endsWith("/")) {
                    zip.write(entered.getValue().getBytes(StandardCharsets.UTF_8));
                }
                zip.closeEntry();
            }
        }
        return jar;
    }

    /**
     * Extrait le jar dexé interne de l'archive du composant vers un fichier lisible
     * par {@link ZipFile} (noms, contenus et horodatages).
     */
    private Path jarInternal(Path archive) throws IOException {
        return jarInternal(archive, archive.getFileName().toString()
                .startsWith("engine-core") ? "engine.jar" : "lib/java-compiler.jar");
    }

    /**
     * Extrait le jar dexé interne de l'archive (chemin interne explicite — un
     * composant compagnon vit en {@code lib/<id>.jar}).
     */
    private Path jarInternal(Path archive, String pathInternal) throws IOException {
        byte[] bytes = enteredUnique(archive, pathInternal);
        Path file = temporary.resolve("interne-" + counter++ + ".jar");
        Files.write(file, bytes);
        return file;
    }

    /** Contenu texte d'une entrée du jar. */
    private static String text(ZipFile jar, String name) throws IOException {
        ZipEntry entered = jar.getEntry(name);
        assertNotNull(entered, "entrée attendue : " + name);
        return new String(jar.getInputStream(entered).readAllBytes(), StandardCharsets.UTF_8);
    }

    /**
     * Lit l'entrée unique attendue d'une archive (toute autre entrée échoue).
     */
    private static byte[] enteredUnique(Path archive, String nameExpected)
            throws IOException {
        byte[] content = null;
        try (ZipInputStream zip = new ZipInputStream(
                Files.newInputStream(archive))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                assertEquals(nameExpected, entry.getName(),
                        "entrée inattendue dans l'archive");
                content = zip.readAllBytes();
            }
        }
        assertNotNull(content, "entrée " + nameExpected + " absente de l'archive");
        return content;
    }
}
