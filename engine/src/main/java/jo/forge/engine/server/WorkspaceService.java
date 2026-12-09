package jo.forge.engine.server;

import jo.forge.api.WorkspaceAar;
import jo.forge.api.WorkspaceAndroidData;
import jo.forge.api.WorkspaceBuildConfigField;
import jo.forge.api.WorkspaceClasspathEntry;
import jo.forge.api.WorkspaceClasspathRequest;
import jo.forge.api.WorkspaceClasspaths;
import jo.forge.api.WorkspaceModel;
import jo.forge.api.WorkspaceModule;
import jo.forge.api.WorkspacePrepared;
import jo.forge.api.WorkspacePreparedModule;
import jo.forge.api.WorkspaceResValue;
import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.AndroidFacet;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModelException;
import jo.forge.engine.model.ProjectModelLoader;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.pipeline.android.AndroidToolsLocator;
import jo.forge.engine.pipeline.java.ClasspathFile;
import jo.forge.engine.pipeline.java.JavaPipeline;
import jo.forge.engine.pipeline.java.KotlinCompiler;
import jo.forge.engine.pipeline.java.KotlinCompilerTask;
import jo.forge.engine.pipeline.java.ResolveDependenciesTask;
import jo.forge.engine.state.FingerprintStore;
import jo.forge.engine.tasks.CancellationFlag;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.text.Texts;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Le service de l'ESPACE DE TRAVAIL (chantier 8.1) : les lectures et les
 * générations que le consommateur d'espace de travail (pont :forge-bridge, code-lsp historique) consomme — le
 * moteur est la SOURCE DE VÉRITÉ du projet (modules, classpath, AAR,
 * générations), les serveurs LSP ne relisent plus Gradle quand il est là.
 *
 * <p>Les quatre demandes du protocole 15 :</p>
 * <ul>
 *   <li>{@code open} — le modèle vu par l'éditeur : une LECTURE, jamais un
 *       build (le motif du répertoire de tâches) ;</li>
 *   <li>{@code classpath} — les entrées ordonnées d'un module pour une portée,
 *       sha256 compris (l'empreinte de contenu du résolveur Kotlin) ;</li>
 *   <li>{@code android} — les données du module champ pour champ celles de
 *       {@code ContractAndroidEngine} de lspjava, plus {@code android.jar} et
 *       les AAR explosés (manifeste, res, R.txt) ;</li>
 *   <li>{@code prepare} — les générations utiles à l'éditeur SEULES :
 *       résolution (AAR explosés, R.txt), BuildConfig, ViewBinding, KSP — et
 *       la CLÔTURE de ce qu'elles EXIGENT (des compilations de frères quand
 *       KSP les réclame — jamais par opportunisme), JAMAIS dex ni
 *       empaquetage.</li>
 * </ul>
 *
 * <p>Le câblage des compilations est réutilisé tel quel : le graphe du projet
 * est assemblé (aucune tâche exécutée pour les lectures), la tâche
 * {@code compileKotlin} du module en est extraite comme porteuse de câblage —
 * la sonde Compose, le classpath, la plate-forme et les plugins y vivent déjà,
 * l'éditeur ne voit jamais un diagnostic que le build contredirait.</p>
 */
final class WorkspaceService {

    /** Le module demandé n'existe pas : l'erreur honnête du contrat. */
    static final String UNKNOWN_MODULE = "module inconnu : ";

    private final Path engineHome;
    private final Path cachesShared;

    /**
     * Crée le service.
     *
     * @param engineHome   répertoire du moteur installé (null en développement).
     * @param cachesShared racine des caches partagés (null : .forge/ du projet).
     */
    WorkspaceService(Path engineHome, Path cachesShared) {
        this.engineHome = engineHome;
        this.cachesShared = cachesShared;
    }

    /**
     * Le modèle vu par l'éditeur (demande {@code workspace/open}) : modules,
     * racines de sources (générées comprises), niveau Java, Kotlin (Compose,
     * plugins compilateur), écarts d'import.
     *
     * @param root  la racine du projet.
     * @param texts le catalogue de la langue.
     * @return le modèle de l'espace de travail.
     * @throws ModelException si le projet est illisible.
     */
    WorkspaceModel open(Path root, Texts texts) throws ModelException {
        ProjectModelLoader.LoadedModel loaded = ProjectModelLoader.load(root, texts);
        ForgeModel model = loaded.model();
        // Le câblage Kotlin (sonde Compose, plugins) : le graphe est assemblé
        // pour ses noms, AUCUNE tâche ne s'exécute — le motif du répertoire.
        Map<String, KotlinCompilerTask> wirings = wiringsKotlin(model, root);
        List<WorkspaceModule> modules = new ArrayList<>();
        for (ForgeModule module : model.modules()) {
            modules.add(moduleOf(root, module, wirings.get(module.name())));
        }
        return new WorkspaceModel(root.toString(), modules,
                List.copyOf(loaded.warnings()),
                KotlinCompiler.available(), KotlinCompiler.compilerVersion());
    }

    /** Le descripteur d'un module pour le modèle de l'espace de travail. */
    private WorkspaceModule moduleOf(Path root, ForgeModule module,
                                     KotlinCompilerTask wiring) {
        ProjectLayout layout = new ProjectLayout(root);
        List<String> sourceRoots = pathsOf(layout.existingSourceDirs(module));
        List<String> testRoots = pathsOf(module.testSources().stream()
                .map(p -> layout.moduleDir(module.name()).resolve(p))
                .filter(Files::isDirectory).toList());
        List<String> resourceRoots = module.android()
                .map(facet -> facet.resourceDirs().stream()
                        .map(p -> layout.moduleDir(module.name()).resolve(p))
                        .filter(Files::isDirectory)
                        .map(Path::toString).toList())
                .orElse(List.of());
        List<String> brothers = module.dependencies().stream()
                .filter(dependency -> dependency instanceof
                        jo.forge.engine.model.ModuleDependency.ProjectDependency)
                .map(dependency -> ((jo.forge.engine.model.ModuleDependency
                        .ProjectDependency) dependency).module())
                .toList();
        boolean composeActive;
        List<String> plugins = List.of();
        if (wiring != null) {
            // La sonde du câblage : frères EXISTANTS + jars Maven résolus.
            try {
                List<Path> classpath = new ArrayList<>();
                for (Path dir : wiring.viewClasspathDirs()) {
                    if (Files.isDirectory(dir)) {
                        classpath.add(dir);
                    }
                }
                if (Files.isRegularFile(wiring.viewClasspathFile())) {
                    classpath.addAll(ClasspathFile.readJarsCompilation(
                            wiring.viewClasspathFile()));
                }
                composeActive = KotlinCompiler.moduleComposed(classpath);
            } catch (IOException unreadable) {
                composeActive = module.android()
                        .map(facet -> facet.buildFeatures().compose())
                        .orElse(false);
            }
            if (composeActive && wiring.viewJarComposedPlugin() != null
                    && Files.isRegularFile(wiring.viewJarComposedPlugin())) {
                plugins = List.of(wiring.viewJarComposedPlugin()
                        .getFileName().toString());
            }
        } else {
            // Sans tâche Kotlin : le drapeau DÉCLARÉ du DSL (honnête — la
            // sonde du classpath viendra avec la résolution).
            composeActive = module.android()
                    .map(facet -> facet.buildFeatures().compose())
                    .orElse(false);
        }
        return new WorkspaceModule(module.name(),
                module.type().name().toLowerCase(java.util.Locale.ROOT),
                module.language(), module.javaRelease(), sourceRoots,
                generatedRoots(root, module), testRoots, resourceRoots,
                brothers, module.android().isPresent(), composeActive, plugins);
    }

    /**
     * Les racines de sources GÉNÉRÉES existantes d'un module : BuildConfig,
     * ViewBinding, KSP, annotations de processeurs, copie Hilt — seulement
     * celles qui EXISTENT (jamais un leurre pour l'éditeur).
     */
    private List<String> generatedRoots(Path root, ForgeModule module) {
        ProjectLayout layout = new ProjectLayout(root);
        List<String> roots = new ArrayList<>();
        Path buildConfig = layout.buildDir(module.name()).resolve("generated")
                .resolve("buildConfig");
        if (Files.isDirectory(buildConfig)) {
            roots.add(buildConfig.toString());
        }
        Path viewBinding = layout.buildDir(module.name()).resolve("generated")
                .resolve("viewbinding");
        if (Files.isDirectory(viewBinding)) {
            roots.add(viewBinding.toString());
        }
        Path ksp = layout.generatedKspSourcesDir(module.name());
        if (Files.isDirectory(ksp)) {
            roots.add(ksp.toString());
        }
        Path annotations = layout.generatedAnnotationsDir(module.name());
        if (Files.isDirectory(annotations)) {
            roots.add(annotations.toString());
        }
        Path hilt = layout.classesHiltDir(module.name());
        if (Files.isDirectory(hilt)) {
            roots.add(hilt.toString());
        }
        return List.copyOf(roots);
    }

    /**
     * Le classpath ordonné d'un module pour une portée (demande
     * {@code workspace/classpath}) : compile, test, ksp ou processors.
     *
     * @param root   la racine du projet.
     * @param module le nom du module.
     * @param scope  la portée.
     * @param texts  le catalogue de la langue.
     * @return les entrées ordonnées (vides si la résolution n'a pas tourné).
     * @throws ModelException si le projet est illisible.
     */
    WorkspaceClasspaths classpath(Path root, String module, String scope,
                                  Texts texts) throws ModelException {
        ForgeModel model = ProjectModelLoader.load(root, texts).model();
        ForgeModule asked = model.module(module).orElseThrow(() ->
                new ModelException(UNKNOWN_MODULE + module));
        ProjectLayout layout = new ProjectLayout(root);
        Path file = switch (scope) {
            case WorkspaceClasspathRequest.SCOPE_TEST ->
                    layout.intermediatesDir(module).resolve("resolved")
                            .resolve("classpath-test.json");
            case WorkspaceClasspathRequest.SCOPE_KSP ->
                    layout.intermediatesDir(module).resolve("resolved")
                            .resolve("classpath-ksp.json");
            case WorkspaceClasspathRequest.SCOPE_PROCESSORS ->
                    layout.intermediatesDir(module).resolve("resolved")
                            .resolve("classpath-processors.json");
            default -> layout.intermediatesDir(module).resolve("resolved")
                    .resolve("classpath.json");
        };
        if (!Files.isRegularFile(file)) {
            // La résolution n'a pas encore tourné : ce n'est PAS une erreur —
            // le pont demande prepare d'abord (le contrat le dit).
            return new WorkspaceClasspaths(root.toString(), asked.name(), scope,
                    List.of(), false);
        }
        try {
            List<WorkspaceClasspathEntry> entries = new ArrayList<>();
            for (ClasspathFile.Entered entered
                    : ClasspathFile.readEntriesCompilation(file)) {
                // Le contrat promet un sha256 PAR ENTRÉE (l'empreinte de
                // contenu du résolveur Kotlin, lot 1 du plan d'espace de travail (code-lsp historique)) ; la
                // résolution ne l'enregistre pas toujours (artefacts venus du
                // cache sans re-téléchargement) — le service le CALCULE alors
                // (flux, jamais tout en mémoire).
                String sha = entered.sha256();
                if (sha == null || sha.isBlank()) {
                    sha = sha256Of(entered.jar());
                }
                entries.add(new WorkspaceClasspathEntry(entered.coordinate(),
                        entered.jar().toString(), sha, entered.packaging(),
                        entered.exploded() == null ? null
                                : entered.exploded().toString()));
            }
            return new WorkspaceClasspaths(root.toString(), asked.name(), scope,
                    List.copyOf(entries), true);
        } catch (IOException unreadable) {
            throw new ModelException("classpath illisible : " + unreadable.getMessage());
        }
    }

    /** L'empreinte SHA-256 d'un fichier (flux, jamais tout en mémoire). */
    private static String sha256Of(Path file) {
        try (java.io.InputStream in = Files.newInputStream(file)) {
            java.security.MessageDigest digest =
                    java.security.MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
            StringBuilder hex = new StringBuilder(digest.getDigestLength() * 2);
            for (byte b : digest.digest()) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception unreadable) {
            return ""; // Introuvable ou algorithme absent : le contrat dit vide.
        }
    }

    /**
     * Les données Android d'un module (demande {@code workspace/android}) :
     * champ pour champ celles de {@code ContractAndroidEngine} de lspjava,
     * plus {@code android.jar} et les AAR explosés du classpath de compilation.
     *
     * @param root   la racine du projet.
     * @param module le nom du module.
     * @param texts  le catalogue de la langue.
     * @return les données Android du module.
     * @throws ModelException si le projet est illisible ou le module sans facette.
     */
    WorkspaceAndroidData android(Path root, String module, Texts texts)
            throws ModelException {
        ForgeModel model = ProjectModelLoader.load(root, texts).model();
        ForgeModule asked = model.module(module).orElseThrow(() ->
                new ModelException(UNKNOWN_MODULE + module));
        AndroidFacet facet = asked.android().orElseThrow(() ->
                new ModelException("module sans facette Android : " + module));
        ProjectLayout layout = new ProjectLayout(root);
        List<String> resourceDirs = facet.resourceDirs().stream()
                .map(p -> layout.moduleDir(module).resolve(p).toString())
                .toList();
        String manifest = layout.moduleDir(module)
                .resolve(facet.manifest()).toString();
        // android.jar : celui que le MOTEUR utilise (le niveau cible — écart
        // documenté) ; introuvable → vide, le pont replie sur sa propre
        // dérivation (le contrat le promet).
        String androidJar = "";
        try {
            Path jar = AndroidToolsLocator.androidJar(facet.targetSdk(), engineHome);
            if (Files.isRegularFile(jar)) {
                androidJar = jar.toString();
            }
        } catch (Exception absent) {
            // Introuvable : la réponse honnête est le champ VIDE.
        }
        List<WorkspaceAar> aars = new ArrayList<>();
        Path classpathFile = layout.intermediatesDir(module).resolve("resolved")
                .resolve("classpath.json");
        if (Files.isRegularFile(classpathFile)) {
            try {
                for (ClasspathFile.Entered entered
                        : ClasspathFile.readEntriesCompilation(classpathFile)) {
                    if (!entered.isAar() || entered.exploded() == null) {
                        continue;
                    }
                    Path directory = entered.exploded();
                    Path res = directory.resolve("res");
                    Path rTxt = directory.resolve("R.txt");
                    Path manifestAar = directory.resolve("AndroidManifest.xml");
                    aars.add(new WorkspaceAar(entered.coordinate(),
                            directory.toString(),
                            Files.isRegularFile(manifestAar)
                                    ? manifestAar.toString() : "",
                            Files.isDirectory(res) ? res.toString() : "",
                            Files.isRegularFile(rTxt) ? rTxt.toString() : ""));
                }
            } catch (IOException unreadable) {
                throw new ModelException("AAR illisibles : "
                        + unreadable.getMessage());
            }
        }
        List<WorkspaceResValue> resValues = facet.resValues().stream()
                .map(resValue -> new WorkspaceResValue(resValue.type(),
                        resValue.name(), resValue.value()))
                .toList();
        List<WorkspaceBuildConfigField> fields = facet.buildConfigFields().stream()
                .map(field -> new WorkspaceBuildConfigField(field.type(),
                        field.name(), field.value()))
                .toList();
        return new WorkspaceAndroidData(root.toString(), asked.name(),
                facet.namespace(), facet.applicationIdEffective(), facet.minSdk(),
                facet.targetSdk(), facet.compileSdk(), resourceDirs, manifest,
                facet.buildFeatures().viewBinding(), false,
                facet.buildFeatures().buildConfig(), facet.nonTransitiveRClass(),
                facet.nonFinalResIds(), resValues, fields, androidJar, aars);
    }

    /**
     * La préparation de l'espace de travail (demande
     * {@code workspace/prepare}) : exécute les générations utiles à l'éditeur
     * — résolution (AAR explosés, R.txt), BuildConfig, ViewBinding, KSP — et
     * la CLÔTURE de ce qu'elles exigent (des compilations de frères quand KSP
     * les réclame), JAMAIS dex ni empaquetage ni signature.
     *
     * @param root         la racine du projet.
     * @param moduleAsked  le SEUL module à préparer (vide : tous).
     * @param texts        le catalogue de la langue.
     * @param diagnostics  le flux d'effondrement du moteur (stderr), jamais le canal.
     * @return les racines générées par module, l'issue et les échecs.
     * @throws ModelException si le projet est illisible.
     * @throws jo.forge.engine.graph.GraphException si le graphe est invalide.
     */
    WorkspacePrepared prepare(Path root, String moduleAsked, Texts texts,
                              java.io.PrintStream diagnostics) throws ModelException {
        long start = System.currentTimeMillis();
        ProjectModelLoader.LoadedModel loaded = ProjectModelLoader.load(root, texts);
        ForgeModel model = loaded.model();
        if (!moduleAsked.isBlank() && model.module(moduleAsked).isEmpty()) {
            throw new ModelException(UNKNOWN_MODULE + moduleAsked);
        }
        List<Task> tasks = JavaPipeline.tasksFor(model, root, false, "arm64-v8a",
                engineHome, cachesShared);
        // Le sous-ensemble des générations : résolution, BuildConfig,
        // ViewBinding, KSP — du module demandé ou de TOUS.
        Set<String> selected = new LinkedHashSet<>();
        for (ForgeModule module : model.modules()) {
            if (!moduleAsked.isBlank() && !module.name().equals(moduleAsked)) {
                continue;
            }
            // D-44 : les noms suivent le TYPE du module (AGP pour un module
            // Android, plugins JVM sinon) — la clôture ignore les absents.
            selected.add(module.name() + ":resolveDependencies");
            selected.add(module.name() + (module.isAndroid()
                    ? ":generateDebugBuildConfig" : ":generateBuildConfig"));
            selected.add(module.name() + (module.isAndroid()
                    ? ":generateDebugViewBinding" : ":generateViewBinding"));
            selected.add(module.kspTaskName());
        }
        // La CLÔTURE de ce que les générations EXIGENT : les compilations de
        // frères qu'un KSP réclame entrent (son analyse en dépend), tout ce
        // qui n'est PAS requis reste dehors — dex, empaquetage, signature.
        Map<String, Task> perName = new LinkedHashMap<>();
        for (Task task : tasks) {
            perName.put(task.name(), task);
        }
        Set<String> closure = new LinkedHashSet<>();
        List<String> stack = new ArrayList<>(selected);
        while (!stack.isEmpty()) {
            String name = stack.remove(stack.size() - 1);
            if (!closure.add(name) || !perName.containsKey(name)) {
                continue;
            }
            stack.addAll(perName.get(name).dependencies());
        }
        List<Task> subset = new ArrayList<>();
        for (Task task : tasks) {
            if (closure.contains(task.name())) {
                subset.add(task);
            }
        }
        ProjectLayout layout = new ProjectLayout(root);
        FingerprintStore store = new FingerprintStore(layout.stateDir(), root,
                warning -> diagnostics.println(Texts.engineDefault()
                        .fingerprintStore(warning)));
        SilentEvents events = new SilentEvents("workspace-prepare");
        TaskGraph graph = TaskGraph.of(subset, texts);
        TaskExecutor executor = new TaskExecutor(graph, events,
                new CancellationFlag(), store, 2, root, texts);
        TaskExecutor.BuildResult result = executor.execute();
        // La réponse : par module DEMANDÉ, les racines générées existantes.
        List<WorkspacePreparedModule> prepared = new ArrayList<>();
        for (ForgeModule module : model.modules()) {
            if (!moduleAsked.isBlank() && !module.name().equals(moduleAsked)) {
                continue;
            }
            Path buildConfig = layout.buildDir(module.name()).resolve("generated")
                    .resolve("buildConfig");
            Path viewBinding = layout.buildDir(module.name()).resolve("generated")
                    .resolve("viewbinding");
            Path ksp = layout.generatedKspSourcesDir(module.name());
            Path hilt = layout.classesHiltDir(module.name());
            prepared.add(new WorkspacePreparedModule(module.name(),
                    Files.isDirectory(buildConfig) ? buildConfig.toString() : "",
                    Files.isDirectory(viewBinding) ? viewBinding.toString() : "",
                    Files.isDirectory(ksp) ? ksp.toString() : "",
                    Files.isDirectory(hilt) ? hilt.toString() : ""));
        }
        return new WorkspacePrepared(root.toString(), List.copyOf(prepared),
                System.currentTimeMillis() - start, result.success(),
                events.failures());
    }

    /** Les tâches compileKotlin du projet, par module (porteuses de câblage). */
    private Map<String, KotlinCompilerTask> wiringsKotlin(ForgeModel model,
                                                          Path root) {
        Map<String, KotlinCompilerTask> wirings = new LinkedHashMap<>();
        try {
            List<Task> tasks = JavaPipeline.tasksFor(model, root, false,
                    "arm64-v8a", engineHome, cachesShared);
            for (Task task : tasks) {
                if (task instanceof KotlinCompilerTask kotlin) {
                    wirings.putIfAbsent(kotlin.name().contains(":")
                            ? kotlin.name().substring(0, kotlin.name().indexOf(':'))
                            : kotlin.name(), kotlin);
                }
            }
        } catch (Exception assemblageImpossible) {
            // L'assemblage ne tient pas (module exigeant une étape non livrée) :
            // le modèle reste servi SONT les sondes Kotlin — le drapeau DSL
            // prend le relais (honnête, jamais muet).
        }
        return wirings;
    }

    private static List<String> pathsOf(List<Path> paths) {
        List<String> strings = new ArrayList<>(paths.size());
        for (Path path : paths) {
            strings.add(path.toString());
        }
        return List.copyOf(strings);
    }

    /**
     * Les événements d'une préparation : SILENCIEUX sur le canal (la réponse
     * est UNE trame), mais l'issue et les tâches échouées y vivent — la
     * préparation ne ment jamais sur ce qui n'a pas tourné.
     */
    private static final class SilentEvents implements TaskExecutor.BuildEvents {

        private final String buildId;
        private final List<String> failures = new ArrayList<>();

        SilentEvents(String buildId) {
            this.buildId = buildId;
        }

        /** Les tâches de génération en échec (noms, ordre d'échec). */
        List<String> failures() {
            return List.copyOf(failures);
        }

        @Override
        public String buildId() {
            return buildId;
        }

        @Override
        public void taskState(jo.forge.api.BuildEvent.TaskStateEvent event) {
            if (event.state() == jo.forge.api.BuildEvent.TaskState.FAILED) {
                failures.add(event.taskName());
            }
        }

        @Override
        public void log(jo.forge.api.BuildEvent.LogEvent.LogLevel level,
                        String message) {
            // Silencieux : le journal du build n'est pas le canal de la
            // préparation — la réponse porte l'issue.
        }

        @Override
        public void progress(int total, int done) {
            // Silencieux : la réponse est unique.
        }

        @Override
        public void buildFinished(jo.forge.api.BuildEvent.BuildFinished finished) {
            // L'issue remonte par la valeur de retour de l'exécuteur.
        }

        @Override
        public String lastFailure() {
            return failures.isEmpty() ? null : failures.get(0);
        }

        @Override
        public void taskFailed(String taskName) {
            if (!failures.contains(taskName)) {
                failures.add(taskName);
            }
        }
    }
}
