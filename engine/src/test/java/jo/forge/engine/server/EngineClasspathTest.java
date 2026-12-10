package jo.forge.engine.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Le classpath des enfants de compilation : celui du système par défaut,
 * celui que l'hôte en processus pose pour le lancement sans app_process.
 */
class EngineClasspathTest {

    @Test
    void fallsBackToSystemClasspathThenHonoursTheHost() {
        EngineClasspath.set(null);
        assertEquals(System.getProperty("java.class.path"),
                EngineClasspath.classpath());

        EngineClasspath.set("/opt/engine/engine.jar:/opt/engine/lib/ksp.jar");
        assertEquals("/opt/engine/engine.jar:/opt/engine/lib/ksp.jar",
                EngineClasspath.classpath());

        EngineClasspath.set("  ");
        assertEquals(System.getProperty("java.class.path"),
                EngineClasspath.classpath(), "un classpath blanc vaut absent");
    }
}
