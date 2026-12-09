package jo.forge.engine.pipeline.android;

import jo.forge.engine.model.AndroidFacet;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskIO;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Tâche {@code <module>:generateDebugViewBinding} (le nom AGP de la variante debug, D-44) (v0.2.18) : écrit une classe
 * {@code <namespace>.databinding.<Layout>Binding} par layout du module —
 * la génération de code qu'AGP porte derrière {@code buildFeatures {
 * viewBinding true }} (le modèle dérivé des layouts vit dans
 * {@link LiaisonsVues}).
 *
 * <p>La classe générée est du JAVA COMPILABLE, la vraie sortie du build (pas
 * un leurre d'éditeur) : champ public final typé par vue identifiée,
 * {@code inflate(LayoutInflater[, ViewGroup, boolean])}, {@code bind(View)}
 * avec le contrôle de présence (NullPointerException nommant l'id manquant,
 * comme AGP), {@code getRoot()} covariant, et l'interface
 * {@code androidx.viewbinding.ViewBinding} — le runtime que le build ajoute
 * au classpath quand la fonctionnalité est demandée (voir
 * {@code AndroidPipeline} : même comportement qu'AGP, la dépendance arrive
 * avec l'opt-in).</p>
 *
 * <p>Empreinte : les fichiers de LAYOUT seuls (une édition de valeurs ne
 * régénère rien) et le namespace. Sortie : le répertoire des liaisons,
 * régénéré proprement — le binding d'un layout renommé ou supprimé ne doit
 * pas survivre sur le chemin des sources.</p>
 */
public final class GenerateViewBindingTask implements Task {

    /** Version du code de cette tâche. */
    static final String TASK_VERSION = "2";

    private final ForgeModule module;
    private final ProjectLayout layout;

    /**
     * Crée la tâche.
     *
     * @param module module Android (application ou bibliothèque).
     * @param layout disposition du projet.
     */
    public GenerateViewBindingTask(ForgeModule module, ProjectLayout layout) {
        this.module = module;
        this.layout = layout;
    }

    @Override
    public String name() {
        return module.name() + ":generateDebugViewBinding";
    }

    @Override
    public TaskIO io() {
        AndroidFacet facet = module.android().orElseThrow();
        Map<String, String> properties = new java.util.TreeMap<>(
                Map.of("namespace", facet.namespace()));
        return new TaskIO(filesLayout(), List.of(), properties,
                List.of(exited()), TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        AndroidFacet facet = module.android().orElseThrow();
        List<Path> directories = directoriesRes();
        List<ViewBindings.Binding> bindings = ViewBindings.bindings(directories,
                facet.namespace());
        regenerateCleanly(exited());
        if (bindings.isEmpty()) {
            Files.createDirectories(exited());
            context.logger().info(context.texts().noLayoutsToBind());
            return;
        }
        Path pkg = exited().resolve(ViewBindings.pkg(facet.namespace())
                .replace('.', '/'));
        Files.createDirectories(pkg);
        for (ViewBindings.Binding binding : bindings) {
            Files.writeString(pkg.resolve(binding.nameClazz() + ".java"),
                    source(binding, facet.namespace()));
        }
        context.logger().info(context.texts().bindingsGenerated(bindings.size(),
                ViewBindings.pkg(facet.namespace())));
    }

    /** Répertoire de sortie (racine de sources Java). */
    Path exited() {
        return layout.buildDir(module.name()).resolve("generated")
                .resolve("viewbinding");
    }

    /** Les répertoires res PROPRES du module (chemins absolus existants). */
    private List<Path> directoriesRes() {
        AndroidFacet facet = module.android().orElseThrow();
        List<Path> directories = new ArrayList<>();
        for (String path : facet.resourceDirs()) {
            Path dir = layout.moduleDir(module.name()).resolve(path);
            if (Files.isDirectory(dir)) {
                directories.add(dir);
            }
        }
        return directories;
    }

    /** Les fichiers de layout du module (seuls eux comptent à l'empreinte). */
    private List<Path> filesLayout() {
        List<Path> files = new ArrayList<>();
        for (Path res : directoriesRes()) {
            try (var dir = Files.list(res)) {
                dir.filter(Files::isDirectory)
                        .filter(of -> of.getFileName().toString()
                                .split("-", 2)[0].equals("layout"))
                        .forEach(of -> {
                            try (var entries = Files.list(of)) {
                                entries.filter(f -> f.toString().endsWith(".xml"))
                                        .forEach(files::add);
                            } catch (IOException failure) {
                                throw new java.io.UncheckedIOException(failure);
                            }
                        });
            } catch (IOException | java.io.UncheckedIOException failure) {
                // Répertoire absent ou illisible au moment de l'empreinte :
                // l'exécution relira et dira.
            }
        }
        files.sort(Path::compareTo);
        return files;
    }

    /** La source Java d'une classe de liaison. */
    private static String source(ViewBindings.Binding binding, String namespace) {
        String r = ViewBindings.pkg(namespace).equals("databinding")
                ? "R" : namespace + ".R";
        StringBuilder text = new StringBuilder();
        text.append("// Généré par Forge — ne pas modifier.\n");
        text.append("package ").append(binding.pkg()).append(";\n\n");
        text.append("public final class ").append(binding.nameClazz())
                .append(" implements androidx.viewbinding.ViewBinding {\n\n");
        text.append("    private final ").append(binding.typeViewRoot())
                .append(" rootView;\n");
        for (ViewBindings.Field field : binding.fields()) {
            // Constat F8 : une vue absente d'au moins une configuration est
            // @Nullable, comme AGP — Kotlin ne la croit plus non nulle, le
            // NullPointerException en paysage ne guette plus.
            if (field.nullable()) {
                text.append("    @androidx.annotation.Nullable\n");
            }
            text.append("    public final ").append(field.typeView())
                    .append(' ').append(field.name()).append(";\n");
        }
        text.append('\n');
        // Constructeur privé : la racine puis chaque champ, en ordre de déclaration.
        text.append("    private ").append(binding.nameClazz()).append('(');
        text.append(binding.typeViewRoot()).append(" rootView");
        for (ViewBindings.Field field : binding.fields()) {
            text.append(", ").append(field.typeView()).append(' ')
                    .append(field.name());
        }
        text.append(") {\n");
        text.append("        this.rootView = rootView;\n");
        for (ViewBindings.Field field : binding.fields()) {
            text.append("        this.").append(field.name()).append(" = ")
                    .append(field.name()).append(";\n");
        }
        text.append("    }\n\n");
        text.append("    @Override\n");
        text.append("    public ").append(binding.typeViewRoot())
                .append(" getRoot() { return rootView; }\n\n");
        text.append("    public static ").append(binding.nameClazz())
                .append(" inflate(android.view.LayoutInflater inflater) {\n");
        text.append("        return inflate(inflater, null, false);\n");
        text.append("    }\n\n");
        text.append("    public static ").append(binding.nameClazz())
                .append(" inflate(android.view.LayoutInflater inflater, ")
                .append("android.view.ViewGroup parent, boolean attachToParent) {\n");
        text.append("        android.view.View rootView = inflater.inflate(")
                .append(r).append(".layout.").append(binding.nameLayout())
                .append(", parent, false);\n");
        text.append("        if (attachToParent) {\n");
        text.append("            parent.addView(rootView);\n");
        text.append("        }\n");
        text.append("        return bind(rootView);\n");
        text.append("    }\n\n");
        text.append("    public static ").append(binding.nameClazz())
                .append(" bind(android.view.View rootView) {\n");
        for (ViewBindings.Field field : binding.fields()) {
            if (field.bindingIncluded()) {
                String view = field.name() + "View";
                text.append("        android.view.View ").append(view)
                        .append(" = rootView.findViewById(").append(r)
                        .append(".id.").append(field.idResource()).append(");\n");
                text.append("        if (").append(view)
                        .append(" == null) { throw new NullPointerException(")
                        .append("\"Vue requise manquante : ")
                        .append(field.idResource()).append("\"); }\n");
                text.append("        ").append(field.typeView()).append(' ')
                        .append(field.name()).append(" = ").append(field.typeView())
                        .append(".bind(").append(view).append(");\n");
            } else {
                text.append("        ").append(field.typeView()).append(' ')
                        .append(field.name()).append(" = rootView.findViewById(")
                        .append(r).append(".id.").append(field.idResource())
                        .append(");\n");
                text.append("        if (").append(field.name())
                        .append(" == null) { throw new NullPointerException(")
                        .append("\"Vue requise manquante : ")
                        .append(field.idResource()).append("\"); }\n");
            }
        }
        text.append("        return new ").append(binding.nameClazz()).append("((")
                .append(binding.typeViewRoot()).append(") rootView");
        for (ViewBindings.Field field : binding.fields()) {
            text.append(", ").append(field.name());
        }
        text.append(");\n");
        text.append("    }\n");
        text.append("}\n");
        return text.toString();
    }

    /** Vide le répertoire de sortie : le binding d'un layout supprimé meurt. */
    private static void regenerateCleanly(Path exited) throws IOException {
        if (!Files.isDirectory(exited)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(exited)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException failure) {
                            throw new java.io.UncheckedIOException(failure);
                        }
                    });
        }
    }
}
