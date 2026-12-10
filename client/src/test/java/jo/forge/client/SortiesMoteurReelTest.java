package jo.forge.client;

import jo.forge.api.BuildEvent;
import jo.forge.api.BuildOptions;
import jo.forge.api.BuildRequest;
import jo.forge.api.BuildStarted;
import jo.forge.api.WorkspaceModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Les sorties du VRAI moteur en conditions réelles (la demande du 2026-12-10) :
 * le moteur de build complet vit dans un VRAI processus séparé
 * ({@code java}, exactement le geste de la coquille sur appareil), construit
 * un projet réel du dépôt sur le canal complet — et chaque événement qu'il
 * émet est AUDITÉ pour ce qu'une application hôte en fait : la cohérence du
 * cycle de vie des tâches, la progression monotone, la console composée PAR
 * le moteur (D-21), le verdict TOUJOURS dernier, le modèle d'espace de
 * travail lisible (protocole 15) et le canal intact après le build.
 *
 * <p>Pourquoi ce test ici : la fenêtre de grâce de l'hôte « moteur mort sans
 * verdict » (rapport appareil du 2026-12-10 — l'atelier qui embarque le
 * moteur) venait d'une attente bornée après l'accusé de DÉMARRAGE ; un build
 * réel dure des MINUTES et ses événements continuent de couler. Ce test FIXE
 * le contrat côté moteur : tant que les tâches vivent, les événements
 * coulent, et le verdict ferme le build — un hôte qui attend le verdict sans
 * délai a raison de l'attendre.</p>
 */
class SortiesMoteurReelTest {

    /** Racine du dépôt (le test tourne depuis le module client). */
    private static final Path ROOT_REPOSITORY = Path.of("..");

    @TempDir
    Path temporary;

    /** Le classpath courant : les classes api, client et engine du test. */
    private static String classpath() {
        return System.getProperty("java.class.path");
    }

    /** Le VRAI moteur de build en processus séparé (pas de --fake). */
    private static VmSpec moteurRéel() {
        return new VmSpec(List.of(classpath()),
                "jo.forge.engine.bootstrap.EngineMain", 512, List.of());
    }

    /** Une copie de travail de l'exemple (le build n'écrit jamais au dépôt). */
    private Path projetRéel(String example) throws IOException {
        Path source = ROOT_REPOSITORY.resolve("examples").resolve(example)
                .toAbsolutePath().normalize();
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isDirectory(source),
                "exemple introuvable : " + source);
        Path root = temporary.resolve(example);
        try (var walk = Files.walk(source)) {
            walk.filter(Files::isRegularFile).forEach(file -> {
                try {
                    Path target = root.resolve(
                            source.relativize(file).toString());
                    Files.createDirectories(target.getParent());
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
     * Tous les événements du canal, l'auditeur d'une coquille : chaque
     * événement est GARDÉ, et le verdict d'un build (son identifiant
     * connu à l'avance) complète le futur posé pour lui.
     */
    private static final class Flux implements Consumer<BuildEvent> {

        final List<BuildEvent> events = new CopyOnWriteArrayList<>();

        private final Map<String, CompletableFuture<BuildEvent.BuildFinished>>
                verdicts = new ConcurrentHashMap<>();

        /** Le futur du verdict d'un build, posé AVANT son démarrage. */
        CompletableFuture<BuildEvent.BuildFinished> verdictDe(String buildId) {
            return verdicts.computeIfAbsent(buildId,
                    id -> new CompletableFuture<>());
        }

        @Override
        public void accept(BuildEvent event) {
            events.add(event);
            if (event instanceof BuildEvent.BuildFinished fin) {
                CompletableFuture<BuildEvent.BuildFinished> attente =
                        verdicts.get(fin.buildId());
                if (attente != null) {
                    attente.complete(fin);
                }
            }
        }

        /** Les événements d'un genre donné, pour un build donné. */
        <T extends BuildEvent> List<T> of(Class<T> genre, String buildId) {
            List<T> trouvés = new ArrayList<>();
            for (BuildEvent event : events) {
                if (genre.isInstance(event) && event.buildId().equals(buildId)) {
                    trouvés.add(genre.cast(event));
                }
            }
            return trouvés;
        }
    }

    /**
     * L'AUDIT d'un build : ce qu'une hôte exploite, vérifié événement par
     * événement. Retourne le verdict attendu (le dernier événement du
     * build).
     */
    private BuildEvent.BuildFinished auditer(Flux flux, String buildId,
            boolean attendTravail) throws Exception {
        // 1. Tous les événements du build portent SON identifiant — une
        //    hôte route par là (sa fenêtre, son état, son journal).
        List<BuildEvent> duBuild = flux.events.stream()
                .filter(e -> e.buildId().equals(buildId)).toList();
        assertTrue(!duBuild.isEmpty(), "le build a vécu sur le canal");

        // 2. Le verdict est TOUJOURS le DERNIER événement du build : ce qui
        //    suit n'existe pas (une hôte ferme sa fenêtre au verdict).
        assertEquals(BuildEvent.BuildFinished.class,
                duBuild.get(duBuild.size() - 1).getClass(),
                "BuildFinished ferme le build : aucun événement après lui");
        BuildEvent.BuildFinished verdict =
                (BuildEvent.BuildFinished) duBuild.get(duBuild.size() - 1);
        assertTrue(verdict.success(), "le build réussit : " + verdict.message());
        assertTrue(verdict.durationMs() > 0, "la durée du verdict est réelle");

        // 3. Le cycle de vie des tâches : chaque tâche démarrée reçoit UN
        //    état terminal, une seule fois, APRÈS son STARTED — et une
        //    tâche UP-TO-DATE ou bloquée (SKIPPED) ne démarre jamais (une
        //    hôte qui anime ses lignes par état n'y verra jamais de
        //    fantôme).
        Map<String, List<BuildEvent.TaskState>> états = new LinkedHashMap<>();
        for (BuildEvent.TaskStateEvent tâche : flux.of(
                BuildEvent.TaskStateEvent.class, buildId)) {
            états.computeIfAbsent(tâche.taskName(), cle -> new ArrayList<>())
                    .add(tâche.state());
        }
        assertTrue(!états.isEmpty(), "des tâches ont vécu sur le canal : "
                + duBuild);
        for (Map.Entry<String, List<BuildEvent.TaskState>> tâche
                : états.entrySet()) {
            List<BuildEvent.TaskState> vécues = tâche.getValue();
            long démarrées = vécues.stream()
                    .filter(état -> état == BuildEvent.TaskState.STARTED).count();
            long finies = vécues.stream().filter(état ->
                    état != BuildEvent.TaskState.STARTED).count();
            assertTrue(finies <= 1,
                    "une tâche reçoit UN état terminal au plus : "
                            + tâche.getKey() + " -> " + vécues);
            if (démarrées > 0) {
                assertEquals(1, démarrées,
                        "une tâche ne démarre qu'une fois : " + tâche.getKey());
                assertEquals(2, vécues.size(),
                        "une tâche démarrée vit STARTED puis UN terminal : "
                                + tâche.getKey() + " -> " + vécues);
                assertEquals(BuildEvent.TaskState.STARTED, vécues.get(0),
                        "le STARTED ouvre la séquence : " + tâche.getKey());
                assertTrue(vécues.get(1) == BuildEvent.TaskState.SUCCEEDED
                                || vécues.get(1) == BuildEvent.TaskState.FAILED
                                || vécues.get(1) == BuildEvent.TaskState.NO_SOURCE,
                        "le terminal d'une tâche démarrée dit son sort : "
                                + tâche.getKey() + " -> " + vécues);
            } else {
                assertTrue(vécues.get(0) == BuildEvent.TaskState.UP_TO_DATE
                                || vécues.get(0) == BuildEvent.TaskState.SKIPPED,
                        "sans démarrage, l'état honnête est UP-TO-DATE ou"
                                + " SKIPPED : " + tâche.getKey() + " -> " + vécues);
            }
        }
        if (attendTravail) {
            assertTrue(états.values().stream().flatMap(List::stream)
                            .anyMatch(état -> état == BuildEvent.TaskState.SUCCEEDED),
                    "au moins une tâche a travaillé (premier build)");
        } else {
            assertTrue(états.values().stream().flatMap(List::stream).anyMatch(
                            état -> état == BuildEvent.TaskState.UP_TO_DATE),
                    "le second build lit des tâches UP-TO-DATE (l'incrémental"
                            + " d'une hôte)");
        }

        // 4. La progression : monotone, bornée par le total, CLOSE au total
        //    — une hôte qui anime une barre y lit un build sain.
        List<BuildEvent.ProgressEvent> progressions =
                flux.of(BuildEvent.ProgressEvent.class, buildId);
        assertTrue(!progressions.isEmpty(), "la progression a coulé");
        int fait = -1;
        for (BuildEvent.ProgressEvent progression : progressions) {
            assertTrue(progression.tasksDone() >= fait,
                    "la progression ne recule jamais : " + progression);
            assertTrue(progression.tasksDone() <= progression.tasksTotal(),
                    "la progression ne dépasse jamais le total : "
                            + progression);
            fait = progression.tasksDone();
        }
        assertEquals(progressions.get(progressions.size() - 1).tasksTotal(),
                fait, "la progression close le graphe : fait == total");

        // 5. La console composée PAR le moteur (D-21) : les lignes de
        //    tâches qu'une hôte affiche TELLES QUELLES — dans la LANGUE
        //    demandée par la requête (fr : « > Tâche », en : « > Task »).
        assertTrue(flux.of(BuildEvent.LogEvent.class, buildId).stream()
                        .anyMatch(ligne -> ligne.message().contains("> Tâche")),
                "les lignes « > Tâche » du moteur traversent le canal : "
                        + flux.of(BuildEvent.LogEvent.class, buildId));
        return verdict;
    }

    /**
     * L'AUDIT complet sur deux builds : le premier TRAVAILLE (le compilateur
     * réel, le travailleur chaud réel), le second lit l'incrémental — les
     * deux fois, chaque invariant d'une hôte vérifié, puis le modèle
     * d'espace de travail et l'arrêt propre.
     */
    @Test
    @Timeout(300)
    void sortiesDuBuildRéelCohérentesPourUnHôte() throws Exception {
        Path projet = projetRéel("multi-modules-java");
        Flux flux = new Flux();
        EngineClient client = EngineClient.launch(new JavaVmLauncher(),
                moteurRéel(), "0.1.0-test", flux, () -> { });

        // La poignée de main : le VRAI moteur, sa version, ses capacités.
        assertEquals(jo.forge.engine.EngineVersion.CURRENT,
                client.hello().engineVersion(),
                "la version du moteur réel se lit à la poignée de main");
        assertTrue(client.hello().capabilities().contains("build"),
                "le moteur réel annonce la capacité build : "
                        + client.hello().capabilities());

        // ---- Le PREMIER build : il travaille ----------------------------
        String buildId = "audit-" + System.currentTimeMillis();
        CompletableFuture<BuildEvent.BuildFinished> verdict =
                flux.verdictDe(buildId);
        BuildStarted démarrage = client.startBuild(new BuildRequest(buildId,
                projet.toString(), options())).get(60, TimeUnit.SECONDS);
        assertEquals(buildId, démarrage.buildId(),
                "l'accusé de démarrage porte l'identifiant");
        // Le verdict EST la synchronisation : arrivé, le build est clos et
        // son flux d'événements est complet (il est TOUJOURS le dernier).
        assertTrue(verdict.get(120, TimeUnit.SECONDS).success(),
                "le verdict du premier build arrive par le canal");
        auditer(flux, buildId, true);

        // 6. Le modèle d'espace de travail (protocole 15) : lisible par la
        //    même session, les modules du projet réel — l'éditeur d'une
        //    hôte y configure ses serveurs de langue.
        WorkspaceModel modèle = client.workspaceOpen(projet.toString())
                .get(60, TimeUnit.SECONDS);
        assertEquals(projet.toString(), modèle.projectRoot(),
                "le modèle d'espace de travail porte la racine demandée");
        assertTrue(modèle.modules().size() >= 2,
                "les modules de l'exemple vivent dans le modèle : "
                        + modèle.modules().size());

        // 7. Le canal est INTACT après le build : la sonde passe — une
        //    hôte garde SA session ouverte pour le build suivant.
        assertTrue(client.ping().get(10, TimeUnit.SECONDS) > 0,
                "le canal vit après le verdict");

        // ---- Le SECOND build : l'incrémental d'une hôte ------------------
        // Une hôte qui rebuild sans changement lit les tâches UP-TO-DATE —
        // jamais un démarrage fantôme, jamais un verdict manqué.
        String buildIdDeux = buildId + "-bis";
        CompletableFuture<BuildEvent.BuildFinished> verdictDeux =
                flux.verdictDe(buildIdDeux);
        client.startBuild(new BuildRequest(buildIdDeux, projet.toString(),
                options())).get(60, TimeUnit.SECONDS);
        assertTrue(verdictDeux.get(120, TimeUnit.SECONDS).success(),
                "le verdict du second build arrive par le canal");
        auditer(flux, buildIdDeux, false);

        // 8. L'arrêt propre : la session close, le moteur rend son code.
        client.shutdown().get(10, TimeUnit.SECONDS);
        assertEquals(0, client.awaitExit(),
                "le moteur réel s'arrête proprement (code 0)");
    }

    /** Les options d'une coquille réelle : graphe complet, console LIFECYCLE. */
    private static BuildOptions options() {
        return new BuildOptions(2, false, false, false, 4096, "x86_64",
                BuildEvent.LogEvent.LogLevel.LIFECYCLE, List.of(), "fr");
    }
}
