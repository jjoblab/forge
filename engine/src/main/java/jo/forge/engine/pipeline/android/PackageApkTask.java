package jo.forge.engine.pipeline.android;

import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskIO;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Tâche {@code <module>:packageDebug} (le nom AGP, D-44) : assemble l'APK —
 * les entrées de l'APK de base issues d'aapt2 (ressources, manifeste, assets)
 * plus les {@code classes*.dex} produits par le dex (un seul, ou plusieurs en
 * multidex natif dès minSdk 21 — fusion par lots D-16 ou assemblage par copie
 * D-19) — puis le SIGNE, comme le {@code packageDebug} d'AGP (v6 : la tâche
 * {@code signApk} séparée est ABSORBÉE ; l'APK non signé reste un
 * intermédiaire, l'index incrémental du build suivant le relit).
 *
 * <p>Chantier 4.B (décision D-34) : MISE À JOUR SUR PLACE — le principe de
 * {@code zipflinger} d'AGP. L'index du build précédent
 * ({@link ApkEntryIndex}, fichier voisin {@code unsigned.apk.index}) mémorise
 * l'empreinte du contenu de chaque entrée : une entrée de même contenu est
 * RECOPIÉE BRUTE (ses octets compressés d'origine, sans décompression ni
 * recompression), seule ce qui a changé est réécrit. Quand l'APK de base
 * d'aapt2 n'a pas changé (empreinte du fichier), ses entrées ne sont même pas
 * relues. L'écriture passe par {@link AlignedZipWriter} : entrées non compressées
 * alignées sur 4 octets (16 KiB pour un {@code lib/<abi>/*.so} non compressé) —
 * {@code zipalign} devient inutile.</p>
 *
 * <p>Déterminisme et sûreté : entrées triées par nom, horodatage fixe (époque
 * DOS), dex compressé (DEFLATED), écriture temporaire + renommage atomique.
 * Un index absent, illisible ou qui ne correspond pas à l'APK présent vaut
 * reconstruction complète — jamais un résultat déduit d'un cache qui
 * mentirait. Les noms d'entrées traversants ({@code ../}, chemins absolus)
 * d'un APK source sont refusés — la même garde que l'extracteur de
 * l'installateur.</p>
 */
public final class PackageApkTask implements Task {

    /**
     * Version du code de cette tâche (v6 : nom AGP {@code packageDebug} et
     * signature ABSORBÉE, D-44 — les sorties gagnent l'APK signé ; v5 : 4.B
     * sur place + échange à chaud 9.2).
     */
    static final String TASK_VERSION = "6";

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final ProcessResourcesTask resources;
    private final DexTask dex;
    private final List<Path> javaResourceDirs;
    /** La variante construite (debug — le quotidien ; release — chantier 7). */
    private final String variant;
    /** Le répertoire des dex à embarquer (la sortie MINIFIÉE pour la release). */
    private final Path dexDirectory;
    /** Le nom de la tâche (packageApk, packageRelease). */
    private final String taskName;
    /** Les dépendances dures (surcharge de la release — chantier 7). */
    private final List<String> dependenciesHard;
    /**
     * La signature (D-44) : {@code packageDebug} SIGNE, comme AGP — la tâche
     * {@code signApk} séparée est ABSORBÉE dans l'empaquetage. L'instance
     * vit dans la tâche, sa logique n'a pas changé (clé de débogage générée
     * en processus pour la debug, {@code signingConfig} de la release).
     */
    private final SignApkTask signing;
    /**
     * La bibliothèque d'échange à chaud injectée (chantier 9, étape 2,
     * D-40) : VARIANTE DEBUG SEULE, et seulement quand la ressource est au
     * classpath du moteur (publication jvmOnly : dégradation honnête).
     */
    private final boolean swapInjected;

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
        this(module, layout, resources, dex, javaResourceDirs,
                ProjectLayout.VARIANT_DEBUG, null, "packageDebug", null);
    }

    /**
     * Crée la tâche d'empaquetage d'une VARIANTE (chantier 7) : la release
     * embarque les dex MINIFIÉS (le répertoire de la tâche R8 quand la
     * minification est active, celui du dex debug sinon) et vit sous
     * {@code intermediates/apk/release/}.
     *
     * @param module    module Android.
     * @param layout    disposition du projet.
     * @param ressources tâche de ressources DE LA VARIANTE (APK de base).
     * @param dex       tâche de dex DEBUG (le fichier de classpath y vit).
     * @param répertoiresRessourcesJava répertoires de ressources Java.
     * @param variante  la variante ({@code debug} ou {@code release}).
     * @param répertoireDex le répertoire des dex à embarquer (null : celui du dex debug).
     * @param nomTâche  le nom de la tâche (sans préfixe module).
     * @param dépendances les dépendances dures (null : ressources + dex,
     *                    la forme historique).
     */
    public PackageApkTask(ForgeModule module, ProjectLayout layout,
                          ProcessResourcesTask resources, DexTask dex,
                          List<Path> javaResourceDirs, String variant,
                          Path dexDirectory, String taskName,
                          List<String> dependencies) {
        this(module, layout, resources, dex, javaResourceDirs, variant,
                dexDirectory, taskName, dependencies,
                ProjectLayout.VARIANT_DEBUG.equals(variant));
    }

    /**
     * Crée la tâche complète avec l'injection d'échange explicite (chantier
     * 9, étape 2) : la debug l'arme par défaut, la release JAMAIS (une
     * application non débogable n'aurait rien à y gagner — le JVMTI y est
     * refusé de toute façon).
     *
     * @param module    module Android.
     * @param layout    disposition du projet.
     * @param ressources tâche de ressources DE LA VARIANTE (APK de base).
     * @param dex       tâche de dex DEBUG (le fichier de classpath y vit).
     * @param répertoiresRessourcesJava répertoires de ressources Java.
     * @param variante  la variante ({@code debug} ou {@code release}).
     * @param répertoireDex le répertoire des dex à embarquer (null : celui du dex debug).
     * @param nomTâche  le nom de la tâche (sans préfixe module).
     * @param dépendances les dépendances dures (null : ressources + dex,
     *                    la forme historique).
     * @param swapInjected injecter la bibliothèque d'échange à chaud.
     */
    public PackageApkTask(ForgeModule module, ProjectLayout layout,
                          ProcessResourcesTask resources, DexTask dex,
                          List<Path> javaResourceDirs, String variant,
                          Path dexDirectory, String taskName,
                          List<String> dependencies, boolean swapInjected) {
        this.module = module;
        this.layout = layout;
        this.resources = resources;
        this.dex = dex;
        this.javaResourceDirs = List.copyOf(javaResourceDirs);
        this.variant = variant;
        this.dexDirectory = dexDirectory != null ? dexDirectory
                : dex.directoryDex();
        this.taskName = taskName;
        this.dependenciesHard = dependencies;
        this.swapInjected = swapInjected;
        this.signing = new SignApkTask(module, layout, this, variant, null);
    }

    @Override
    public String name() {
        return module.name() + ":" + taskName;
    }

    @Override
    public List<String> dependencies() {
        if (dependenciesHard != null) {
            return dependenciesHard;
        }
        return List.of(resources.name(), dex.name());
    }

    @Override
    public TaskIO io() {
        // Le répertoire de dex est une ENTREE DE RÉPERTOIRE (hachée récursivement,
        // contenu par contenu) : déclaré comme fichier, l'oracle refusait le
        // répertoire (« Entrée non régulière », rapport appareil v0.2.22) et la tâche
        // ne pouvait jamais passer À JOUR.
        // Correctif du chantier 4 : le constat C4 avait PERDU cette entrée en
        // ajoutant les ressources Java — depuis la v0.4.3, un dex changé seul
        // laissait l'empaquetage À JOUR et livrait un APK PÉRIMÉ (mesuré au
        // banc : S3 n'exécutait plus packageApk). Le répertoire revient.
        List<Path> entered = new ArrayList<>(javaResourceDirs);
        entered.add(dexDirectory);
        if (Files.isRegularFile(dex.classpathFile())) {
            // C4 : les jars d'exécution portent les ressources Java — leur
            // présence dans les entrées invalide l'empaquetage à chaque
            // re-résolution (le fichier de classpath change avec eux).
            entered.add(dex.classpathFile());
        }
        Map<String, String> properties = new java.util.LinkedHashMap<>();
        properties.put("module", module.name());
        properties.put("variante", variant);
        // D-44 : la signature vit DANS la tâche — ses entrées d'oracle aussi.
        jo.forge.engine.model.AndroidFacet facet =
                module.android().orElseThrow();
        properties.put("minSdk", Integer.toString(facet.minSdk()));
        if (ProjectLayout.VARIANT_RELEASE.equals(variant)
                && facet.release().signingStoreFile() != null) {
            // Le magasin de la release participe PAR SON CHEMIN et sa TAILLE —
            // jamais son contenu (les secrets ne se hasent pas dans un oracle
            // qu'on relit).
            properties.put("magasin", facet.release().signingStoreFile());
        }
        if (swapInjected) {
            // Chantier 9 : l'empreinte de la bibliothèque d'échange AUX
            // PROPRIÉTÉS — un moteur dont la bibliothèque change (nouvelle
            // version) invalide l'empaquetage, jamais un APK périmé.
            properties.put("échange", SwapLibrary.fingerprint());
        }
        // Les sorties (D-44) : l'APK non signé (l'index incrémental du build
        // suivant le relit) ET le livrable signé avec ses métadonnées — la
        // signature est ABSORBÉE dans packageDebug, comme AGP.
        List<Path> sorties = new ArrayList<>();
        sorties.add(apkNoSigned());
        sorties.add(signing.apkSigned());
        sorties.add(signing.apkSigned().resolveSibling("output-metadata.json"));
        return new TaskIO(List.of(resources.apkBase()),
                entered,
                java.util.Map.copyOf(properties),
                List.copyOf(sorties), TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        Path exited = apkNoSigned();
        Files.createDirectories(exited.getParent());
        Path temporary = exited.resolveSibling(exited.getFileName() + ".part");
        Path indexFile = exited.resolveSibling(exited.getFileName() + ".index");

        // L'index du build précédent : absent, illisible ou orphelin de son APK —
        // reconstruction complète (repli honnête, jamais un cache qui ment).
        ApkEntryIndex previous = ApkEntryIndex.read(indexFile);
        if (previous != null && !Files.isRegularFile(exited)) {
            previous = null;
        }
        if (previous == null) {
            context.logger().debug(context.texts().apkIndexAbsent());
        }

        // L'APK de base : empreinte du FICHIER inchangée → ses entrées ne sont
        // même pas relues (le raccuci du groupe « base » de l'index).
        String apkBaseSha = ModuleClassDexer.sha256Of(
                Files.readAllBytes(resources.apkBase()));
        boolean baseCached = previous != null
                && previous.apkBaseSha256().equals(apkBaseSha);
        TreeMap<String, byte[]> base = null;

        // Tous les classes*.dex du répertoire de dex (multidex natif dès minSdk 21 :
        // fusion par lots D-16 ou assemblage par copie D-19), triés par INDICE
        // numérique — classes.dex avant classes2.dex… et classes10 après classes9.
        List<Path> filesDex = new ArrayList<>();
        try (DirectoryStream<Path> walk = Files.newDirectoryStream(
                dexDirectory, "classes*.dex")) {
            walk.forEach(filesDex::add);
        }
        filesDex.sort(Comparator.comparingInt(PackageApkTask::indexDex));
        if (filesDex.isEmpty()) {
            throw new IOException(context.texts()
                    .dexMissingAtPackaging(dexDirectory.toString()));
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
                JavaResources.merge(javaResourceDirs, jarsRuntime),
                baseNamesView(base, previous, baseCached));

        // LE PLAN : chaque entrée, copiée brute (contenu inchangé) ou réécrite.
        // Ordre trié par nom — le déterminisme du fichier entier.
        List<AlignedZipWriter.Entry> plan = new ArrayList<>();
        Map<String, String> groups = new TreeMap<>();
        Map<String, String> shas = new TreeMap<>();
        int copied = 0;
        if (baseCached) {
            // Base inchangée : reprise brute de TOUTES ses entrées, sans lire
            // l'APK de base. Un index qui ne correspondrait pas à l'APK présent
            // (décalage illisible) échoue ici même — la base est relue entière.
            try {
                for (ApkEntryIndex.Entry old : previous.entries().values()) {
                    if (!old.group().equals("b")) {
                        continue;
                    }
                    plan.add(AlignedZipWriter.Entry.copied(old.name(),
                            old.method(), old.crc(), old.size(),
                            old.compressedSize(), exited,
                            AlignedZipWriter.dataOffsetOf(exited, old.offset(),
                                    old.name())));
                    groups.put(old.name(), "b");
                    shas.put(old.name(), old.sha256());
                    copied++;
                }
            } catch (IOException stale) {
                // L'index ne correspond pas à l'APK présent : reconstruction
                // complète de la base — jamais des octets décalés.
                context.logger().info(context.texts().apkIndexStale());
                plan.removeIf(entry -> "b".equals(groups.get(entry.name)));
                groups.keySet().removeIf(name -> "b".equals(groups.get(name)));
                shas.keySet().removeIf(name -> "b".equals(groups.get(name)));
                copied = 0;
                baseCached = false;
                base = entriesBase(context);
                javaResources = JavaResources.withoutBase(
                        JavaResources.merge(javaResourceDirs, jarsRuntime), base);
            }
        }
        if (!baseCached) {
            if (base == null) {
                base = entriesBase(context);
            }
            for (Map.Entry<String, byte[]> entered : base.entrySet()) {
                copied += planFresh(plan, groups, shas, entered.getKey(),
                        entered.getValue(), "b", previous, exited, context);
            }
        }
        // Les dex, compressés (l'alignement ne regarde pas les entrées compressées).
        for (Path fileDex : filesDex) {
            String name = fileDex.getFileName().toString();
            byte[] content = Files.readAllBytes(fileDex);
            copied += planFresh(plan, groups, shas, name, content, "d",
                    previous, exited, context);
        }
        // Chantier 9, étape 2 (D-40) : la bibliothèque d'échange à chaud —
        // VARIANTE DEBUG SEULE, ressource au classpath du moteur, et
        // minSdk 21 AU MOINS (le dex de la bibliothèque rejoint la séquence
        // multidex NATIVE ; sous 21, l'application n'en chargerait qu'un).
        if (swapInjected) {
            if (!SwapLibrary.available()) {
                context.logger().info(context.texts().swapAbsent());
            } else {
                jo.forge.engine.model.AndroidFacet facetSwap =
                        module.android().orElse(null);
                if (facetSwap == null || facetSwap.minSdk() < 21) {
                    context.logger().info(context.texts().swapMinSdkTooLow(
                            facetSwap == null ? -1 : facetSwap.minSdk()));
                } else {
                    int next = filesDex.stream()
                            .mapToInt(PackageApkTask::indexDex)
                            .max().orElse(0) + 1;
                    String name = "classes" + (next + 1) + ".dex";
                    byte[] dexSwap = SwapLibrary.dexCached(
                            layout.intermediatesDir(module.name())
                                    .resolve("swap"),
                            dex.androidJar(), context);
                    copied += planFresh(plan, groups, shas, name, dexSwap,
                            "d", previous, exited, context);
                    for (String abi : SwapLibrary.ABIS) {
                        copied += planFresh(plan, groups, shas,
                                "lib/" + abi + "/libforgeswap.so",
                                SwapLibrary.nativeOf(abi), "n", previous,
                                exited, context);
                    }
                    context.logger().info(context.texts().swapInjected(name,
                            SwapLibrary.ABIS.size()));
                }
            }
        }
        // Les ressources Java du module et des frères.
        for (Map.Entry<String, byte[]> resource : javaResources.entrySet()) {
            copied += planFresh(plan, groups, shas, resource.getKey(),
                    resource.getValue(), "j", previous, exited, context);
        }
        if (!javaResources.isEmpty()) {
            context.logger().info(context.texts()
                    .javaResourcesPackaged(javaResources.size()));
        }

        // Écriture alignée (tri par nom — le plan est construit groupe par
        // groupe, l'ordre du fichier est l'ordre des noms).
        plan.sort(Comparator.comparing(entry -> entry.name));
        List<AlignedZipWriter.Written> wrote = AlignedZipWriter.write(temporary,
                plan);
        try {
            Files.move(temporary, exited, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException stepAtomic) {
            Files.move(temporary, exited, StandardCopyOption.REPLACE_EXISTING);
        }

        // L'index du build suivant : entrée par entrée, avec les positions
        // D'APRÈS l'écriture qui vient d'avoir lieu.
        TreeMap<String, ApkEntryIndex.Entry> indexed = new TreeMap<>();
        Map<String, AlignedZipWriter.Entry> byName = new LinkedHashMap<>();
        for (AlignedZipWriter.Entry entry : plan) {
            byName.put(entry.name, entry);
        }
        for (AlignedZipWriter.Written one : wrote) {
            AlignedZipWriter.Entry entry = byName.get(one.name());
            indexed.put(one.name(), new ApkEntryIndex.Entry(one.name(),
                    groups.get(one.name()),
                    shas.get(one.name()), entry.method, entry.crc, entry.size,
                    entry.compressedSize, one.offset()));
        }
        new ApkEntryIndex(apkBaseSha, indexed).write(indexFile);

        // Compteurs du banc (chantier 0) : le travail réel de l'empaquetage.
        int written = plan.size() - copied;
        context.counter("apkEntriesCopied", copied);
        context.counter("apkEntriesWritten", written);
        if (copied > 0) {
            context.logger().info(context.texts().apkIncremental(copied,
                    written));
        }
        context.logger().info(context.texts().apkAssembled(
                exited.getFileName().toString(),
                context.texts().readableSize(Files.size(exited))));

        // D-44 : la SIGNATURE, comme AGP — packageDebug signe l'APK qu'il
        // vient d'assembler (clé de débogage ou signingConfig de la release),
        // écrit le livrable signé et ses métadonnées. L'APK non signé reste
        // un INTERMÉDIAIRE (l'index incrémental du build suivant le relit).
        signing.execute(context);
    }

    /**
     * Planifie une entrée au CONTENU CONNU : inchangée (même empreinte, même
     * méthode, même groupe que l'index précédent) → copie brute de ses octets
     * portés ; sinon écriture fraîche (déflatée ou stockée, la règle historique).
     *
     * @return 1 si l'entrée est copiée, 0 sinon.
     */
    private static int planFresh(List<AlignedZipWriter.Entry> plan,
                                 Map<String, String> groups,
                                 Map<String, String> shas, String name,
                                 byte[] content, String group,
                                 ApkEntryIndex previous, Path previousApk,
                                 TaskContext context) throws IOException {
        String sha = ModuleClassDexer.sha256Of(content);
        boolean compressed = deflate(name);
        int method = compressed ? AlignedZipWriter.METHOD_DEFLATED
                : AlignedZipWriter.METHOD_STORED;
        ApkEntryIndex.Entry old = previous != null
                ? previous.entries().get(name) : null;
        if (old != null && old.method() == method && old.group().equals(group)
                && old.sha256().equals(sha)) {
            try {
                plan.add(AlignedZipWriter.Entry.copied(name, old.method(),
                        old.crc(), old.size(), old.compressedSize(), previousApk,
                        AlignedZipWriter.dataOffsetOf(previousApk, old.offset(),
                                name)));
                groups.put(name, group);
                shas.put(name, sha);
                return 1;
            } catch (IOException unreadable) {
                // Décalage illisible pour CETTE entrée : écriture fraîche — le
                // contenu est là, c'est le chemin honnête et sûr.
            }
        }
        plan.add(compressed
                ? AlignedZipWriter.Entry.deflated(name, content)
                : AlignedZipWriter.Entry.stored(name, content));
        groups.put(name, group);
        shas.put(name, sha);
        return 0;
    }

    /**
     * La vue des NOMS des entrées de base (l'exclusion des ressources Java ne
     * regarde que les noms) : la carte lue quand la base a changé, les noms du
     * groupe « base » de l'index quand elle est inchangée (valeurs nulles —
     * seules les clés servent).
     */
    private static Map<String, byte[]> baseNamesView(TreeMap<String, byte[]> base,
                                                     ApkEntryIndex previous,
                                                     boolean baseCached) {
        if (base != null) {
            return base;
        }
        TreeMap<String, byte[]> names = new TreeMap<>();
        if (baseCached && previous != null) {
            for (ApkEntryIndex.Entry old : previous.entries().values()) {
                if (old.group().equals("b")) {
                    names.put(old.name(), null);
                }
            }
        }
        return names;
    }

    /** APK non signé. */
    Path apkNoSigned() {
        return layout.intermediatesDir(module.name()).resolve("apk")
                .resolve(variant).resolve("unsigned.apk");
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
     * Les bibliothèques natives ({@code lib/<abi>/*.so}) restent NON COMPRESSÉES
     * et alignées 16 KiB (AlignedZipWriter) : le geste d'AGP — l'entrée se charge
     * directement de l'APK quand l'application déclare {@code extractNativeLibs="false"},
     * et s'extrait sinon (les deux chemins marchent).
     */
    private static boolean deflate(String name) {
        if (name.startsWith("lib/") && name.endsWith(".so")) {
            return false;
        }
        return !name.endsWith(".arsc") && !name.endsWith(".dex");
    }
}
