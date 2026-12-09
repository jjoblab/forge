package jo.forge.engine.pipeline.java;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * La version du compilateur Kotlin embarqué (correctif rapport appareil
 * v0.4.12) : sur ART, le manifeste du jar dexé ne voyage pas et
 * {@code Package.getImplementationVersion()} y répond « 0.0 » — la console de
 * l'appareil disait « Compiling Kotlin with kotlinc 0.0 » (diagnostics du
 * 2026-12-09). La version se lit du manifeste, avec repli à la constante
 * compilée du stdlib embarqué dans le compilateur : jamais « 0.0 », jamais
 * « inconnue » quand le compilateur est présent.
 */
class KotlinCompilerVersionTest {

    @Test
    void versionReelleJamaisZero() {
        assertTrue(KotlinCompiler.available(),
                "le compilateur Kotlin vit au classpath de test");
        String version = KotlinCompiler.compilerVersion();
        assertFalse("0.0".equals(version),
                "« 0.0 » est la réponse du manifeste absent d'ART, jamais la nôtre : "
                        + version);
        assertFalse("inconnue".equals(version),
                "la version se connaît — manifeste ou constante compilée : " + version);
        assertTrue(version.matches("\\d+\\.\\d+.*"),
                "une vraie version, lisible par un humain : " + version);
    }
}
