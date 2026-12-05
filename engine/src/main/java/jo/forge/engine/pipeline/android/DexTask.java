package jo.forge.engine.pipeline.android;

import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.pipeline.java.ClasspathFile;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskIO;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Tâche {@code <module>:dex} : conversion des classes du module (et de ses
 * dépendances) en {@code classes.dex} par d8, <strong>en processus</strong> — mais
 * PAR BIBLIOTHÈQUE depuis la v0.2.22 (décision D-16, {@link DexBibliothèques}) :
 * chaque jar est dexé séparément dans un seau à hash de contenu. Le pic de mémoire
 * de chaque invocation d8 est borné par la plus grosse bibliothèque, et chaque seau
 * terminé survit à une mort brutale.
 *
 * <p>Depuis la v0.2.23 (décision D-19), dès {@code minSdk 26} chaque seau est dexé
 * en forme FINALE et l'assemblage multidex est une COPIE renumérotée — plus aucune
 * fusion d8 : le constat appareil v0.2.22 (moteur tué pendant la fusion, puis
 * 104 s de fusion au retry réussi) est refermé. Sous 26, la fusion par lots
 * intermédiaires de D-16 reste (le désucrage exige l'univers des jars).</p>
 *
 * <p>Entrées de l'oracle : le répertoire de classes du module, les répertoires de
 * classes des dépendances de projet, le fichier de classpath Maven résolu (les jars y
 * sont résumés par coordonnées), le niveau d'API minimal et la voie du dexeur.
 * Sortie : le répertoire de dex (un ou plusieurs {@code classes*.dex} en multidex
 * natif dès minSdk 21).</p>
 *
 * <p>Les diagnostics d8 passent par son API de gestionnaire (pas de parsing de
 * sortie) ; l'échec du dexeur cite la première erreur. La progression est PULSÉE :
 * chaque bibliothèque posée en message de progression, plus l'assemblage — plus
 * jamais de silence opaque pendant le dexage.</p>
 */
public final class DexTask implements Task {

    /** Version du code de cette tâche. */
    static final String TASK_VERSION = "4";

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final List<Path> programsAdditional;
    private final Path classpathFile;
    private final Path androidJar;
    private final Path cacheShared;
    /**
     * Le répertoire de classes du module : la COPIE réécrite par Hilt quand la
     * transformation est active, les sorties de compilation SINON — Java et
     * Kotlin, répertoires distincts (D9), un seul dex. Null : sorties de
     * compilation (comportement historique).
     */
    private final List<Path> classesModule;
    /** Les dépendances dures de la tâche (compileJava, et rewriteHilt quand
     * la transformation Hilt est active pour le module). */
    private final List<String> dependenciesModule;

    /**
     * Crée la tâche.
     *
     * @param module      module Android.
     * @param layout      disposition du projet.
     * @param programmesSupplémentaires classes des dépendances de projet (répertoires).
     * @param classpathFile fichier de classpath Maven résolu.
     * @param androidJar  jar de la plate-forme (bibliothèque de référence d8).
     */
    public DexTask(ForgeModule module, ProjectLayout layout,
                   List<Path> programsAdditional, Path classpathFile,
                   Path androidJar) {
        this(module, layout, programsAdditional, classpathFile, androidJar,
                null);
    }

    /**
     * Crée la tâche avec cache de seaux partagé entre projets (décision D-18 :
     * {@code <moteur>/cache/dex} — survit à une réimportation du projet).
     *
     * @param module      module Android.
     * @param layout      disposition du projet.
     * @param programmesSupplémentaires classes des dépendances de projet (répertoires).
     * @param classpathFile fichier de classpath Maven résolu.
     * @param androidJar  jar de la plate-forme (bibliothèque de référence d8).
     * @param cachePartagé racine du cache de seaux partagé (null : cache projet).
     */
    public DexTask(ForgeModule module, ProjectLayout layout,
                   List<Path> programsAdditional, Path classpathFile,
                   Path androidJar, Path cacheShared) {
        this(module, layout, programsAdditional, classpathFile, androidJar,
                cacheShared, null, List.of());
    }

    /**
     * Crée la tâche complète (cache partagé, répertoire de classes et
     * dépendances paramétrables — la transformation Hilt active y passe la
     * COPIE réécrite et sa tâche, v0.4.5).
     *
     * @param module      module Android.
     * @param layout      disposition du projet.
     * @param programmesSupplémentaires classes des dépendances de projet (répertoires).
     * @param classpathFile fichier de classpath Maven résolu.
     * @param androidJar  jar de la plate-forme (bibliothèque de référence d8).
     * @param cachePartagé racine du cache de seaux partagé (null : cache projet).
     * @param classesModule répertoire de classes du module (null : sortie de
     *                      compilation — comportement historique).
     * @param dependenciesModule dépendances dures (compileJava + rewriteHilt
     *                           quand Hilt est actif).
     */
    public DexTask(ForgeModule module, ProjectLayout layout,
                   List<Path> programsAdditional, Path classpathFile,
                   Path androidJar, Path cacheShared, List<Path> classesModule,
                   List<String> dependenciesModule) {
        this.module = module;
        this.layout = layout;
        this.programsAdditional = List.copyOf(programsAdditional);
        this.classpathFile = classpathFile;
        this.androidJar = androidJar;
        this.cacheShared = cacheShared;
        this.classesModule = classesModule != null
                ? List.copyOf(classesModule) : layout.classesMainDirs(module.name());
        this.dependenciesModule = dependenciesModule == null
                ? List.of(module.name() + ":compileJava")
                : List.copyOf(dependenciesModule);
    }

    /**
     * Le fichier de classpath Maven résolu (constat C4) : l'empaquetage y lit
     * les jars d'exécution pour embarquer leurs ressources Java — d8 ne les
     * transporte pas.
     *
     * @return le chemin du fichier de classpath.
     */
    Path classpathFile() {
        return classpathFile;
    }

    @Override
    public String name() {
        return module.name() + ":dex";
    }

    @Override
    public List<String> dependencies() {
        return dependenciesModule;
    }

    @Override
    public TaskIO io() {
        List<Path> entries = new ArrayList<>(programsAdditional);
        entries.addAll(classesModule);
        int minSdk = module.android().orElseThrow().minSdk();
        return new TaskIO(List.of(classpathFile), entries,
                Map.of("minApi", Integer.toString(minSdk),
                        "dexeur", minSdk >= 26 ? "d8-final-multidex" : "d8-lots"),
                List.of(directoryDex()), TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        gardeHilt(context);
        int minSdk = module.android().orElseThrow().minSdk();
        boolean wayFinal = minSdk >= 26; // D-19 : assemblage par copie, sans fusion.
        // Les programmes : les classes du module (emballées en jar déterministe),
        // celles des dépendances de projet, puis les bibliothèques Maven du
        // classpath d'exécution (un AAR y contribue par son classes.jar et ses
        // libs/*.jar).
        List<Path> programsDeps = new ArrayList<>();
        for (Path source : programsAdditional) {
            if (Files.isDirectory(source)) {
                programsDeps.add(inJarOne(source, context));
            } else if (Files.isRegularFile(source)) {
                programsDeps.add(source);
            }
            // Constat D9 : un frère Java pur n'a PAS de classes/kotlin/main —
            // l'entrée absente ne rejoint NI le jar NI d8 (NoSuchFileException
            // au doigt de l'empreinte du seau).
        }
        Path jarModule = inJar(classesModule,
                ProjectLayout.flatModuleName(module.name()) + "-classes", context);
        List<Path> jarsMaven = Files.isRegularFile(classpathFile)
                ? ClasspathFile.readJarsExecution(classpathFile) : List.of();

        // Ordre APK (D-19) : le module D'ABORD — ses classes ombragent celles des
        // bibliothèques à l'exécution (classes.dex parcouru le premier) — puis les
        // dépendances de projet, puis les bibliothèques Maven. La voie intermédiaire
        // utilise le même ordre (la fusion re-indexe tout, l'ordre n'y est que
        // déterminisme).
        List<Path> order = new ArrayList<>();
        order.add(jarModule);
        order.addAll(programsDeps);
        order.addAll(jarsMaven);

        // Dexage PAR BIBLIOTHÈQUE (D-16) : clé de contenu seul dès minApi 26 (pas de
        // désucrage) ; sous 26, le désucrage dépend de l'ensemble — l'empreinte
        // d'univers entre dans la clé des seaux.
        Path rootCache = cacheShared != null
                ? cacheShared : layout.root().resolve(".forge").resolve("dex");
        LibraryDexTask dexer = new LibraryDexTask(rootCache, minSdk,
                minSdk < 26 ? LibraryDexTask.fingerprintUniverse(order) : "");

        List<Path> buckets = new ArrayList<>();
        int resumes = 0;
        long classesRedexees = 0;
        for (int i = 0; i < order.size(); i++) {
            context.checkCancelled();
            Path program = order.get(i);
            context.progress(context.texts().dexProgress(i + 1, order.size(),
                    program.getFileName().toString()));
            LibraryDexTask.SeauDexe seau = dexer.bucketOfDetaille(program, androidJar,
                    context);
            if (buckets.contains(seau.seau())) {
                continue; // Deux chemins vers le même artefact : un seul seau.
            }
            buckets.add(seau.seau());
            if (seau.reconstruit()) {
                classesRedexees += countClasses(program);
            } else {
                resumes++;
            }
        }
        // Chantier 0 (banc de performances) : le travail réel du dexage — les
        // seaux RECONSTRUITS (l'ancien compte de « reprises » lisait une
        // sentinelle au mauvais nom, « .seau-complet » contre
        // « .bucket-complete » : il annonçait toujours zéro) et les classes
        // réellement redexées, entrées .class des programmes reconstruits.
        context.counter("seauxReconstruits", buckets.size() - resumes);
        context.counter("seauxRepris", resumes);
        context.counter("classesRedexees", classesRedexees);
        context.logger().info(context.texts().dexBuckets(buckets.size(), wayFinal,
                resumes));
        dexer.merge(buckets, directoryDex(), androidJar, context);
        context.logger().info(context.texts().dexProduced(directoryDex().toString()));
    }

    /**
     * Compte les entrées {@code .class} d'un programme dexé (jar du module ou
     * bibliothèque Maven) — la mesure du compteur {@code classesRedexees} : ce
     qui est ENTRÉ dans d8 pour un seau reconstruit, pas ce qui en est sorti
     * (les synthétiques s'ajustent au moment de la fusion).
     */
    private static long countClasses(Path program) {
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(program.toFile())) {
            long count = 0;
            java.util.Enumeration<? extends java.util.zip.ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                if (entries.nextElement().getName().endsWith(".class")) {
                    count++;
                }
            }
            return count;
        } catch (IOException unreadable) {
            return 0; // Un jar illisible ne fausse pas le compteur : il échouera plus loin, bruyamment.
        }
    }

    /**
     * Emballe UN répertoire de classes en jar déterministe (les dépendances de
     * projet, une par une — d8 n'accepte que des fichiers) : le nom dérive du
     * répertoire (l'ancienne règle, unique par frère).
     */
    private Path inJarOne(Path directory, TaskContext context) throws IOException {
        String name = directory.getParent() == null
                ? directory.getFileName().toString()
                : directory.getParent().getFileName() + "-"
                        + directory.getFileName();
        return inJar(List.of(directory), name, context);
    }

    /**
     * Emballe les répertoires de classes en UN jar déterministe (d8 n'accepte
     * que des fichiers) : les DEUX langages du module fusionnent (D9) —
     * entrées triées, horodatage fixe, écriture atomique.
     */
    private Path inJar(List<Path> directories, String name, TaskContext context)
            throws IOException {
        Path jar = layout.intermediatesDir(module.name())
                .resolve("dex-input").resolve(ProjectLayout.VARIANT_DEBUG)
                .resolve(name + ".jar");
        Files.createDirectories(jar.getParent());
        Path temporary = jar.resolveSibling(jar.getFileName() + ".part");
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(temporary))) {
            List<Path> files = new ArrayList<>();
            for (Path directory : directories) {
                if (Files.isDirectory(directory)) {
                    try (var walk = Files.walk(directory)) {
                        walk.filter(Files::isRegularFile).forEach(files::add);
                    }
                }
            }
            files.sort(Path::compareTo);
            for (Path file : files) {
                // Le nom d'entrée est relatif au répertoire PORTEUR de la classe
                // (les deux langages partagent la racine de paquets).
                String relative = null;
                for (Path directory : directories) {
                    if (file.startsWith(directory)) {
                        relative = directory.relativize(file).toString()
                                .replace('\\', '/');
                        break;
                    }
                }
                java.util.zip.ZipEntry entered = new java.util.zip.ZipEntry(
                        relative == null ? file.getFileName().toString() : relative);
                entered.setTime(315532800000L);
                zip.putNextEntry(entered);
                Files.copy(file, zip);
                zip.closeEntry();
            }
        }
        try {
            Files.move(temporary, jar, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException stepAtomic) {
            Files.move(temporary, jar, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        context.logger().debug(context.texts().classesPackagedForD8(
                jar.getFileName().toString()));
        return jar;
    }

    /** Répertoire de sortie du dex. */
    Path directoryDex() {
        return layout.intermediatesDir(module.name()).resolve("dex")
                .resolve(ProjectLayout.VARIANT_DEBUG);
    }

    /**
     * La garde du silence d'injection (v0.4.5, D-29) : des classes
     * {@code @AndroidEntryPoint}/{@code @HiltAndroidApp} sans processeur hilt
     * sur le chemin ksp compilerait une application où l'injection n'arrive
     * JAMAIS ({@code @Inject} à null) — l'option silencieuse que D-28 refuse
     * d'échanger contre un échec de build. L'avertissement le DIT ; quand la
     * sonde dit oui, la garde se tait (la réécriture, elle, ÉCHOUE
     * honnêtement si une base générée manque).
     */
    private void gardeHilt(TaskContext context) throws IOException {
        if (RewriteHiltTask.onPath(module)) {
            return;
        }
        int entries = 0;
        for (Path directory : classesModule) {
            if (!Files.isDirectory(directory)) {
                continue;
            }
            try (var walk = Files.walk(directory)) {
                for (Path file : walk.filter(Files::isRegularFile)
                        .filter(f -> f.toString().endsWith(".class"))
                        .toList()) {
                    if (jo.forge.engine.pipeline.java.SuperclassSwap
                            .read(file).entryHilt()) {
                        entries++;
                    }
                }
            }
        }
        if (entries > 0) {
            context.logger().warn(context.texts()
                    .hiltEntriesWithoutProcessor(entries));
        }
    }
}
