package jo.forge.engine.pipeline.java;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Le registre des plugins compilateur Kotlin LIVRÉS (chantier 10) : la
 * résolution des identifiants Gradle (l'ALIAS COURT de parcelize mène au même
 * plugin que l'identifiant complet), la LOCALISATION des jars sur le classpath
 * de test (la sonde du registrar), et l'ALIGNEMENT EXACT des versions avec le
 * compilateur embarqué — le critère du chantier 10 : « une version de plugin
 * désalignée avec le compilateur est refusée avec un message clair, jamais
 * chargée silencieusement ». L'assemblage vérifie le manifeste des jars
 * publiés ; CE test rejoue l'alignement sur le classpath de la CI.
 */
class KotlinCompilerPluginsTest {

    /** La résolution des identifiants Gradle : canoniques et alias. */
    @Test
    void ofDeclaredResolvesGradleIdsAndAliases() {
        assertEquals(KotlinCompilerPlugins.COMPOSE,
                KotlinCompilerPlugins.ofDeclared("org.jetbrains.kotlin.plugin.compose"));
        assertEquals(KotlinCompilerPlugins.SERIALIZATION,
                KotlinCompilerPlugins.ofDeclared(
                        "org.jetbrains.kotlin.plugin.serialization"));
        assertEquals(KotlinCompilerPlugins.PARCELIZE,
                KotlinCompilerPlugins.ofDeclared(
                        "org.jetbrains.kotlin.plugin.parcelize"));
        // L'ALIAS COURT de parcelize : le même plugin (le comportement Gradle).
        assertEquals(KotlinCompilerPlugins.PARCELIZE,
                KotlinCompilerPlugins.ofDeclared("kotlin-parcelize"));
        // Les identifiants vides autour : inconnus du registre.
        assertNull(KotlinCompilerPlugins.ofDeclared("com.android.application"));
        assertNull(KotlinCompilerPlugins.ofDeclared("org.jetbrains.kotlin.android"));
        assertNull(KotlinCompilerPlugins.ofDeclared(null));
        assertNull(KotlinCompilerPlugins.ofDeclared("  "));
        // Les alias de chaque entrée : listés canonique d'abord.
        assertEquals(java.util.List.of("org.jetbrains.kotlin.plugin.parcelize",
                        "kotlin-parcelize"),
                KotlinCompilerPlugins.PARCELIZE.allGradleIds());
    }

    /**
     * La LOCALISATION sur la JVM de développement : chaque jar se sonde par la
     * classe de son registrar au classpath de test — le miroir exact du
     * {@code lib/<fichier>} du moteur installé.
     */
    @Test
    void jarsLocalizedByRegistrarOnTheTestClasspath() {
        assumeTrue(KotlinCompiler.available(), "kotlinc absent du classpath");
        for (KotlinCompilerPlugins plugin : KotlinCompilerPlugins.values()) {
            Path jar = plugin.jar(null);
            assertNotNull(jar, plugin + " localisé par son registrar");
            assertTrue(Files.isRegularFile(jar), plugin + " : " + jar);
        }
        Path runtime = KotlinCompilerPlugins.jarParcelizeRuntime(null);
        assertNotNull(runtime, "le runtime parcelize localisé (kotlinx.parcelize"
                + ".Parcelize au classpath de test)");
        assertTrue(Files.isRegularFile(runtime));
    }

    /**
     * L'ALIGNEMENT des versions (critère du chantier 10) : le manifeste de
     * chaque plugin compilateur porte la MÊME version d'implémentation que le
     * compilateur embarqué — la distribution Kotlin les livre ensemble, un jar
     * d'une autre ligne serait refusé à l'assemblage ET ici.
     */
    @Test
    void pluginVersionsAlignWithTheEmbeddedCompiler() throws IOException {
        assumeTrue(KotlinCompiler.available(), "kotlinc absent du classpath");
        String compiler = KotlinCompiler.compilerVersion();
        assertTrue(compiler.matches("\\d+\\.\\d+\\.\\d+.*"),
                "la version du compilateur est lue de son jar : " + compiler);
        for (KotlinCompilerPlugins plugin : new KotlinCompilerPlugins[] {
                KotlinCompilerPlugins.SERIALIZATION,
                KotlinCompilerPlugins.PARCELIZE}) {
            Path jar = plugin.jar(null);
            assumeTrue(jar != null, plugin + " absent du classpath de test");
            String version = implementationVersion(jar);
            assertNotNull(version, plugin + " : manifeste lisible ("
                    + jar.getFileName() + ")");
            assertEquals(compiler, version, plugin + " : la version du plugin"
                    + " est EXACTEMENT celle du compilateur embarqué"
                    + " (critère du chantier 10)");
        }
    }

    /** La version d'implémentation du manifeste d'un jar, ou null. */
    private static String implementationVersion(Path jar) throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            java.util.zip.ZipEntry manifest =
                    zip.getEntry("META-INF/MANIFEST.MF");
            if (manifest == null) {
                return null;
            }
            String text = new String(zip.getInputStream(manifest).readAllBytes(),
                    StandardCharsets.UTF_8);
            for (String line : text.split("\r?\n")) {
                if (line.startsWith("Implementation-Version:")) {
                    return line.substring("Implementation-Version:".length()).strip();
                }
            }
        }
        return null;
    }

    /** La forme du nom pour les empreintes : stable, minuscule. */
    @Test
    void keysAreStableLowercase() {
        for (KotlinCompilerPlugins plugin : KotlinCompilerPlugins.values()) {
            assertEquals(plugin.name().toLowerCase(Locale.ROOT), plugin.key());
        }
    }
}
