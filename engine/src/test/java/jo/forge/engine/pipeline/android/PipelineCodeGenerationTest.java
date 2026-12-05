package jo.forge.engine.pipeline.android;

import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ModelCodec;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.pipeline.java.JavaPipeline;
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
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Intégration de la GÉNÉRATION DE CODE (v0.2.18) dans la chaîne Android
 * complète : un module application avec {@code buildFeatures {
 * buildConfig, viewBinding }} — les tâches {@code generateBuildConfig} et
 * {@code generateViewBinding} précèdent les compilations, leurs sources
 * rejoignent le chemin des sources (comme les R), le runtime ViewBinding est
 * AJOUTÉ à la résolution comme AGP le fait (le script ne le porte pas), et
 * l'APK signé contient les classes générées DEXÉES.
 *
 * <p>Vrais outils (aapt2, android.jar, d8, apksig) — ignoré s'ils manquent,
 * comme {@link AndroidPipelineAarTest}. Le runtime ViewBinding est servi par
 * le dépôt local de test à la coordonnée exacte que le pipeline ajoute.</p>
 */
class PipelineCodeGenerationTest {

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

    /**
     * Assemble le runtime ViewBinding (l'interface seule) en AAR : le moteur
     * l'ajoute à la résolution sous la coordonnée
     * {@code androidx.databinding:viewbinding} quand la fonctionnalité est
     * demandée — le dépôt local de test la sert.
     */
    private byte[] runtimeViewBinding(Path root) throws IOException {
        Path source = Projects.file(root, "fixture/androidx/viewbinding/ViewBinding.java", """
                package androidx.viewbinding;

                public interface ViewBinding {
                    android.view.View getRoot();
                }
                """);
        Path classes = root.resolve("fixture-classes");
        jo.forge.engine.pipeline.java.EcjCompiler.CompileResult result =
                jo.forge.engine.pipeline.java.EcjCompiler.compile(List.of(source),
                        List.of(), List.of(androidJar), classes, 17,
                        diagnostic -> { });
        assertTrue(result.success(), "l'interface ViewBinding compile : "
                + result.consoleLines());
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
        ByteArrayOutputStream aarBytes = new ByteArrayOutputStream();
        try (ZipOutputStream aar = new ZipOutputStream(aarBytes)) {
            aar.putNextEntry(new ZipEntry("AndroidManifest.xml"));
            aar.write(("""
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                            package="androidx.viewbinding"/>
                    """).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            aar.closeEntry();
            aar.putNextEntry(new ZipEntry("classes.jar"));
            aar.write(bytes.toByteArray());
            aar.closeEntry();
        }
        return aarBytes.toByteArray();
    }

    @Test
    void buildConfigAndViewBindingUpToTheApkSigned() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Path root = temporary.resolve("projet");

            jo.forge.engine.deps.Coordinate runtime =
                    new jo.forge.engine.deps.Coordinate("androidx.databinding",
                            "viewbinding", AndroidPipeline.RUNTIME_VIEWBINDING);
            repository.publishPom(runtime, """
                    <project><groupId>androidx.databinding</groupId>
                    <artifactId>viewbinding</artifactId>
                    <version>%s</version>
                    <packaging>aar</packaging></project>
                    """.formatted(runtime.version()));
            repository.publishAar(runtime, runtimeViewBinding(root));

            // Le script ne porte PAS le runtime ViewBinding : le pipeline
            // l'ajoute (même comportement qu'AGP).
            Projects.file(root, "forge.json", """
                    { "modelVersion": 1,
                      "repositories": [ "%s" ],
                      "modules": [
                        { "name": "app", "type": "application",
                          "android": { "manifest": "src/main/AndroidManifest.xml",
                                       "res": ["src/main/res"],
                                       "minSdk": 28, "targetSdk": 34,
                                       "namespace": "demo.app",
                                       "versionCode": 3, "versionName": "2.0",
                                       "buildFeatures": { "buildConfig": true,
                                                          "viewBinding": true },
                                       "buildConfigFields": [
                                         { "type": "String", "name": "API_HOST",
                                           "value": "\\"https://api.exemple.com\\"" } ] } }
                      ] }
                    """.formatted(repository.url()));
            Projects.file(root, "app/src/main/AndroidManifest.xml", """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                            package="demo.app">
                        <application android:label="@string/app_name">
                            <activity android:name=".MainActivity" android:exported="true">
                                <intent-filter>
                                    <action android:name="android.intent.action.MAIN"/>
                                    <category android:name="android.intent.category.LAUNCHER"/>
                                </intent-filter>
                            </activity>
                        </application>
                    </manifest>
                    """);
            Projects.file(root, "app/src/main/res/values/strings.xml", """
                    <?xml version="1.0" encoding="utf-8"?>
                    <resources>
                        <string name="app_name">Démo génération</string>
                    </resources>
                    """);
            Projects.file(root, "app/src/main/res/layout/activity_main.xml", """
                    <?xml version="1.0" encoding="utf-8"?>
                    <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                            android:layout_width="match_parent"
                            android:layout_height="match_parent"
                            android:orientation="vertical">
                        <TextView
                                android:id="@+id/titre"
                                android:layout_width="wrap_content"
                                android:layout_height="wrap_content"/>
                    </LinearLayout>
                    """);
            // L'activité UTILISE les deux générations : ActivityMainBinding
            // (ViewBinding) et BuildConfig (constantes + champ personnalisé).
            Projects.file(root, "app/src/main/java/demo/app/MainActivity.java", """
                    package demo.app;

                    import android.app.Activity;
                    import android.os.Bundle;
                    import demo.app.databinding.ActivityMainBinding;

                    public final class MainActivity extends Activity {
                        @Override
                        protected void onCreate(Bundle état) {
                            super.onCreate(état);
                            ActivityMainBinding liaison =
                                    ActivityMainBinding.inflate(getLayoutInflater());
                            liaison.titre.setText(BuildConfig.VERSION_NAME
                                    + " " + BuildConfig.API_HOST);
                            setContentView(liaison.getRoot());
                        }
                    }
                    """);

            Recorder log = new Recorder();
            TaskExecutor.BuildResult result = execute(root, log);
            assertTrue(result.success(), "le build avec génération doit réussir : "
                    + log.errors + log.diagnostics + " journal="
                    + log.allLines + " échec=" + result.failedTask());

            // Les tâches de génération ont tourné AVANT les compilations.
            assertTrue(log.allLines.stream().anyMatch(l ->
                            l.contains("BuildConfig généré")),
                    "la génération BuildConfig a journalisé");
            assertTrue(log.allLines.stream().anyMatch(l ->
                            l.contains("classe(s) de liaison générée(s)")),
                    "la génération ViewBinding a journalisé");

            // Les sources générées existent, avec le bon contenu.
            assertTrue(Files.isRegularFile(root.resolve(
                    "app/build/generated/buildConfig/demo/app/BuildConfig.java")));
            String buildConfig = Files.readString(root.resolve(
                    "app/build/generated/buildConfig/demo/app/BuildConfig.java"));
            assertTrue(buildConfig.contains("VERSION_CODE = 3"));
            assertTrue(buildConfig.contains("API_HOST"));
            assertTrue(Files.isRegularFile(root.resolve(
                    "app/build/generated/viewbinding/demo/app/databinding/"
                            + "ActivityMainBinding.java")));

            // Les classes générées sont COMPILÉES dans le module.
            assertTrue(Files.isRegularFile(root.resolve(
                    "app/build/classes/java/main/demo/app/BuildConfig.class")),
                    "BuildConfig est compilé");
            assertTrue(Files.isRegularFile(root.resolve(
                    "app/build/classes/java/main/demo/app/databinding/"
                            + "ActivityMainBinding.class")),
                    "la liaison est compilée");

            // Le runtime ViewBinding a bien été AJOUTÉ à la résolution (le
            // script ne le portait pas) : sa classe est DEXÉE dans l'APK.
            Path apk = root.resolve("app/build/outputs/apk/debug/app-debug.apk");
            assertTrue(Files.isRegularFile(apk), "l'APK signé existe : " + apk);
            try (ZipFile zip = new ZipFile(apk.toFile())) {
                byte[] dex = zip.getInputStream(zip.getEntry("classes.dex"))
                        .readAllBytes();
                String contenu = new String(dex,
                        java.nio.charset.StandardCharsets.ISO_8859_1);
                assertTrue(contenu.contains("demo/app/databinding/ActivityMainBinding"),
                        "la liaison générée est dexée");
                assertTrue(contenu.contains("androidx/viewbinding/ViewBinding"),
                        "le runtime ajouté automatiquement est dexé");
                assertTrue(contenu.contains("demo/app/BuildConfig"),
                        "le BuildConfig généré est dexé");
            }
        }
    }

    private TaskExecutor.BuildResult execute(Path root, Recorder log)
            throws IOException {
        ForgeModel model = ModelCodec.read(root);
        List<Task> tasks = JavaPipeline.tasksFor(model, root, false, "x86_64");
        TaskGraph graph = TaskGraph.of(tasks);
        ProjectLayout layout = new ProjectLayout(root);
        FingerprintStore store = new FingerprintStore(layout.stateDir(),
                root, warning -> { });
        return new TaskExecutor(graph, log,
                new jo.forge.engine.tasks.CancellationFlag(), store, 2,
                root).execute();
    }

    /** Enregistreur d'événements (harnais du pipeline Android). */
    static final class Recorder implements TaskExecutor.BuildEvents {

        final List<jo.forge.engine.diag.Diagnostic> diagnostics =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> allLines =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> states =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final StringBuffer errors = new StringBuffer();

        @Override
        public String buildId() {
            return "test-génération-code";
        }

        @Override
        public void taskState(jo.forge.api.BuildEvent.TaskStateEvent event) {
            states.add(event.taskName() + ":" + event.state());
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
        public void taskFailed(String nameTask) {
            errors.append(nameTask).append(' ');
            // Correctif v0.4.2 : l'harnais MEMORISAIT la première tâche échouée —
            // son lastFailure() rendait TOUJOURS null, le TaskExecutor croyait le
            // build réussi et le test réseau opt-in affirmait « success » sur un
            // build ÉCHOUÉ (l'exemple application-android cassé depuis le
            // renommage v0.4.0 passait la première assertion pour cette raison).
            if (firstFailure == null) {
                firstFailure = nameTask;
            }
        }

        /** Première tâche échouée (null si aucune) — l'harnais est honnête. */
        volatile String firstFailure;

        @Override
        public String lastFailure() {
            return firstFailure;
        }
    }
}
