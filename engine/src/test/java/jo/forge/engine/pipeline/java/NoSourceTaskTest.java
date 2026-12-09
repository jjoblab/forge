package jo.forge.engine.pipeline.java;

import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModuleType;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.tasks.CancellationFlag;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskLogger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le marquage {@code NO_SOURCE} (protocole 16) : compileJava d'un module sans
 * AUCUNE source Java — le cas du module Kotlin pur — marque le contexte
 * « sans source » : l'exécuteur rapportera {@code TaskState.NO_SOURCE} au lieu
 * d'un succès silencieux, et l'ABI du module reste écrite (chantier 3 : les
 * frères consommateurs s'y branchent, vide de Java ou pas).
 */
class NoSourceTaskTest {

    @TempDir
    Path tmp;

    @Test
    void compileJavaSansSourcesMarqueNoSourceEtEcritLAbi() throws Exception {
        ForgeModule module = new ForgeModule("app", ModuleType.JAVA_LIBRARY, 17,
                List.of("src/main/java"), List.of(), List.of(), Optional.empty());
        Files.createDirectories(tmp.resolve("src/main/java")); // vide de Java
        ProjectLayout layout = new ProjectLayout(tmp);
        ContextMarqué context = new ContextMarqué();

        new CompileJavaTask(module, layout, List.of(), List.of(), List.of(),
                List.of(), null).execute(context);

        assertTrue(context.sansSource.get(),
                "compileJava sans sources a marqué NO_SOURCE (protocole 16) —"
                        + " l'exécuteur rapportera l'état au lieu d'un succès muet");
        assertTrue(Files.exists(layout.moduleAbiFile("app")),
                "l'ABI du module reste écrite (chantier 3, vide de Java ou pas)");
    }

    /** Le faux contexte : n'enregistre QUE le marquage sans source. */
    private static final class ContextMarqué implements TaskContext {
        final AtomicBoolean sansSource = new AtomicBoolean();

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
        public void markNoSource() {
            sansSource.set(true);
        }
    }
}
