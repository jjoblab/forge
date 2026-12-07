package jo.forge.engine.pipeline.android;

import com.android.apksig.ApkVerifier;
import jo.forge.client.install.InstallPlan;
import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ModelCodec;
import jo.forge.engine.pipeline.LifecycleTasks;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.pipeline.java.JavaPipeline;
import jo.forge.engine.state.FingerprintStore;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.testutil.AndroidTestTools;
import jo.forge.engine.testutil.Projects;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L'INJECTION d'échange à chaud (chantier 9, étape 2, décision D-40) sur la
 * chaîne RÉELLE : un projet Android complet, de vrais outils (aapt2,
 * android.jar, d8, apksig).
 *
 * <p>Les critères :</p>
 * <ul>
 *   <li>l'APK DEBUG porte le dex de la bibliothèque (en FIN de séquence
 *       multidex, définissant {@code jo.forge.swap.ForgeSwapProvider}) et les
 *       QUATRE natives {@code lib/<abi>/libforgeswap.so} NON COMPRESSÉES ;</li>
 *   <li>le manifeste fusionné est DÉBOGABLE et porte le fournisseur
 *       (autorité {@code <paquet>.forgeswap}, non exporté) ;</li>
 *   <li>l'APK reste SIGNÉ et vérifiable ;</li>
 *   <li>la modification d'un CORPS DE MÉTHODE seule rend le verdict DEX
 *       SEULS du plan d'installation (l'étape 2 ne casse pas l'étape 1) ;
 *       le dex de la bibliothèque est RECOPIÉ BRUT (contenu constant) ;</li>
 *   <li>la RELEASE ne porte RIEN de tout cela (jamais de fournisseur
 *       fantôme, jamais de bibliothèque dans une application non
 *       débogable).</li>
 * </ul>
 */
class SwapInjectionTest {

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
        // La ressource d'échange doit être au classpath du test (processResources
        // de :engine l'y pose — la publication jvmOnly seule s'en passe).
        Assumptions.assumeTrue(SwapLibrary.available(),
                "ressource d'échange absente du classpath (moteur construit "
                        + "sans SDK) — test ignoré");
        System.setProperty("forge.aapt2", aapt2.toString());
        System.setProperty("forge.androidJar", androidJar.toString());
    }

    private void projectAndroid(Path root) throws IOException {
        Projects.file(root, "forge.json", """
                { "modelVersion": 1,
                  "repositories": [],
                  "modules": [
                    { "name": "app", "type": "application",
                      "android": { "manifest": "src/main/AndroidManifest.xml",
                                   "res": ["src/main/res"],
                                   "minSdk": 28, "targetSdk": 34,
                                   "namespace": "demo.app" } }
                  ] }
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
                    <string name="app_name">Démo Échange</string>
                </resources>
                """);
        Projects.file(root, "app/src/main/java/demo/app/MainActivity.java", """
                package demo.app;

                import android.app.Activity;
                import android.os.Bundle;
                import android.widget.TextView;

                public final class MainActivity extends Activity {
                    @Override
                    protected void onCreate(Bundle état) {
                        super.onCreate(état);
                        TextView texte = new TextView(this);
                        texte.setText("premier corps");
                        setContentView(texte);
                    }
                }
                """);
    }

    @Test
    void debugApkCarriesTheSwapLibraryAndTheManifestIsArmed() throws Exception {
        Path root = temporary.resolve("projet");
        projectAndroid(root);
        Recorder log = new Recorder();
        assertTrue(execute(root, List.of("assemble"), log).success(),
                "le build debug doit réussir : " + log.errors);

        Path apk = root.resolve("app/build/outputs/apk/debug/app-debug.apk");
        assertTrue(Files.isRegularFile(apk), "l'APK signé doit exister : " + apk);

        // 1. Le manifeste fusionné : DÉBOGABLE + FOURNISSEUR d'échange.
        String manifest = Files.readString(root.resolve(
                        "app/build/intermediates/merged-manifest/debug/"
                                + "AndroidManifest.xml"),
                StandardCharsets.UTF_8);
        assertTrue(manifest.contains("android:debuggable=\"true\""),
                "la variante debug est débogable : " + manifest);
        assertTrue(manifest.contains(
                        "jo.forge.swap.ForgeSwapProvider"),
                "le fournisseur d'échange est déclaré : " + manifest);
        assertTrue(manifest.contains("demo.app.forgeswap"),
                "l'autorité dérive du paquet : " + manifest);

        // 2. L'APK : le dex de la bibliothèque en fin de séquence, les
        //    natives NON COMPRESSÉES (alignées 16 KiB — la règle AGP).
        Map<String, ZipEntry> entries = new TreeMap<>();
        Map<String, List<String>> dexClasses = new TreeMap<>();
        try (ZipFile zip = new ZipFile(apk.toFile())) {
            zip.stream().forEach(entry -> entries.put(entry.getName(), entry));
            for (Map.Entry<String, ZipEntry> entry : entries.entrySet()) {
                if (entry.getKey().matches("classes\\d*\\.dex")) {
                    java.io.ByteArrayOutputStream bytes =
                            new java.io.ByteArrayOutputStream();
                    try (var in = zip.getInputStream(entry.getValue())) {
                        in.transferTo(bytes);
                    }
                    dexClasses.put(entry.getKey(), DexDefinedClasses.read(
                            java.nio.file.Files.write(
                                    temporary.resolve(entry.getKey()),
                                    bytes.toByteArray())));
                }
            }
        }
        String swapDex = null;
        for (Map.Entry<String, List<String>> dex : dexClasses.entrySet()) {
            if (dex.getValue().contains("Ljo/forge/swap/ForgeSwapProvider;")) {
                swapDex = dex.getKey();
            }
        }
        assertNotNull(swapDex, "un dex définit le fournisseur d'échange : "
                + dexClasses);
        assertEquals("classes.dex",
                dexClasses.keySet().stream().sorted().findFirst().orElseThrow(),
                "l'application garde son classes.dex");
        assertTrue(dexClasses.get(swapDex).contains(
                        "Ljo/forge/swap/ForgeSwapServer;"),
                "le serveur d'échange voyage avec le fournisseur");
        for (String abi : SwapLibrary.ABIS) {
            ZipEntry so = entries.get("lib/" + abi + "/libforgeswap.so");
            assertNotNull(so, "la native " + abi + " est embarquée");
            assertEquals(ZipEntry.STORED, so.getMethod(),
                    "la native " + abi + " n'est PAS compressée (alignement 16 KiB)");
        }

        // 3. La signature reste vérifiable (v1 ET v2).
        ApkVerifier.Result verification = new ApkVerifier.Builder(apk.toFile())
                .setMinCheckedPlatformVersion(1).build().verify();
        assertTrue(verification.isVerified(), "signature vérifiée : "
                + verification.getErrors());

        // 4. La modification d'un CORPS SEUL : verdict DEX SEULS du plan
        //    (l'étape 2 ne casse pas l'étape 1), le dex de la bibliothèque
        //    RECOPIÉ BRUT (contenu constant d'un build à l'autre).
        Path indexCurrent = root.resolve(
                "app/build/intermediates/apk/debug/unsigned.apk.index");
        Path indexInstalled = root.resolve(
                "app/build/intermediates/apk/debug/installed.apk.index");
        Files.copy(indexCurrent, indexInstalled,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        String swapShaBefore = shaOfEntry(apk, swapDex);

        Projects.file(root, "app/src/main/java/demo/app/MainActivity.java", """
                package demo.app;

                import android.app.Activity;
                import android.os.Bundle;
                import android.widget.TextView;

                public final class MainActivity extends Activity {
                    @Override
                    protected void onCreate(Bundle état) {
                        super.onCreate(état);
                        TextView texte = new TextView(this);
                        texte.setText("corps modifié — échange à chaud");
                        setContentView(texte);
                    }
                }
                """);
        Recorder second = new Recorder();
        assertTrue(execute(root, List.of("assemble"), second).success(),
                "le second build doit réussir : " + second.errors);

        InstallPlan.Plan plan = InstallPlan.of(indexInstalled, indexCurrent);
        assertEquals(InstallPlan.Kind.DEX_ONLY, plan.kind(),
                "un corps de méthode seul commande la voie rapide : " + plan);
        assertTrue(plan.changedDex().contains("classes.dex"),
                "le dex de l'application a changé : " + plan.changedDex());
        assertFalse(plan.changedDex().contains(swapDex),
                "le dex de la bibliothèque ne change pas : " + plan.changedDex());
        assertEquals(swapShaBefore, shaOfEntry(apk, swapDex),
                "la bibliothèque est recoPIÉE brute (contenu constant)");

        // 5. La RELEASE ne porte RIEN de l'échange.
        Recorder release = new Recorder();
        assertTrue(execute(root, List.of("assembleRelease"), release).success(),
                "le build release doit réussir : " + release.errors);
        Path apkRelease = root.resolve(
                "app/build/outputs/apk/release/app-release.apk");
        assertTrue(Files.isRegularFile(apkRelease),
                "l'APK release doit exister : " + apkRelease);
        String manifestRelease = Files.readString(root.resolve(
                        "app/build/intermediates/merged-manifest/release/"
                                + "AndroidManifest.xml"),
                StandardCharsets.UTF_8);
        assertFalse(manifestRelease.contains("forgeswap"),
                "la release ne porte pas le fournisseur : " + manifestRelease);
        assertFalse(manifestRelease.contains("android:debuggable=\"true\""),
                "la release n'est pas débogable : " + manifestRelease);
        try (ZipFile zip = new ZipFile(apkRelease.toFile())) {
            assertNull(zip.getEntry("lib/arm64-v8a/libforgeswap.so"),
                    "aucune native d'échange en release");
            assertNull(zip.getEntry("classes9.dex"),
                    "aucun dex d'échange en release");
        }
    }

    /** L'empreinte d'une entrée de l'APK (sha256 du contenu non compressé). */
    private static String shaOfEntry(Path apk, String name) throws IOException {
        java.security.MessageDigest sha;
        try {
            sha = java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        try (ZipFile zip = new ZipFile(apk.toFile())) {
            try (var in = zip.getInputStream(zip.getEntry(name))) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    sha.update(buffer, 0, read);
                }
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte one : sha.digest()) {
            hex.append(String.format("%02x", one));
        }
        return hex.toString();
    }

    private TaskExecutor.BuildResult execute(Path root, List<String> requested,
                                             Recorder log) throws IOException {
        ForgeModel model = ModelCodec.read(root);
        List<Task> tasks = JavaPipeline.tasksFor(model, root, false, "x86_64");
        tasks = LifecycleTasks.target(root, tasks, requested);
        TaskGraph graph = TaskGraph.of(tasks);
        ProjectLayout layout = new ProjectLayout(root);
        FingerprintStore store = new FingerprintStore(layout.stateDir(),
                root, warning -> { });
        return new TaskExecutor(graph, log,
                new jo.forge.engine.tasks.CancellationFlag(), store, 2,
                root).execute();
    }

    /** Enregistreur d'événements pour les assertions (collections sûres). */
    private static final class Recorder implements TaskExecutor.BuildEvents {

        final StringBuffer errors = new StringBuffer();
        private final java.util.concurrent.atomic.AtomicReference<String> firstFailure =
                new java.util.concurrent.atomic.AtomicReference<>();

        @Override
        public String buildId() {
            return "test-swap";
        }

        @Override
        public void taskState(jo.forge.api.BuildEvent.TaskStateEvent event) {
        }

        @Override
        public void log(jo.forge.api.BuildEvent.LogEvent.LogLevel level,
                        String message) {
            if (level == jo.forge.api.BuildEvent.LogEvent.LogLevel.ERROR) {
                errors.append(message).append('\n');
            }
        }

        @Override
        public void progress(int total, int done) {
        }

        @Override
        public void diagnostic(jo.forge.engine.diag.Diagnostic diagnostic) {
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
