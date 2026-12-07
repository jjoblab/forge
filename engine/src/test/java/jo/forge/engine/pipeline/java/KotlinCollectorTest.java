package jo.forge.engine.pipeline.java;

import jo.forge.api.BuildEvent;
import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.text.Texts;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le collecteur de messages du compilateur Kotlin SUR APPAREIL (v0.4.9,
 * rapport appareil) : deux messages du compilateur y sont STRUCTURELS et
 * sans conséquence — le moteur vit dexé, aucun JDK n'y a de disposition de
 * classes. Ils étaient servis en ERREUR/AVERTISSEMENT dans la console de
 * builds pourtant RÉUSSIS (l'exemple kotlin-simple : « No class roots are
 * found in the JDK path: /apex/com.android.art » et « Your JDK doesn't seem
 * to support mapped buffer unmapping ») ; sur appareil ils sont rétrogradés
 * en INFO AVEC l'explication, et hors appareil ils gardent leur sévérité —
 * sur la JVM ces mêmes messages diraient une vraie panne.
 */
class KotlinCollectorTest {

    /** Le collecteur des diagnostics du test. */
    private final List<Diagnostic> diagnostics = new ArrayList<>();

    private KotlinCompiler.Collector collector(boolean onDevice) {
        return new KotlinCompiler.Collector(diagnostics::add, Texts.FRENCH,
                onDevice);
    }

    /** La méthode report(...) du MessageCollector du compilateur embarqué. */
    private static Method report() throws Exception {
        Class<?> severity = Class.forName(
                "org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity");
        Class<?> location = Class.forName(
                "org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation");
        return Class.forName(
                "org.jetbrains.kotlin.cli.common.messages.MessageCollector")
                .getMethod("report", severity, String.class, location);
    }

    /** La méthode hasErrors() du MessageCollector. */
    private static Method hasErrors() throws Exception {
        return Class.forName(
                "org.jetbrains.kotlin.cli.common.messages.MessageCollector")
                .getMethod("hasErrors");
    }

    private void report(KotlinCompiler.Collector collector, String severity,
                        String text) throws Exception {
        collector.invoke(null, report(), new Object[]{severity, text, null});
    }

    @Test
    void onDeviceTheExpectedJdkMessagesAreInfoNotErrors() throws Exception {
        KotlinCompiler.Collector onDevice = collector(true);
        report(onDevice, "ERROR",
                "No class roots are found in the JDK path: /apex/com.android.art");
        report(onDevice, "WARNING",
                "Your JDK doesn't seem to support mapped buffer unmapping, so"
                        + " the slower (old) version of JAR FS will be used");
        assertEquals(2, diagnostics.size(), "les deux messages sont dits");
        assertEquals(BuildEvent.Severity.INFO, diagnostics.get(0).severity(),
                "« No class roots » est attendu sur appareil : INFO");
        assertEquals(BuildEvent.Severity.INFO, diagnostics.get(1).severity(),
                "« mapped buffer unmapping » est attendu sur appareil : INFO");
        assertTrue(diagnostics.get(0).message().contains(
                        "attendu sur appareil"),
                "le message rétrogradé EXPLIQUE pourquoi il est attendu : "
                        + diagnostics.get(0).message());
        assertEquals(Boolean.FALSE,
                onDevice.invoke(null, hasErrors(), new Object[0]),
                "un message attendu ne compte pas comme une erreur du projet");
    }

    @Test
    void onDeviceARealErrorStaysAnError() throws Exception {
        KotlinCompiler.Collector onDevice = collector(true);
        report(onDevice, "ERROR", "unresolved reference: inconnu");
        assertEquals(1, diagnostics.size());
        assertEquals(BuildEvent.Severity.ERROR, diagnostics.get(0).severity(),
                "une vraie erreur du projet reste une erreur");
        assertEquals(Boolean.TRUE,
                onDevice.invoke(null, hasErrors(), new Object[0]),
                "les vraies erreurs comptent");
    }

    @Test
    void offDeviceTheSameMessagesKeepTheirSeverity() throws Exception {
        KotlinCompiler.Collector offDevice = collector(false);
        report(offDevice, "ERROR",
                "No class roots are found in the JDK path: /quelque/chose");
        report(offDevice, "WARNING",
                "Your JDK doesn't seem to support mapped buffer unmapping, so"
                        + " the slower (old) version of JAR FS will be used");
        assertEquals(BuildEvent.Severity.ERROR, diagnostics.get(0).severity(),
                "hors appareil, « No class roots » est une vraie panne");
        assertEquals(BuildEvent.Severity.WARNING,
                diagnostics.get(1).severity(),
                "hors appareil, l'avertissement garde sa sévérité");
    }
}
