package jo.forge.app;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Garde du principe D-21/D-25 : face à un moteur qui compose sa console
 * (protocole 4 et plus), la coquille AFFICHE les lignes reçues — elle ne les
 * rédige, ne les traduit, ne les filtre et ne les reforme JAMAIS. Toute
 * retouche des sorties est un argument du moteur (niveau de console, tâches
 * demandées), exactement comme les applications hôtes de Gradle affichent ce
 * que Gradle émet.
 *
 * <p>Même méthode que {@code WiringViewsTest} : la source est lue comme du
 * texte (la coquille n'a pas de tests d'instrumentation) — la garde échoue
 * AVANT l'installation sur appareil si une recomposition locale revient dans
 * la branche moderne.</p>
 */
class EngineConsolePassThroughTest {

    /** Répertoires candidats : les tests de module tournent depuis app/. */
    private static final String[] PATHS_SOURCES = {
            "src/main/java/jo/forge/app/MainActivity.java",
            "app/src/main/java/jo/forge/app/MainActivity.java"};

    /**
     * Chaînes de composition locale : elles n'ont le droit de vivre QUE dans
     * la branche héritée (moteur d'avant le protocole 4 — dégradation D-21).
     */
    private static final String[] COMPOSITION_STRINGS = {
            "R.string.build_task_line",
            "R.string.build_diagnostic_line",
            "R.string.build_finished_ok",
            "R.string.build_finished_ko",
            "R.string.download_finished_line"};

    private static String readSource() {
        for (String path : PATHS_SOURCES) {
            try {
                Path file = Path.of(path);
                if (Files.isRegularFile(file)) {
                    return new String(Files.readAllBytes(file),
                            StandardCharsets.UTF_8);
                }
            } catch (Exception failureRead) {
                throw new IllegalStateException(
                        "Lecture impossible de " + path + " : " + failureRead);
            }
        }
        throw new IllegalStateException("MainActivity.java introuvable (chemins essayés : "
                + String.join(", ", PATHS_SOURCES) + ") — la garde ne doit jamais être ignorée");
    }

    /**
     * Corps complet d'une méthode : depuis sa signature jusqu'à l'accolade
     * fermante appariée. Les commentaires de fin de ligne sont sautés — une
     * accolade dans un commentaire ne doit pas casser l'appariement.
     */
    private static String methodBody(String source, String signature) {
        int start = source.indexOf(signature);
        assertTrue(start >= 0, "méthode introuvable : « " + signature
                + " » — renommée ? la garde doit suivre");
        int opening = source.indexOf('{', start);
        assertTrue(opening > start, "accolade ouvrante introuvable après " + signature);
        int depth = 0;
        for (int i = opening; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '/' && i + 1 < source.length() && source.charAt(i + 1) == '/') {
                int endOfLine = source.indexOf('\n', i);
                if (endOfLine < 0) {
                    break;
                }
                i = endOfLine;
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return source.substring(start, i + 1);
                }
            }
        }
        throw new IllegalStateException("accolade fermante introuvable pour " + signature);
    }

    @Test
    void engineConsoleBranchDisplaysReceivedLinesVerbatim() {
        String body = methodBody(readSource(),
                "private void displayEventConsoleEngine(BuildEvent event)");
        // Le transfert à la lettre : la ligne reçue est la ligne affichée.
        assertTrue(body.contains("addLine(log.message());"),
                "la branche moderne doit afficher le message reçu TEL QUEL "
                        + "(addLine(log.message())) — aucune recomposition");
        // Aucune rédaction locale dans la branche moderne.
        for (String composed : COMPOSITION_STRINGS) {
            assertTrue(!body.contains(composed),
                    "« " + composed + " » vit dans la branche moderne : la coquille "
                            + "compose une ligne que le moteur a déjà composée (D-21) — "
                            + "la composition locale n'existe que pour les moteurs "
                            + "d'avant le protocole 4");
        }
    }

    @Test
    void compositionStringsStayInTheLegacyBranchOnly() {
        String source = readSource();
        String engineConsoleBranch = methodBody(source,
                "private void displayEventConsoleEngine(BuildEvent event)");
        String legacyDisplay = methodBody(source,
                "private void displayEvent(BuildEvent event)");
        String legacyEnd = methodBody(source,
                "private void displayEndLegacy(BuildEvent.BuildFinished end)");
        String legacyTask = methodBody(source,
                "private void displayTask(BuildEvent.TaskStateEvent task)");
        String legacyDownload = methodBody(source,
                "private void displayDownload(BuildEvent.DownloadEvent download)");
        for (String composed : COMPOSITION_STRINGS) {
            String where = null;
            if (legacyDisplay.contains(composed) || legacyEnd.contains(composed)
                    || legacyTask.contains(composed) || legacyDownload.contains(composed)) {
                where = "héritée";
            }
            if (engineConsoleBranch.contains(composed)) {
                throw new AssertionError("« " + composed
                        + " » compose dans la branche moderne (interdit, D-21)");
            }
            assertNotNull(where, "« " + composed + " » a disparu : la dégradation héritée "
                    + "(moteur d'avant le protocole 4) a perdu sa console, ou la chaîne "
                    + "a été renommée — la garde doit suivre");
        }
    }

    @Test
    void engineConsoleChoiceFollowsTheNegotiatedProtocol() {
        assertTrue(readSource().contains(
                        "consoleOfEngine = engine.protocolVersion() >= 4"),
                "la console du moteur suit le protocole NÉGOCIÉ (D-21) — une coquille "
                        + "ne devine jamais, elle lit le protocole du client");
    }

    @Test
    void everyEngineParameterTravelsAsARequestArgument() {
        // D-25 : le niveau de console, les tâches, le hors ligne, le
        // parallélisme et la basse mémoire partent avec la REQUÊTE — le moteur
        // les applique ; la coquille ne retouche jamais les sorties reçues.
        String launch = methodBody(readSource(),
                "private void launchEngineAndBuild(String path, boolean sync");
        assertTrue(launch.contains("parameters.consoleLevel()"),
                "le niveau de console demandé doit partir dans BuildOptions (D-21, "
                        + "l'équivalent des -q/-i/-d)");
        assertTrue(launch.contains("parameters.ligne().tasks()"),
                "les tâches demandées doivent partir dans BuildOptions (D-22, "
                        + "l'équivalent des arguments de gradlew — depuis la mission "
                        + "parlée-Gradle, la LIGNE de la coquille les porte : "
                        + "parameters.ligne().tasks())");
        assertTrue(launch.contains("parameters.offline()"),
                "le mode hors ligne doit partir dans BuildOptions");
        assertTrue(launch.contains("parameters.parallelism()"),
                "le parallélisme doit partir dans BuildOptions");
        assertTrue(launch.contains("parameters.lowMemory()"),
                "le mode basse mémoire doit piloter la VM ET les options du moteur");
        // Protocole 17 (mission parlée-Gradle) : les options à la Gradle
        // traversent AUSSI — la ligne de la coquille les porte jusqu'à la
        // requête, le moteur les applique.
        assertTrue(launch.contains("parameters.ligne().rerunTasks()"),
                "--rerun-tasks doit partir dans BuildOptions (protocole 17)");
        assertTrue(launch.contains("parameters.ligne().continueOnFailure()"),
                "--continue doit partir dans BuildOptions (protocole 17)");
        assertTrue(launch.contains("parameters.ligne().dryRun()"),
                "--dry-run doit partir dans BuildOptions (protocole 17)");
        assertTrue(launch.contains("parameters.ligne().excluded()"),
                "-x <tâche> doit partir dans BuildOptions (protocole 17)");
        assertTrue(launch.contains("parameters.ligne().testFilter()"),
                "--tests doit partir dans BuildOptions (protocole 17)");
        assertTrue(launch.contains("parameters.ligne().consoleMode()"),
                "--console doit partir dans BuildOptions (protocole 17)");
        assertTrue(launch.contains("parameters.ligne().profile()"),
                "--profile doit partir dans BuildOptions (protocole 17)");
    }

    @Test
    void parametersAreCapturedOnTheUiThreadBeforeLaunch() {
        String source = readSource();
        String launchBuild = methodBody(source,
                "private void launchBuild(boolean sync)");
        // Les champs de l'écran ne se lisent pas depuis un fil d'arrière-plan :
        // la capture précède le lancement, et la reprise D-20 rejoue LES MÊMES
        // paramètres (parametersBuild).
        assertTrue(launchBuild.contains("parametersBuild = readBuildParameters();"),
                "les paramètres doivent être capturés sur le fil d'interface "
                        + "avant le lancement");
        String read = methodBody(source,
                "private BuildParameters readBuildParameters()");
        assertTrue(read.contains("levelConsoleOf(verbosity)"),
                "le niveau de console de la requête vient de la verbosité affichée");
        String resume = methodBody(source,
                "private void publishDiedEngine(long generation)");
        assertTrue(resume.contains("parametersBuild"),
                "la reprise automatique (D-20) doit rejouer les paramètres capturés "
                        + "du build repris — pas relire un écran touché depuis");
    }
}
