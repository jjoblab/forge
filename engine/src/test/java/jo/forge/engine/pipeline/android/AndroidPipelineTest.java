package jo.forge.engine.pipeline.android;

import com.android.apksig.ApkVerifier;
import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ModelCodec;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.state.FingerprintStore;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.testutil.AndroidTestTools;
import jo.forge.engine.testutil.Projects;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Intégration du pipeline Android : chaîne complète d'un module {@code application}
 * jusqu'à l'APK signé, avec de VRAIS outils (aapt2 extrait du jar Maven, android.jar
 * réel, d8 et apksig en processus) — ignoré si les outils sont absents de la machine.
 *
 * <p>Couverture : construction du graphe, incrémentalité par empreintes (une source
 * modifiée ne relance pas les ressources ; une ressource modifiée relance la chaîne
 * aval), diagnostics de ressources localisés, signature vérifiée par apksig (schémas
 * v1 et v2), contenu de l'APK (dex, arsc, manifeste).</p>
 */
class AndroidPipelineTest {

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

    private void projectAndroid(Path root) throws IOException {
        Projects.file(root, "forge.json", """
                { "modelVersion": 1,
                  "repositories": [],
                  "modules": [
                    { "name": "core", "type": "java-library" },
                    { "name": "app", "type": "application",
                      "dependencies": [ { "project": "core", "scope": "api" } ],
                      "android": { "manifest": "src/main/AndroidManifest.xml",
                                   "res": ["src/main/res"],
                                   "minSdk": 28, "targetSdk": 34,
                                   "namespace": "demo.app" } }
                  ] }
                """);
        Projects.file(root, "core/src/main/java/demo/core/Salutations.java", """
                package demo.core;

                public final class Salutations {
                    private Salutations() { }

                    public static String app() { return "Salutations !"; }
                }
                """);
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
                    <string name="app_name">Démo Forge</string>
                </resources>
                """);
        Projects.file(root, "app/src/main/res/layout/main.xml", """
                <?xml version="1.0" encoding="utf-8"?>
                <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                        android:layout_width="match_parent"
                        android:layout_height="match_parent"
                        android:orientation="vertical">
                    <TextView
                            android:layout_width="wrap_content"
                            android:layout_height="wrap_content"
                            android:text="@string/app_name"/>
                </LinearLayout>
                """);
        Projects.file(root, "app/src/main/java/demo/app/MainActivity.java", """
                package demo.app;

                import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
import demo.core.Salutations;

public final class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle état) {
        super.onCreate(état);
        TextView texte = new TextView(this);
        texte.setText(Salutations.app() + " " + getString(R.string.app_name));
        setContentView(texte);
    }
}
""");
    }

    @Test
    void stringCompleteUpToTheApkSigned() throws Exception {
        Path root = temporary.resolve("projet");
        projectAndroid(root);

        Recorder log = new Recorder();
        TaskExecutor.BuildResult first = execute(root, log);
        assertTrue(first.success(), "le build Android complet doit réussir : "
                + log.errors + log.diagnostics + " états=" + log.states
                + " journal=" + log.allLines
                + " échec=" + first.failedTask());

        Path apk = root.resolve("app/build/outputs/apk/debug/app-debug.apk");
        assertTrue(Files.isRegularFile(apk), "l'APK signé doit exister : " + apk);

        // Contenu : dex, table de ressources, manifeste.
        try (ZipFile zip = new ZipFile(apk.toFile())) {
            assertNotNull(zip.getEntry("classes.dex"), "l'APK contient classes.dex");
            assertNotNull(zip.getEntry("resources.arsc"), "l'APK contient resources.arsc");
            assertNotNull(zip.getEntry("AndroidManifest.xml"),
                    "l'APK contient le manifeste");
        }

        // Signature : vérifiée par apksig (v1 ET v2 — plateforme 1 pour forcer
        // l'évaluation de v1, que le manifeste rendrait sinon facultative).
        ApkVerifier.Result verification = new ApkVerifier.Builder(apk.toFile())
                .setMinCheckedPlatformVersion(1)
                .build().verify();
        assertTrue(verification.isVerified(), "signature vérifiée : "
                + verification.getErrors());
        assertTrue(verification.isVerifiedUsingV1Scheme(), "schéma v1 vérifié : "
                + verification.getErrors());
        assertTrue(verification.isVerifiedUsingV2Scheme(), "schéma v2 vérifié : "
                + verification.getErrors());

        // Les sources R ont bien été générées et compilées.
        assertTrue(Files.isRegularFile(root.resolve(
                "app/build/generated/r/debug/demo/app/R.java")));
        assertTrue(Files.isRegularFile(root.resolve(
                "app/build/classes/java/main/demo/app/MainActivity.class")));

        // Second build : tout à jour.
        Recorder second = new Recorder();
        assertTrue(execute(root, second).success());
        assertTrue(second.tasks(jo.forge.api.BuildEvent.TaskState.UP_TO_DATE).size()
                        >= second.tasks(jo.forge.api.BuildEvent.TaskState.STARTED).size()
                        + 4,
                "au second passage, tout est à jour : "
                        + second.tasks(jo.forge.api.BuildEvent.TaskState.UP_TO_DATE)
                        + " vs relancées "
                        + second.tasks(jo.forge.api.BuildEvent.TaskState.STARTED));

        // Une SOURCE modifiée : les ressources restent à jour, la chaîne aval relance.
        Projects.file(root, "app/src/main/java/demo/app/MainActivity.java", """
                package demo.app;

                import android.app.Activity;
                import android.os.Bundle;
                import android.widget.TextView;
                import demo.core.Salutations;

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
        Recorder afterSource = new Recorder();
        assertTrue(execute(root, afterSource).success());
        assertTrue(afterSource.tasks(jo.forge.api.BuildEvent.TaskState.UP_TO_DATE)
                        .contains("app:processDebugResources"),
                "les ressources restent à jour quand seule une source change : "
                        + afterSource.tasks(jo.forge.api.BuildEvent.TaskState.STARTED));
        assertTrue(afterSource.tasks(jo.forge.api.BuildEvent.TaskState.STARTED)
                        .contains("app:compileDebugJavaWithJavac"));

        // Une RESSOURCE modifiée : la chaîne aval relance, les sources ne relancent
        // que la compilation (R régénéré).
        Projects.file(root, "app/src/main/res/values/strings.xml", """
                <?xml version="1.0" encoding="utf-8"?>
                <resources>
                    <string name="app_name">Démo Forge (modifiée)</string>
                </resources>
                """);
        Recorder afterResource = new Recorder();
        assertTrue(execute(root, afterResource).success());
        assertTrue(afterResource.tasks(jo.forge.api.BuildEvent.TaskState.STARTED)
                        .contains("app:processDebugResources"),
                "les ressources relancent après modification : "
                        + afterResource.tasks(jo.forge.api.BuildEvent.TaskState.STARTED));
    }

    /**
     * v0.4.8 (rapport atelier : aapt2 refusait le manifeste fusionné,
     * {@code <manifest> must have a 'package' attribute}) : un projet
     * MODERNE — namespace dans le modèle, AUCUN attribut package dans le
     * manifeste, la notation AGP 8 — doit construire jusqu'à l'APK signé :
     * le fusionneur injecte l'identifiant effectif, aapt2 lie.
     */
    @Test
    void modernProjectWithoutPackageAttributeBuildsToTheApk() throws Exception {
        Path root = temporary.resolve("projet-sans-package");
        projectAndroid(root);
        // Le manifeste moderne : PAS d'attribut package (il vit dans le
        // namespace du script de build — la voie du gabarit de l'atelier).
        Projects.file(root, "app/src/main/AndroidManifest.xml", """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android">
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

        Recorder log = new Recorder();
        TaskExecutor.BuildResult result = execute(root, log);
        assertTrue(result.success(), "le projet moderne (sans package au manifeste)"
                + " doit réussir : " + log.errors + log.diagnostics
                + " journal=" + log.allLines + " échec=" + result.failedTask());

        // Le manifeste fusionné porte l'identifiant injecté (le namespace).
        Path merged = root.resolve("app/build/intermediates/merged-manifest/debug/AndroidManifest.xml");
        assertTrue(Files.isRegularFile(merged), "le manifeste fusionné existe : " + merged);
        assertTrue(Files.readString(merged).contains("package=\"demo.app\""),
                "l'identifiant effectif est injecté : " + Files.readString(merged));

        // L'APK signé existe : aapt2 a LIÉ ce manifeste (sans l'injection, il
        // refusait : <manifest> must have a 'package' attribute).
        Path apk = root.resolve("app/build/outputs/apk/debug/app-debug.apk");
        assertTrue(Files.isRegularFile(apk), "l'APK signé doit exister : " + apk);
    }

    @Test
    void stringKotlinUpToTheApkSigned() throws Exception {
        Assumptions.assumeTrue(
                jo.forge.engine.pipeline.java.KotlinCompiler.available(),
                "kotlin-compiler-embeddable requis sur le classpath de test");
        Path root = temporary.resolve("projet-kotlin");
        projectAndroid(root);
        // Le module app passe en KOTLIN : l'activité en Kotlin (elle référence
        // le R.java généré — compilation jointe — et un utilitaire Kotlin), une
        // classe Java du module l'appelle (mixte, comme sur l'appareil).
        Projects.file(root, "forge.json", """
                { "modelVersion": 1,
                  "repositories": [],
                  "modules": [
                    { "name": "core", "type": "java-library" },
                    { "name": "app", "type": "application", "language": "kotlin",
                      "dependencies": [ { "project": "core", "scope": "api" } ],
                      "android": { "manifest": "src/main/AndroidManifest.xml",
                                   "res": ["src/main/res"],
                                   "minSdk": 28, "targetSdk": 34,
                                   "namespace": "demo.app" } }
                  ] }
                """);
        java.nio.file.Files.delete(root.resolve(
                "app/src/main/java/demo/app/MainActivity.java"));
        Projects.file(root, "app/src/main/kotlin/demo/app/Outils.kt", """
                package demo.app

                object Outils {
                    fun légende(salutation: String, nom: String): String =
                            "${salutation} $nom"
                }
                """);
        Projects.file(root, "app/src/main/kotlin/demo/app/MainActivity.kt", """
                package demo.app

                import android.app.Activity
                import android.os.Bundle
                import android.widget.TextView
                import demo.core.Salutations

                class MainActivity : Activity() {
                    override fun onCreate(etat: Bundle?) {
                        super.onCreate(etat)
                        val texte = TextView(this)
                        texte.text = Outils.légende(Salutations.app(),
                                getString(R.string.app_name))
                        setContentView(texte)
                    }
                }
                """);
        Projects.file(root, "app/src/main/java/demo/app/Vérificateur.java", """
                package demo.app;

                /** Java du module KOTLIN : compile CONTRE les classes Kotlin. */
                public final class Vérificateur {
                    private Vérificateur() { }

                    public static String légende() {
                        return Outils.INSTANCE.légende("Salut", "Forge");
                    }
                }
                """);

        Recorder log = new Recorder();
        TaskExecutor.BuildResult result = execute(root, log);
        assertTrue(result.success(), "le build Android KOTLIN complet doit "
                + "réussir : " + log.errors + log.diagnostics
                + " états=" + log.states + " journal=" + log.allLines
                + " échec=" + result.failedTask());

        // L'APK signé existe ET sa signature est vérifiée (v1+v2, comme la
        // chaîne Java) ; les classes des DEUX langages sont émises.
        Path apk = root.resolve("app/build/outputs/apk/debug/app-debug.apk");
        assertTrue(Files.isRegularFile(apk), "l'APK signé doit exister : " + apk);
        ApkVerifier.Result verification = new ApkVerifier.Builder(apk.toFile())
                .setMinCheckedPlatformVersion(1)
                .build().verify();
        assertTrue(verification.isVerified(), "signature vérifiée : "
                + verification.getErrors());
        // D9 : les langages vivent dans des répertoires DISTINCTS.
        assertTrue(Files.isRegularFile(root.resolve(
                        "app/build/classes/kotlin/main/demo/app/MainActivity.class")),
                "la classe Kotlin de l'activité est émise");
        assertTrue(Files.isRegularFile(root.resolve(
                        "app/build/classes/kotlin/main/demo/app/Outils.class")),
                "l'objet Kotlin est émis");
        assertTrue(Files.isRegularFile(root.resolve(
                        "app/build/classes/java/main/demo/app/Vérificateur.class")),
                "la classe Java du module Kotlin est émise (par ECJ)");

        // Ordre : compileKotlin suit processResources (R joint) et précède
        // compileJava.
        assertTrue(log.tasks(jo.forge.api.BuildEvent.TaskState.SUCCEEDED)
                        .containsAll(List.of("app:processDebugResources",
                                "app:compileDebugKotlin",
                                "app:compileDebugJavaWithJavac")),
                "la chaîne complète est passée : " + log.states);
    }

    @Test
    void diagnosticOfResourceLocalizedGoes() throws Exception {
        Path root = temporary.resolve("projet-fautif");
        projectAndroid(root);
        // Sabotage : attribut inconnu dans le layout.
        Projects.file(root, "app/src/main/res/layout/main.xml", """
                <?xml version="1.0" encoding="utf-8"?>
                <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                        android:layout_width="match_parent"
                        android:layout_height="match_parent"
                        android:orientation="vertical">
                    <TextView
                            android:layout_width="wrap_content"
                            android:layout_height="wrap_content"
                            android:fontFamilee="sans-serif"/>
                </LinearLayout>
                """);

        Recorder log = new Recorder();
        TaskExecutor.BuildResult failure = execute(root, log);
        assertTrue(!failure.success(), "le build doit échouer sur la ressource fautive");
        assertEquals("app:processDebugResources", failure.failedTask());
        assertTrue(log.diagnostics.stream().anyMatch(of ->
                        of.severity() == jo.forge.api.BuildEvent.Severity.ERROR
                                && of.tool().equals("aapt2")
                                && of.file().contains("main.xml")
                                && of.line() > 0),
                "un diagnostic aapt2 localisé doit remonter : " + log.diagnostics);
    }

    private TaskExecutor.BuildResult execute(Path root, Recorder log)
            throws IOException {
        ForgeModel model = ModelCodec.read(root);
        List<Task> tasks = jo.forge.engine.pipeline.java.JavaPipeline.tasksFor(
                model, root, false, "x86_64");
        // Chantier 7 : le chemin du serveur — la demande vide reste le graphe
        // debug (la chaîne release ne s'exécute que demandée).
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

    /** Enregistreur d'événements pour les assertions — collections CONCURRENTES : le
     * puits est appelé depuis les threads du pool (des collections partagées non
     * synchronisées perdent des événements sous charge — flocon constaté en CI). */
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

        List<String> tasks(jo.forge.api.BuildEvent.TaskState state) {
            return states.getOrDefault(state, List.of());
        }

        @Override
        public String buildId() {
            return "test-android";
        }

        @Override
        public void taskState(jo.forge.api.BuildEvent.TaskStateEvent event) {
            states.computeIfAbsent(event.state(),
                            k -> new java.util.concurrent.CopyOnWriteArrayList<>())
                    .add(event.taskName());
        }

        @Override
        public void log(jo.forge.api.BuildEvent.LogEvent.LogLevel level, String message) {
            allLines.add(level + " " + message);
            if (level == jo.forge.api.BuildEvent.LogEvent.LogLevel.ERROR) {
                errors.append(message).append('\n');
            }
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
