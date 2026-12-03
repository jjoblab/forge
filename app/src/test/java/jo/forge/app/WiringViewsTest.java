package jo.forge.app;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Garde anti-régression du câblage des vues de l'écran principal, établie après
 * la v0.2.2 : un bouton de journal y était branché (setOnClickListener) sans
 * jamais être assigné par findViewById — NullPointerException à l'ouverture,
 * « force close » immédiat sur appareil, invisible des tests JVM existants.
 *
 * <p>Ce test lit les sources comme du texte (la coquille n'a pas de tests
 * d'instrumentation) et échoue AVANT l'installation sur appareil :</p>
 * <ul>
 *   <li>chaque champ de vue déclaré dans MainActivity doit être assigné par
 *       {@code findViewById} ;</li>
 *   <li>chaque identifiant {@code R.id.…} référencé doit exister dans la
 *       disposition {@code activity_main.xml} ;</li>
 *   <li>chaque bouton qui reçoit un écouteur doit être un champ câblé.</li>
 * </ul>
 */
class WiringViewsTest {

    /** Répertoires candidats : les tests de module tournent depuis app/. */
    private static final String[] PATHS_SOURCES = {
            "src/main/java/jo/forge/app/MainActivity.java",
            "app/src/main/java/jo/forge/app/MainActivity.java"};

    private static final String[] PATHS_LAYOUT = {
            "src/main/res/layout/activity_main.xml",
            "app/src/main/res/layout/activity_main.xml"};

    /** Types de vues dont les champs doivent passer par findViewById. */
    private static final Pattern DECLARATION_VIEW = Pattern.compile(
            "private\\s+(?:final\\s+)?(?:TextView|Button|EditText|ProgressBar|View|Switch)\\s+"
                    + "([\\w]+)\\s*(?:=[^;]*)?;",
            Pattern.UNICODE_CHARACTER_CLASS);

    private static String readSource(String[] paths, String description) {
        for (String path : paths) {
            try {
                Path file = Path.of(path);
                if (Files.isRegularFile(file)) {
                    // readAllBytes (API 26) : readString est absent d'android.jar,
                    // et les tests de la coquille compilent contre lui aussi.
                    return new String(Files.readAllBytes(file),
                            StandardCharsets.UTF_8);
                }
            } catch (Exception failureRead) {
                fail("Lecture impossible de " + path + " : " + failureRead);
            }
        }
        fail(description + " introuvable (chemins essayés : "
                + String.join(", ", paths) + ") — la garde ne doit jamais être ignorée");
        return null; // jamais atteint (fail lève)
    }

    @Test
    void eachFieldOfViewIsAssignedPerFindViewById() {
        String source = readSource(PATHS_SOURCES, "la source de MainActivity");
        Map<String, Boolean> assignments = new LinkedHashMap<>();
        Matcher declarations = DECLARATION_VIEW.matcher(source);
        while (declarations.find()) {
            String field = declarations.group(1);
            Pattern assignment = Pattern.compile(Pattern.quote(field)
                    + "\\s*=\\s*findViewById\\s*\\(");
            assignments.put(field, assignment.matcher(source).find());
        }
        // Le test ne doit pas tourner à vide : l'écran principal a de nombreuses vues.
        assertTrue(assignments.size() >= 15,
                "champs de vues détectés : " + assignments.size()
                        + " — le motif de détection est-il cassé ?");

        String noWired = assignments.entrySet().stream()
                .filter(e -> !e.getValue())
                .map(Map.Entry::getKey)
                .collect(Collectors.joining(", "));
        assertTrue(noWired.isEmpty(),
                "Champs déclarés mais jamais assignés par findViewById ( NullPointerException "
                        + "garantie à l'ouverture) : " + noWired);
    }

    @Test
    void eachIdentifierReferencedExistsInLayout() {
        String source = readSource(PATHS_SOURCES, "la source de MainActivity");
        String layout = readSource(PATHS_LAYOUT,
                "la disposition activity_main.xml");

        TreeSet<String> referenced = new TreeSet<>();
        Matcher usage = Pattern.compile("R\\.id\\.(\\w+)").matcher(source);
        while (usage.find()) {
            referenced.add(usage.group(1));
        }
        TreeSet<String> declared = new TreeSet<>();
        Matcher declaration = Pattern.compile("@\\+id/(\\w+)").matcher(layout);
        while (declaration.find()) {
            declared.add(declaration.group(1));
        }

        assertTrue(referenced.size() >= 15,
                "identifiants R.id détectés : " + referenced.size()
                        + " — le motif est-il cassé ?");
        referenced.removeAll(declared);
        assertTrue(referenced.isEmpty(),
                "R.id référencés dans MainActivity mais absents de activity_main.xml : "
                        + String.join(", ", referenced));
    }

    @Test
    void eachButtonWithListenerIsFieldWired() {
        String source = readSource(PATHS_SOURCES, "la source de MainActivity");
        // Toute la disposition des vues vit dans onCreate : un écouteur posé hors
        // de cette méthode tournerait avant l'assignation (ou sur un champ local).
        int startBody = source.indexOf("protected void onCreate");
        int endBody = source.indexOf("protected void onResume");
        assertTrue(startBody > 0 && endBody > startBody,
                "méthodes onCreate/onResume introuvables — signature changée ?");
        String onCreate = source.substring(startBody, endBody);

        // Les noms de champs sont français : é et compagnie comptent comme lettres.
        Matcher listeners = Pattern.compile("(\\w+)\\.setOnClickListener",
                Pattern.UNICODE_CHARACTER_CLASS).matcher(onCreate);
        int wired = 0;
        while (listeners.find()) {
            String button = listeners.group(1);
            Pattern fieldAssigned = Pattern.compile(Pattern.quote(button)
                    + "\\s*=\\s*findViewById\\s*\\(");
            assertTrue(fieldAssigned.matcher(source).find(),
                    "« " + button + ".setOnClickListener » posé sur un champ jamais "
                            + "assigné par findViewById — plantage à l'ouverture");
            wired++;
        }
        // Garde de non-vacuité : l'écran a au moins une dizaine d'écouteurs.
        assertTrue(wired >= 10, "écouteurs détectés : " + wired);
    }
}
