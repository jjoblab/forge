package jo.forge.engine.pipeline.java;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * La génération KSP incrémentale (chantier 2.C de la feuille de route) : ce
 * que le build précédent savait de ses sources et de ses générés, sérialisé
 * dans {@code .forge/state/<module>/ksp-incr.bin}.
 *
 * <p><b>La répartition du travail</b> : le MOTEUR calcule le diff (empreinte
 * SHA-256 de chaque source, {@code .kt} ET {@code .java} — l'analyse des
 * processeurs dépend des deux) et l'empreinte du CONTEXTE (classpath par
 * résolution, frères par CONTENU, jars de processeurs, options, version du
 * frontal) ; le FRONTAL KSP2 exécute l'incrémental officiel — ses caches
 * ({@code generated/ksp-state/caches}) suivent les ORIGINES des fichiers
 * générés (une source disparue y perd ses générés) et les processeurs non
 * isolants y retombent en traitement complet TOUT SEULS. Le moteur ne
 * réinvente jamais cette mécanique : il la nourrit
 * ({@code setModifiedSources}/{@code setRemovedSources}) et l'invalide
 * franchement (vidage des caches) quand le contexte a changé.</p>
 *
 * <p><b>La règle du chantier 2</b>, héritée de 2.A et 2.B : le moindre
 * doute vaut une génération complète — un état illisible, d'une autre
 * version, ou dont le contexte ne correspond plus rend un passage COMPLET,
 * DIT en information. Jamais un résultat faux, jamais un échec silencieux
 * (règle 0.3).</p>
 *
 * <p><b>Les générés</b> : un passage — complet OU incrémental — purge la
 * racine des générés AVANT de tourner (le geste exact du plugin Gradle :
 * « Clean stale files for now. TODO: support incremental processing ») ;
 * le FRONTAL rétablit ensuite depuis ses SAUVEGARDES ({@code
 * generated/ksp-state/caches/backups}) les générés des sources INTACTES —
 * l'incrémental de KSP2 2.2.10 vit dans l'ANALYSE (sales calculés,
 * recherches de symboles) et dans ce rétablissement, pas dans la
 * préservation des sorties. L'état du moteur retient la liste des générés
 * de chaque passage : la table de ce que le build a produit (la trace s'y
 * retrouve, le banc y compte).</p>
 */
final class KspIncremental {

    /** La magie du fichier d'état (Forge KSP Incremental State). */
    private static final String MAGIC = "FKPS";

    /** La version du format d'état. */
    private static final int VERSION = 1;

    private KspIncremental() {
    }

    // ---- L'état : sources → empreintes, générés → noms ----------------------

    /**
     * Ce que le build précédent savait : l'empreinte de chaque source
     * ({@code .kt} et {@code .java} de la résolution jointe), l'empreinte du
     * contexte, et la liste des fichiers GÉNÉRÉS (chemins relatifs à la
     * racine des générés — la table des orphelins du build suivant).
     */
    record State(String contextFingerprint, Map<String, String> sources,
                 List<String> generated) {
    }

    /** Le diff des sources depuis l'état : modifiées (ou nouvelles) et disparues. */
    record Changes(List<Path> modified, List<Path> removed) {

        /** Vrai quand AUCUNE source n'a bougé. */
        boolean nothing() {
            return modified.isEmpty() && removed.isEmpty();
        }
    }

    /**
     * Charge l'état — {@code null} s'il est absent, d'une autre version ou
     * corrompu : la génération complète suivante, DITE en information, est
     * la réponse honnête.
     */
    static State load(Path stateFile) {
        if (!Files.isRegularFile(stateFile)) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(
                Files.newInputStream(stateFile))) {
            if (!MAGIC.equals(in.readUTF()) || in.readInt() != VERSION) {
                return null;
            }
            String contextFingerprint = in.readUTF();
            int count = in.readInt();
            Map<String, String> sources = new LinkedHashMap<>();
            for (int i = 0; i < count; i++) {
                sources.put(in.readUTF(), in.readUTF());
            }
            int nombreGeneres = in.readInt();
            List<String> generated = new ArrayList<>(nombreGeneres);
            for (int i = 0; i < nombreGeneres; i++) {
                generated.add(in.readUTF());
            }
            return new State(contextFingerprint, sources, generated);
        } catch (IOException unreadable) {
            return null;
        }
    }

    /**
     * Écrit l'état — atomiquement (un fichier temporaire puis le
     * remplacement) : un build tué en pleine écriture ne laisse jamais un
     * état tronqué qui serait lu au suivant.
     */
    static void write(Path stateFile, String contextFingerprint,
                      List<Path> sourcesKotlin, List<Path> sourcesJava,
                      Path rootProject, List<String> generated)
            throws IOException {
        Files.createDirectories(stateFile.getParent());
        Path temporary = stateFile.resolveSibling(
                stateFile.getFileName() + ".part");
        try (DataOutputStream out = new DataOutputStream(
                Files.newOutputStream(temporary))) {
            out.writeUTF(MAGIC);
            out.writeInt(VERSION);
            out.writeUTF(contextFingerprint);
            Map<String, String> hashed = hashes(sourcesKotlin, sourcesJava,
                    rootProject);
            out.writeInt(hashed.size());
            for (Map.Entry<String, String> entry
                    : new TreeMap<>(hashed).entrySet()) {
                out.writeUTF(entry.getKey());
                out.writeUTF(entry.getValue());
            }
            List<String> sorted = new ArrayList<>(generated);
            sorted.sort(String::compareTo);
            out.writeInt(sorted.size());
            for (String relative : sorted) {
                out.writeUTF(relative);
            }
        }
        Files.move(temporary, stateFile,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    /** Les empreintes SHA-256 des sources (à la clé relative au projet). */
    private static Map<String, String> hashes(List<Path> sourcesKotlin,
                                              List<Path> sourcesJava,
                                              Path rootProject) throws IOException {
        Map<String, String> hashed = new LinkedHashMap<>();
        for (Path source : sourcesKotlin) {
            hashed.put(IncrementalState.sourceKey(rootProject,
                    source.toAbsolutePath()), fingerprint(source));
        }
        for (Path source : sourcesJava) {
            hashed.put(IncrementalState.sourceKey(rootProject,
                    source.toAbsolutePath()), fingerprint(source));
        }
        return hashed;
    }

    /** L'empreinte SHA-256 du CONTENU d'un fichier (absent : marqueur honnête). */
    private static String fingerprint(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return "absent";
        }
        byte[] content;
        try {
            content = Files.readAllBytes(file);
        } catch (IOException unreadable) {
            return "illisible";
        }
        return IncrementalState.hash(content);
    }

    /**
     * Le diff des sources depuis un état : modifiées ou nouvelles d'un côté,
     * disparues de l'autre. Les clés sont relatives au projet — le build
     * déplacé garde son état.
     */
    static Changes diff(State state, List<Path> sourcesKotlin,
                        List<Path> sourcesJava, Path rootProject)
            throws IOException {
        Map<String, String> current = hashes(sourcesKotlin, sourcesJava,
                rootProject);
        List<Path> modified = new ArrayList<>();
        for (Map.Entry<String, String> entry : current.entrySet()) {
            String before = state.sources().get(entry.getKey());
            if (before == null || !before.equals(entry.getValue())) {
                // Chemin ABSOLU : le frontal compare ces fichiers à ses
                // racines sources — la clé de l'état est relative
                // (portable), le diff résout au projet.
                modified.add(rootProject.resolve(Path.of(entry.getKey()))
                        .toAbsolutePath().normalize());
            }
        }
        List<Path> removed = new ArrayList<>();
        for (String key : state.sources().keySet()) {
            if (!current.containsKey(key)) {
                removed.add(rootProject.resolve(Path.of(key))
                        .toAbsolutePath().normalize());
            }
        }
        return new Changes(modified, removed);
    }

    // ---- Le contexte ---------------------------------------------------------

    /**
     * L'empreinte du CONTEXTE d'un passage KSP : tout ce qui, sans changer
     * une source, change le résultat — le classpath d'analyse (jars par leur
     * fichier de résolution, répertoires PROPRES par leur CONTENU, FRÈRES par
     * leur FICHIER D'ABI — chantier 3 : un frère reconstruit sans changer
     * d'ABI n'invalide plus le contexte), la bibliothèque de plate-forme,
     * les JARS DE PROCESSEURS (leur résolution fait foi : changer de version
     * de Room régénère), les options passées aux processeurs, et le FRONTAL
     * lui-même (ses jars : une mise à jour du composant ksp invalide).
     *
     * @param module         le nom du module.
     * @param classpathFile  le fichier de classpath Maven résolu du module.
     * @param processorsFile le fichier du chemin de processeurs résolu.
     * @param classesOwn     répertoires de classes PROPRES au module.
     * @param abisBrothers   les fichiers d'ABI des frères (chantier 3).
     * @param platform       la bibliothèque de plate-forme ({@code android.jar}).
     * @param options        les options passées aux processeurs.
     * @param runnerJars     les jars du frontal (classpath ou composant).
     * @param languageVersion la version du language analysée.
     * @return l'empreinte SHA-256 hexadécimale.
     */
    static String contextFingerprint(String module, Path classpathFile,
                                     Path processorsFile,
                                     List<Path> classesOwn,
                                     List<Path> abisBrothers,
                                     List<Path> platform,
                                     Map<String, String> options,
                                     List<Path> runnerJars,
                                     String languageVersion) {
        StringBuilder canonical = new StringBuilder(512);
        canonical.append("module ").append(module).append('\n');
        canonical.append("language ").append(languageVersion).append('\n');
        canonical.append("jars ").append(IncrementalState.fileFingerprint(
                classpathFile)).append('\n');
        canonical.append("processors ").append(IncrementalState.fileFingerprint(
                processorsFile)).append('\n');
        for (Path directory : classesOwn) {
            canonical.append("dir ").append(directory).append(' ')
                    .append(IncrementalState.directoryFingerprint(directory))
                    .append('\n');
        }
        for (Path abi : abisBrothers) {
            canonical.append("abi ").append(abi).append(' ')
                    .append(IncrementalState.fileFingerprint(abi)).append('\n');
        }
        for (Path jar : platform) {
            canonical.append("platform ").append(jar).append(' ')
                    .append(IncrementalState.fileFingerprint(jar)).append('\n');
        }
        for (Path jar : runnerJars) {
            canonical.append("runner ").append(jar).append(' ')
                    .append(IncrementalState.fileFingerprint(jar)).append('\n');
        }
        for (Map.Entry<String, String> option
                : new TreeMap<>(options).entrySet()) {
            canonical.append("option ").append(option.getKey()).append('=')
                    .append(option.getValue()).append('\n');
        }
        return IncrementalState.hash(canonical.toString());
    }

    // ---- Les générés --------------------------------------------------------

    /**
     * La liste triée des fichiers générés d'une racine — chemins RELATIFS à
     * la racine, séparateurs unifiés : la table de ce que le passage a
     * produit (les intacts RÉTABLIS par le frontal compris).
     */
    static List<String> walkGenerated(Path outputDir) throws IOException {
        if (!Files.isDirectory(outputDir)) {
            return List.of();
        }
        List<String> generated = new ArrayList<>();
        try (var walk = Files.walk(outputDir)) {
            walk.filter(Files::isRegularFile)
                    .forEach(file -> generated.add(relativeKey(outputDir, file)));
        }
        generated.sort(String::compareTo);
        return generated;
    }

    /** Supprime récursivement un répertoire (le repli part propre). */
    static void wipe(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException ignored) {
                            // Déjà mort : le vidage continue au mieux.
                        }
                    });
        } catch (IOException unreadable) {
            // Répertoire illisible : la génération complète n'en dépend pas.
        }
    }

    /** Le chemin relatif unifié (séparateurs {@code /}) d'un fichier à sa racine. */
    private static String relativeKey(Path root, Path file) {
        String relative = root.toAbsolutePath().normalize()
                .relativize(file.toAbsolutePath().normalize()).toString()
                .replace('\\', '/');
        return relative.isEmpty() ? file.getFileName().toString() : relative;
    }
}
