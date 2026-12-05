package jo.forge.engine.pipeline.android;

import jo.forge.engine.model.AndroidFacet;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModuleType;
import jo.forge.engine.pipeline.ProjectLayout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Le nom de l'APK d'un module IMBRIQUÉ (constat D2 du rapport d'analyse) :
 * {@code feature:login} produit {@code feature-login-debug.apk} — le nom aplati,
 * jamais le nom brut (« : » légal sous Linux, inpartageable ailleurs).
 */
class SignApkTaskTest {

    @TempDir
    Path temporary;

    private static ForgeModule application(String name) {
        return new ForgeModule(name, ModuleType.APPLICATION,
                ForgeModule.DEFAULT_JAVA_RELEASE, List.of("src/main/java"), List.of(),
                List.of(), Optional.of(new AndroidFacet("src/main/AndroidManifest.xml",
                        List.of("src/main/res"), List.of(), 21, 34, name, name)));
    }

    /**
     * L'APK signé d'un module imbriqué : nom aplati, répertoire traduit.
     *
     * <p>L'empaquetage amont n'est pas nécessaire : le chemin se calcule du
     * module et de la disposition, jamais de la tâche amont.</p>
     */
    @Test
    void apkOfNestedModuleCarriesFlattenedName() {
        ProjectLayout layout = new ProjectLayout(temporary);
        SignApkTask task = new SignApkTask(application("feature:login"), layout, null);

        assertEquals(
                temporary.resolve("feature").resolve("login").resolve("build")
                        .resolve("outputs").resolve("apk").resolve("debug")
                        .resolve("feature-login-debug.apk"),
                task.apkSigned(),
                "l'APK porte le nom aplati du module sous outputs/apk/debug — "
                        + "feature-login-debug.apk, pas feature:login-debug.apk");
    }

    /** Un module simple garde son nom : app-debug.apk. */
    @Test
    void apkOfSimpleModuleKeepsItsName() {
        ProjectLayout layout = new ProjectLayout(temporary);
        SignApkTask task = new SignApkTask(application("app"), layout, null);

        assertEquals(
                temporary.resolve("app").resolve("build").resolve("outputs")
                        .resolve("apk").resolve("debug").resolve("app-debug.apk"),
                task.apkSigned());
    }
}
