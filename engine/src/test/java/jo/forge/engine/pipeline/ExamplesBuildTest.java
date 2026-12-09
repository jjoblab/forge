package jo.forge.engine.pipeline;

import jo.forge.api.BuildEvent;
import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ProjectModelLoader;
import jo.forge.engine.pipeline.java.JavaPipeline;
import jo.forge.engine.state.FingerprintStore;
import jo.forge.engine.tasks.CancellationFlag;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.testutil.AndroidTestTools;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Construction de CHAQUE exemple du dépôt, de bout en bout, sur la JVM — la
 * validation de bureau de ce que l'appareil va construire (v0.4.2).
 *
 * <p>Constat fondateur : les exemples {@code application-kotlin} et
 * {@code kotlin-simple} du dépôt étaient cassés par le renommage v0.4.0
 * (identifiants mi-français mi-anglais, références non résolues) et RIEN ne le
 * voyait — le test de parité ne lit que le MODÈLE, jamais les SOURCES. Le
 * rapport d'appareil du 2026-12-03 l'a montré : trois erreurs
 * « Unresolved reference » sur {@code MainActivity.kt}. Ce test COMPILE donc
 * les sources réelles de chaque exemple, avec les VRAIS dépôts Maven (comme
 * {@code TestTaskTest} — la CI a le réseau) ; les outils Android (aapt2 du
 * jar Maven de test, android.jar réel) viennent de
 * {@link AndroidTestTools} : absents, le test exemple concerné est ignoré
 * (la CI les a, la machine de développement les télécharge une fois).</p>
 *
 * <p>Ce que chaque exemple prouve, au-delà de « ça compile » :</p>
 * <ul>
 *   <li>{@code multi-modules-java} : modules Java purs, ressources, portée
 *       {@code api} ;</li>
 *   <li>{@code kotlin-simple} : Kotlin+Java mélangés DANS un module (le Java
 *       compile contre les classes Kotlin) ;</li>
 *   <li>{@code kotlin-dsl} : scripts {@code .kts}, catalogue de versions, et
 *       un VRAI test JUnit 5 exécuté par {@code <module>:test} ;</li>
 *   <li>{@code application-kotlin} : le scénario du rapport d'appareil —
 *       application Android Kotlin, compilation JOINTE (R.java + Java du
 *       module), référence croisée vers un module Java, jusqu'à l'APK signé ;</li>
 *   <li>{@code application-bibliotheque} : bibliothèque
 *       {@code android-library} Kotlin consommée par une application Java, et
 *       la fermeture RUNTIME des frères (la stdlib de la bibliothèque doit
 *       rejoindre le DEX de l'application — parité Gradle, v0.4.2).</li>
 * </ul>
 */
class ExamplesBuildTest {

    /** Racine du dépôt (le test tourne depuis le module engine). */
    private static final Path ROOT_REPOSITORY = Path.of("..");

    @TempDir
    Path temporary;

    private static Path aapt2;
    private static Path androidJar;

    @BeforeAll
    static void tools() throws IOException {
        // aapt2 et android.jar ne servent que les exemples Android ; les
        // exemples JVM ci-dessous n'en ont pas besoin.
        aapt2 = AndroidTestTools.extractAapt2();
        androidJar = AndroidTestTools.androidJar();
    }

    /**
     * multi-modules-java : deux bibliothèques Java, ressources, portée api —
     * aucun outil Android requis, aucune dépendance Maven (aucun réseau).
     */
    @Test
    @Timeout(120)
    void multiModulesJavaBuildsUpToTheJars() throws Exception {
        TaskExecutor.BuildResult result = build("multi-modules-java");

        assertTrue(result.success(), "l'exemple multi-modules-java construit : "
                + result.failedTask());
        assertTrue(Files.isRegularFile(root("multi-modules-java")
                        .resolve("core/build/libs/core.jar")),
                "le jar du module core existe");
        assertTrue(Files.isRegularFile(root("multi-modules-java")
                        .resolve("app/build/classes/java/main/demo/app/App.class")),
                "les classes de l'exemple sont compilées");
    }

    /**
     * kotlin-simple : module Kotlin et Java mélangés — compileKotlin puis
     * compileJava CONTRE les classes Kotlin (stdub résolue par Maven).
     */
    @Test
    @Timeout(180)
    void kotlinSimpleBuildsMixedKotlinJava() throws Exception {
        TaskExecutor.BuildResult result = build("kotlin-simple");

        assertTrue(result.success(), "l'exemple kotlin-simple construit : "
                + result.failedTask());
        // D9 : les classes des deux langages vivent dans des répertoires distincts.
        Path classesKotlin = root("kotlin-simple")
                .resolve("kalc/build/classes/kotlin/main");
        Path classesJava = root("kotlin-simple")
                .resolve("kalc/build/classes/java/main");
        assertTrue(Files.isRegularFile(classesKotlin.resolve("demo/Computations.class")),
                "l'objet Kotlin est compilé : " + classesKotlin);
        assertTrue(Files.isRegularFile(classesJava.resolve("demo/Main.class")),
                "le Java du module compile contre les classes Kotlin : "
                        + classesJava);
    }

    /**
     * kotlin-dsl : scripts Kotlin DSL, catalogue de versions, et le VRAI test
     * Jupiter du source set de test exécuté par la tâche <module>:test.
     */
    @Test
    @Timeout(180)
    void kotlinDslBuildsAndRunsTheTests() throws Exception {
        Recorder events = new Recorder();
        TaskExecutor.BuildResult result = build("kotlin-dsl", events);

        assertTrue(result.success(), "l'exemple kotlin-dsl construit : "
                + result.failedTask() + " journal=" + events.allLines
                + " PILE=" + events.stacks);
        assertTrue(events.succeeded("core:test"),
                "la tâche core:test a exécuté les tests : " + events.states
                        + " PILE=" + events.stacks);
        assertTrue(events.allLines.stream()
                        .anyMatch(line -> line.contains("2 tests exécutés")),
                "les deux tests Jupiter ont tourné : " + events.allLines);
    }

    /**
     * application-android : application Java avec génération de code (BuildConfig
     * + ViewBinding, runtime ViewBinding auto-ajouté par le moteur depuis Google
     * Maven) — jusqu'à l'APK signé. L'exemple avait été cassé par le renommage
     * v0.4.0 (EXEMPLE_URL mi-français) et RIEN ne le voyait : le test réseau
     * opt-in affirmait « success » d'un harnais dont lastFailure() rendait
     * toujours null. Depuis v0.4.2, l'exemple se construit en CI (réseau réel,
     * comme TestTaskTest) et l'harnais est honnête.
     */
    @Test
    @Timeout(300)
    void applicationAndroidBuildsUpToTheApk() throws Exception {
        assumeAndroidTools();
        TaskExecutor.BuildResult result = build("application-android");

        assertTrue(result.success(), "l'exemple application-android construit "
                + "jusqu'à l'APK : " + result.failedTask());
        Path classes = root("application-android").resolve("app/build/classes/java/main");
        assertTrue(Files.isRegularFile(classes.resolve(
                        "demo/app/databinding/MainBinding.class")),
                "la liaison de l'exemple est générée ET compilée");
        assertTrue(Files.isRegularFile(classes.resolve("demo/app/BuildConfig.class")),
                "le BuildConfig de l'exemple est généré ET compilé");
        assertTrue(Files.isRegularFile(root("application-android")
                        .resolve("app/build/outputs/apk/debug/app-debug.apk")),
                "l'APK signé de l'exemple existe");
    }

    /**
     * application-kotlin : LE scénario du rapport d'appareil du 2026-12-03 —
     * application Android Kotlin avec compilation jointe (R.java + Java du
     * module parsés par kotlinc), référence croisée vers le module Java
     * « core », jusqu'à l'APK signé.
     */
    @Test
    @Timeout(300)
    void applicationKotlinBuildsUpToTheApk() throws Exception {
        assumeAndroidTools();
        TaskExecutor.BuildResult result = build("application-kotlin");

        assertTrue(result.success(), "l'exemple application-kotlin construit "
                + "jusqu'à l'APK (le scénario du rapport d'appareil) : "
                + result.failedTask());
        Path classesKotlin = root("application-kotlin")
                .resolve("app/build/classes/kotlin/main");
        Path classesJava = root("application-kotlin")
                .resolve("app/build/classes/java/main");
        assertTrue(Files.isRegularFile(classesKotlin.resolve("demo/app/MainActivity.class")),
                "l'activité Kotlin est compilée (compilation jointe) : "
                        + classesKotlin);
        assertTrue(Files.isRegularFile(classesJava.resolve("demo/app/Verifier.class")),
                "le Java du module Kotlin est compilé : " + classesJava);
        assertTrue(Files.isRegularFile(root("application-kotlin")
                        .resolve("app/build/outputs/apk/debug/app-debug.apk")),
                "l'APK signé de l'exemple existe");
    }

    /**
     * application-bibliotheque : bibliothèque android-library KOTLIN consommée
     * par une application JAVA — et la fermeture RUNTIME des frères : la
     * stdlib Kotlin de la bibliothèque (déclarée implementation, donc non
     * exportée à la compilation) doit rejoindre le DEX de l'application, comme
     * Gradle (v0.4.2). Sans elle, l'APK s'installait et s'écroulait à la
     * première classe Kotlin chargée.
     */
    @Test
    @Timeout(300)
    void applicationLibraryBuildsLibraryAndApkWithRuntimeClosure() throws Exception {
        assumeAndroidTools();
        Recorder events = new Recorder();
        TaskExecutor.BuildResult result = build("application-bibliotheque", events);

        assertTrue(result.success(), "l'exemple application-bibliotheque "
                + "construit : " + result.failedTask() + " journal=" + events.allLines
                + " pile=" + events.stacks);
        // D9 : l'objet Kotlin vit dans classes/kotlin/main ; le BuildConfig
        // GÉNÉRÉ (Java) dans classes/java/main.
        Path classesUiKotlin = root("application-bibliotheque")
                .resolve("ui/build/classes/kotlin/main");
        Path classesUiJava = root("application-bibliotheque")
                .resolve("ui/build/classes/java/main");
        assertTrue(Files.isRegularFile(classesUiKotlin.resolve("demo/ui/UiTools.class")),
                "l'objet Kotlin de la bibliothèque est compilé : "
                        + classesUiKotlin);
        assertTrue(Files.isRegularFile(classesUiJava.resolve("demo/ui/BuildConfig.class")),
                "le BuildConfig de la bibliothèque (LIBRARY_PACKAGE_NAME + champ"
                        + " personnalisé) est généré ET compilé");
        Path apk = root("application-bibliotheque")
                .resolve("app/build/outputs/apk/debug/app-debug.apk");
        assertTrue(Files.isRegularFile(apk), "l'APK signé de l'exemple existe");
        assertTrue(dexContains(apk, "kotlin/jvm/internal/Intrinsics"),
                "la fermeture RUNTIME des frères rejoint le DEX : la stdlib "
                        + "Kotlin de la bibliothèque (implementation) est dexée "
                        + "dans l'APK de l'application — parité Gradle");
    }

    /**
     * application-moderne : LA pile moderne multi-module — app Compose
     * (Kotlin+Java), bibliothèque core Kotlin+Java, base Room JAVA (génération
     * AppDatabase_Impl/UserDao_Impl par annotationProcessor), graphe Dagger JAVA
     * (DaggerAppComponent par annotationProcessor) — jusqu'à l'APK signé. C'est
     * l'épreuve réelle de la v0.4.3 : la génération de code s'exécute à la
     * compilation, sur les DEUX chemins du compilateur (frontal pour la JVM,
     * interne pour android.jar).
     */
    @Test
    @Timeout(600)
    void applicationModerneBuildsTheModernStackUpToTheApk() throws Exception {
        assumeAndroidTools();
        Recorder events = new Recorder();
        TaskExecutor.BuildResult result = build("application-moderne", events);

        assertTrue(result.success(), "l'exemple application-moderne construit la pile"
                + " moderne jusqu'à l'APK : " + result.failedTask()
                + " journal=" + events.allLines + " PILE=" + events.stacks);
        // Room : la génération de code a eu lieu dans le module data.
        Path generatedData = root("application-moderne")
                .resolve("data/build/generated/sources/annotations/demo/data");
        assertTrue(Files.isRegularFile(generatedData.resolve(
                        "AppDatabase_Impl.java")),
                "le processeur Room a généré AppDatabase_Impl : " + generatedData);
        assertTrue(Files.isRegularFile(generatedData.resolve("UserDao_Impl.java")),
                "le processeur Room a généré UserDao_Impl");
        assertTrue(Files.isRegularFile(root("application-moderne")
                        .resolve("data/build/classes/java/main/demo/data/AppDatabase_Impl.class")),
                "le code généré de Room est compilé dans les classes de data");
        // Dagger : le composant généré rejoint les classes de di.
        assertTrue(Files.isRegularFile(root("application-moderne")
                        .resolve("di/build/classes/java/main/demo/di/DaggerAppComponent.class")),
                "le processeur Dagger a généré DaggerAppComponent, compilé dans di");
        Path generatedDi = root("application-moderne")
                .resolve("di/build/generated/sources/annotations/demo/di");
        assertTrue(Files.isRegularFile(generatedDi.resolve(
                        "DaggerAppComponent.java")),
                "la source générée de Dagger reste consultable : " + generatedDi);
        // Le journal du build dit ce que les processeurs ont fait.
        assertTrue(events.allLines.stream().anyMatch(line ->
                        line.contains("processeurs d'annotations (1) : androidx.room:room-compiler")),
                "la tâche data:compileJava annonce son processeur : "
                        + events.allLines);
        assertTrue(events.allLines.stream().anyMatch(line ->
                        line.contains("processeurs d'annotations (1) : com.google.dagger:dagger-compiler")),
                "la tâche di:compileJava annonce son processeur : "
                        + events.allLines);
        // L'APK signé existe.
        Path apk = root("application-moderne")
                .resolve("app/build/outputs/apk/debug/app-debug.apk");
        assertTrue(Files.isRegularFile(apk), "l'APK signé de l'exemple existe");
        assertTrue(dexContains(apk, "demo/data/AppDatabase_Impl"),
                "le code Room généré rejoint le DEX de l'application");
        assertTrue(dexContains(apk, "demo/di/DaggerAppComponent"),
                "le code Dagger généré rejoint le DEX de l'application");
    }

    /**
     * application-serialization (chantier 10) : le plugin compilateur
     * kotlinx.serialization est DÉCLARÉ dans plugins { … } (le comportement du
     * plugin Gradle) — le jar LIVRÉ s'applique par -Xplugin, les sérialiseurs
     * des @Serializable sont GÉNÉRÉS, le VRAI test Jupiter de core prouve
     * l'aller-retour JSON (tâche core:test), et l'application consomme le
     * profil jusqu'à l'APK signé. Le runtime kotlinx-serialization-json reste
     * une dépendance NORMALE du projet, résolue comme les autres.
     */
    @Test
    @Timeout(600)
    void applicationSerializationBuildsGeneratedSerializersUpToTheApk()
            throws Exception {
        assumeAndroidTools();
        Recorder events = new Recorder();
        TaskExecutor.BuildResult result = build("application-serialization", events);

        assertTrue(result.success(), "l'exemple application-serialization"
                + " construit jusqu'à l'APK : " + result.failedTask()
                + " journal=" + events.allLines + " DIAGNOSTICS="
                + events.diagnostics + " PILE=" + events.stacks);
        // Le plugin compilateur DÉCLARÉ est appliqué, et dit.
        assertTrue(events.allLines.stream().anyMatch(line ->
                        line.contains("plugin compilateur")
                                && line.contains("serialization")
                                && line.contains("appliqué")),
                "la tâche app:compileKotlin (ou core:compileKotlin) annonce le"
                        + " plugin déclaré : " + events.allLines);
        // Le sérialiseur GÉNÉRÉ par le plugin existe dans les classes de core.
        assertTrue(Files.isRegularFile(root("application-serialization")
                        .resolve("core/build/classes/kotlin/main/demo/core/"
                                + "Profile$$serializer.class")),
                "le plugin compilateur a généré Profile$$serializer");
        // L'aller-retour JSON du chantier 10 : le VRAI test de core l'exécute.
        assertTrue(events.succeeded("core:test"),
                "la tâche core:test exécute l'aller-retour JSON : "
                        + events.states + " PILE=" + events.stacks);
        // L'application compile le profil et son activité jusqu'à l'APK signé.
        Path apk = root("application-serialization")
                .resolve("app/build/outputs/apk/debug/app-debug.apk");
        assertTrue(Files.isRegularFile(apk), "l'APK signé de l'exemple existe");
        assertTrue(dexContains(apk, "demo/core/Profile"),
                "le profil sérialisable rejoint le DEX de l'application");
        assertTrue(dexContains(apk, "demo/serialization/MainActivity"),
                "l'activité qui encode puis décode rejoint le DEX");
    }

    /**
     * application-parcelize (chantier 10) : le plugin compilateur parcelize
     * est DÉCLARÉ par son ALIAS COURT kotlin-parcelize (l'identifiant complet
     * mène au même plugin, normalisé à l'import) — le jar LIVRÉ s'applique,
     * writeToParcel et CREATOR sont GÉNÉRÉS dans la classe @Parcelize, et le
     * runtime kotlin-parcelize-runtime est ajouté AUTOMATIQUEMENT au classpath
     * de compilation en compileOnly, comme le fait le plugin Gradle (dit en
     * INFO), jusqu'à l'APK signé.
     */
    @Test
    @Timeout(600)
    void applicationParcelizeBuildsGeneratedParcelableUpToTheApk()
            throws Exception {
        assumeAndroidTools();
        Recorder events = new Recorder();
        TaskExecutor.BuildResult result = build("application-parcelize", events);

        assertTrue(result.success(), "l'exemple application-parcelize"
                + " construit jusqu'à l'APK : " + result.failedTask()
                + " journal=" + events.allLines + " DIAGNOSTICS="
                + events.diagnostics + " PILE=" + events.stacks);
        // Le plugin compilateur DÉCLARÉ (alias court normalisé) est appliqué,
        // et le runtime compileOnly est ajouté — les deux dits.
        assertTrue(events.allLines.stream().anyMatch(line ->
                        line.contains("plugin compilateur")
                                && line.contains("parcelize")
                                && line.contains("appliqué")),
                "la tâche app:compileKotlin annonce le plugin déclaré : "
                        + events.allLines);
        assertTrue(events.allLines.stream().anyMatch(line ->
                        line.contains("runtime parcelize")
                                && line.contains("compileOnly")),
                "le runtime parcelize compileOnly est annoncé : "
                        + events.allLines);
        // Les membres GÉNÉRÉS vivent dans la classe : writeToParcel (la
        // méthode) et CREATOR (le champ) sont dans le pool de constantes.
        Path score = root("application-parcelize")
                .resolve("app/build/classes/kotlin/main/demo/parcelize/Score.class");
        assertTrue(Files.isRegularFile(score),
                "la classe @Parcelize est compilée : " + score);
        byte[] bytes = Files.readAllBytes(score);
        assertTrue(new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1)
                        .contains("writeToParcel"),
                "le plugin compilateur a généré writeToParcel");
        assertTrue(new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1)
                        .contains("CREATOR"),
                "le plugin compilateur a généré CREATOR");
        // L'application parcelable jusqu'à l'APK signé.
        Path apk = root("application-parcelize")
                .resolve("app/build/outputs/apk/debug/app-debug.apk");
        assertTrue(Files.isRegularFile(apk), "l'APK signé de l'exemple existe");
        assertTrue(dexContains(apk, "demo/parcelize/Score"),
                "le score parcellable rejoint le DEX de l'application");
    }

    /**
     * kotlin-ksp : LA génération de code KOTLIN (v0.4.4) — la base Room 2.7 en
     * Kotlin vit dans sa bibliothèque Android, sa génération par KSP s'exécute
     * à la tâche db:kspDebugKotlin (nom AGP, D-44 — frontal autonome KSP2,
     * chargé par réflexion) : AppDatabase_Impl.kt et UserDao_Impl.kt sont
     * GÉNÉRÉS sous generated/sources/ksp/kotlin, compilés par
     * db:compileDebugKotlin (compilation jointe), et l'application consomme
     * le tout jusqu'à l'APK signé — le code généré traverse la frontière du
     * module jusqu'au DEX.
     */
    @Test
    @Timeout(600)
    void kotlinKspBuildsUpToTheApk() throws Exception {
        assumeAndroidTools();
        Recorder events = new Recorder();
        TaskExecutor.BuildResult result = build("kotlin-ksp", events);

        assertTrue(result.success(), "l'exemple kotlin-ksp construit jusqu'à"
                + " l'APK : " + result.failedTask()
                + " journal=" + events.allLines + " PILE=" + events.stacks);
        // La tâche de génération a eu lieu et l'a dit.
        assertTrue(events.succeeded("db:kspDebugKotlin"),
                "la tâche db:kspDebugKotlin a exécuté les processeurs : "
                        + events.states + " PILE=" + events.stacks);
        assertTrue(events.allLines.stream().anyMatch(line ->
                        line.contains("Génération KSP (1)")
                                && line.contains("androidx.room:room-compiler")),
                "la tâche db:kspDebugKotlin annonce son processeur : "
                        + events.allLines);
        // Les sources générées vivent sous la racine KSP.
        Path generated = root("kotlin-ksp")
                .resolve("db/build/generated/sources/ksp/kotlin/demo/db");
        assertTrue(Files.isRegularFile(generated.resolve("AppDatabase_Impl.kt")),
                "Room a généré AppDatabase_Impl.kt (KSP) : " + generated);
        assertTrue(Files.isRegularFile(generated.resolve("UserDao_Impl.kt")),
                "Room a généré UserDao_Impl.kt (KSP)");
        // Le généré est compilé comme une source du module.
        assertTrue(Files.isRegularFile(root("kotlin-ksp")
                        .resolve("db/build/classes/kotlin/main/demo/db/AppDatabase_Impl.class")),
                "le code généré par KSP est compilé dans les classes de db");
        // L'application consomme la base, l'APK embarque le généré.
        assertTrue(Files.isRegularFile(root("kotlin-ksp")
                        .resolve("app/build/classes/kotlin/main/demo/app/MainActivity.class")),
                "l'application Kotlin de l'exemple est compilée");
        Path apk = root("kotlin-ksp").resolve("app/build/outputs/apk/debug/app-debug.apk");
        assertTrue(Files.isRegularFile(apk), "l'APK signé de l'exemple existe");
        assertTrue(dexContains(apk, "demo/db/AppDatabase_Impl"),
                "le code généré par KSP rejoint le DEX de l'application");
    }

    /**
     * kotlin-hilt : la réécriture POST-COMPILATION (v0.4.5, D-29) — hilt-
     * compiler tourne à la tâche kspDebugKotlin (nom AGP, D-44 — les bases
     * Hilt_ sont GÉNÉRÉES),
     * puis la tâche rewriteHilt permute les superclasses dans une COPIE de
     * la sortie de compilation : l'activité de bibliothèque, l'application
     * et l'activité principale, jusqu'à l'APK signé — et l'ORIGINAL reste
     * intact, jamais réécrit en place.
     */
    @Test
    @Timeout(900)
    void kotlinHiltRewrittenUpToTheApk() throws Exception {
        assumeAndroidTools();
        Recorder events = new Recorder();
        TaskExecutor.BuildResult result = build("kotlin-hilt", events);

        assertTrue(result.success(), "l'exemple kotlin-hilt construit jusqu'à"
                + " l'APK : " + result.failedTask()
                + " journal=" + events.allLines + " PILE=" + events.stacks);
        // La génération ET la réécriture ont eu lieu, et l'ont dit.
        assertTrue(events.succeeded("app:kspDebugKotlin"),
                "la tâche app:kspDebugKotlin a exécuté hilt-compiler (nom AGP,"
                        + " D-44) : " + events.states);
        assertTrue(events.succeeded("app:hiltJavaCompileDebug"),
                "la tâche app:hiltJavaCompileDebug a permuté les superclasses"
                        + " (nom du plugin Hilt, D-44) : " + events.states
                        + " PILE=" + events.stacks);
        assertTrue(events.succeeded("di:hiltJavaCompileDebug"),
                "la tâche di:hiltJavaCompileDebug a permuté la bibliothèque : "
                        + events.states);
        assertTrue(events.allLines.stream().anyMatch(line ->
                        line.contains("réécriture Hilt de 2 classes")
                                && line.contains("module app")),
                "la tâche app:rewriteHilt annonce ses classes : "
                        + events.allLines);
        // Les bases Hilt_ sont GÉNÉRÉES par le processeur, en source JAVA
        // (hilt code en javapoet même pour un module Kotlin — mesuré).
        Path generated = root("kotlin-hilt")
                .resolve("app/build/generated/sources/ksp/java/demo/app");
        assertTrue(Files.isRegularFile(generated.resolve("Hilt_App.java")),
                "hilt-compiler a généré Hilt_App.java (KSP) : " + generated);
        assertTrue(Files.isRegularFile(generated.resolve("Hilt_MainActivity.java")),
                "hilt-compiler a généré Hilt_MainActivity.java (KSP)");
        // LA PREUVE de la réécriture : la copie porte la superclasse
        // permutée, l'original porte la sienne INTACTE (jamais en place).
        Path copy = root("kotlin-hilt")
                .resolve("app/build/intermediates/hilt/classes/demo/app/App.class");
        Path original = root("kotlin-hilt")
                .resolve("app/build/classes/kotlin/main/demo/app/App.class");
        assertTrue(Files.isRegularFile(copy), "la copie réécrite existe : "
                + copy);
        assertTrue(Files.isRegularFile(original), "l'original existe : "
                + original);
        jo.forge.engine.pipeline.java.SuperclassSwap.ClassInfo read =
                jo.forge.engine.pipeline.java.SuperclassSwap.read(copy);
        assertTrue("demo/app/Hilt_App".equals(read.superclass()),
                "la copie porte la superclasse permutée : " + read);
        assertTrue("android/app/Application".equals(
                        jo.forge.engine.pipeline.java.SuperclassSwap
                                .read(original).superclass()),
                "l'original garde sa superclasse — jamais réécrit en place");
        // La bibliothèque aussi, jusqu'au DEX de l'application.
        Path apk = root("kotlin-hilt").resolve("app/build/outputs/apk/debug/app-debug.apk");
        assertTrue(Files.isRegularFile(apk), "l'APK signé de l'exemple existe");
        assertTrue(dexContains(apk, "demo/app/Hilt_App"),
                "la base Hilt_App générée rejoint le DEX de l'application");
        assertTrue(dexContains(apk, "demo/di/Hilt_LibraryActivity"),
                "la classe de bibliothèque permutée rejoint le DEX"
                        + " (frontière du module, copie collectée)");
    }

    // ---- Harnais ---------------------------------------------------------

    /** Les exemples Android exigent aapt2 + android.jar (ignorés sinon). */
    private static void assumeAndroidTools() {
        Assumptions.assumeTrue(aapt2 != null && androidJar != null,
                "aapt2 ou android.jar indisponible — exemple Android ignoré");
        System.setProperty("forge.aapt2", aapt2.toString());
        System.setProperty("forge.androidJar", androidJar.toString());
    }

    /**
     * Construit un exemple du dépôt : copie vers le temporaire (le build n'y
     * écrit jamais dans le dépôt), lecture du modèle par le chargeur RÉEL
     * (les scripts Gradle sont la source, décision D-24), pipeline, graphe,
     * exécuteur avec empreintes — exactement le chemin du serveur de build.
     */
    private TaskExecutor.BuildResult build(String example) throws Exception {
        return build(example, new Recorder());
    }

    /**
     * Construit un exemple avec le puits d'événements donné (assertions sur
     * les tâches et le journal).
     */
    private TaskExecutor.BuildResult build(String example, Recorder events)
            throws Exception {
        Path root = root(example);
        ForgeModel model = ProjectModelLoader.load(root).model();
        List<Task> tasks = JavaPipeline.tasksFor(model, root, false, "x86_64");
        // Chantier 7 : le chemin du serveur — la cible (demande vide = le
        // graphe debug, la chaîne release ne s'exécute que demandée).
        tasks = LifecycleTasks.target(root, tasks, List.of());
        TaskGraph graph = TaskGraph.of(tasks);
        FingerprintStore store = new FingerprintStore(
                new ProjectLayout(root).stateDir(), root, warning -> { });
        return new TaskExecutor(graph, events, new CancellationFlag(), store, 2,
                root).execute();
    }

    /** Copie un exemple du dépôt vers le temporaire, retourne sa racine. */
    private Path root(String example) throws IOException {
        Path source = ROOT_REPOSITORY.resolve("examples").resolve(example)
                .toAbsolutePath().normalize();
        Assumptions.assumeTrue(Files.isDirectory(source),
                "exemple introuvable : " + source);
        Path root = temporary.resolve(example);
        try (var walk = Files.walk(source)) {
            walk.filter(Files::isRegularFile).forEach(file -> {
                try {
                    Path target = root.resolve(source.relativize(file).toString());
                    Files.createDirectories(target.getParent());
                    // REPLACE_EXISTING : le parcours peut visiter DEUX FOIS un même
                    // fichier (readdir dupliqué d'un système de fichiers superposé,
                    // constaté sur le bac à sable) — recopier le même contenu est
                    // idempotent, échouer ne l'est pas.
                    Files.copy(file, target,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            });
        }
        return root;
    }

    /**
     * Un dex de l'APK contient-il la chaîne donnée ? (Les chaînes du dex sont
     * en MUTF-8, un sur-ensemble d'ASCII : une chaîne de noms de classes
     * Java, pure ASCII, s'y cherche octet à octet.)
     */
    private static boolean dexContains(Path apk, String needle) throws IOException {
        byte[] wanted = needle.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        try (ZipFile zip = new ZipFile(apk.toFile())) {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!entry.getName().endsWith(".dex")) {
                    continue;
                }
                byte[] dex = zip.getInputStream(entry).readAllBytes();
                if (indexOf(dex, wanted) >= 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Recherche naïve d'un tableau d'octets dans un autre. */
    private static int indexOf(byte[] haystack, byte[] needle) {
        next:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue next;
                }
            }
            return i;
        }
        return -1;
    }

    /** Puits d'événements qui enregistre tout (assertions des tests). */
    static final class Recorder implements TaskExecutor.BuildEvents {

        final List<BuildEvent.TaskStateEvent> states = new CopyOnWriteArrayList<>();
        final List<String> allLines = new CopyOnWriteArrayList<>();
        final List<Diagnostic> diagnostics = new CopyOnWriteArrayList<>();
        final List<String> stacks = new CopyOnWriteArrayList<>();
        volatile BuildEvent.BuildFinished end;
        volatile String firstFailure;

        @Override
        public String buildId() {
            return "b-exemples";
        }

        @Override
        public void taskState(BuildEvent.TaskStateEvent event) {
            states.add(event);
        }

        @Override
        public void log(BuildEvent.LogEvent.LogLevel level, String message) {
            allLines.add(level + " " + message);
        }

        @Override
        public void progress(int total, int done) {
        }

        @Override
        public void buildFinished(BuildEvent.BuildFinished finished) {
            this.end = finished;
        }

        @Override
        public String lastFailure() {
            return firstFailure;
        }

        @Override
        public void taskFailed(String taskName) {
            if (firstFailure == null) {
                firstFailure = taskName;
            }
        }

        @Override
        public void diagnostic(Diagnostic diagnostic) {
            diagnostics.add(diagnostic);
        }

        @Override
        public void failureStack(String taskName, List<String> stack) {
            stacks.addAll(stack);
        }

        boolean succeeded(String taskName) {
            return states.stream().anyMatch(event ->
                    event.taskName().equals(taskName)
                            && event.state() == BuildEvent.TaskState.SUCCEEDED);
        }

        /** La fin du build enregistrée (jamais nulle après un build). */
        BuildEvent.BuildFinished end() {
            assertNotNull(end, "le build a fini");
            return end;
        }
    }
}
