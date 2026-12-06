package jo.forge.client.fixtures;

import jo.forge.api.FrameReader;
import jo.forge.api.FrameType;
import jo.forge.api.FrameWriter;
import jo.forge.api.MessageIO;
import jo.forge.api.WorkspaceChanged;
import jo.forge.api.WorkspaceClasspathEntry;
import jo.forge.api.WorkspaceClasspaths;
import jo.forge.api.WorkspaceDiagnostic;
import jo.forge.api.WorkspaceDiagnosticsBuild;
import jo.forge.api.WorkspaceModel;
import jo.forge.api.WorkspaceModule;

import java.io.DataInputStream;
import java.io.ByteArrayInputStream;
import java.util.List;

/**
 * Moteur factice qui parle le protocole « espace de travail » (15) : la
 * poignée de main, une réponse enregistrée par type de demande, et une
 * notification spontanée envoyée après l'accusé de négociation — de quoi
 * tester {@code EngineClient} de bout en bout sans vrai moteur.
 *
 * <p>Le premier argument dit la version MAX annoncée à la poignée de main
 * (14 : les demandes workspace sont refusées par le CLIENT ; 15 : elles
 * passent).</p>
 */
public final class FakeWorkspaceEngine {

    private FakeWorkspaceEngine() {
        // Point d'entrée statique.
    }

    /**
     * Point d'entrée : lit les trames sur stdin, répond sur stdout.
     *
     * @param args le premier argument est la version max annoncée (défaut 15).
     * @throws Exception si le canal meurt.
     */
    public static void main(String[] args) throws Exception {
        int max = args.length > 0 ? Integer.parseInt(args[0]) : 15;
        FrameWriter writer = new FrameWriter(System.out);
        FrameReader reader = new FrameReader(System.in);
        // La salutation initiale du moteur : la plage de protocole et les
        // capacités — le vrai moteur l'écrit dès son démarrage.
        writer.write(FrameType.HELLO, 0, out -> MessageIO.writeHello(out,
                new jo.forge.api.Hello("factice-1.0", 1, Math.min(max, 15),
                        List.of("ping", "status", "build", "workspace"))));
        boolean notified = false;
        while (true) {
            jo.forge.api.Frame frame = reader.readFrame();
            if (frame == null) {
                return; // EOF : arrêt propre.
            }
            switch (frame.type()) {
                case CLIENT_HELLO -> writer.write(FrameType.CLIENT_HELLO,
                        frame.correlationId(), out ->
                                MessageIO.writeClientHello(out,
                                        new jo.forge.api.ClientHello("factice-1.0",
                                                Math.min(max, 15))));
                case WORKSPACE_OPEN -> writer.write(FrameType.WORKSPACE_MODEL,
                        frame.correlationId(), out -> MessageIO.writeWorkspaceModel(
                                out, new WorkspaceModel("/projets/demo",
                                        List.of(new WorkspaceModule("app",
                                                "application", "kotlin", 17,
                                                List.of("/projets/demo/app/src"),
                                                List.of(), List.of(), List.of(),
                                                List.of(), true, false, List.of())),
                                        List.of(), true, "2.2.10-factice")));
                case WORKSPACE_CLASSPATH -> writer.write(FrameType.WORKSPACE_CLASSPATHS,
                        frame.correlationId(), out ->
                                MessageIO.writeWorkspaceClasspaths(out,
                                        new WorkspaceClasspaths("/projets/demo", "app",
                                                "compile",
                                                List.of(new WorkspaceClasspathEntry(
                                                        "g:a:1", "/cache/a.jar", "sha",
                                                        "jar", null)), true)));
                case WORKSPACE_ANDROID -> writer.write(FrameType.WORKSPACE_ANDROID_DATA,
                        frame.correlationId(), out ->
                                MessageIO.writeWorkspaceAndroidData(out,
                                        new jo.forge.api.WorkspaceAndroidData(
                                                "/projets/demo", "app", "demo.app",
                                                "demo.app", 28, 34, 34,
                                                List.of("/projets/demo/app/res"),
                                                "/projets/demo/app/AndroidManifest.xml",
                                                false, false, false, true, true,
                                                List.of(), List.of(),
                                                "/sdk/android.jar", List.of())));
                case WORKSPACE_PREPARE -> writer.write(FrameType.WORKSPACE_PREPARED,
                        frame.correlationId(), out ->
                                MessageIO.writeWorkspacePrepared(out,
                                        new jo.forge.api.WorkspacePrepared(
                                                "/projets/demo",
                                                List.of(new jo.forge.api
                                                        .WorkspacePreparedModule("app",
                                                        "/build/ksp", "", "", "")),
                                                5L, true, List.of())));
                case WORKSPACE_ANALYZE_KOTLIN -> {
                    jo.forge.api.WorkspaceAnalyzeKotlin request =
                            MessageIO.readWorkspaceAnalyzeKotlin(
                                    new DataInputStream(new ByteArrayInputStream(
                                            frame.payload())));
                    writer.write(FrameType.WORKSPACE_KOTLIN_ANALYSIS,
                            frame.correlationId(), out ->
                                    MessageIO.writeWorkspaceKotlinAnalysis(out,
                                            new jo.forge.api.WorkspaceKotlinAnalysis(
                                                    "/projets/demo", "app",
                                                    request.documentVersion(),
                                                    List.of(), 12L, 1, true, true)));
                }
                case PING -> {
                    // Au PREMIER ping : les notifications spontanées de
                    // l'espace de travail AVANT la réponse — le test s'abonne
                    // puis ping : la distribution est déterministe (une
                    // coquille 14 n'en reçoit AUCUNE).
                    if (max >= 15 && !notified) {
                        notified = true;
                        writer.write(FrameType.WORKSPACE_CHANGED, 0, out ->
                                MessageIO.writeWorkspaceChanged(out,
                                        new WorkspaceChanged("/projets/demo",
                                                "app",
                                                WorkspaceChanged.WHAT_CLASSPATH)));
                        writer.write(FrameType.WORKSPACE_DIAGNOSTICS, 0, out ->
                                MessageIO.writeWorkspaceDiagnosticsBuild(out,
                                        new WorkspaceDiagnosticsBuild("/projets/demo",
                                                "/projets/demo/app/A.kt",
                                                List.of(new WorkspaceDiagnostic("ERROR",
                                                        "/projets/demo/app/A.kt", 3, 1,
                                                        "", "référence inconnue",
                                                        "kotlinc")))));
                    }
                    writer.write(FrameType.PONG, frame.correlationId(),
                            out -> MessageIO.writePong(out,
                                    new jo.forge.api.Pong(System.currentTimeMillis())));
                }
                case SHUTDOWN -> {
                    writer.write(FrameType.SHUTDOWN, frame.correlationId(), out -> { });
                    return;
                }
                default -> {
                    // Inconnu : ignoré (le faux vit simple).
                }
            }
        }
    }
}
