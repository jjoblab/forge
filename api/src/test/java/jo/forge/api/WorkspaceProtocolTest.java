package jo.forge.api;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Round-trips du protocole « espace de travail » (protocole 15, chantier 8) :
 * chaque charge utile écrite puis relue rend l'ÉGAL — le contrat binaire est
 * le SEUL lien entre le pont :forge-bridge (code-lsp historique) et le moteur, il se
 * teste des deux côtés (la bibliothèque :client rejoue ces codecs).
 */
class WorkspaceProtocolTest {

    @Test
    void openRoundTrip() throws IOException {
        WorkspaceOpen message = new WorkspaceOpen("/projets/demo");
        assertEquals(message, roundTrip(message, MessageIO::writeWorkspaceOpen,
                MessageIO::readWorkspaceOpen));
    }

    @Test
    void modelRoundTrip() throws IOException {
        WorkspaceModel message = new WorkspaceModel("/projets/demo",
                List.of(new WorkspaceModule("app", "application", "kotlin", 17,
                                List.of("/projets/demo/app/src/main/java"),
                                List.of("/projets/demo/app/build/generated/ksp"),
                                List.of(), List.of("/projets/demo/app/src/main/res"),
                                List.of("core"), true, true,
                                List.of("compose-compiler.jar")),
                        new WorkspaceModule("core", "java-library", "java", 17,
                                List.of(), List.of(), List.of(), List.of(),
                                List.of(), false, false, List.of())),
                List.of("construction non comprise : truc()"),
                true, "2.2.10");
        assertEquals(message, roundTrip(message, MessageIO::writeWorkspaceModel,
                MessageIO::readWorkspaceModel));
    }

    @Test
    void classpathRoundTrip() throws IOException {
        WorkspaceClasspathRequest request = new WorkspaceClasspathRequest(
                "/projets/demo", "app", WorkspaceClasspathRequest.SCOPE_KSP);
        assertEquals(request, roundTrip(request,
                MessageIO::writeWorkspaceClasspathRequest,
                MessageIO::readWorkspaceClasspathRequest));
        WorkspaceClasspaths response = new WorkspaceClasspaths("/projets/demo",
                "app", WorkspaceClasspathRequest.SCOPE_COMPILE,
                List.of(new WorkspaceClasspathEntry("androidx.core:core:1.13.1",
                                "/cache/core-1.13.1.aar", "abc123", "aar",
                                "/cache/core-1.13.1-exploded"),
                        new WorkspaceClasspathEntry("org.jetbrains.kotlin:kotlin-stdlib:2.0.21",
                                "/cache/kotlin-stdlib-2.0.21.jar", "def456", "jar",
                                null)),
                true);
        assertEquals(response, roundTrip(response,
                MessageIO::writeWorkspaceClasspaths,
                MessageIO::readWorkspaceClasspaths));
    }

    @Test
    void androidRoundTrip() throws IOException {
        WorkspaceAndroidRequest request = new WorkspaceAndroidRequest(
                "/projets/demo", "app");
        assertEquals(request, roundTrip(request,
                MessageIO::writeWorkspaceAndroidRequest,
                MessageIO::readWorkspaceAndroidRequest));
        WorkspaceAndroidData data = new WorkspaceAndroidData("/projets/demo", "app",
                "demo.app", "demo.app", 28, 34, 34,
                List.of("/projets/demo/app/src/main/res"),
                "/projets/demo/app/src/main/AndroidManifest.xml", true, false, true,
                true, true,
                List.of(new WorkspaceResValue("string", "env", "\"prod\"")),
                List.of(new WorkspaceBuildConfigField("boolean", "PREMIUM",
                        "false")),
                "/sdk/platforms/android-34/android.jar",
                List.of(new WorkspaceAar("androidx.core:core:1.13.1",
                        "/cache/core-exploded", "/cache/core-exploded/AndroidManifest.xml",
                        "/cache/core-exploded/res", "/cache/core-exploded/R.txt")));
        assertEquals(data, roundTrip(data, MessageIO::writeWorkspaceAndroidData,
                MessageIO::readWorkspaceAndroidData));
    }

    @Test
    void prepareRoundTrip() throws IOException {
        WorkspacePrepareRequest request = new WorkspacePrepareRequest(
                "/projets/demo", "");
        assertEquals(request, roundTrip(request,
                MessageIO::writeWorkspacePrepareRequest,
                MessageIO::readWorkspacePrepareRequest));
        WorkspacePrepared response = new WorkspacePrepared("/projets/demo",
                List.of(new WorkspacePreparedModule("app",
                        "/build/generated/buildConfig", "", "/build/generated/ksp",
                        "/build/classes-hilt")),
                1234L, true, List.of());
        assertEquals(response, roundTrip(response,
                MessageIO::writeWorkspacePrepared,
                MessageIO::readWorkspacePrepared));
    }

    @Test
    void notificationsRoundTrip() throws IOException {
        WorkspaceChanged changed = new WorkspaceChanged("/projets/demo", "app",
                WorkspaceChanged.WHAT_GENERATED_SOURCES);
        assertEquals(changed, roundTrip(changed, MessageIO::writeWorkspaceChanged,
                MessageIO::readWorkspaceChanged));
        WorkspaceDiagnosticsBuild diagnostics = new WorkspaceDiagnosticsBuild(
                "/projets/demo", "/projets/demo/app/src/main/java/demo/app/App.kt",
                List.of(new WorkspaceDiagnostic("ERROR",
                        "/projets/demo/app/src/main/java/demo/app/App.kt", 12, 5,
                        "", "référence non résolue : truc", "kotlinc")));
        assertEquals(diagnostics, roundTrip(diagnostics,
                MessageIO::writeWorkspaceDiagnosticsBuild,
                MessageIO::readWorkspaceDiagnosticsBuild));
    }

    @Test
    void analyzeKotlinRoundTrip() throws IOException {
        WorkspaceAnalyzeKotlin request = new WorkspaceAnalyzeKotlin("/projets/demo",
                "app", 7L, List.of("/projets/demo/app/src/main/java/demo/app/App.kt"),
                List.of("/projets/demo/app/src/main/java/demo/app/Vieux.kt"),
                List.of(new WorkspaceAnalyzeKotlin.UnsavedContent(
                        "/projets/demo/app/src/main/java/demo/app/App.kt",
                        "package demo.app\n")));
        assertEquals(request, roundTrip(request,
                MessageIO::writeWorkspaceAnalyzeKotlin,
                MessageIO::readWorkspaceAnalyzeKotlin));
        WorkspaceKotlinAnalysis response = new WorkspaceKotlinAnalysis(
                "/projets/demo", "app", 7L,
                List.of(new WorkspaceDiagnostic("ERROR",
                        "/projets/demo/app/src/main/java/demo/app/App.kt", 3, 1,
                        "", "référence non résolue : truc", "kotlinc")),
                456L, 1, true, true);
        assertEquals(response, roundTrip(response,
                MessageIO::writeWorkspaceKotlinAnalysis,
                MessageIO::readWorkspaceKotlinAnalysis));
    }

    /** Un round-trip encode → décode : l'ÉGAL structurel rend le contrat sûr. */
    private <T> T roundTrip(T message, Writer<T> writer, Reader<T> reader)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            writer.writeTo(out, message);
        }
        try (DataInputStream in = new DataInputStream(
                new ByteArrayInputStream(bytes.toByteArray()))) {
            return reader.readFrom(in);
        }
    }

    /** Écriveur typé. */
    @FunctionalInterface
    private interface Writer<T> {

        void writeTo(java.io.DataOutput out, T message) throws IOException;
    }

    /** Lecteur typé. */
    @FunctionalInterface
    private interface Reader<T> {

        T readFrom(java.io.DataInput in) throws IOException;
    }
}
