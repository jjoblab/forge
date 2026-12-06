package jo.forge.engine.pipeline.android;

import com.android.tools.r8.CompilationFailedException;
import com.android.tools.r8.D8;
import com.android.tools.r8.D8Command;
import com.android.tools.r8.OutputMode;
import jo.forge.engine.tasks.TaskContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Dexage INCRÉMENTAL PAR CLASSE d'un programme-répertoire (chantier 4.A, décision
 * D-34) — les classes du module et celles des frères, là où {@link LibraryDexTask}
 * couvre les jars (bibliothèques Maven, jars de frères).
 *
 * <p>Pourquoi : la voie finale (D-19) dexait le jar ENTIER du module à chaque
 * changement — une modification de corps dans S3 redexait TOUTES les classes du
 * module (et le jar du frère modifié rebondissait pareil). Ici chaque
 * {@code .class} vit dans une case de cache à hash de contenu
 * {@code <cache>/minApi<N>-module-v1/<sha256>.dex} : seules les classes MODIFIÉES
 * repassent par d8, puis une FUSION (d8 indexé, bornée au programme) réassemble
 * les cases en {@code classes.dex}. La fusion elle-même est reprise telle quelle
 * quand les entrées n'ont pas changé (sentinelle d'empreinte, le motif des seaux
 * D-16) : un programme-répertoire intact ne coûte RIEN.</p>
 *
 * <p>Frontière assumée, celle de D-16/D-19 : la voie ne s'applique qu'à
 * {@code minApi ≥ 26}, SANS désucrage — un passage par classe émettrait sinon des
 * synthétiques globaux (désucrage des méthodes d'interface, lambdas) qui
 * n'appartiennent à AUCUNE classe : la détection d'un seul de ces fichiers
 * déclenche le repli honnête vers le jar complet du frère ({@link Outcome#fallback()}
 * — jamais un résultat faux). Le désucrage sous 26 exige l'univers des jars, la
 * voie par seaux de D-16 reste.</p>
 *
 * <p>Déterminisme prouvé par test : la fusion d'un état donné produit les MÊMES
 * octets que les cases viennent d'être dexées (passage complet) ou reprises du
 * cache (passage incrémental) — d8 en mode {@code DexFilePerClassFile} dexe chaque
 * classe indépendamment de son lot.</p>
 */
final class ModuleClassDexer {

    /** Version du format des cases de cache (tout changement du dexeur l'incrémente). */
    private static final String FORMAT_CLASSES = "module-v1";

    /** Marqueur d'empreinte d'entrée de la fusion d'un programme (reprise de fusion). */
    private static final String MARKER_MERGE_INPUT = ".merge-input";

    /** Niveau d'API minimal (clé de case, borne d8). */
    private final int minApi;

    /** Racine du cache de cases (partagé entre projets — D-18). */
    private final Path cacheRoot;

    /**
     * Crée le dexeur par classe.
     *
     * @param cacheRoot racine du cache de cases (celle des seaux de D-16).
     * @param minApi    niveau d'API minimal du module.
     */
    ModuleClassDexer(Path cacheRoot, int minApi) {
        this.cacheRoot = cacheRoot;
        this.minApi = minApi;
    }

    /**
     * Résultat du dexage incrémental d'un programme-répertoire : les dex FUSIONNÉS
     * du programme (dans son répertoire de travail, {@code classes.dex},
     * {@code classes2.dex}… triés par indice), le décompte des classes redexées et
     * reprises du cache, et le signal de repli (synthétiques globaux : le jar
     * complet du programme reprend, la voie par classe est invalide POUR LUI).
     *
     * @param mergedDexes    les dex fusionnés (vide : programme sans classe).
     * @param dexedClasses   les classes réellement passées par d8.
     * @param cachedClasses  les classes reprises du cache.
     * @param mergeReused    la fusion a été reprise (entrées inchangées).
     * @param fallback       repli honnête demandé (synthétiques globaux).
     */
    record Outcome(List<Path> mergedDexes, int dexedClasses, int cachedClasses,
                   boolean mergeReused, boolean fallback) {

        static Outcome withFallback() {
            return new Outcome(List.of(), 0, 0, false, true);
        }
    }

    /**
     * Dexe un programme-répertoire par classe, puis fusionne.
     *
     * @param label      le libellé du programme (module ou frère — répertoire de travail).
     * @param classesDirs les répertoires de classes du programme (un ou plusieurs).
     * @param androidJar jar de la plate-forme (bibliothèque de référence d8).
     * @param staging    le répertoire de travail du programme (fusion + sentinelle).
     * @param context    contexte d'exécution (progression, annulation, diagnostics).
     * @return l'issue du passage (dex fusionnés, décomptes, ou repli).
     * @throws IOException si le dexage ou la fusion échoue.
     */
    Outcome dexProgram(String label, List<Path> classesDirs, Path androidJar,
                       Path staging, TaskContext context) throws IOException {
        context.checkCancelled();
        TreeMap<String, Path> classFiles = collectClasses(classesDirs);
        if (classFiles.isEmpty()) {
            return new Outcome(List.of(), 0, 0, false, false);
        }
        // La case de chaque classe : hash du CONTENU du .class (l'identité de la
        // classe, indépendante du lot qui l'a dexée).
        Map<String, Path> slots = new TreeMap<>();
        List<String> names = new ArrayList<>(classFiles.keySet());
        List<String> missing = new ArrayList<>();
        for (String name : names) {
            Path slot = slotOf(classFiles.get(name));
            slots.put(name, slot);
            if (!Files.isRegularFile(slot)) {
                missing.add(name);
            }
        }
        if (!missing.isEmpty()) {
            try {
                dexMissing(label, missing, classFiles, androidJar, context);
            } catch (GlobalSynthetics | PerClassFailed signal) {
                return Outcome.withFallback();
            }
        }
        boolean reused;
        List<Path> merged;
        try {
            merged = mergeProgram(label, slots, androidJar, staging, context);
            reused = false;
        } catch (MergeAlreadyDone already) {
            merged = already.dexes();
            reused = true;
        }
        return new Outcome(merged, missing.size(), names.size() - missing.size(),
                reused, false);
    }

    /**
     * Les {@code .class} des répertoires du programme : noms relatifs triés, sans
     * {@code module-info}, doublon premier-gagne (la collision Java/Kotlin d'un
     * même nom qualifié est une erreur de projet — le jar historique laissait
     * passer des entrées dupliquées, silence que D-34 ne reproduit pas).
     */
    private static TreeMap<String, Path> collectClasses(List<Path> classesDirs)
            throws IOException {
        TreeMap<String, Path> collected = new TreeMap<>();
        for (Path directory : classesDirs) {
            if (!Files.isDirectory(directory)) {
                continue; // Constat D9 : un frère Java pur n'a pas de classes/kotlin/main.
            }
            try (var walk = Files.walk(directory)) {
                for (Path file : walk.filter(Files::isRegularFile)
                        .filter(f -> f.toString().endsWith(".class"))
                        .filter(f -> !f.getFileName().toString()
                                .equals("module-info.class"))
                        .sorted().toList()) {
                    String relative = directory.relativize(file).toString()
                            .replace('\\', '/');
                    String className = relative.substring(0,
                            relative.length() - ".class".length());
                    collected.putIfAbsent(className, file);
                }
            }
        }
        return collected;
    }

    /** La case de cache d'une classe : hash de contenu de son {@code .class}. */
    private Path slotOf(Path classFile) throws IOException {
        return rootClasses().resolve(fingerprint(classFile) + ".dex");
    }

    /** La racine des cases de ce format ({@code minApi} dans la clé). */
    private Path rootClasses() {
        return cacheRoot.resolve("minApi" + minApi + "-" + FORMAT_CLASSES);
    }

    /**
     * Dexe les classes manquantes : UN passage d8 intermédiaire par classe pour
     * tout le lot (un jar déterministe — le chemin éprouvé de D-16), chaque
     * sortie rangée dans sa case par écriture atomique.
     *
     * <p>Les HÔTES DE NID accompagnent le lot (Java 11+ : d8 exige l'hôte d'un
     * membre de nid sur le programme ou le classpath — la leçon du banc S6 :
     * une resource changée ne réveille que {@code R$string}, et l'hôte
     * {@code R} vit au CACHE). Les préfixes « {@code $} » du nom suffisent à le
     * retrouver — re-dexage bénin : même contenu, même case.</p>
     *
     * <p>Toute défaillance du passage par classe (compilation, classe
     * silencieusement écartée) est un signal de REPLI, pas un échec du build :
     * le jar complet du programme reprend la voie D-19 éprouvée — s'il échoue
     * LUI aussi, l'échec est réel et nommé.</p>
     */
    private void dexMissing(String label, List<String> missing,
                            Map<String, Path> classFiles, Path androidJar,
                            TaskContext context) throws IOException, GlobalSynthetics,
            PerClassFailed {
        List<String> batch = new ArrayList<>(missing);
        for (String name : missing) {
            int dollar;
            String host = name;
            while ((dollar = host.lastIndexOf('$')) > 0) {
                host = host.substring(0, dollar);
                if (classFiles.containsKey(host) && !batch.contains(host)) {
                    batch.add(host); // L'hôte de nid présent au programme rejoint le lot.
                }
            }
        }
        context.progress(context.texts().dexClassesProgress(missing.size(), label));
        Files.createDirectories(rootClasses());
        Path work = Files.createTempDirectory(rootClasses(), "lot-");
        try {
            Path batchJar = writeBatchJar(work, batch, classFiles);
            Path outPerClass = work.resolve("per-class");
            Path outSynthetics = work.resolve("synthetics");
            Files.createDirectories(outPerClass);
            Files.createDirectories(outSynthetics);
            D8Command.Builder command = D8Command.builder(
                            new QuietDiagnostics(context))
                    .addProgramFiles(batchJar)
                    .addLibraryFiles(androidJar)
                    .setMinApiLevel(minApi)
                    .setIntermediate(true)
                    .setOutput(outPerClass, OutputMode.DexFilePerClassFile)
                    .setGlobalSyntheticsOutput(outSynthetics);
            try {
                D8.run(command.build());
            } catch (CompilationFailedException failure) {
                // REPLI : le jar complet dira l'erreur réelle s'il y en a une —
                // le passage par classe peut buter sur une limite du mode.
                context.logger().debug(context.texts().moduleDexFailed(label)
                        + " : " + failure.getMessage());
                throw new PerClassFailed();
            }
            if (hasRegularFiles(outSynthetics)) {
                // Repli honnête (D-34) : un synthétique global n'appartient à aucune
                // classe — le cacher fausserait la fusion. Le jar complet reprend.
                throw new GlobalSynthetics();
            }
            // Exactitude : chaque classe manquante doit avoir son .dex (leçon du
            // moteur de référence — un dexeur peut « réussir » en silenciant) ;
            // une classe écartée en mode par classe est un REPLI, pas un échec.
            List<String> absent = new ArrayList<>();
            for (String name : missing) {
                if (!Files.isRegularFile(outPerClass.resolve(name + ".dex"))) {
                    absent.add(name);
                }
            }
            if (!absent.isEmpty()) {
                context.logger().debug(context.texts().d8DroppedClasses(label,
                        absent.size(), absent.get(0)));
                throw new PerClassFailed();
            }
            for (String name : batch) {
                Path dex = outPerClass.resolve(name + ".dex");
                if (Files.isRegularFile(dex)) {
                    moveAtomically(dex, rootClasses().resolve(
                            fingerprint(classFiles.get(name)) + ".dex"));
                }
            }
        } finally {
            removeTree(work);
        }
    }

    /**
     * Fusionne les cases d'un programme en {@code classes.dex} indexé ({@code d8}
     * découpe lui-même au-delà de 64 k références) — ou REPREND la fusion
     * précédente quand l'empreinte des entrées n'a pas changé (sentinelle, le
     * motif des seaux D-16 : un programme intact ne re-fusionne pas).
     */
    private List<Path> mergeProgram(String label, Map<String, Path> slots,
                                    Path androidJar, Path staging,
                                    TaskContext context)
            throws IOException, MergeAlreadyDone {
        String input = fingerprintOfMergeInput(slots);
        Path marker = staging.resolve(MARKER_MERGE_INPUT);
        List<Path> existing = dexFilesOf(staging);
        if (!existing.isEmpty() && Files.isRegularFile(marker)
                && Files.readString(marker, StandardCharsets.UTF_8).strip()
                .equals(input)) {
            throw new MergeAlreadyDone(existing); // Mêmes entrées → sortie déterministe reprise.
        }
        removeTree(staging);
        Files.createDirectories(staging);
        context.progress(context.texts().dexMergeProgress(slots.size(), label));
        D8Command.Builder command = D8Command.builder(
                        new LibraryDexTask.DiagnosticsToSink(context))
                .addProgramFiles(new ArrayList<>(slots.values()))
                .addLibraryFiles(androidJar)
                .setMinApiLevel(minApi)
                .setOutput(staging, OutputMode.DexIndexed);
        try {
            D8.run(command.build());
        } catch (CompilationFailedException failure) {
            throw new IOException(context.texts().moduleMergeFailed(label),
                    failure);
        }
        // Exactitude : les classes DÉFINIES par les dex produits couvrent celles
        // attendues (D-19 — le nom de fichier n'a plus aucun lien avec la classe).
        Set<String> defined = new java.util.HashSet<>();
        for (Path dex : dexFilesOf(staging)) {
            defined.addAll(DexDefinedClasses.read(dex));
        }
        List<String> absent = new ArrayList<>();
        for (String name : slots.keySet()) {
            if (!defined.contains("L" + name + ";")) {
                absent.add(name);
            }
        }
        if (!absent.isEmpty()) {
            removeTree(staging);
            throw new IOException(context.texts().d8DroppedClasses(label,
                    absent.size(), absent.get(0)));
        }
        writeAtomically(marker, input.getBytes(StandardCharsets.UTF_8));
        List<Path> merged = dexFilesOf(staging);
        if (merged.isEmpty()) {
            throw new IOException(context.texts().moduleMergeFailed(label));
        }
        return merged;
    }

    /** L'empreinte d'entrée d'une fusion : format + minApi + cases (nom, hash). */
    private String fingerprintOfMergeInput(Map<String, Path> slots) throws IOException {
        StringBuilder input = new StringBuilder(FORMAT_CLASSES)
                .append('\n').append(minApi).append('\n');
        for (Map.Entry<String, Path> slot : slots.entrySet()) {
            input.append(slot.getKey()).append(' ')
                    .append(slot.getValue().getFileName()).append('\n');
        }
        return sha256Of(input.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** Le jar déterministe du lot (entrées triées, horodatage fixe — D-16). */
    private static Path writeBatchJar(Path work, List<String> missing,
                                      Map<String, Path> classFiles) throws IOException {
        Path jar = work.resolve("lot.jar");
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(jar))) {
            for (String name : missing) {
                java.util.zip.ZipEntry entered = new java.util.zip.ZipEntry(
                        name + ".class");
                entered.setTime(315532800000L);
                zip.putNextEntry(entered);
                Files.copy(classFiles.get(name), zip);
                zip.closeEntry();
            }
        }
        return jar;
    }

    /** Les {@code classes*.dex} d'un répertoire, triés par indice numérique. */
    static List<Path> dexFilesOf(Path directory) throws IOException {
        List<Path> files = new ArrayList<>();
        if (!Files.isDirectory(directory)) {
            return files;
        }
        try (DirectoryStream<Path> walk = Files.newDirectoryStream(directory,
                "classes*.dex")) {
            walk.forEach(files::add);
        }
        files.sort(Comparator.comparingInt(ModuleClassDexer::indexDex));
        return files;
    }

    /** L'indice numérique d'un nom {@code classes.dex} / {@code classes2.dex}… */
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

    /** Un répertoire contient-il au moins un fichier régulier ? */
    private static boolean hasRegularFiles(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return false;
        }
        try (DirectoryStream<Path> walk = Files.newDirectoryStream(directory)) {
            return walk.iterator().hasNext();
        }
    }

    /** Écriture atomique d'octets (temporaire unique puis renommage). */
    private static void writeAtomically(Path target, byte[] content) throws IOException {
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(),
                target.getFileName().toString(), ".part");
        Files.write(temporary, content);
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException stepAtomic) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Déplacement atomique (même système de fichiers : le lot vit dans le cache). */
    private static void moveAtomically(Path source, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException stepAtomic) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** SHA-256 d'un fichier, 24 hexadécimaux (identité de case — D-16). */
    private static String fingerprint(Path file) throws IOException {
        return sha256Of(Files.readAllBytes(file));
    }

    /** SHA-256 d'octets, 24 hexadécimaux. */
    static String sha256Of(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest(content)) {
                if (hex.length() >= 24) {
                    break;
                }
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 absent de la plate-forme",
                    impossible);
        }
    }

    /** Supprime un répertoire entier (silencieux si absent). */
    private static void removeTree(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (var walk = Files.walk(directory)) {
            walk.sorted(Comparator.reverseOrder())
                    .forEach(file -> {
                        try {
                            Files.deleteIfExists(file);
                        } catch (IOException unreadable) {
                            // Un reste indélégable ne doit pas bloquer le build : la
                            // sentinelle manquante déclenchera sa reconstruction.
                        }
                    });
        }
    }

    /** Signal interne : des synthétiques globaux — repli vers le jar complet. */
    private static final class GlobalSynthetics extends Exception {
        private GlobalSynthetics() {
            super(null, null, false, false);
        }
    }

    /** Signal interne : le passage par classe a buté — repli vers le jar complet. */
    private static final class PerClassFailed extends Exception {
        private PerClassFailed() {
            super(null, null, false, false);
        }
    }

    /**
     * Diagnostics DISCRETS du passage par classe : une défaillance y est un
     * signal de REPLI (le jar complet reprend — et dit l'erreur réelle s'il y
     * en a une) ; les polluer en ERROR sur un build qui RÉUSSIT par le repli
     * mentirait à l'utilisateur.
     */
    private record QuietDiagnostics(TaskContext context) implements
            com.android.tools.r8.DiagnosticsHandler {

        @Override
        public void warning(com.android.tools.r8.Diagnostic diagnostic) {
            context.logger().debug("d8 : " + diagnostic.getDiagnosticMessage());
        }

        @Override
        public void error(com.android.tools.r8.Diagnostic diagnostic) {
            context.logger().debug("d8 (repli) : " + diagnostic.getDiagnosticMessage());
        }
    }

    /** Signal interne : la fusion précédente est déjà à jour — reprise telle quelle. */
    private static final class MergeAlreadyDone extends Exception {
        private final List<Path> dexes;

        private MergeAlreadyDone(List<Path> dexes) {
            super(null, null, false, false);
            this.dexes = dexes;
        }

        List<Path> dexes() {
            return dexes;
        }
    }
}
