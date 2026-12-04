package jo.forge.engine.pipeline.java;

import jo.forge.engine.EngineVersion;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskIO;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Tâche {@code <module>:jar} : assemble les classes et ressources du module en un jar
 * **déterministe**.
 *
 * <p>Déterminisme (parité avec l'exigence de builds reproductibles) : entrées triées
 * par nom, horodatage fixe des entrées (1<sup>er</sup> janvier 1980, époque DOS),
 * manifeste sans donnée variable. Deux exécutions sur les mêmes entrées produisent des
 * octets identiques — testé par assertion d'égalité d'empreinte.</p>
 *
 * <p>Contenu : fichiers du répertoire de classes + fichiers des répertoires de
 * ressources, chemins relatifs préservés, collisions refusées (le jar qui écraserait
 * silencieusement est un bug).</p>
 */
public final class JarTask implements Task {

    /** Version du code de cette tâche. */
    static final String TASK_VERSION = "1";

    /** Horodatage fixe de toutes les entrées du zip (1980-01-01T00:00:00Z). */
    private static final long TIMESTAMP_FIXED = 315532800000L;

    private final ForgeModule module;
    private final ProjectLayout layout;
    /** Le répertoire de classes du module : la COPIE réécrite par Hilt quand
     * la transformation est active (v0.4.5, D-29), la sortie de compilation
     * sinon — null : comportement historique. */
    private final Path classesModule;
    /** Les dépendances dures additionnelles (rewriteHilt quand Hilt est actif). */
    private final List<String> dependenciesAdditional;

    /**
     * Crée la tâche.
     *
     * @param module module à empaqueter.
     * @param layout disposition du projet.
     */
    public JarTask(ForgeModule module, ProjectLayout layout) {
        this(module, layout, null, List.of());
    }

    /**
     * Crée la tâche avec répertoire de classes et dépendances paramétrables —
     * la transformation Hilt active y passe la COPIE réécrite et sa tâche
     * (v0.4.5, D-29) : le jar porte les classes PERMUTÉES, les bases Hilt_
     * comprises.
     *
     * @param module module à empaqueter.
     * @param layout disposition du projet.
     * @param classesModule répertoire de classes (null : sortie de compilation).
     * @param dependenciesAdditional dépendances dures additionnelles.
     */
    public JarTask(ForgeModule module, ProjectLayout layout, Path classesModule,
                   List<String> dependenciesAdditional) {
        this.module = module;
        this.layout = layout;
        this.classesModule = classesModule;
        this.dependenciesAdditional = List.copyOf(dependenciesAdditional);
    }

    @Override
    public String name() {
        return module.jarTaskName();
    }

    @Override
    public List<String> dependencies() {
        List<String> dependencies = new ArrayList<>(
                List.of(module.compileTaskName()));
        dependencies.addAll(dependenciesAdditional);
        return dependencies;
    }

    @Override
    public TaskIO io() {
        List<Path> entries = new ArrayList<>();
        entries.add(classesDir());
        entries.addAll(layout.existingResourceDirs(module));
        return new TaskIO(List.of(), entries,
                Map.of("module", module.name()),
                List.of(layout.jarFile(module.name())), TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        Path jar = layout.jarFile(module.name());
        Files.createDirectories(jar.getParent());
        Path staging = jar.resolveSibling(jar.getFileName() + ".part");
        List<Contenu> contenu = collectionContenu(context);
        try (OutputStream file = Files.newOutputStream(staging);
             ZipOutputStream zip = new ZipOutputStream(file)) {
            writeManifest(zip);
            for (Contenu entry : contenu) {
                zip.putNextEntry(entryZip(entry.name()));
                Files.copy(entry.file(), zip);
                zip.closeEntry();
            }
        }
        // Écriture atomique : staging + renommage (jamais de jar à moitié écrit).
        Files.move(staging, jar,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        context.logger().info(context.texts().jarAssembled(contenu.size(),
                jar.getFileName().toString(),
                context.texts().readableSize(Files.size(jar))));
    }

    /**
     * Entrée zip standard avec horodatage fixe.
     */
    private ZipEntry entryZip(String name) {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(TIMESTAMP_FIXED);
        return entry;
    }

    /**
     * Manifeste minimal et stable (aucune donnée variable : la trace reste
     * reproductible).
     */
    private void writeManifest(ZipOutputStream zip) throws IOException {
        zip.putNextEntry(entryZip("META-INF/MANIFEST.MF"));
        zip.write(("Manifest-Version: 1.0\nCreated-By: Forge " + EngineVersion.CURRENT
                + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    /**
     * Collecte classes + ressources, triées par nom d'entrée, collisions refusées.
     */
    private List<Contenu> collectionContenu(TaskContext context) throws IOException {
        List<Contenu> contenu = new ArrayList<>();
        Path classes = classesDir();
        if (Files.isDirectory(classes)) {
            addTree(classes, classes, contenu);
        }
        for (Path resources : layout.existingResourceDirs(module)) {
            addTree(resources, resources, contenu);
        }
        contenu.sort(Comparator.comparing(Contenu::name));
        for (int i = 1; i < contenu.size(); i++) {
            if (contenu.get(i - 1).name().equals(contenu.get(i).name())) {
                throw new IOException(context.texts().jarEntryConflict(module.name(),
                        contenu.get(i).name()));
            }
        }
        return contenu;
    }

    /** Le répertoire de classes du module (effectif quand Hilt est actif). */
    private Path classesDir() {
        return classesModule != null
                ? classesModule : layout.classesDir(module.name());
    }

    /**
     * Ajoute tous les fichiers d'un arbre, relativement à sa racine.
     */
    private void addTree(Path root, Path dir, List<Contenu> contenu)
            throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.filter(Files::isRegularFile).forEach(file -> {
                String name = root.relativize(file).toString()
                        .replace('\\', '/');
                contenu.add(new Contenu(name, file));
            });
        }
    }

    /** Une entrée du jar : nom relatif et fichier source. */
    private record Contenu(String name, Path file) {
    }
}
