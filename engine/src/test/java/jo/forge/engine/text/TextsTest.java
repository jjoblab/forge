package jo.forge.engine.text;

import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Le contrat du catalogue des messages du moteur (protocole 8) : chaque
 * méthode produit UN texte par langue, jamais nul ni vide — et les textes
 * français et anglais DIFFÈRENT (une méthode qui rend le même texte pour
 * les deux langues est une traduction oubliée ; seules les méthodes
 * explicitement réputées neutres y échappent, et elles sont listées ici).
 */
class TextsTest {

    /** Les méthodes réputées NEUTRES : même texte pour les deux langues. */
    private static final List<String> NEUTRAL = List.of(
            // La flèche et le format sont universels ; la taille intérieure
            // est localisée.
            "downloadLine",
            // Millisecondes, secondes, minutes : les unités courtes sont
            // universelles.
            "durationReadable",
            // Piles d'exception (§7) : « at » et « Caused by: » sont le format
            // STANDARD de la JVM — mêmes textes dans toutes les langues, pour
            // que les outils reconnaissent les cadres.
            "stackCausedBy", "stackFrameAt",
            // Les GROUPES de tâches de Gradle (D-44) : « build »,
            // « verification », « help » — les mots de Gradle, non traduits
            // même en français : c'est ainsi que le répertoire de Gradle se
            // lit, la console localisée ne localise pas ses noms de groupes.
            "lifecycleGroup", "groupOfTask",
            // La ligne TERSE de la simulation (--dry-run, protocole 17) :
            // « app:x SKIPPED » — le format de Gradle, jamais traduit.
            "dryRunLine");

    @Test
    void everyMessageDiffersBetweenFrenchAndEnglish() {
        List<String> methods = new java.util.ArrayList<>();
        for (Method method : Texts.class.getDeclaredMethods()) {
            // values() et les synthétiques ne sont pas des messages (leur
            // retour n'est pas une chaîne) ; les neutres sont listés.
            if (method.isSynthetic() || NEUTRAL.contains(method.getName())
                    || method.getReturnType() != String.class
                    || !java.lang.reflect.Modifier.isPublic(method.getModifiers())) {
                continue;
            }
            Object[] arguments = argumentsOf(method);
            String french = invoke(Texts.FRENCH, method, arguments);
            String english = invoke(Texts.ENGLISH, method, arguments);
            assertNotNull(french, method.getName() + " : jamais nul en français");
            assertNotNull(english, method.getName() + " : jamais nul en anglais");
            assertTrue(!french.isBlank(), method.getName() + " : jamais vide en français");
            assertTrue(!english.isBlank(),
                    method.getName() + " : jamais vide en anglais");
            assertNotEquals(french, english, method.getName()
                    + " rend le MÊME texte pour les deux langues — traduction"
                    + " oubliée (français : « " + french + " »)");
            methods.add(method.getName());
        }
        assertTrue(methods.size() >= 100,
                "le catalogue porte tous les messages du moteur : "
                        + methods.size());
    }

    /** Des arguments factices, typés par paramètre. */
    private static Object[] argumentsOf(Method method) {
        Object[] arguments = new Object[method.getParameterCount()];
        for (int i = 0; i < method.getParameterCount(); i++) {
            Class<?> type = method.getParameterTypes()[i];
            if (type == String.class) {
                arguments[i] = "x";
            } else if (type == int.class) {
                arguments[i] = 2;
            } else if (type == long.class) {
                arguments[i] = 2L;
            } else if (type == boolean.class) {
                arguments[i] = true;
            } else if (type == List.class) {
                arguments[i] = List.of("x");
            } else if (type == Object.class) {
                // Les rendus de type trouvé (suite de D-26) acceptent
                // l'objet JSON tel quel — sa valeur factice rend "x".
                arguments[i] = "x";
            } else if (type.isEnum()) {
                arguments[i] = type.getEnumConstants()[0];
            } else {
                throw new IllegalStateException("paramètre non factice : " + type);
            }
        }
        return arguments;
    }

    private static String invoke(Texts language, Method method, Object[] arguments) {
        try {
            return (String) method.invoke(language, arguments);
        } catch (IllegalAccessException | InvocationTargetException failure) {
            throw new IllegalStateException("méthode invoquable : " + method, failure);
        }
    }

    @Test
    void ofResolvesCodesInsensitively() {
        assertSame(Texts.FRENCH, Texts.of(null), "nul : le français historique");
        assertSame(Texts.FRENCH, Texts.of(""), "vide : le français historique");
        assertSame(Texts.FRENCH, Texts.of("fr"));
        assertSame(Texts.FRENCH, Texts.of("FR"));
        assertSame(Texts.FRENCH, Texts.of(" français "));
        assertSame(Texts.ENGLISH, Texts.of("en"));
        assertSame(Texts.ENGLISH, Texts.of("EN"));
        assertSame(Texts.FRENCH, Texts.of("de"),
                "une langue inconnue retombe sur le français stable");
    }

    @Test
    void engineDefaultIsFrenchUntilChanged() {
        assertEquals(Texts.FRENCH, Texts.engineDefault(),
                "le défaut du processus démarre en français (jamais de surprise"
                        + " pour une coquille installée)");
    }

    @Test
    void engineDefaultCanBeChangedByLaunchArgument() {
        Texts.setEngineDefault("en");
        try {
            assertSame(Texts.ENGLISH, Texts.engineDefault(),
                    "--lang=en oriente le défaut du processus");
        } finally {
            Texts.setEngineDefault("fr");
        }
        Texts.setEngineDefault("zz");
        try {
            assertSame(Texts.FRENCH, Texts.engineDefault(),
                    "une demande illisible ne change pas le défaut");
        } finally {
            Texts.setEngineDefault("fr");
        }
    }

    @Test
    void englishConsoleReadsLikeTheReferenceEngine() {
        assertEquals("> Task :app:compileJava — UP-TO-DATE",
                Texts.ENGLISH.taskLine(":app:compileJava")
                        + Texts.ENGLISH.badgeUpToDate());
        assertEquals("BUILD SUCCESSFUL in 12s",
                Texts.ENGLISH.buildSuccess("12s"));
        assertEquals("FAILURE: Build failed with an exception.",
                Texts.ENGLISH.failureAtTask(":app:compileKotlin"));
        assertEquals("Execution failed for task ':app:compileKotlin'.",
                Texts.ENGLISH.executionFailedForTask("app:compileKotlin"));
        assertEquals("> symbol not found (3 errors, 1 warning)",
                Texts.ENGLISH.whatHappenedCause("symbol not found", 3, 1));
        assertEquals("> Failed resolution of: Ljava/awt/EventQueue;",
                Texts.ENGLISH.whatHappenedCause(
                        "Failed resolution of: Ljava/awt/EventQueue;", 1, 0));
        assertEquals("8 actionable tasks: 7 up-to-date, 2 no-source, 1 failed,"
                        + " 4 skipped (non-actionable)",
                Texts.ENGLISH.summaryCounts(0, 7, 0, 1, 4, 2));
        // La durée compacte de Gradle.
        assertEquals("45s", Texts.ENGLISH.durationReadable(45_000));
        assertEquals("1m 13s", Texts.ENGLISH.durationReadable(73_000));
        assertEquals("5m 0s", Texts.ENGLISH.durationReadable(300_548));
        assertEquals("240ms", Texts.FRENCH.durationReadable(240));
        assertEquals("4.2 MiB", Texts.ENGLISH.sizeReadable(4 * 1024 * 1024 + 200 * 1024));
        assertEquals("4,2 Mio", Texts.FRENCH.sizeReadable(4 * 1024 * 1024 + 200 * 1024));
    }
}
