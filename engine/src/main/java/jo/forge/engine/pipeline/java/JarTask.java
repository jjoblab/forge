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

    /**
     * Version du code de cette tâche (v2 : alignement Gradle — les
     * ressources passent par {@code build/resources/main} avant le jar,
     * la sortie du {@code processResources} de Gradle).
     */
    static final String TASK_VERSION = "2";

    /** Horodatage fixe de toutes les entrées du zip (1980-01-01T00:00:00Z). */
    private static final long TIMESTAMP_FIXED = 315532800000L;

    private final ForgeModule module;
    private final ProjectLayout layout;
    /**
     * Les répertoires de classes du module : la COPIE réécrite par Hilt quand
     * la transformation est active (v0.4.5, D-29), les sorties de compilation
     * SINON — Java et Kotlin, répertoires distincts (D9). Null : comportement
     * historique (les sorties de compilation du module).
     */
    private final List<Path> classesModule;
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
     * Crée la tâche avec répertoires de classes et dépendances paramétrables —
     * la transformation Hilt active y passe la COPIE réécrite et sa tâche
     * (v0.4.5, D-29) : le jar porte les classes PERMUTÉES, les bases Hilt_
     * comprises.
     *
     * @param module module à empaqueter.
     * @param layout disposition du projet.
     * @param classesModule répertoires de classes (null : sorties de compilation).
     * @param dependenciesAdditional dépendances dures additionnelles.
     */
    public JarTask(ForgeModule module, ProjectLayout layout, List<Path> classesModule,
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
        entries.addAll(classesDirs());
        entries.addAll(layout.existingResourceDirs(module));
        // Alignement Gradle : build/resources/main est une SORTIE de la tâche
        // (la copie traitée de processResources vit dedans).
        return new TaskIO(List.of(), entries,
                Map.of("module", module.name()),
                List.of(layout.jarFile(module.name()),
                        layout.resourcesMainDir(module.name())),
                TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        // Alignement Gradle (chantier « dossier build ») : les ressources
        // Java passent d'abord par build/resources/main — la sortie du
        // processResources de Gradle. La copie est COMPLÈTE à chaque passage
        // (un arbre propre, jamais un fichier retiré de la source qui
        // survivrait) : le jar y puise, l'utilisateur y retrouve le même
        // contenu que Gradle y écrit.
        Path processed = processResources(context);
        Path jar = layout.jarFile(module.name());
        Files.createDirectories(jar.getParent());
        Path staging = jar.resolveSibling(jar.getFileName() + ".part");
        List<Content> content = contentCollection(context, processed);
        try (OutputStream file = Files.newOutputStream(staging);
             ZipOutputStream zip = new ZipOutputStream(file)) {
            writeManifest(zip);
            for (Content entry : content) {
                zip.putNextEntry(entryZip(entry.name()));
                Files.copy(entry.file(), zip);
                zip.closeEntry();
            }
        }
        // Écriture atomique : staging + renommage (jamais de jar à moitié écrit).
        Files.move(staging, jar,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        context.logger().info(context.texts().jarAssembled(content.size(),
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
     * Copie les ressources déclarées vers {@code build/resources/main} — la
     * sortie du {@code processResources} de Gradle (alignement « dossier
     * build ») : arbre propre à chaque passage, l'arborescence et les octets
     * des fichiers préservés.
     */
    private Path processResources(TaskContext context) throws IOException {
        Path processed = layout.resourcesMainDir(module.name());
        if (java.nio.file.Files.isDirectory(processed)) {
            try (Stream<Path> old = java.nio.file.Files.walk(processed)) {
                for (Path file : old.sorted(java.util.Comparator.reverseOrder())
                        .toList()) {
                    java.nio.file.Files.deleteIfExists(file);
                }
            }
        }
        java.nio.file.Files.createDirectories(processed);
        for (Path resources : layout.existingResourceDirs(module)) {
            copyTree(resources, processed, context);
        }
        return processed;
    }

    /** Copie récursive d'un arbre de ressources (octets préservés). */
    private static void copyTree(Path from, Path to, TaskContext context)
            throws IOException {
        try (Stream<Path> files = java.nio.file.Files.walk(from)) {
            for (Path file : files.filter(
                    path -> java.nio.file.Files.isRegularFile(path)).toList()) {
                Path target = to.resolve(from.relativize(file).toString());
                java.nio.file.Files.createDirectories(target.getParent());
                context.checkCancelled();
                java.nio.file.Files.copy(file, target,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /**
     * Collecte classes + ressources, triées par nom d'entrée, collisions
     * refusées — les ressources viennent de la copie TRAITÉE
     * ({@code build/resources/main}).
     */
    private List<Content> contentCollection(TaskContext context, Path processed)
            throws IOException {
        List<Content> content = new ArrayList<>();
        for (Path classes : classesDirs()) {
            if (Files.isDirectory(classes)) {
                addTree(classes, classes, content);
            }
        }
        if (Files.isDirectory(processed)) {
            addTree(processed, processed, content);
        }
        content.sort(Comparator.comparing(Content::name));
        for (int i = 1; i < content.size(); i++) {
            if (content.get(i - 1).name().equals(content.get(i).name())) {
                throw new IOException(context.texts().jarEntryConflict(module.name(),
                        content.get(i).name()));
            }
        }
        return content;
    }

    /**
     * Les répertoires de classes du module (effectifs quand Hilt est actif) :
     * la COPIE réécrite seule, sinon les DEUX langages (D9).
     */
    private List<Path> classesDirs() {
        return classesModule != null
                ? classesModule : layout.classesMainDirs(module.name());
    }

    /**
     * Ajoute tous les fichiers d'un arbre, relativement à sa racine.
     */
    private void addTree(Path root, Path dir, List<Content> content)
            throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.filter(Files::isRegularFile).forEach(file -> {
                String name = root.relativize(file).toString()
                        .replace('\\', '/');
                content.add(new Content(name, file));
            });
        }
    }

    /** Une entrée du jar : nom relatif et fichier source. */
    private record Content(String name, Path file) {
    }
}
