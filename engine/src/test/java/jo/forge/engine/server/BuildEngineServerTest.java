package jo.forge.engine.server;

import jo.forge.api.BuildEvent;
import jo.forge.api.BuildOptions;
import jo.forge.api.BuildRequest;
import jo.forge.api.BuildStarted;
import jo.forge.api.ClientHello;
import jo.forge.api.EngineState;
import jo.forge.api.Frame;
import jo.forge.api.FrameReader;
import jo.forge.api.FrameType;
import jo.forge.api.FrameWriter;
import jo.forge.api.Hello;
import jo.forge.api.MessageIO;
import jo.forge.api.Status;
import jo.forge.api.TaskDescription;
import jo.forge.api.TasksRequest;
import jo.forge.api.TasksResponse;
import jo.forge.api.WorkspaceChanged;
import jo.forge.api.WorkspaceClasspathRequest;
import jo.forge.api.WorkspaceClasspaths;
import jo.forge.api.WorkspaceModel;
import jo.forge.api.WorkspaceOpen;
import jo.forge.engine.testutil.Projects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du vrai serveur de build sur de vrais tuyaux : le protocole complet
 * (poignée de main, build, annulation, état, arrêt) avec le pipeline réel derrière —
 * sans processus séparé, mais par le même canal que sur appareil.
 */
class BuildEngineServerTest {

    @TempDir
    Path temporary;

    @Test
    @Timeout(60)
    void buildCompleteThenIncrementalOnChannel() throws Exception {
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain();

            List<BuildEvent> events = session.build(temporary);
            BuildEvent.BuildFinished end = last(events, BuildEvent.BuildFinished.class);
            assertTrue(end.success(), "le build réel doit réussir : " + end.message());
            assertTrue(events.stream().anyMatch(e ->
                            e instanceof BuildEvent.TaskStateEvent t
                                    && t.state() == BuildEvent.TaskState.SUCCEEDED
                                    && t.taskName().equals("core:compileJava")),
                    "la compilation de core doit réussir");
            // Trace exportable (A-13) : écrite à la racine du projet, atomique.
            assertTrue(Files.isRegularFile(temporary.resolve(".forge/traces/b2.json")),
                    "la trace du premier build doit exister");
            assertTrue(Files.readString(temporary.resolve(".forge/traces/b2.json"))
                            .contains("core:compileJava"),
                    "la trace contient les tâches");

            // Second build sans changement : tout à jour, toujours par le canal.
            List<BuildEvent> second = session.build(temporary);
            BuildEvent.BuildFinished end2 = last(second, BuildEvent.BuildFinished.class);
            assertTrue(end2.success());
            assertTrue(second.stream().filter(e ->
                            e instanceof BuildEvent.TaskStateEvent t
                                    && t.state() == BuildEvent.TaskState.UP_TO_DATE)
                            .count() >= 4,
                    "les quatre tâches doivent être à jour");

            // Modifier une source : seule sa branche relance.
            Projects.file(temporary, "app/src/main/java/demo/app/App.java", """
                    package demo.app;

                    import demo.core.Textes;

                    public final class App {
                        private App() { }

                        public static String bienvenue() {
                            return Textes.joindre(" ", "Encore", "bonjour !");
                        }
                    }
                    """);
            List<BuildEvent> third = session.build(temporary);
            assertTrue(last(third, BuildEvent.BuildFinished.class).success());
            assertTrue(third.stream().noneMatch(e ->
                            e instanceof BuildEvent.TaskStateEvent t
                                    && t.state() == BuildEvent.TaskState.STARTED
                                    && t.taskName().startsWith("core:")),
                    "le module amont ne doit pas se relancer");

            // État puis arrêt propre. La retombée du serveur à IDLE (retrait du
            // build de la carte des builds actifs) suit l'ENVOI de la trame de
            // fin : un client rapide peut interroger l'état AVANT la transition.
            // On attend la retombée, borné — la course n'est pas le sujet du test.
            Status state = session.status();
            for (int i = 0; i < 150 && state.state() != EngineState.IDLE; i++) {
                Thread.sleep(20);
                state = session.status();
            }
            assertEquals(EngineState.IDLE, state.state());
            assertTrue(state.capabilities().contains("build"));
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void projectWithoutModelFailureCleanWithoutBreakChannel() throws Exception {
        Path empty = temporary.resolve("projet-vide");
        java.nio.file.Files.createDirectories(empty);
        try (Session session = Session.start()) {
            session.handshakeOfMain();
            List<BuildEvent> events = session.build(empty);
            BuildEvent.BuildFinished end = last(events,
                    BuildEvent.BuildFinished.class);
            assertTrue(!end.success(), "le build doit échouer proprement");
            assertTrue(end.message().contains("forge.json"),
                    "le message doit citer le fichier manquant : " + end.message());
            // Le canal survit : un second build sur un vrai projet fonctionne.
            Path project = temporary.resolve("projet-ok");
            Projects.projectTwoModules(project);
            BuildEvent.BuildFinished end2 = last(session.build(project),
                    BuildEvent.BuildFinished.class);
            assertTrue(end2.success(), "le moteur doit rester utilisable après l'échec");
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void diagnosticOfCompilationCrossesChannel() throws Exception {
        Projects.projectTwoModules(temporary);
        Projects.file(temporary, "core/src/main/java/demo/core/Fautif.java", """
                package demo.core;

                public class Fautif {
                    int calcul() { return inconnu; }
                }
                """);
        try (Session session = Session.start()) {
            session.handshakeOfMain();
            List<BuildEvent> events = session.build(temporary);
            BuildEvent.BuildFinished end = last(events,
                    BuildEvent.BuildFinished.class);
            assertTrue(!end.success());
            assertEquals("core:compileJava", end.failedTask());
            BuildEvent.DiagnosticEvent diagnostic = events.stream()
                    .filter(e -> e instanceof BuildEvent.DiagnosticEvent)
                    .map(e -> (BuildEvent.DiagnosticEvent) e)
                    .filter(of -> of.file().endsWith("Fautif.java"))
                    .findFirst().orElseThrow();
            assertEquals(4, diagnostic.line(), "l'erreur est ligne 4 (return fautif)");
            assertTrue(diagnostic.column() > 0);
            assertEquals("java-compiler", diagnostic.tool());
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void syncNeCompileNeverAndAnnouncedCapacity() throws Exception {
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(2);
            Status state = session.status();
            assertTrue(state.capabilities().contains("sync"),
                    "le moteur annonce la capacité sync : " + state.capabilities());

            List<BuildEvent> events = session.sync(temporary);
            BuildEvent.BuildFinished end = last(events,
                    BuildEvent.BuildFinished.class);
            assertTrue(end.success(), "le sync doit réussir : " + end.message());

            List<String> tasksExecuted = events.stream()
                    .filter(e -> e instanceof BuildEvent.TaskStateEvent t
                            && t.state() == BuildEvent.TaskState.SUCCEEDED)
                    .map(e -> ((BuildEvent.TaskStateEvent) e).taskName())
                    .toList();
            assertEquals(List.of("app:resolveDependencies", "core:resolveDependencies")
                    .stream().sorted().toList(),
                    tasksExecuted.stream().sorted().toList(),
                    "un sync n'exécute QUE la résolution des dépendances");
            assertTrue(events.stream().noneMatch(e ->
                            e instanceof BuildEvent.TaskStateEvent t
                                    && t.taskName().contains("compile")),
                    "aucune tâche de compilation dans un sync");
            assertTrue(events.stream().anyMatch(e ->
                            e instanceof BuildEvent.LogEvent l && l.message()
                                    .startsWith("sync")),
                    "le journal annonce le sync");

            // Un build complet APRÈS un sync : la résolution est à jour, la
            // compilation reste à faire — les deux mondes coexistent.
            List<BuildEvent> build = session.build(temporary);
            assertTrue(last(build, BuildEvent.BuildFinished.class).success());
            assertTrue(build.stream().anyMatch(e ->
                            e instanceof BuildEvent.TaskStateEvent t
                                    && t.state() == BuildEvent.TaskState.UP_TO_DATE
                                    && t.taskName().endsWith(":resolveDependencies")),
                    "le build voit la résolution faite par le sync comme à jour");
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void ConsoleOfEngineComposedTasksAndVerdict() throws Exception {
        // Protocole 4 (D-21) : les lignes de console partent COMPOSÉES par le moteur —
        // une ligne de journal par tâche à son issue, un verdict final décompté, et
        // RIEN de plus au niveau par défaut (l'annonce « build de … » en INFO est
        // triée côté moteur, comme un -q de Gradle tait le superflu).
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(4);

            List<BuildEvent> events = session.build(temporary,
                    BuildEvent.LogEvent.LogLevel.LIFECYCLE);
            assertTrue(last(events, BuildEvent.BuildFinished.class).success());

            List<String> linesConsole = events.stream()
                    .filter(e -> e instanceof BuildEvent.LogEvent l
                            && l.level() == BuildEvent.LogEvent.LogLevel.LIFECYCLE)
                    .map(e -> ((BuildEvent.LogEvent) e).message())
                    .toList();
            long tasksAtTheEnd = events.stream()
                    .filter(e -> e instanceof BuildEvent.TaskStateEvent t
                            && t.state() != BuildEvent.TaskState.STARTED)
                    .count();
            assertEquals(tasksAtTheEnd,
                    linesConsole.stream().filter(l -> l.startsWith("> Tâche ")).count(),
                    "une ligne de console par tâche à son issue");
            assertTrue(linesConsole.stream().anyMatch(l -> l.startsWith("BUILD RÉUSSI en")),
                    "le verdict clôt la console : " + linesConsole);
            assertTrue(events.stream().noneMatch(e -> e instanceof BuildEvent.LogEvent l
                            && l.message().startsWith("build de ")),
                    "au niveau par défaut, l'annonce INFO est triée côté moteur");
            // Le verdict est la DERNIÈRE ligne : rien ne suit le BuildFinished.
            assertEquals(BuildEvent.BuildFinished.class,
                    events.get(events.size() - 1).getClass());
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void levelInfoOfEngineResolvesLinesInformation() throws Exception {
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(4);
            List<BuildEvent> events = session.build(temporary,
                    BuildEvent.LogEvent.LogLevel.INFO);
            assertTrue(last(events, BuildEvent.BuildFinished.class).success());
            assertTrue(events.stream().anyMatch(e -> e instanceof BuildEvent.LogEvent l
                            && l.message().startsWith("build de ")),
                    "au niveau INFO, l'annonce de build revient (l'équivalent du -i)");
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void levelErrorTaitConsoleButStepStructure() throws Exception {
        // Console silencieuse (l'équivalent du -q de Gradle) : plus AUCUNE ligne de
        // tâche ni de verdict — mais le flux STRUCTURÉ reste entier (états de tâches,
        // progression, fin) : c'est lui qui nourrit barre et verdict d'interface.
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(4);
            List<BuildEvent> events = session.build(temporary,
                    BuildEvent.LogEvent.LogLevel.ERROR);
            assertTrue(last(events, BuildEvent.BuildFinished.class).success());
            assertTrue(events.stream().anyMatch(e ->
                            e instanceof BuildEvent.TaskStateEvent t
                                    && t.state() == BuildEvent.TaskState.SUCCEEDED),
                    "les états de tâches restent émis (flux structuré)");
            assertTrue(events.stream().noneMatch(e -> e instanceof BuildEvent.LogEvent),
                    "aucune ligne de journal au niveau ERROR sur un build réussi — reçues : "
                            + events.stream()
                            .filter(e -> e instanceof BuildEvent.LogEvent)
                            .map(e -> e.toString())
                            .toList());
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void shellOfBeforeProtocol4NeReceivesNoneLineComposed() throws Exception {
        // Une coquille qui négocie la version 3 compose ENCORE ses lignes depuis les
        // événements structurés : le moteur ne doit RIEN lui envoyer de composé —
        // sinon sa console afficherait chaque tâche deux fois.
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(3);
            List<BuildEvent> events = session.build(temporary);
            assertTrue(last(events, BuildEvent.BuildFinished.class).success());
            assertTrue(events.stream().noneMatch(e -> e instanceof BuildEvent.LogEvent l
                            && l.message().startsWith("> Tâche")),
                    "aucune ligne de tâche composée vers une coquille ancienne");
            assertTrue(events.stream().noneMatch(e -> e instanceof BuildEvent.LogEvent l
                            && l.message().startsWith("BUILD ")),
                    "aucun verdict composé vers une coquille ancienne");
            assertTrue(events.stream().anyMatch(e -> e instanceof BuildEvent.LogEvent l
                            && l.message().startsWith("build de ")),
                    "le comportement d'avant tient : l'INFO n'est pas trié pour elle");
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void pressureOfMemoryRefusedUnderProtocol13() throws Exception {
        // Protocole 13 (chantier 1) : une trame MEMORY_PRESSURE d'un canal qui
        // n'a PAS négocié 13 dénonce un canal désordonné — refus PROTOCOL_ERROR,
        // le canal se ferme (motif TASKS_REQUEST d'un protocole inférieur).
        try (Session session = Session.start()) {
            session.handshakeOfMain(9);
            session.writePublic(FrameType.MEMORY_PRESSURE,
                    out -> MessageIO.writeMemoryPressure(out, true));
            Frame refused = session.readFramePublic();
            assertEquals(FrameType.PROTOCOL_ERROR, refused.type(),
                    "la notification mémoire est refusée sous le protocole 13");
        }
    }

    @Test
    @Timeout(60)
    void pressureOfMemoryAcceptedAtProtocol13WithoutResponse() throws Exception {
        // À 13 : la notification est une REQUÊTE SANS RÉPONSE — le moteur
        // relance la pression vers son travailleur sur SON fil (jamais derrière
        // une compilation) et le canal reste VIVANT : la sonde d'état qui suit
        // doit être servie normalement.
        try (Session session = Session.start()) {
            session.handshakeOfMain(13);
            session.writePublic(FrameType.MEMORY_PRESSURE,
                    out -> MessageIO.writeMemoryPressure(out, true));
            // Le fil du relais vit sa vie : lui laisser une seconde.
            Thread.sleep(1_000);
            // La preuve que le canal n'a pas cassé : l'état répond.
            Status status = session.status();
            assertNotNull(status, "le moteur répond à la sonde après la notification");
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void diagnosticOfCompilationComposedLineAtLevelEcho() throws Exception {
        // Protocole 4 : l'erreur de compilation garde son événement structuré (pour
        // l'éditeur) ET arrive en ligne de console composée par le moteur, au niveau
        // de sévérité correspondant (ERROR — jamais trié).
        Projects.projectTwoModules(temporary);
        Projects.file(temporary, "core/src/main/java/demo/core/Fautif.java", """
                package demo.core;

                public class Fautif {
                    int calcul() { return inconnu; }
                }
                """);
        try (Session session = Session.start()) {
            session.handshakeOfMain(4);
            List<BuildEvent> events = session.build(temporary,
                    BuildEvent.LogEvent.LogLevel.ERROR);
            assertTrue(!last(events, BuildEvent.BuildFinished.class).success());
            assertTrue(events.stream().anyMatch(e -> e instanceof BuildEvent.LogEvent l
                            && l.level() == BuildEvent.LogEvent.LogLevel.ERROR
                            && l.message().startsWith("error: ")
                            && l.message().contains("Fautif.java")),
                    "la ligne de diagnostic est composée par le moteur (R3 : sévérité"
                            + " dans la ligne), même au niveau ERROR");
            assertTrue(events.stream().anyMatch(e ->
                            e instanceof BuildEvent.TaskStateEvent t
                                    && t.state() == BuildEvent.TaskState.FAILED
                                    && t.taskName().equals("core:compileJava")),
                    "l'état structuré de la tâche fautive reste émis");
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void directoryOfTasksOnChannel() throws Exception {
        // Protocole 5-6 (D-22/D-23) : TASKS_REQUEST → TASKS en une trame. Le
        // moteur énumère CE QUI PEUT TOURNER — concrets (groupés, décrits) +
        // cycle de vie (assemble, build honnête, clean) — la coquille affiche
        // sans deviner.
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(6);
            TasksResponse directory = session.directory(temporary);
            assertEquals(temporary.toString(), directory.projectRoot());
            List<String> names = directory.tasks().stream()
                    .map(TaskDescription::name).toList();
            assertEquals(List.of("app:compileJava", "app:compileTestJava",
                            "app:jar", "app:resolveDependencies",
                            "core:compileJava", "core:compileTestJava", "core:jar",
                            "core:resolveDependencies", "app:test", "core:test",
                            "assemble", "build", "check", "test", "classes",
                            "testClasses", "help", "tasks", "projects",
                            "properties", "dependencies", "clean"), names,
                    "dix tâches concrètes (source set de test, lot L3) + cycle de vie "
                            + "en fin (assemble, build, check, test, classes, clean —"
                            + " l'agrégat test existe désormais, une vraie tâche le"
                            + " porte ; classes depuis le rapport v0.4.12)");
            TaskDescription compile = directory.tasks().stream()
                    .filter(t -> t.name().equals("app:compileJava")).findFirst().orElseThrow();
            assertEquals("build", compile.group());
            assertTrue(compile.description().contains("Java"),
                    "la description dit ce que fait la tâche : " + compile.description());
            assertTrue(compile.dependencies().contains("app:resolveDependencies"));
            assertTrue(compile.dependencies().contains("core:compileJava"),
                    "les dépendances de projet sont citées");
            TaskDescription assemble = directory.tasks().stream()
                    .filter(t -> t.name().equals("assemble")).findFirst().orElseThrow();
            assertTrue(assemble.lifecycle());
            assertEquals(List.of("app:jar", "core:jar"), assemble.dependencies(),
                    "assemble agrège les sorties terminales des deux modules");
            // build (protocole 6, D-23) : l'alias HONNÊTE — sans vérification il
            // vaut assemble, ses dépendances le MONTRENT et sa description le DIT.
            TaskDescription build = directory.tasks().stream()
                    .filter(t -> t.name().equals("build")).findFirst().orElseThrow();
            assertTrue(build.lifecycle());
            assertEquals(List.of("app:jar", "core:jar", "app:test", "core:test"),
                    build.dependencies(),
                    "build = assemble + les vérifications EXISTANTES (lot L3 : les"
                            + " tests existent désormais) — les dépendances le"
                            + " disent, pas la promesse");
            assertTrue(build.description().contains("assemble"),
                    "la description de build dit ce qu'il vaut : "
                            + build.description());
            // Lot L3 : test et check EXISTENT désormais (une vraie tâche :test
            // les porte) — lint reste promis seulement quand une tâche :lint
            // existera. Aucun alias sans tâche.
            assertTrue(directory.tasks().stream().noneMatch(t ->
                            t.name().equals("lint")),
                    "lint n'est pas promis sans tâche de lint");
            assertTrue(directory.tasks().stream().anyMatch(t ->
                            t.name().equals("test")),
                    "l'agrégat test existe : une vraie tâche :test le porte (F-6 fermé)");
            TaskDescription clean = directory.tasks().stream()
                    .filter(t -> t.name().equals("clean")).findFirst().orElseThrow();
            assertTrue(clean.lifecycle());
            assertEquals(List.of(), clean.dependencies());
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void directoryPerUnderTogetherOfModules() throws Exception {
        // Protocole 6 (D-23) : TASKS_REQUEST porte des modules — la vue de core
        // (l'équivalent de gradlew :core:tasks) expose ses concrets + SES
        // agrégats (core:assemble, core:clean) ; jamais l'assemble global
        // redéfini en silence.
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(6);
            TasksResponse view = session.directory(temporary, List.of("core"));
            List<String> names = view.tasks().stream()
                    .map(TaskDescription::name).toList();
            assertEquals(List.of("core:compileJava", "core:compileTestJava",
                    "core:jar", "core:resolveDependencies", "core:test",
                    "core:assemble", "core:classes", "core:clean"), names,
                    "la vue sous-ensemble : les concrets du module + SES agrégats "
                            + "(core:classes compris, rapport appareil v0.4.12)");
            TaskDescription assembleCore = view.tasks().stream()
                    .filter(t -> t.name().equals("core:assemble")).findFirst().orElseThrow();
            assertTrue(assembleCore.lifecycle());
            assertEquals(List.of("core:jar"), assembleCore.dependencies(),
                    "core:assemble agrège les sorties de core SEULEMENT");
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void moduleUnknownInDirectoryRefusedOnChannel() throws Exception {
        // Un module inconnu est une erreur de la DEMANDE : INTERNAL_ERROR honnête
        // (modules disponibles cités), le moteur reste vivant.
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(6);
            session.writePublic(FrameType.TASKS_REQUEST, out ->
                    MessageIO.writeTasksRequest(out,
                            new TasksRequest(temporary.toString(), List.of("zork"))));
            Frame response = session.readFramePublic();
            assertEquals(FrameType.INTERNAL_ERROR, response.type(),
                    "le refus d'un module inconnu est une erreur de demande");
            String message = MessageIO.readErrorMessage(new DataInputStream(
                    new ByteArrayInputStream(response.payload())));
            assertTrue(message.contains("zork") && message.contains("core"),
                    "le refus cite le fautif et les modules disponibles : " + message);
            // Le moteur reste vivant : le répertoire complet répond encore.
            // 22 depuis D-44 : les cinq tâches d'aide et testClasses
            // s'ajoutent au répertoire (les agrégats conditionnels inclus).
            assertEquals(22, session.directory(temporary).tasks().size(),
                    "le canal a survécu à la mauvaise question (classes compris)");
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void buildAsAliasBuiltAllOnChannel() throws Exception {
        // build (protocole 6, D-23) : l'alias honnête — sans vérification il
        // exécute la clôture d'assemble, l'agrégat réussit comme une tâche.
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(6);
            List<BuildEvent> events = session.build(temporary,
                    List.of("build"));
            assertTrue(last(events, BuildEvent.BuildFinished.class).success());
            List<String> executed = tasksSucceeded(events);
            assertEquals(List.of("app:compileJava", "app:compileTestJava",
                    "app:jar", "app:resolveDependencies", "app:test", "build",
                    "core:compileJava", "core:compileTestJava", "core:jar",
                    "core:resolveDependencies", "core:test"), executed,
                    "build exécute tout le graphe + l'agrégat — assemble ET"
                            + " vérifications, l'alias honnête a grandi (lot L3)");
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void buildOfModuleSingleNeBuiltThatModule() throws Exception {
        // core:assemble (protocole 6) : le nom EST le périmètre — la clôture de
        // core, jamais app.
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(6);
            List<BuildEvent> events = session.build(temporary,
                    List.of("core:assemble"));
            assertTrue(last(events, BuildEvent.BuildFinished.class).success());
            assertEquals(List.of("core:assemble", "core:compileJava", "core:jar",
                    "core:resolveDependencies"), tasksSucceeded(events),
                    "core:assemble construit core, rien d'autre");
            assertTrue(Files.isDirectory(temporary.resolve("core").resolve("build")
                    .resolve("classes")), "les sorties de core existent");
            assertFalse(Files.exists(temporary.resolve("app").resolve("build")),
                    "les sorties de app n'existent PAS");
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void taskRefusedOutsideProtocolCinq() throws Exception {
        // Une coquille qui n'a pas négocié le protocole 5 n'a pas à parler
        // TASKS_REQUEST ; si elle le fait quand même, le canal est désordonné :
        // PROTOCOL_ERROR puis fermeture (le contrat des trames inattendues).
        try (Session session = Session.start()) {
            session.handshakeOfMain(4);
            session.writePublic(FrameType.TASKS_REQUEST, out ->
                    MessageIO.writeTasksRequest(out,
                            new TasksRequest(temporary.toString())));
            Frame response = session.readFramePublic();
            assertEquals(FrameType.PROTOCOL_ERROR, response.type());
        }
    }

    @Test
    @Timeout(60)
    void buildTargetedOnTaskNExecutesThatClosure() throws Exception {
        // La cible du build est un ARGUMENT (protocole 5) : demander
        // core:compileJava exécute resolveDependencies + compileJava — jamais le
        // jar, jamais app. La clôture se calcule côté moteur.
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(5);
            List<BuildEvent> events = session.build(temporary,
                    List.of("core:compileJava"));
            BuildEvent.BuildFinished end = last(events, BuildEvent.BuildFinished.class);
            assertTrue(end.success(), "le build ciblé doit réussir : " + end.message());
            List<String> executed = events.stream()
                    .filter(e -> e instanceof BuildEvent.TaskStateEvent t
                            && t.state() == BuildEvent.TaskState.SUCCEEDED)
                    .map(e -> ((BuildEvent.TaskStateEvent) e).taskName()).sorted().toList();
            assertEquals(List.of("core:compileJava", "core:resolveDependencies"), executed,
                    "seule la clôture demandée s'exécute");
            assertTrue(Files.isDirectory(temporary.resolve("core").resolve("build")
                            .resolve("classes")),
                    "les sorties de la cible existent");
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void buildAssembleBuiltAllOutputs() throws Exception {
        // assemble = la clôture des terminales + l'agrégat : tout le graphe concret
        // s'exécute et la tâche de cycle de vie elle-même réussit (elle ne fait
        // rien : son travail est ses dépendances).
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(5);
            List<BuildEvent> events = session.build(temporary,
                    List.of("assemble"));
            assertTrue(last(events, BuildEvent.BuildFinished.class).success());
            List<String> succeeded = events.stream()
                    .filter(e -> e instanceof BuildEvent.TaskStateEvent t
                            && t.state() == BuildEvent.TaskState.SUCCEEDED)
                    .map(e -> ((BuildEvent.TaskStateEvent) e).taskName()).sorted().toList();
            assertEquals(List.of("app:compileJava", "app:jar", "app:resolveDependencies",
                            "assemble", "core:compileJava", "core:jar",
                            "core:resolveDependencies"), succeeded,
                    "toutes les tâches + l'agrégat ont tourné");
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void buildCleanRemovedOutputsStepSources() throws Exception {
        // clean demandé seul : le build/ du projet disparaît, les sources et
        // l'état .forge/ (empreintes) restent — le modèle du clean de Gradle.
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(5);
            assertTrue(last(session.build(temporary),
                    BuildEvent.BuildFinished.class).success());
            assertTrue(Files.isDirectory(temporary.resolve("core").resolve("build")),
                    "le premier build a produit des sorties");
            List<BuildEvent> cleanup = session.build(temporary, List.of("clean"));
            assertTrue(last(cleanup, BuildEvent.BuildFinished.class).success());
            assertFalse(Files.exists(temporary.resolve("core").resolve("build")),
                    "le répertoire build/ du module doit disparaître");
            assertTrue(Files.exists(temporary.resolve("core").resolve("src")
                            .resolve("main").resolve("java").resolve("demo")
                            .resolve("core").resolve("Textes.java")),
                    "les sources ne sont jamais touchées");
            assertTrue(Files.isDirectory(temporary.resolve(".forge")),
                    "l'état .forge/ (empreintes) survit au clean");
            session.stop();
        }
    }

    // ---- Espace de travail (protocole 15, chantier 8) -----------------------

    @Test
    @Timeout(60)
    void workspaceOpenServesTheModelOnTheChannel() throws Exception {
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(15);
            session.writePublic(FrameType.WORKSPACE_OPEN, out ->
                    MessageIO.writeWorkspaceOpen(out,
                            new WorkspaceOpen(temporary.toString())));
            Frame response = session.readFramePublic();
            assertEquals(FrameType.WORKSPACE_MODEL, response.type(),
                    "la réponse est le modèle de l'espace de travail");
            WorkspaceModel model = MessageIO.readWorkspaceModel(
                    new DataInputStream(new ByteArrayInputStream(response.payload())));
            assertEquals(temporary.toString(), model.projectRoot());
            assertEquals(2, model.modules().size(), "core et app");
            assertEquals(List.of("app", "core"),
                    model.modules().stream().map(m -> m.name()).sorted().toList());
            assertTrue(model.modules().get(0).sourceRoots().stream()
                    .anyMatch(source -> source.endsWith("src/main/java")),
                    "les racines sources sont absolues et réelles : "
                            + model.modules().get(0).sourceRoots());
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void workspaceClasspathEmptyBeforeResolutionIsNotAnError() throws Exception {
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(15);
            session.writePublic(FrameType.WORKSPACE_CLASSPATH, out ->
                    MessageIO.writeWorkspaceClasspathRequest(out,
                            new WorkspaceClasspathRequest(temporary.toString(), "app",
                                    WorkspaceClasspathRequest.SCOPE_COMPILE)));
            Frame response = session.readFramePublic();
            assertEquals(FrameType.WORKSPACE_CLASSPATHS, response.type());
            WorkspaceClasspaths classpath = MessageIO.readWorkspaceClasspaths(
                    new DataInputStream(new ByteArrayInputStream(response.payload())));
            assertFalse(classpath.resolved(),
                    "la résolution n'a pas tourné — le contrat le dit, pas une erreur");
            assertTrue(classpath.entries().isEmpty());
            session.stop();
        }
    }

    @Test
    @Timeout(60)
    void workspaceFrameWithoutProtocol15IsRefusedAndClosesTheChannel() throws Exception {
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(14);
            session.writePublic(FrameType.WORKSPACE_OPEN, out ->
                    MessageIO.writeWorkspaceOpen(out,
                            new WorkspaceOpen(temporary.toString())));
            Frame response = session.readFramePublic();
            assertEquals(FrameType.PROTOCOL_ERROR, response.type(),
                    "le refus suit le motif TASKS_REQUEST");
            String message = MessageIO.readErrorMessage(
                    new DataInputStream(new ByteArrayInputStream(response.payload())));
            assertTrue(message.contains("15"),
                    "le message cite la version exigée : " + message);
            // Le refus coupe la boucle de lecture du serveur (return false) :
            // la fermeture du try-with-resources joint son fil — un fil qui
            // survivrait au refus ferait échouer le join du close() en 10 s
            // et le test par le délai.
        }
    }

    @Test
    @Timeout(120)
    void workspaceChangedNotificationsFollowTheBuild() throws Exception {
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(15);
            // Un lecteur de fond collecte TOUT ce qui suit le BuildFinished :
            // les notifications workspace ne sont pas des événements de build.
            List<Frame> after = new java.util.concurrent.CopyOnWriteArrayList<>();
            final Session sessionFinal = session;
            Thread reader = new Thread(() -> {
                try {
                    Frame frame;
                    while ((frame = sessionFinal.readFramePublic()) != null) {
                        after.add(frame);
                    }
                } catch (Exception closed) {
                    // Fin de session : normale.
                }
            }, "lecteur-notifications");
            reader.setDaemon(true);
            List<BuildEvent> events = session.build(temporary);
            assertTrue(last(events, BuildEvent.BuildFinished.class).success(),
                    "le build réussit");
            reader.start();
            Thread.sleep(1500);
            List<WorkspaceChanged> changed = new ArrayList<>();
            for (Frame frame : after) {
                if (frame.type() == FrameType.WORKSPACE_CHANGED) {
                    changed.add(MessageIO.readWorkspaceChanged(
                            new DataInputStream(new ByteArrayInputStream(
                                    frame.payload()))));
                }
            }
            // Premier build : le modèle a changé (première lecture) ET la
            // résolution a tourné — les DEUX modules sont notifiés des deux.
            assertTrue(changed.stream().anyMatch(c ->
                            WorkspaceChanged.WHAT_MODEL.equals(c.what())
                                    && "core".equals(c.module())),
                    "le modèle changé de core est notifié : " + changed);
            assertTrue(changed.stream().anyMatch(c ->
                            WorkspaceChanged.WHAT_MODEL.equals(c.what())
                                    && "app".equals(c.module())),
                    "le modèle changé de app est notifié : " + changed);
            assertTrue(changed.stream().anyMatch(c ->
                            WorkspaceChanged.WHAT_CLASSPATH.equals(c.what())
                                    && "core".equals(c.module())),
                    "le classpath résolu de core est notifié : " + changed);
            assertTrue(changed.stream().anyMatch(c ->
                            WorkspaceChanged.WHAT_CLASSPATH.equals(c.what())
                                    && "app".equals(c.module())),
                    "le classpath résolu de app est notifié : " + changed);
            // Un avis PAR module et nature — jamais le spam.
            long models = changed.stream()
                    .filter(c -> WorkspaceChanged.WHAT_MODEL.equals(c.what())).count();
            assertTrue(models <= 2, "au plus UN avis modèle par module : " + changed);
            // Pas de session.stop() ici : le lecteur de fond tient le canal —
            // la fermeture du try-with-resources coupe le tuyau, le lecteur
            // voit l'EOF et meurt (il est démon).
        }
    }

    @Test
    @Timeout(60)
    void taskUnknownFailsCleanlyWithCandidates() throws Exception {
        // Le refus de Gradle : le nom fautif est cité, les candidats suivent —
        // jamais un écroulement du canal.
        Projects.projectTwoModules(temporary);
        try (Session session = Session.start()) {
            session.handshakeOfMain(5);
            List<BuildEvent> events = session.build(temporary,
                    List.of("app:dex"));
            BuildEvent.BuildFinished end = last(events, BuildEvent.BuildFinished.class);
            assertFalse(end.success(), "une cible inconnue échoue");
            assertTrue(end.message().contains("app:dex"),
                    "le nom fautif est cité : " + end.message());
            assertTrue(end.message().contains("app:jar"),
                    "les candidats disponibles accompagnent le refus");
            session.stop();
        }
    }

    /**
     * Récupère le dernier événement du type demandé.
     */
    /** Les noms des tâches réussies d'un build, triés — le décompte réel. */
    private static List<String> tasksSucceeded(List<BuildEvent> events) {
        return events.stream()
                .filter(e -> e instanceof BuildEvent.TaskStateEvent t
                        && t.state() == BuildEvent.TaskState.SUCCEEDED)
                .map(e -> ((BuildEvent.TaskStateEvent) e).taskName()).sorted().toList();
    }

    private static <T extends BuildEvent> T last(List<BuildEvent> events,
                                                    Class<T> type) {
        T found = null;
        for (BuildEvent event : events) {
            if (type.isInstance(event)) {
                found = type.cast(event);
            }
        }
        if (found == null) {
            throw new AssertionError("aucun événement " + type.getSimpleName()
                    + " reçu");
        }
        return found;
    }

    /**
     * Session de test : le serveur tourne sur des tuyaux, le test joue la coquille.
     */
    private static final class Session implements AutoCloseable {

        private final BuildEngineServer server;
        private final Thread thread;
        private final FrameWriter toEngine;
        private final FrameReader ofEngine;
        private final PipedOutputStream exitedToEngine;
        private long correlation;

        private Session(BuildEngineServer server, Thread thread, FrameWriter toEngine,
                        FrameReader ofEngine, PipedOutputStream exitedToEngine) {
            this.server = server;
            this.thread = thread;
            this.toEngine = toEngine;
            this.ofEngine = ofEngine;
            this.exitedToEngine = exitedToEngine;
        }

        static Session start() throws IOException {
            PipedOutputStream toEngineOut = new PipedOutputStream();
            PipedInputStream engineIn = new PipedInputStream(toEngineOut, 1 << 16);
            PipedOutputStream engineOut = new PipedOutputStream();
            PipedInputStream sinceEngine = new PipedInputStream(engineOut, 1 << 16);

            BuildEngineServer server = new BuildEngineServer(engineOut, System.err);
            Thread thread = new Thread(() -> {
                try {
                    server.serve(engineIn);
                } catch (IOException e) {
                    // Fermeture du tuyau en fin de test : normale.
                }
            }, "serveur-moteur-test");
            thread.setDaemon(true);
            thread.start();

            Session session = new Session(server, thread,
                    new FrameWriter(toEngineOut), new FrameReader(sinceEngine),
                    toEngineOut);
            // Poignée de main initiale du moteur.
            Frame hello = session.readFrame();
            assertEquals(FrameType.HELLO, hello.type());
            return session;
        }

        /** Poignée de main complète : CLIENT_HELLO et accusé. */
        void handshakeOfMain() throws IOException {
            handshakeOfMain(1);
        }

        /** Poignée de main complète à une version de protocole donnée. */
        void handshakeOfMain(int version) throws IOException {
            write(FrameType.CLIENT_HELLO, out -> MessageIO.writeClientHello(out,
                    new ClientHello("0.1.0-test", version)));
            assertEquals(FrameType.CLIENT_HELLO, readFrame().type());
        }

        /** Lance un build et collecte tous les événements jusqu'à la fin. */
        List<BuildEvent> build(Path root) throws IOException {
            return build(root, (BuildEvent.LogEvent.LogLevel) null);
        }

        /** Lance un build au niveau de console demandé et collecte les événements. */
        List<BuildEvent> build(Path root, BuildEvent.LogEvent.LogLevel consoleLevel)
                throws IOException {
            return request(FrameType.START_BUILD, root, consoleLevel);
        }

        /** Lance un build CIBLÉ (protocole 5) : la liste des tâches demandées
         *  part avec la requête — la clôture se calcule côté moteur. */
        List<BuildEvent> build(Path root, List<String> tasks) throws IOException {
            return requestTargeted(FrameType.START_BUILD, root, tasks);
        }

        /** Lance un sync (protocole 2) et collecte les événements jusqu'à la fin. */
        List<BuildEvent> sync(Path root) throws IOException {
            return request(FrameType.SYNC_BUILD, root, null);
        }

        /** Envoie START_BUILD ou SYNC_BUILD au niveau de console donné (null : défaut). */
        List<BuildEvent> request(FrameType type, Path root,
                                 BuildEvent.LogEvent.LogLevel consoleLevel) throws IOException {
            return requestTargeted(type, root, null, consoleLevel);
        }

        /** Envoie une requête de build avec une cible (protocole 5, null : graphe
         *  complet) au niveau de console défaut. */
        List<BuildEvent> requestTargeted(FrameType type, Path root, List<String> tasks)
                throws IOException {
            return requestTargeted(type, root, tasks, null);
        }

        /** Requête complète : cible + niveau de console. */
        List<BuildEvent> requestTargeted(FrameType type, Path root, List<String> tasks,
                                       BuildEvent.LogEvent.LogLevel consoleLevel)
                throws IOException {
            BuildRequest request = new BuildRequest("b" + (++correlation),
                    root.toString(),
                    new BuildOptions(2, false, false, false, 4096, "x86_64",
                            consoleLevel, tasks));
            write(type,
                    out -> MessageIO.writeBuildRequest(out, request));
            Frame acked = readFrame();
            assertEquals(FrameType.BUILD_STARTED, acked.type());
            assertEquals(request.buildId(),
                    MessageIO.readBuildStarted(new DataInputStream(
                            new ByteArrayInputStream(acked.payload()))).buildId());

            List<BuildEvent> events = new ArrayList<>();
            while (true) {
                Frame frame = readFrame();
                if (frame.type() != FrameType.BUILD_EVENT) {
                    throw new AssertionError("trame inattendue : " + frame.type());
                }
                BuildEvent event = MessageIO.readBuildEvent(new DataInputStream(
                        new ByteArrayInputStream(frame.payload())));
                events.add(event);
                if (event instanceof BuildEvent.BuildFinished) {
                    return events;
                }
            }
        }

        /** Demande le répertoire des tâches (protocole 5). */
        TasksResponse directory(Path root) throws IOException {
            return directory(root, null);
        }

        /** Demande le répertoire PAR SOUS-ENSEMBLE de modules (protocole 6,
         *  null ou vide : tout le projet). */
        TasksResponse directory(Path root, List<String> modules) throws IOException {
            write(FrameType.TASKS_REQUEST, out ->
                    MessageIO.writeTasksRequest(out,
                            new TasksRequest(root.toString(), modules)));
            Frame response = readFrame();
            assertEquals(FrameType.TASKS, response.type());
            return MessageIO.readTasksResponse(new DataInputStream(
                    new ByteArrayInputStream(response.payload())));
        }

        /** Écrit une trame brute (tests de contrat, hors helpers dédiés). */
        void writePublic(FrameType type, FrameWriter.PayloadWriter load)
                throws IOException {
            write(type, load);
        }

        /** Lit une trame brute (tests de contrat, hors helpers dédiés). */
        Frame readFramePublic() throws IOException {
            return readFrame();
        }

        /** Demande l'état du moteur. */
        Status status() throws IOException {
            write(FrameType.STATUS_REQUEST, out -> { });
            Frame response = readFrame();
            assertEquals(FrameType.STATUS, response.type());
            return MessageIO.readStatus(new DataInputStream(
                    new ByteArrayInputStream(response.payload())));
        }

        /** Arrêt propre du moteur. */
        void stop() throws IOException, InterruptedException {
            write(FrameType.SHUTDOWN, out -> { });
            assertEquals(FrameType.SHUTDOWN, readFrame().type());
            exitedToEngine.close();
            thread.join(TimeUnit.SECONDS.toMillis(10));
        }

        private Frame readFrame() throws IOException {
            Frame frame = ofEngine.readFrame();
            if (frame == null) {
                throw new AssertionError("canal fermé avant la trame attendue");
            }
            return frame;
        }

        private void write(FrameType type, FrameWriter.PayloadWriter load)
                throws IOException {
            toEngine.write(type, ++correlation, load);
            toEngine.flush();
        }

        @Override
        public void close() {
            try {
                exitedToEngine.close();
            } catch (IOException ignored) {
                // Déjà fermé.
            }
            try {
                thread.join(TimeUnit.SECONDS.toMillis(10));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
