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
 *       ({@link AnalyseBytecode.Analyse} — empreinte d'ABI, types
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
final class EtatIncremental {

    /** La magie du fichier d'état. */
    private static final String MAGIE = "FJIC";

    /** La version du format (toute rupture invalide l'état, sans bruit). */
    private static final int VERSION = 1;

    /**
     * Ce que l'état sait d'un fichier source : son empreinte, ses classes
     * produites, et les classes du module qu'il QUALIFIE dans son texte
     * ({@code Constante.MAX} — le piège des constantes de compilation : ECJ
     * les inline, le bytecode de l'appelant n'en garde AUCUNE trace, la
     * fermeture conservatrice passe par le TEXTE).
     */
    record SourceEtat(String empreinte, List<String> classes,
                      List<String> qualifiees) {

        /** L'état historique sans qualifications (jamais lu : compat). */
        SourceEtat(String empreinte, List<String> classes) {
            this(empreinte, classes, List.of());
        }
    }

    private final Map<String, SourceEtat> sources;
    private final Map<String, AnalyseBytecode.Analyse> analyses;
    private final String empreinteContexte;

    private EtatIncremental(Map<String, SourceEtat> sources,
                            Map<String, AnalyseBytecode.Analyse> analyses,
                            String empreinteContexte) {
        this.sources = sources;
        this.analyses = analyses;
        this.empreinteContexte = empreinteContexte;
    }

    /** Un état vide du contexte donné (le point de départ d'un premier build). */
    static EtatIncremental vide(String empreinteContexte) {
        return new EtatIncremental(new LinkedHashMap<>(),
                new LinkedHashMap<>(), empreinteContexte);
    }

    /**
     * Un état assemblé de ses tables (le planificateur reconstruit l'état du
     * build suivant : analyses fraîches des recompilées, analyses conservées
     * des intactes).
     */
    static EtatIncremental deTables(Map<String, SourceEtat> sources,
                                    Map<String, AnalyseBytecode.Analyse> analyses,
                                    String empreinteContexte) {
        return new EtatIncremental(new LinkedHashMap<>(sources),
                new LinkedHashMap<>(analyses), empreinteContexte);
    }

    /** Les sources connues (chemin relatif → état). */
    Map<String, SourceEtat> sources() {
        return sources;
    }

    /** Les analyses de classes (nom interne → analyse). */
    Map<String, AnalyseBytecode.Analyse> analyses() {
        return analyses;
    }

    /** L'empreinte du contexte enregistrée. */
    String empreinteContexte() {
        return empreinteContexte;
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
    static EtatIncremental charger(Path fichier) {
        if (!Files.isRegularFile(fichier)) {
            return null;
        }
        try (DataInputStream entree = new DataInputStream(
                Files.newInputStream(fichier))) {
            if (!MAGIE.equals(entree.readUTF()) || entree.readInt() != VERSION) {
                return null;
            }
            String empreinteContexte = entree.readUTF();
            int nombreSources = entree.readInt();
            Map<String, SourceEtat> sources = new LinkedHashMap<>();
            for (int i = 0; i < nombreSources; i++) {
                String chemin = entree.readUTF();
                String empreinte = entree.readUTF();
                int nombreClasses = entree.readInt();
                List<String> classes = new ArrayList<>(nombreClasses);
                for (int c = 0; c < nombreClasses; c++) {
                    classes.add(entree.readUTF());
                }
                int nombreQualifiees = entree.readInt();
                List<String> qualifiees = new ArrayList<>(nombreQualifiees);
                for (int q = 0; q < nombreQualifiees; q++) {
                    qualifiees.add(entree.readUTF());
                }
                sources.put(chemin, new SourceEtat(empreinte, classes,
                        qualifiees));
            }
            int nombreAnalyses = entree.readInt();
            Map<String, AnalyseBytecode.Analyse> analyses = new LinkedHashMap<>();
            for (int i = 0; i < nombreAnalyses; i++) {
                String classe = entree.readUTF();
                String superclasse = entree.readUTF();
                boolean constantes = entree.readBoolean();
                String abi = entree.readUTF();
                String empreinteConstantes = entree.readUTF();
                int nombreReferences = entree.readInt();
                List<String> references = new ArrayList<>(nombreReferences);
                for (int r = 0; r < nombreReferences; r++) {
                    references.add(entree.readUTF());
                }
                analyses.put(classe, new AnalyseBytecode.Analyse(classe,
                        superclasse, new java.util.TreeSet<>(references),
                        constantes, abi, empreinteConstantes, ""));
            }
            return new EtatIncremental(sources, analyses, empreinteContexte);
        } catch (IOException illisible) {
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
    void ecrire(Path fichier) throws IOException {
        Files.createDirectories(fichier.getParent());
        Path temporaire = fichier.resolveSibling(
                fichier.getFileName() + ".part");
        try (DataOutputStream sortie = new DataOutputStream(
                Files.newOutputStream(temporaire))) {
            sortie.writeUTF(MAGIE);
            sortie.writeInt(VERSION);
            sortie.writeUTF(empreinteContexte);
            sortie.writeInt(sources.size());
            for (Map.Entry<String, SourceEtat> entree
                    : new TreeMap<>(sources).entrySet()) {
                sortie.writeUTF(entree.getKey());
                sortie.writeUTF(entree.getValue().empreinte());
                sortie.writeInt(entree.getValue().classes().size());
                for (String classe : entree.getValue().classes()) {
                    sortie.writeUTF(classe);
                }
                List<String> qualifiees = entree.getValue().qualifiees();
                sortie.writeInt(qualifiees == null ? 0 : qualifiees.size());
                if (qualifiees != null) {
                    for (String qualifiee : qualifiees) {
                        sortie.writeUTF(qualifiee);
                    }
                }
            }
            sortie.writeInt(analyses.size());
            for (Map.Entry<String, AnalyseBytecode.Analyse> entree
                    : new TreeMap<>(analyses).entrySet()) {
                AnalyseBytecode.Analyse analyse = entree.getValue();
                sortie.writeUTF(entree.getKey());
                sortie.writeUTF(analyse.superclasse());
                sortie.writeBoolean(analyse.constantesDefinies());
                sortie.writeUTF(analyse.empreinteAbi());
                sortie.writeUTF(analyse.empreinteConstantes());
                sortie.writeInt(analyse.typesReferences().size());
                for (String reference : analyse.typesReferences()) {
                    sortie.writeUTF(reference);
                }
            }
        }
        Files.move(temporaire, fichier,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    // ---- Le contexte ---------------------------------------------------------

    /**
     * L'empreinte du CONTEXTE d'une compilation : niveau Java, plate-forme,
     * classpath (jars par leur fichier de résolution, répertoires des frères
     * par leur CONTENU — un frère reconstruit change le contexte, la
     * recompilation est complète : c'est le chantier 3, par l'ABI des frères,
     * qui affinera).
     *
     * @param release      le niveau Java cible.
     * @param classpathJars les jars du classpath (le fichier de résolution
     *                     fait foi : coordonnées et sommes).
     * @param classpathDirs les répertoires du classpath (classes des frères).
     * @param plateforme   la bibliothèque de plate-forme.
     * @return l'empreinte SHA-256 hexadécimale.
     */
    static String empreinteContexte(int release, Path classpathJars,
                                    List<Path> classpathDirs,
                                    List<Path> plateforme) {
        StringBuilder canonique = new StringBuilder(512);
        canonique.append("release ").append(release).append('\n');
        canonique.append("jars ").append(empreinteFichier(classpathJars))
                .append('\n');
        for (Path repertoire : classpathDirs) {
            canonique.append("dir ").append(repertoire).append(' ')
                    .append(empreinteRepertoire(repertoire)).append('\n');
        }
        for (Path jar : plateforme) {
            canonique.append("platform ").append(jar).append(' ')
                    .append(empreinteFichier(jar)).append('\n');
        }
        return hacher(canonique.toString());
    }

    /** L'empreinte rapide d'un fichier (chemin, taille, date — pas son contenu). */
    private static String empreinteFichier(Path fichier) {
        try {
            if (!Files.isRegularFile(fichier)) {
                return "absent";
            }
            return Files.size(fichier) + "@"
                    + Files.getLastModifiedTime(fichier).toMillis();
        } catch (IOException illisible) {
            return "illisible";
        }
    }

    /**
     * L'empreinte d'un répertoire de classes : la liste triée de ses
     * {@code .class} avec taille et date — un frère reconstruit y change
     * TOUT (ses fichiers sont réécrits), un frère intact n'y bouge rien.
     */
    private static String empreinteRepertoire(Path repertoire) {
        if (!Files.isDirectory(repertoire)) {
            return "absent";
        }
        StringBuilder contenu = new StringBuilder(256);
        try (var parcours = Files.walk(repertoire)) {
            parcours.filter(Files::isRegularFile)
                    .filter(f -> f.getFileName().toString().endsWith(".class"))
                    .sorted()
                    .forEach(f -> {
                        try {
                            contenu.append(repertoire.relativize(f)).append(':')
                                    .append(Files.size(f)).append('@')
                                    .append(Files.getLastModifiedTime(f)
                                            .toMillis()).append(';');
                        } catch (IOException ignored) {
                            // Un fichier disparu pendant le parcours : la
                            // liste suivante le dira.
                        }
                    });
        } catch (IOException illisible) {
            return "illisible";
        }
        return hacher(contenu.toString());
    }

    /** L'empreinte SHA-256 d'un texte. */
    static String hacher(String canonique) {
        try {
            MessageDigest condensat = MessageDigest.getInstance("SHA-256");
            byte[] somme = condensat.digest(
                    canonique.getBytes(StandardCharsets.UTF_8));
            StringBuilder hexa = new StringBuilder(64);
            for (byte octet : somme) {
                hexa.append(Character.forDigit((octet >> 4) & 0xf, 16))
                        .append(Character.forDigit(octet & 0xf, 16));
            }
            return hexa.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 indisponible", impossible);
        }
    }

    /** L'empreinte SHA-256 d'un contenu binaire. */
    static String hacher(byte[] contenu) {
        try {
            MessageDigest condensat = MessageDigest.getInstance("SHA-256");
            byte[] somme = condensat.digest(contenu);
            StringBuilder hexa = new StringBuilder(64);
            for (byte octet : somme) {
                hexa.append(Character.forDigit((octet >> 4) & 0xf, 16))
                        .append(Character.forDigit(octet & 0xf, 16));
            }
            return hexa.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 indisponible", impossible);
        }
    }

    /** Le chemin relatif unifié (séparateurs {@code /}) d'une source au projet. */
    static String cleSource(Path projet, Path source) {
        String relatif = projet.relativize(
                source.toAbsolutePath().normalize()).toString()
                .replace('\\', '/');
        return relatif.isEmpty() ? source.getFileName().toString() : relatif;
    }
}
