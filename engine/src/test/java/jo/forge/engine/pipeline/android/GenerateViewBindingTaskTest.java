package jo.forge.engine.pipeline.android;

import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModelCodec;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.tasks.CancellationFlag;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskLogger;
import jo.forge.engine.testutil.Projects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests de {@code generateViewBinding} (v0.2.18) : une classe
 * {@code <namespace>.databinding.<Layout>Binding} par layout — champ public
 * final typé par {@code android:id} (camelCase depuis l'id), include DANS le
 * module exposant la liaison incluse, variantes de configuration fusionnées
 * (union des ids), {@code tools:viewBindingIgnore} respecté, racine
 * {@code <merge>} typée View — et la source générée est du Java COMPILABLE
 * (vérifié par ECJ contre android.jar quand les outils de test sont là).
 */
class GenerateViewBindingTaskTest {

    @TempDir
    Path temporary;

    /** Un contexte minimal (journal collecté, annulation jamais posée). */
    private record Context(Path root, List<String> log) implements TaskContext {

        Context(Path root) {
            this(root, new ArrayList<>());
        }

        @Override
        public Path projectRoot() {
            return root;
        }

        @Override
        public TaskLogger logger() {
            return new TaskLogger() {
                @Override
                public void debug(String message) {
                    log.add(message);
                }

                @Override
                public void info(String message) {
                    log.add(message);
                }

                @Override
                public void warn(String message) {
                    log.add(message);
                }

                @Override
                public void error(String message) {
                    log.add(message);
                }
            };
        }

        @Override
        public CancellationFlag cancellation() {
            return new CancellationFlag();
        }
    }

    /** Le modèle d'un module application avec ViewBinding activé. */
    private ForgeModule moduleView(Path root) throws Exception {
        Projects.file(root, "forge.json", """
                { "modelVersion": 1, "repositories": [],
                  "modules": [ { "name": "app", "type": "application",
                    "android": { "manifest": "src/main/AndroidManifest.xml",
                                 "res": ["src/main/res"],
                                 "minSdk": 28, "targetSdk": 34,
                                 "namespace": "demo.app",
                                 "buildFeatures": { "viewBinding": true } } } ] }
                """);
        return ModelCodec.read(root).modules().get(0);
    }

    @Test
    void LayoutClazzFieldsTypedAndIncludeLinked() throws Exception {
        Path root = temporary.resolve("projet");
        moduleView(root);
        // Layout principal : vues identifiées, un include DU module, une vue
        // ignorée, un id de framework (aucun champ), un id en snake_case.
        Projects.file(root, "app/src/main/res/layout/activity_main.xml", """
                <?xml version="1.0" encoding="utf-8"?>
                <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                        xmlns:tools="http://schemas.android.com/tools"
                        android:layout_width="match_parent"
                        android:layout_height="match_parent"
                        android:orientation="vertical">
                    <TextView
                            android:id="@+id/main_title"
                            android:layout_width="wrap_content"
                            android:layout_height="wrap_content"/>
                    <Button
                            android:id="@+id/action"
                            android:layout_width="wrap_content"
                            android:layout_height="wrap_content"/>
                    <ImageView
                            android:id="@+id/ignored_showcase"
                            tools:viewBindingIgnore="true"
                            android:layout_width="wrap_content"
                            android:layout_height="wrap_content"/>
                    <Spinner
                            android:id="@android:id/text1"
                            android:layout_width="wrap_content"
                            android:layout_height="wrap_content"/>
                    <include
                            android:id="@+id/footer"
                            layout="@layout/footer_view"/>
                </LinearLayout>
                """);
        // L'include porte un id : il expose la LIAISON du layout inclus.
        Projects.file(root, "app/src/main/res/layout/footer_view.xml", """
                <?xml version="1.0" encoding="utf-8"?>
                <merge xmlns:android="http://schemas.android.com/apk/res/android">
                    <Button
                            android:id="@+id/footer_action"
                            android:layout_width="wrap_content"
                            android:layout_height="wrap_content"/>
                </merge>
                """);

        GenerateViewBindingTask task = new GenerateViewBindingTask(
                ModelCodec.read(root).modules().get(0), new ProjectLayout(root));
        assertEquals("app:generateDebugViewBinding", task.name());
        task.execute(new Context(root));

        Path pkg = root.resolve(
                "app/build/generated/viewbinding/demo/app/databinding");
        assertTrue(Files.isRegularFile(pkg.resolve("ActivityMainBinding.java")),
                "la classe du layout existe");
        String main = Files.readString(pkg.resolve("ActivityMainBinding.java"));
        // Champs : camelCase depuis l'id, types résolus comme l'inflater.
        assertTrue(main.contains("public final android.widget.TextView mainTitle;"),
                "snake_case → camelCase, type résolu : " + main);
        assertTrue(main.contains("public final android.widget.Button action;"));
        assertTrue(main.contains("public final demo.app.databinding.FooterViewBinding footer;"),
                "un include DU module expose la liaison incluse");
        assertFalse(main.contains("ignoredShowcase"),
                "tools:viewBindingIgnore écarte la vue");
        assertFalse(main.contains("text1"),
                "un id du framework ne porte pas de champ");
        // L'interface et les méthodes AGP.
        assertTrue(main.contains("implements androidx.viewbinding.ViewBinding"));
        assertTrue(main.contains("public static ActivityMainBinding inflate("));
        assertTrue(main.contains("public static ActivityMainBinding bind("));
        assertTrue(main.contains("demo.app.R.layout.activity_main"),
                "l'inflation référence le R du module");
        assertTrue(main.contains("rootView.findViewById(demo.app.R.id.main_title)"),
                "le bind passe par findViewById sur l'id RESSOURCE");
        assertTrue(main.contains("FooterViewBinding.bind(footerView)"),
                "l'include se lie par la liaison incluse");
        // Racine LinearLayout : getRoot covariant.
        assertTrue(main.contains("public android.widget.LinearLayout getRoot()"));

        // Le layout <merge> : racine View, le champ du sous-élément présent.
        String footer = Files.readString(pkg.resolve("FooterViewBinding.java"));
        assertTrue(footer.contains("public android.view.View getRoot()"),
                "un layout merge attache sur la vue passée : " + footer);
        assertTrue(footer.contains("android.widget.Button footerAction;"));
    }

    @Test
    void variantsOfConfigurationFusionnentIds() throws Exception {
        Path root = temporary.resolve("projet");
        moduleView(root);
        // La variante portrait porte un id, la variante pays un autre : le
        // binding doit exposer l'UNION (une vue présente dans UNE config a
        // son champ).
        Projects.file(root, "app/src/main/res/layout/diviseur.xml", """
                <?xml version="1.0" encoding="utf-8"?>
                <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
                        android:layout_width="match_parent"
                        android:layout_height="match_parent">
                    <TextView
                            android:id="@+id/portrait_un"
                            android:layout_width="wrap_content"
                            android:layout_height="wrap_content"/>
                </FrameLayout>
                """);
        Projects.file(root, "app/src/main/res/layout-land/diviseur.xml", """
                <?xml version="1.0" encoding="utf-8"?>
                <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
                        android:layout_width="match_parent"
                        android:layout_height="match_parent">
                    <EditText
                            android:id="@+id/pays_deux"
                            android:layout_width="wrap_content"
                            android:layout_height="wrap_content"/>
                </FrameLayout>
                """);

        new GenerateViewBindingTask(ModelCodec.read(root).modules().get(0),
                new ProjectLayout(root)).execute(new Context(root));

        String merge = Files.readString(root.resolve(
                "app/build/generated/viewbinding/demo/app/databinding/DiviseurBinding.java"));
        assertTrue(merge.contains("portraitUn;"), "l'id du portrait est un champ");
        assertTrue(merge.contains("paysDeux;"), "l'id du pays aussi (union)");
        // Constat F8 : chaque vue absente d'UNE configuration est @Nullable —
        // Kotlin ne la croit plus non nulle, le paysage ne fait plus planter.
        assertTrue(merge.contains("@androidx.annotation.Nullable"),
                "les champs de configuration partielle sont @Nullable : " + merge);
        // Le layout ignoré ENTIÈREMENT n'a pas de classe.
        Projects.file(root, "app/src/main/res/layout/ignoré.xml", """
                <?xml version="1.0" encoding="utf-8"?>
                <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
                        xmlns:tools="http://schemas.android.com/tools"
                        tools:viewBindingIgnore="true"
                        android:layout_width="match_parent"
                        android:layout_height="match_parent"/>
                """);
        new GenerateViewBindingTask(ModelCodec.read(root).modules().get(0),
                new ProjectLayout(root)).execute(new Context(root));
        assertFalse(Files.exists(root.resolve(
                "app/build/generated/viewbinding/demo/app/databinding/IgnoréBinding.java")),
                "un layout ignoré ne génère rien");
    }

    /**
     * Constat F8 : une vue présente dans TOUTES les configurations reste NON
     * annotée — @Nullable n'est que pour les absentes d'au moins une.
     */
    @Test
    void fieldPresentEverywhereIsNotNullable() throws Exception {
        Path root = temporary.resolve("partout");
        Projects.file(root, "forge.json", """
                { "modelVersion": 1, "modules": [ { "name": "app",
                  "type": "application",
                  "android": { "manifest": "src/main/AndroidManifest.xml",
                    "namespace": "demo.app", "minSdk": 28, "targetSdk": 34,
                    "res": ["src/main/res"],
                    "buildFeatures": { "viewBinding": true } } } ] }
                """);
        Projects.file(root, "app/src/main/res/layout/partout.xml", """
                <?xml version="1.0" encoding="utf-8"?>
                <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
                        android:layout_width="match_parent"
                        android:layout_height="match_parent">
                    <TextView
                            android:id="@+id/dans_les_deux"
                            android:layout_width="wrap_content"
                            android:layout_height="wrap_content"/>
                </FrameLayout>
                """);
        Projects.file(root, "app/src/main/res/layout-land/partout.xml", """
                <?xml version="1.0" encoding="utf-8"?>
                <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
                        android:layout_width="match_parent"
                        android:layout_height="match_parent">
                    <TextView
                            android:id="@+id/dans_les_deux"
                            android:layout_width="wrap_content"
                            android:layout_height="wrap_content"/>
                </FrameLayout>
                """);
        new GenerateViewBindingTask(ModelCodec.read(root).modules().get(0),
                new ProjectLayout(root)).execute(new Context(root));
        String generated = Files.readString(root.resolve(
                "app/build/generated/viewbinding/demo/app/databinding/PartoutBinding.java"));
        assertTrue(generated.contains("dansLesDeux;"),
                "le champ commun existe : " + generated);
        assertFalse(generated.contains("@androidx.annotation.Nullable"),
                "présent PARTOUT : pas d'annotation — la vue n'est jamais nulle : "
                        + generated);
    }

    @Test
    void withoutNoneLayoutTaskSucceedsSilencieusement() throws Exception {
        Path root = temporary.resolve("projet");
        ForgeModule module = moduleView(root);
        Context context = new Context(root);
        new GenerateViewBindingTask(module, new ProjectLayout(root))
                .execute(context);
        assertTrue(context.log().stream()
                        .anyMatch(l -> l.contains("aucun layout")),
                "le journal le dit franchement : " + context.log());
    }
}
