package jo.forge.engine.pipeline.android;

import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskIO;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Tâche {@code <module>:packageApk} : assemble l'APK non signé — les entrées de l'APK
 * de base issues d'aapt2 (ressources, manifeste, assets) plus les
 * {@code classes*.dex} produits par le dex (un seul, ou plusieurs en multidex
 * natif dès minSdk 21 — fusion par lots D-16 ou assemblage par copie D-19).
 *
 * <p>Déterminisme et sûreté : entrées recopiées triées par nom, horodatage fixe
 * (époque DOS), dex compressé (DEFLATED), écriture temporaire + renommage atomique.
 * Les noms d'entrées traversants ({@code ../}, chemins absolus) d'un APK source sont
 * refusés — la même garde que l'extracteur de l'installateur.</p>
 */
public final class PackageApkTask implements Task {

    /** Version du code de cette tâche (v3 : ressources Java embarquées, C4). */
    static final String TASK_VERSION = "3";

    /** Horodatage fixe de toutes les entrées (1980-01-01, époque DOS). */
    private static final long TIMESTAMP_FIXED = 315532800000L;

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final ProcessResourcesTask resources;
    private final DexTask dex;
    private final List<Path> javaResourceDirs;

    /**
     * Crée la tâche.
     *
     * @param module    module Android.
     * @param layout    disposition du projet.
     * @param ressources tâche de ressources (pour l'APK de base).
     * @param dex       tâche de dex (pour classes.dex).
     */
    public PackageApkTask(ForgeModule module, ProjectLayout layout,
                          ProcessResourcesTask resources, DexTask dex) {
        this(module, layout, resources, dex, List.of());
    }

    /**
     * Crée la tâche avec les répertoires de ressources JAVA (constat C4) : les
     * ressources du module et de ses frères rejoignent la racine de l'APK —
     * d8 ne transporte pas {@code META-INF/services}, les {@code .properties}
     * et fichiers du genre, et toute bibliothèque à {@link java.util.ServiceLoader}
     * échouait à l'exécution.
     *
     * @param module    module Android.
     * @param layout    disposition du projet.
     * @param ressources tâche de ressources (pour l'APK de base).
     * @param dex       tâche de dex (pour classes.dex).
     * @param répertoiresRessourcesJava répertoires de ressources Java du module
     *                   et de ses frères (absents filtrés).
     */
    public PackageApkTask(ForgeModule module, ProjectLayout layout,
                          ProcessResourcesTask resources, DexTask dex,
                          List<Path> javaResourceDirs) {
        this.module = module;
        this.layout = layout;
        this.resources = resources;
        this.dex = dex;
        this.javaResourceDirs = List.copyOf(javaResourceDirs);
    }

    @Override
    public String name() {
        return module.name() + ":packageApk";
    }

    @Override
    public List<String> dependencies() {
        return List.of(resources.name(), dex.name());
    }

    @Override
    public TaskIO io() {
        // Le répertoire de dex est une ENTREE DE RÉPERTOIRE (hachée récursivement,
        // contenu par contenu) : déclaré comme fichier, l'oracle refusait le
        // répertoire (« Entrée non régulière », rapport appareil v0.2.22) et la tâche
        // ne pouvait jamais passer À JOUR.
        List<Path> entered = new ArrayList<>(javaResourceDirs);
        if (Files.isRegularFile(dex.classpathFile())) {
            // C4 : les jars d'exécution portent les ressources Java — leur
            // présence dans les entrées invalide l'empaquetage à chaque
            // re-résolution (le fichier de classpath change avec eux).
            entered.add(dex.classpathFile());
        }
        return new TaskIO(List.of(resources.apkBase()),
                entered,
                Map.of("module", module.name()),
                List.of(apkNoSigned()), TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        Path exited = apkNoSigned();
        Files.createDirectories(exited.getParent());
        Path temporary = exited.resolveSibling(exited.getFileName() + ".part");
        // Tous les classes*.dex du répertoire de dex (multidex natif dès minSdk 21 :
        // fusion par lots D-16 ou assemblage par copie D-19), triés par INDICE
        // numérique — classes.dex avant classes2.dex… et classes10 après classes9.
        List<Path> filesDex = new ArrayList<>();
        try (DirectoryStream<Path> walk = Files.newDirectoryStream(
                dex.directoryDex(), "classes*.dex")) {
            walk.forEach(filesDex::add);
        }
        filesDex.sort(Comparator.comparingInt(PackageApkTask::indexDex));
        if (filesDex.isEmpty()) {
            throw new IOException(context.texts()
                    .dexMissingAtPackaging(dex.directoryDex().toString()));
        }
        // Toutes les entrées de l'APK de base, triées (déterminisme), noms sûrs —
        // lues UNE fois : aapt2 en reste le maître, les ressources Java ne
        // prennent que les noms qu'il n'utilise pas.
        TreeMap<String, byte[]> base = entriesBase(context);
        try (ZipOutputStream zip = new ZipOutputStream(
                Files.newOutputStream(temporary))) {
            for (Map.Entry<String, byte[]> entered : base.entrySet()) {
                write(zip, entered.getKey(), entered.getValue(), deflate(entered.getKey()));
            }
            // Les dex, compressés (alignement géré par la signature v2).
            for (Path fileDex : filesDex) {
                try (InputStream enteredDex = Files.newInputStream(fileDex)) {
                    write(zip, fileDex.getFileName().toString(),
                            enteredDex.readAllBytes(), true);
                }
            }
            // Constat C4 : les ressources Java du module et des bibliothèques —
            // d8 ne transporte PAS ce qui vit dans les jars : ServiceLoader
            // (META-INF/services), .properties, publicsuffixes.gz… Règles
            // d'AGP : signatures exclues, services FUSIONNÉS, pickFirst ailleurs,
            // l'APK de base (aapt2) reste maître de ses noms.
            List<Path> jarsRuntime = Files.isRegularFile(dex.classpathFile())
                    ? jo.forge.engine.pipeline.java.ClasspathFile.readJarsExecution(
                            dex.classpathFile()) : List.of();
            TreeMap<String, byte[]> javaResources = JavaResources.withoutBase(
                    JavaResources.merge(javaResourceDirs, jarsRuntime), base);
            for (Map.Entry<String, byte[]> resource : javaResources.entrySet()) {
                write(zip, resource.getKey(), resource.getValue(),
                        deflate(resource.getKey()));
            }
            if (!javaResources.isEmpty()) {
                context.logger().info(context.texts()
                        .javaResourcesPackaged(javaResources.size()));
            }
        }
        try {
            Files.move(temporary, exited, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException stepAtomic) {
            Files.move(temporary, exited, StandardCopyOption.REPLACE_EXISTING);
        }
        context.logger().info(context.texts().apkAssembled(
                exited.getFileName().toString(),
                context.texts().readableSize(Files.size(exited))));
    }

    /** APK non signé. */
    Path apkNoSigned() {
        return layout.intermediatesDir(module.name()).resolve("apk")
                .resolve(ProjectLayout.VARIANT_DEBUG).resolve("unsigned.apk");
    }

    /**
     * L'indice numérique d'un nom {@code classes.dex} / {@code classes2.dex}… — le
     * tri LEXICOGRAPHIQUE mettait {@code classes10.dex} AVANT {@code classes2.dex} ;
     * la voie finale D-19 produit un dex par bibliothèque (plusieurs dizaines pour
     * une fermeture Compose), l'ordre des entrées de l'APK redevient celui de la
     * séquence multidex.
     */
    private static int indexDex(Path file) {
        String name = file.getFileName().toString();
        if (name.equals("classes.dex")) {
            return 0;
        }
        try {
            return Integer.parseInt(name.substring("classes".length(),
                    name.length() - ".dex".length()));
        } catch (NumberFormatException stepIndex) {
            return Integer.MAX_VALUE; // Nom invu : en fin de liste, jamais perdu.
        }
    }

    /**
     * Lecture ordonnée des entrées de l'APK de base (contenu en mémoire borné par la
     * taille de l'APK de ressources — acceptable pour v1 ; le flux direct viendra avec
     * le cache d'entrées de l'étape 12).
     */
    private TreeMap<String, byte[]> entriesBase(TaskContext context) throws IOException {
        TreeMap<String, byte[]> entries = new TreeMap<>();
        try (ZipInputStream zip = new ZipInputStream(
                Files.newInputStream(resources.apkBase()))) {
            ZipEntry entered;
            while ((entered = zip.getNextEntry()) != null) {
                if (entered.isDirectory()) {
                    continue;
                }
                verifyName(entered.getName(), context);
                entries.put(entered.getName(), zip.readAllBytes());
            }
        }
        return entries;
    }

    /**
     * Refuse les noms d'entrées traversants (zip-slip en lecture).
     */
    private static void verifyName(String name, TaskContext context) throws IOException {
        if (name.startsWith("/") || name.contains("..") || name.contains("\\")
                || name.chars().anyMatch(c -> c == '\0')) {
            throw new IOException(context.texts().apkEntryForbidden(name));
        }
    }

    /**
     * Compression : l'arsc et les ressources natives restent non compressées comme
     * aapt2 les a produites — v1 : tout le reste déflaté, l'arsc STORED pour l'alignement.
     */
    private static boolean deflate(String name) {
        return !name.endsWith(".arsc") && !name.endsWith(".dex");
    }

    private static void write(ZipOutputStream zip, String name, byte[] contenu,
                               boolean compressed) throws IOException {
        ZipEntry entered = new ZipEntry(name);
        entered.setTime(TIMESTAMP_FIXED);
        if (!compressed) {
            entered.setMethod(ZipEntry.STORED);
            entered.setSize(contenu.length);
            entered.setCrc(new java.util.zip.CRC32() {
                {
                    update(contenu);
                }
            }.getValue());
        }
        zip.putNextEntry(entered);
        zip.write(contenu);
        zip.closeEntry();
    }
}
