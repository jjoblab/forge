package jo.forge.engine.pipeline.android;

import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ModelCodec;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.pipeline.java.EcjCompiler;
import jo.forge.engine.state.FingerprintStore;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.testutil.LocalRepository;
import jo.forge.engine.testutil.AndroidTestTools;
import jo.forge.engine.testutil.Projects;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Intégration Android avec une DÉPENDANCE AAR (v0.2.15, prérequis Compose) :
 * résolution + explosion dans le cache, classes de la bibliothèque au
 * classpath de compilation ET au dex, ressources de la bibliothèque fusionnées
 * par aapt2, manifeste de la bibliothèque fusionné (provider), R de la
 * bibliothèque régénéré par {@code --extra-packages} — jusqu'à l'APK signé.
 *
 * <p>Vrais outils (aapt2, android.jar, d8, apksig) — ignoré s'ils manquent,
 * comme {@link AndroidPipelineTest}. L'AAR fixture est assemblé dans le test :
 * ses classes sont compilées par ECJ (le compilateur embarqué du moteur).</p>
 */
class AndroidPipelineAarTest {

    @TempDir
    Path temporary;

    private static Path aapt2;
    private static Path androidJar;

    @BeforeAll
    static void tools() throws IOException {
        aapt2 = AndroidTestTools.extractAapt2();
        androidJar = AndroidTestTools.androidJar();
        Assumptions.assumeTrue(aapt2 != null && androidJar != null,
                "aapt2 ou android.jar indisponible sur cette machine — test ignoré "
                        + "(la CI l'exécute avec le SDK)");
        System.setProperty("forge.aapt2", aapt2.toString());
        System.setProperty("forge.androidJar", androidJar.toString());
    }

    /** Assemble le classes.jar de l'AAR : une classe compilée par ECJ. */
    private byte[] classesOfLibrary(Path root) throws IOException {
        Path source = root.resolve("fixture/demo/lib/Salutations.java");
        Projects.file(root, "fixture/demo/lib/Salutations.java", """
                package demo.lib;

                public final class Salutations {
                    private Salutations() { }

                    public static String app() { return "Salutations de la bibliothèque"; }
                }
                """);
        Path classes = root.resolve("fixture-classes");
        EcjCompiler.CompileResult result = EcjCompiler.compile(List.of(source),
                List.of(), List.of(), classes, 17, diagnostic -> { });
        assertTrue(result.success(), "le fixture ECJ compile : " + result.consoleLines());
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes);
             var walk = Files.walk(classes)) {
            for (Path clazz : walk.filter(Files::isRegularFile).toList()) {
                zip.putNextEntry(new ZipEntry(
                        classes.relativize(clazz).toString()));
                zip.write(Files.readAllBytes(clazz));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    @Test
    void applicationWithDependencyAarUpToTheApkSigned() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Path root = temporary.resolve("projet");

            // L'AAR : manifeste (paquet + provider RELATIF), classes.jar (ECJ),
            // res/, métadonnées AAR sous la cible du module.
            ByteArrayOutputStream aarBytes = new ByteArrayOutputStream();
            try (ZipOutputStream aar = new ZipOutputStream(aarBytes)) {
                aar.putNextEntry(new ZipEntry("AndroidManifest.xml"));
                aar.write(("""
                        <?xml version="1.0" encoding="utf-8"?>
                        <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                                package="demo.lib">
                            <uses-sdk android:minSdkVersion="21"/>
                            <application>
                                <provider android:name=".FournisseurLib"
                                        android:authorities="demo.lib.init"
                                        android:exported="false"/>
                            </application>
                        </manifest>
                        """).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                aar.closeEntry();
                aar.putNextEntry(new ZipEntry("classes.jar"));
                aar.write(classesOfLibrary(root));
                aar.closeEntry();
                aar.putNextEntry(new ZipEntry("res/values/values.xml"));
                aar.write(("""
                        <?xml version="1.0" encoding="utf-8"?>
                        <resources>
                            <string name="salutation_lib">Salutations de la bibliothèque</string>
                        </resources>
                        """).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                aar.closeEntry();
                aar.putNextEntry(new ZipEntry(
                        "META-INF/com/android/build/gradle/aar-metadata.properties"));
                aar.write("aarFormatVersion=1.0\nminCompileSdk=28\n".getBytes(
                        java.nio.charset.StandardCharsets.UTF_8));
                aar.closeEntry();
            }
            jo.forge.engine.deps.Coordinate lib =
                    new jo.forge.engine.deps.Coordinate("demo", "lib-android", "1.0");
            repository.publishPom(lib, """
                    <project><groupId>demo</groupId><artifactId>lib-android</artifactId>
                    <version>1.0</version><packaging>aar</packaging></project>
                    """);
            repository.publishAar(lib, aarBytes.toByteArray());

            Projects.file(root, "forge.json", """
                    { "modelVersion": 1,
                      "repositories": [ "%s" ],
                      "modules": [
                        { "name": "app", "type": "application",
                          "dependencies": [ { "maven": "demo:lib-android:1.0" } ],
                          "android": { "manifest": "src/main/AndroidManifest.xml",
                                       "res": ["src/main/res"],
                                       "minSdk": 28, "targetSdk": 34,
                                       "namespace": "demo.app" } }
                      ] }
                    """.formatted(repository.url()));
            // Le manifeste de l'application UTILISE la ressource de la
            // bibliothèque : la fusion res doit la rendre visible de la liaison.
            Projects.file(root, "app/src/main/AndroidManifest.xml", """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                            package="demo.app">
                        <application android:label="@string/salutation_lib">
                            <activity android:name=".MainActivity" android:exported="true">
                                <intent-filter>
                                    <action android:name="android.intent.action.MAIN"/>
                                    <category android:name="android.intent.category.LAUNCHER"/>
                                </intent-filter>
                            </activity>
                        </application>
                    </manifest>
                    """);
            Projects.file(root, "app/src/main/res/values/styles.xml", """
                    <?xml version="1.0" encoding="utf-8"?>
                    <resources>
                        <style name="AppTheme" parent="android:Theme.Material.Light"/>
                    </resources>
                    """);
            // L'activité UTILISE la classe de la bibliothèque : elle doit être au
            // classpath de compilation (implementation = fermeture api, v0.2.15).
            Projects.file(root, "app/src/main/java/demo/app/MainActivity.java", """
                    package demo.app;

                    import android.app.Activity;
                    import android.os.Bundle;
                    import android.widget.TextView;
                    import demo.lib.Salutations;

                    public final class MainActivity extends Activity {
                        @Override
                        protected void onCreate(Bundle état) {
                            super.onCreate(état);
                            TextView texte = new TextView(this);
                            texte.setText(Salutations.app());
                            setContentView(texte);
                        }
                    }
                    """);

            Recorder log = new Recorder();
            TaskExecutor.BuildResult result = execute(root, log);
            assertTrue(result.success(), "le build avec AAR doit réussir : "
                    + log.errors + log.diagnostics + " journal="
                    + log.allLines + " échec=" + result.failedTask());

            // Le manifeste FUSIONNÉ porte le provider de la bibliothèque (nom
            // relatif étendu au paquet de la lib).
            String merged = Files.readString(root.resolve(
                    "app/build/intermediates/merged-manifest/debug/AndroidManifest.xml"));
            assertTrue(merged.contains("demo.lib.FournisseurLib"),
                    "le provider de la bibliothèque est fusionné : " + merged);

            // Le R de la bibliothèque est généré (extra-packages) et compilé.
            assertTrue(Files.isRegularFile(root.resolve(
                    "app/build/generated/r/debug/demo/lib/R.java")),
                    "le R de la bibliothèque est régénéré par --extra-packages");
            assertTrue(Files.isRegularFile(root.resolve(
                    "app/build/classes/java/main/demo/lib/R.class")),
                    "…et compilé dans le module");

            // L'APK : la classe de la bibliothèque est DEXÉE (runtime), la table
            // de ressources porte la fusion.
            Path apk = root.resolve("app/build/outputs/apk/debug/app-debug.apk");
            assertTrue(Files.isRegularFile(apk), "l'APK signé existe : " + apk);
            try (ZipFile zip = new ZipFile(apk.toFile())) {
                assertNotNull(zip.getEntry("resources.arsc"),
                        "la table de ressources est liée");
                byte[] dex = zip.getInputStream(zip.getEntry("classes.dex"))
                        .readAllBytes();
                String content = new String(dex, java.nio.charset.StandardCharsets.ISO_8859_1);
                assertTrue(content.contains("demo/lib/Salutations"),
                        "la classe de la bibliothèque est dexée dans l'APK");
            }
        }
    }

    private TaskExecutor.BuildResult execute(Path root, Recorder log)
            throws IOException {
        ForgeModel model = ModelCodec.read(root);
        List<Task> tasks = jo.forge.engine.pipeline.java.JavaPipeline.tasksFor(
                model, root, false, "x86_64");
        // Chantier 7 : le chemin du serveur (le graphe debug par défaut).
        tasks = jo.forge.engine.pipeline.LifecycleTasks.target(root, tasks,
                List.of());
        TaskGraph graph = TaskGraph.of(tasks);
        ProjectLayout layout = new ProjectLayout(root);
        FingerprintStore store = new FingerprintStore(layout.stateDir(),
                root, warning -> { });
        return new TaskExecutor(graph, log,
                new jo.forge.engine.tasks.CancellationFlag(), store, 2,
                root).execute();
    }

    /** Enregistreur d'événements (harnais du pipeline Android). */
    private static final class Recorder implements TaskExecutor.BuildEvents {

        final Map<jo.forge.api.BuildEvent.TaskState, List<String>> states =
                new java.util.concurrent.ConcurrentHashMap<>();
        final List<jo.forge.engine.diag.Diagnostic> diagnostics =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> allLines =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final StringBuffer errors = new StringBuffer();
        private final java.util.concurrent.atomic.AtomicReference<String> firstFailure =
                new java.util.concurrent.atomic.AtomicReference<>();

        @Override
        public String buildId() {
            return "test-android-aar";
        }

        @Override
        public void taskState(jo.forge.api.BuildEvent.TaskStateEvent event) {
            states.computeIfAbsent(event.state(),
                            k -> new java.util.concurrent.CopyOnWriteArrayList<>())
                    .add(event.taskName());
        }

        @Override
        public void log(jo.forge.api.BuildEvent.LogEvent.LogLevel level, String message) {
            allLines.add(message);
        }

        @Override
        public void progress(int total, int done) {
        }

        @Override
        public void diagnostic(jo.forge.engine.diag.Diagnostic diagnostic) {
            diagnostics.add(diagnostic);
        }

        @Override
        public void buildFinished(jo.forge.api.BuildEvent.BuildFinished finished) {
        }

        @Override
        public String lastFailure() {
            return firstFailure.get();
        }

        @Override
        public void taskFailed(String taskName) {
            firstFailure.compareAndSet(null, taskName);
        }
    }
}
