package jo.forge.engine.pipeline.java;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * L'ÉTAT de la compilation incrémentale Java (chantier 2 de la feuille de
 * route) : ce que le build précédent savait de ses sources et de ses
 * classes, sérialisé dans {@code .forge/state/<module>/java-incr.bin}.
 *
 * <p><b>Trois tables</b> :</p>
 * <ul>
 *   <li><b>par SOURCE</b> (chemin relatif au projet, séparateurs unifiés) :
 *       l'empreinte SHA-256 du contenu et les classes produites — classes
 *       internes et anonymes comprises (c'est la liste de SUPPRESSION : un
 *       fichier modifié y perd ses classes orphelines) ;</li>
 *   <li><b>par CLASSE produite</b> (nom interne) : l'analyse de bytecode
 *       ({@link BytecodeAnalysis.Analyse} — empreinte d'ABI, types
 *       référencés, constantes de compilation) ;</li>
 *   <li><b>le CONTEXTE</b> : l'empreinte de ce qui entoure les sources —
 *       niveau Java, entrées du classpath (jars par leur résolution,
 *       répertoires des frères par le contenu), plate-forme. Un contexte
 *       changé invalide l'état : la recompilation est COMPLÈTE, la raison
 *       est dite (règle de la feuille de route).</li>
 * </ul>
 *
 * <p><b>Format binaire versionné</b> : magie {@code FJIC}, version 1 — un
 * état illisible, d'une autre version ou tronqué rend {@code null} : le
 * build repart en compilation complète, jamais en résultats faux. Les
 * références de types sont sérialisées en SOUS-FORME de paquet (les
 * {@code java/lang/String} du pool) : rien à désérialiser de plus.</p>
 */
final class IncrementalState {

    /** La magie du fichier d'état. */
    private static final String MAGIC = "FJIC";

    /** La version du format (toute rupture invalide l'état, sans bruit). */
    private static final int VERSION = 1;

    /**
     * Ce que l'état sait d'un fichier source : son empreinte, ses classes
     * produites, et les classes du module qu'il QUALIFIE dans son texte
     * ({@code Constante.MAX} — le piège des constantes de compilation : ECJ
     * les inline, le bytecode de l'appelant n'en garde AUCUNE trace, la
     * fermeture conservatrice passe par le TEXTE).
     */
    record SourceState(String fingerprint, List<String> classes,
                      List<String> qualified) {

        /** L'état historique sans qualifications (jamais lu : compat). */
        SourceState(String fingerprint, List<String> classes) {
            this(fingerprint, classes, List.of());
        }
    }

    private final Map<String, SourceState> sources;
    private final Map<String, BytecodeAnalysis.Analysis> analyses;
    private final String contextFingerprint;

    private IncrementalState(Map<String, SourceState> sources,
                            Map<String, BytecodeAnalysis.Analysis> analyses,
                            String contextFingerprint) {
        this.sources = sources;
        this.analyses = analyses;
        this.contextFingerprint = contextFingerprint;
    }

    /** Un état vide du contexte donné (le point de départ d'un premier build). */
    static IncrementalState vide(String contextFingerprint) {
        return new IncrementalState(new LinkedHashMap<>(),
                new LinkedHashMap<>(), contextFingerprint);
    }

    /**
     * Un état assemblé de ses tables (le planificateur reconstruit l'état du
     * build suivant : analyses fraîches des recompilées, analyses conservées
     * des intactes).
     */
    static IncrementalState fromTables(Map<String, SourceState> sources,
                                    Map<String, BytecodeAnalysis.Analysis> analyses,
                                    String contextFingerprint) {
        return new IncrementalState(new LinkedHashMap<>(sources),
                new LinkedHashMap<>(analyses), contextFingerprint);
    }

    /** Les sources connues (chemin relatif → état). */
    Map<String, SourceState> sources() {
        return sources;
    }

    /** Les analyses de classes (nom interne → analyse). */
    Map<String, BytecodeAnalysis.Analysis> analyses() {
        return analyses;
    }

    /** L'empreinte du contexte enregistrée. */
    String contextFingerprint() {
        return contextFingerprint;
    }

    // ---- Le chargement et l'écriture ----------------------------------------

    /**
     * Charge l'état d'un fichier — silencieusement {@code null} s'il est
     * absent, d'une autre version ou corrompu : la compilation complète
     * suivante, DITE en information, est la réponse honnête (la règle du
     * chantier 2 : l'incrémental donne des résultats FAUX s'il est mal
     * fait — un doute vaut une recompilation).
     *
     * @param fichier {@code .forge/state/<module>/java-incr.bin}.
     * @return l'état, ou {@code null}.
     */
    static IncrementalState load(Path file) {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(
                Files.newInputStream(file))) {
            if (!MAGIC.equals(in.readUTF()) || in.readInt() != VERSION) {
                return null;
            }
            String contextFingerprint = in.readUTF();
            int nombreSources = in.readInt();
            Map<String, SourceState> sources = new LinkedHashMap<>();
            for (int i = 0; i < nombreSources; i++) {
                String path = in.readUTF();
                String fingerprint = in.readUTF();
                int nombreClasses = in.readInt();
                List<String> classes = new ArrayList<>(nombreClasses);
                for (int c = 0; c < nombreClasses; c++) {
                    classes.add(in.readUTF());
                }
                int nombreQualifiees = in.readInt();
                List<String> qualified = new ArrayList<>(nombreQualifiees);
                for (int q = 0; q < nombreQualifiees; q++) {
                    qualified.add(in.readUTF());
                }
                sources.put(path, new SourceState(fingerprint, classes,
                        qualified));
            }
            int nombreAnalyses = in.readInt();
            Map<String, BytecodeAnalysis.Analysis> analyses = new LinkedHashMap<>();
            for (int i = 0; i < nombreAnalyses; i++) {
                String className = in.readUTF();
                String superclassName = in.readUTF();
                boolean constants = in.readBoolean();
                String abi = in.readUTF();
                String constantsFingerprint = in.readUTF();
                int nombreReferences = in.readInt();
                List<String> references = new ArrayList<>(nombreReferences);
                for (int r = 0; r < nombreReferences; r++) {
                    references.add(in.readUTF());
                }
                analyses.put(className, new BytecodeAnalysis.Analysis(className,
                        superclassName, new java.util.TreeSet<>(references),
                        constants, abi, constantsFingerprint, ""));
            }
            return new IncrementalState(sources, analyses, contextFingerprint);
        } catch (IOException unreadable) {
            return null;
        }
    }

    /**
     * Écrit l'état — ATOMIQUEMENT (un fichier temporaire puis le remplacement)
     * : un build tué en pleine écriture ne laisse jamais un état tronqué qui
     * serait lu au suivant (il serait rejeté par la magie, mais l'atomicité
     * ne coûte rien).
     *
     * @param fichier la destination.
     * @throws IOException si l'écriture échoue.
     */
    void write(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporaire = file.resolveSibling(
                file.getFileName() + ".part");
        try (DataOutputStream out = new DataOutputStream(
                Files.newOutputStream(temporaire))) {
            out.writeUTF(MAGIC);
            out.writeInt(VERSION);
            out.writeUTF(contextFingerprint);
            out.writeInt(sources.size());
            for (Map.Entry<String, SourceState> in
                    : new TreeMap<>(sources).entrySet()) {
                out.writeUTF(in.getKey());
                out.writeUTF(in.getValue().fingerprint());
                out.writeInt(in.getValue().classes().size());
                for (String className : in.getValue().classes()) {
                    out.writeUTF(className);
                }
                List<String> qualified = in.getValue().qualified();
                out.writeInt(qualified == null ? 0 : qualified.size());
                if (qualified != null) {
                    for (String qualifiee : qualified) {
                        out.writeUTF(qualifiee);
                    }
                }
            }
            out.writeInt(analyses.size());
            for (Map.Entry<String, BytecodeAnalysis.Analysis> in
                    : new TreeMap<>(analyses).entrySet()) {
                BytecodeAnalysis.Analysis analysis = in.getValue();
                out.writeUTF(in.getKey());
                out.writeUTF(analysis.superclassName());
                out.writeBoolean(analysis.definesConstants());
                out.writeUTF(analysis.abiFingerprint());
                out.writeUTF(analysis.constantsFingerprint());
                out.writeInt(analysis.typesReferences().size());
                for (String reference : analysis.typesReferences()) {
                    out.writeUTF(reference);
                }
            }
        }
        Files.move(temporaire, file,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    // ---- Le contexte ---------------------------------------------------------

    /**
     * L'empreinte du CONTEXTE d'une compilation : niveau Java, plate-forme,
     * classpath — les jars par leur fichier de résolution, les répertoires
     * PROPRES du module par leur CONTENU (le Kotlin fraîchement compilé y
     * rejoint le Java), et les FRÈRES par leur FICHIER D'ABI (chantier 3 :
     * un frère reconstruit sans changer d'ABI n'invalide plus le contexte —
     * c'est lui qui épargne les consommateurs ; un fichier d'ABI absent vaut
     * son empreinte de fichier, la règle « absent » reste honnête).
     *
     * @param release      le niveau Java cible.
     * @param classpathJars les jars du classpath (le fichier de résolution
     *                     fait foi : coordonnées et sommes).
     * @param classesOwn   les répertoires de classes PROPRES au module.
     * @param abisBrothers les fichiers d'ABI des frères (chantier 3).
     * @param plateforme   la bibliothèque de plate-forme.
     * @return l'empreinte SHA-256 hexadécimale.
     */
    static String contextFingerprint(int release, Path classpathJars,
                                    List<Path> classesOwn,
                                    List<Path> abisBrothers,
                                    List<Path> plateforme) {
        StringBuilder canonical = new StringBuilder(512);
        canonical.append("release ").append(release).append('\n');
        canonical.append("jars ").append(fileFingerprint(classpathJars))
                .append('\n');
        for (Path directory : classesOwn) {
            canonical.append("dir ").append(directory).append(' ')
                    .append(directoryFingerprint(directory)).append('\n');
        }
        for (Path abi : abisBrothers) {
            canonical.append("abi ").append(abi).append(' ')
                    .append(fileFingerprint(abi)).append('\n');
        }
        for (Path jar : plateforme) {
            canonical.append("platform ").append(jar).append(' ')
                    .append(fileFingerprint(jar)).append('\n');
        }
        return hash(canonical.toString());
    }

    /** L'empreinte rapide d'un fichier (chemin, taille, date — pas son contenu). */
    static String fileFingerprint(Path file) {
        if (file == null) {
            return "sans";
        }
        try {
            if (!Files.isRegularFile(file)) {
                return "absent";
            }
            return Files.size(file) + "@"
                    + Files.getLastModifiedTime(file).toMillis();
        } catch (IOException unreadable) {
            return "illisible";
        }
    }

    /**
     * L'empreinte d'un répertoire de classes : la liste triée de ses
     * {@code .class} avec taille et date — un frère reconstruit y change
     * TOUT (ses fichiers sont réécrits), un frère intact n'y bouge rien.
     */
    static String directoryFingerprint(Path directory) {
        if (directory == null || !Files.isDirectory(directory)) {
            return "absent";
        }
        StringBuilder content = new StringBuilder(256);
        try (var walk = Files.walk(directory)) {
            walk.filter(Files::isRegularFile)
                    .filter(f -> f.getFileName().toString().endsWith(".class"))
                    .sorted()
                    .forEach(f -> {
                        try {
                            content.append(directory.relativize(f)).append(':')
                                    .append(Files.size(f)).append('@')
                                    .append(Files.getLastModifiedTime(f)
                                            .toMillis()).append(';');
                        } catch (IOException ignored) {
                            // Un fichier disparu pendant le parcours : la
                            // liste suivante le dira.
                        }
                    });
        } catch (IOException unreadable) {
            return "illisible";
        }
        return hash(content.toString());
    }

    /** L'empreinte SHA-256 d'un texte. */
    static String hash(String canonical) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] sum = digest.digest(
                    canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : sum) {
                hex.append(Character.forDigit((b >> 4) & 0xf, 16))
                        .append(Character.forDigit(b & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 indisponible", impossible);
        }
    }

    /** L'empreinte SHA-256 d'un contenu binaire. */
    static String hash(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] sum = digest.digest(content);
            StringBuilder hex = new StringBuilder(64);
            for (byte b : sum) {
                hex.append(Character.forDigit((b >> 4) & 0xf, 16))
                        .append(Character.forDigit(b & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 indisponible", impossible);
        }
    }

    /** Le chemin relatif unifié (séparateurs {@code /}) d'une source au projet. */
    static String sourceKey(Path project, Path source) {
        String relatif = project.relativize(
                source.toAbsolutePath().normalize()).toString()
                .replace('\\', '/');
        return relatif.isEmpty() ? source.getFileName().toString() : relatif;
    }
}
