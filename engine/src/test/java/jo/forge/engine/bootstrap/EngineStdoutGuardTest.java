package jo.forge.engine.bootstrap;

import jo.forge.api.BuildEvent;
import jo.forge.api.BuildOptions;
import jo.forge.api.BuildRequest;
import jo.forge.client.EngineClient;
import jo.forge.client.JavaVmLauncher;
import jo.forge.client.VmSpec;
import jo.forge.engine.testutil.AndroidTestTools;
import jo.forge.engine.testutil.LocalRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * La GARDE du canal contre le bavardage des outils sur stdout (correctif du
 * chantier 0) : d8 écrit {@code Info: Stripped invalid locals information…}
 * directement sur {@code System.out} quand il dexe des classes Kotlin aux
 * tables locales invalides — kotlinx-coroutines en produit, donc TOUT build
 * Compose. Ces octets au milieu des trames longueur-préfixées corrompaient le
 * canal : le client lisait « Longueur de trame invalide » et le build mourait
 * côté coquille, le moteur continuant seul (mesuré sur application-compose,
 * deux exécutions, même octet d'arrêt).
 *
 * <p>Ce test rejoue la scène EN VRAI : moteur dans une VM séparée (comme la
 * coquille), projet Android dont la dépendance contient ces classes, build
 * complet jusqu'à l'APK. Sans la garde — {@code EngineMain} capture stdout
 * AVANT de le détourner vers stderr — la trame de fin n'arrive jamais.</p>
 *
 * <p>Nécessite le SDK Android (aapt2, android.jar) : absent, le test est
 * IGNORÉ (les tests Android ne tournent pas sans SDK, la CI l'a).</p>
 */
class EngineStdoutGuardTest {

    @TempDir
    Path temporary;

    private LocalRepository depot;

    @BeforeEach
    void demarrerDepot() throws IOException {
        depot = LocalRepository.start();
    }

    @AfterEach
    void arreterDepot() {
        if (depot != null) {
            depot.close();
        }
    }

    /**
     * Le jar kotlinx-coroutines (classes aux tables locales invalides) est
     * publié par le dépôt de test depuis le classpath des tests : le build le
     * RÉSOUT et le DEXE comme en production — c'est lui qui fait écrire d8.
     */
    @Test
    @Timeout(300)
    void unBuildQuiFaitEcrireD8SurStdoutNeCorromptPasLeCanal() throws Exception {
        Assumptions.assumeTrue(AndroidTestTools.available(),
                "le SDK Android est requis (aapt2, android.jar)");

        Path jarCoroutines = jarDeClasse("kotlinx.coroutines.flow.FlowCollector");
        Assumptions.assumeTrue(jarCoroutines != null,
                "kotlinx-coroutines absent du classpath de test");

        jo.forge.engine.deps.Coordinate coordonnee = new jo.forge.engine.deps.Coordinate(
                "org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.7.3");
        depot.publishPom(coordonnee, """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>org.jetbrains.kotlinx</groupId>
                  <artifactId>kotlinx-coroutines-core-jvm</artifactId>
                  <version>1.7.3</version>
                </project>
                """);
        depot.publishJar(coordonnee, Files.readAllBytes(jarCoroutines));

        Path projet = projetAndroid(depot);

        CompletableFuture<BuildEvent.BuildFinished> fin =
                new CompletableFuture<>();
        List<String> echecs = new java.util.concurrent.CopyOnWriteArrayList<>();
        EngineClient client = EngineClient.launch(new JavaVmLauncher(),
                new VmSpec(List.of(System.getProperty("java.class.path")),
                        "jo.forge.engine.bootstrap.EngineMain", 1024, List.of()),
                "test-garde", evenement -> {
                    if (evenement instanceof BuildEvent.BuildFinished termine) {
                        fin.complete(termine);
                    } else if (evenement instanceof BuildEvent.TaskStateEvent etat
                            && etat.state() == BuildEvent.TaskState.FAILED) {
                        echecs.add("tâche échouée : " + etat.taskName());
                    } else if (evenement instanceof BuildEvent.DiagnosticEvent diagnostic
                            && diagnostic.severity() == BuildEvent.Severity.ERROR) {
                        echecs.add(diagnostic.file() + ":" + diagnostic.line() + " — "
                                + diagnostic.message());
                    } else if (evenement instanceof BuildEvent.LogEvent ligne
                            && ligne.level() == BuildEvent.LogEvent.LogLevel.ERROR) {
                        echecs.add("log : " + ligne.message());
                    }
                }, () -> { }, null);
        try {
            client.startBuild(new BuildRequest("garde-" + UUID.randomUUID(),
                    projet.toString(),
                    new BuildOptions(2, false, false, false, 4096, "x86_64",
                            BuildEvent.LogEvent.LogLevel.LIFECYCLE, List.of("assemble"),
                            "fr"))).get(60, TimeUnit.SECONDS);
            BuildEvent.BuildFinished termine = fin.get(240, TimeUnit.SECONDS);
            assertTrue(termine.success(),
                    "le build doit RÉUSSIR : les écritures d8 sur stdout sont"
                            + " détournées vers stderr par EngineMain — message : "
                            + termine.message() + " ; diagnostics : "
                            + String.join(" | ", echecs));
        } finally {
            client.shutdown().get(15, TimeUnit.SECONDS);
            client.kill();
        }
    }

    /**
     * Le projet Android minimal qui déclenche la scène : une dépendance
     * coroutines. Le modèle passe par {@code forge.json} — les dépôts
     * personnalisés ({@code maven { url … }}) sont hors périmètre de l'import
     * statique (D-24), et le test vise la GARDE du canal, pas l'import.
     */
    private Path projetAndroid(LocalRepository depot) throws IOException {
        Path racine = temporary.resolve("projet");
        Files.createDirectories(racine);
        Files.writeString(racine.resolve("forge.json"), """
                { "modelVersion": 1,
                  "repositories": [ "%s" ],
                  "modules": [
                    { "name": "app", "type": "application",
                      "dependencies": [ { "maven": "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.7.3",
                                          "scope": "implementation" } ],
                      "android": { "manifest": "src/main/AndroidManifest.xml",
                                   "res": [ "src/main/res" ],
                                   "minSdk": 28, "targetSdk": 34,
                                   "namespace": "demo.garde" } }
                  ] }
                """.formatted(depot.url()));
        Files.createDirectories(racine.resolve("app/src/main/res/values"));
        Files.writeString(racine.resolve("app/src/main/res/values/strings.xml"), """
                <?xml version="1.0" encoding="utf-8"?>
                <resources>
                    <string name="app_name">Garde</string>
                </resources>
                """);
        Files.writeString(racine.resolve("app/src/main/AndroidManifest.xml"), """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                    <application android:label="@string/app_name">
                        <activity android:name=".Vide" android:exported="true"/>
                    </application>
                </manifest>
                """);
        Files.createDirectories(racine.resolve("app/src/main/java/demo/garde"));
        Files.writeString(racine.resolve("app/src/main/java/demo/garde/Vide.java"), """
                package demo.garde;

                import kotlinx.coroutines.flow.FlowCollector;

                public final class Vide {
                    public static void collecte(FlowCollector<Object> collecteur) {
                    }
                }
                """);
        return racine;
    }

    /** Le jar qui porte une classe (null si introuvable). */
    private static Path jarDeClasse(String nomClasse) {
        try {
            Class<?> classe = Class.forName(nomClasse);
            var location = classe.getProtectionDomain().getCodeSource().getLocation();
            return Path.of(location.toURI());
        } catch (Exception introuvable) {
            return null;
        }
    }
}
