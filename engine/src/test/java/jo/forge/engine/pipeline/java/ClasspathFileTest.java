package jo.forge.engine.pipeline.java;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests du format v2 du fichier de classpath résolu (v0.2.15) : entrées AAR
 * (packaging + répertoire d'explosion), jars d'un AAR = classes.jar +
 * libs/*.jar, rétrocompatibilité du format v1 (entrées sans packaging).
 */
class ClasspathFileTest {

    @TempDir
    Path temporary;

    @Test
    void roundTripV2WithAarAndLibsNested() throws Exception {
        Path exploded = temporary.resolve("lib-1.0-exploded");
        Files.createDirectories(exploded.resolve("libs"));
        Files.createDirectories(exploded.resolve("res/values"));
        byte[] jarEmpty = new byte[22];
        Files.write(exploded.resolve("classes.jar"), jarEmpty);
        Files.write(exploded.resolve("libs").resolve("b.jar"), jarEmpty);
        Files.write(exploded.resolve("libs").resolve("a.jar"), jarEmpty);

        Path file = temporary.resolve("classpath.json");
        ClasspathFile.write(file,
                List.of(new ClasspathFile.Entered("demo:lib:1.0",
                        exploded.resolve("classes.jar"), null, "aar", exploded)),
                List.of(new ClasspathFile.Entered("demo:lib:1.0",
                        exploded.resolve("classes.jar"), null, "aar", exploded)));

        List<ClasspathFile.Entered> entries = ClasspathFile.readEntriesCompilation(file);
        assertEquals(1, entries.size());
        assertEquals("aar", entries.get(0).packaging());
        assertEquals(exploded, entries.get(0).exploded());
        assertEquals(true, entries.get(0).isAar());

        // Les jars d'un AAR : classes.jar puis libs/*.jar TRIÉS.
        List<Path> jars = ClasspathFile.readJarsCompilation(file);
        assertEquals(List.of(exploded.resolve("classes.jar"),
                        exploded.resolve("libs").resolve("a.jar"),
                        exploded.resolve("libs").resolve("b.jar")),
                jars, "un AAR contribue par classes.jar + libs/*.jar triés");
    }

    @Test
    void formatV1ReadAsOfJars() throws Exception {
        Path file = temporary.resolve("classpath-v1.json");
        Files.writeString(file, """
                { "version": 1,
                  "compile": [ { "coordinate": "demo:a:1.0", "jar": "/ailleurs/a-1.0.jar" } ],
                  "runtime": [ { "coordinate": "demo:a:1.0", "jar": "/ailleurs/a-1.0.jar",
                                 "sha256": "abc" } ] }
                """);

        assertEquals(List.of(Path.of("/ailleurs/a-1.0.jar")),
                ClasspathFile.readJarsCompilation(file),
                "un fichier v1 (sans packaging) se lit comme avant");
        List<ClasspathFile.Entered> entries = ClasspathFile.readEntriesExecution(file);
        assertEquals("jar", entries.get(0).packaging(),
                "l'absence de packaging vaut jar");
        assertEquals(null, entries.get(0).exploded());
        assertEquals("abc", entries.get(0).sha256());
    }
}
