package jo.forge.engine.pipeline.java;

import jo.forge.engine.pipeline.ProjectLayout;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * L'empreinte d'ABI d'un MODULE (chantier 3 de la feuille de route) : ce que
 * les CONSOMMATEURS voient de ses classes — le pacte de l'évitement de
 * compilation entre modules.
 *
 * <p><b>Le principe</b> : si {@code core} change un corps de méthode, l'ABI
 * de {@code core} ne change pas, et ses consommateurs n'ont PAS à être
 * recompilés (il suffit de redexer et de repackager). L'empreinte combine,
 * pour chaque {@code .class} du module (les répertoires java ET kotlin — le
 * jar n'y voit qu'un module) :</p>
 * <ul>
 *   <li>l'empreinte d'ABI de la classe ({@link BytecodeAnalysis} : signatures
 *       publiques et protégées, génériques, exceptions déclarées,
 *       annotations AVEC leurs valeurs — visibles à la compilation) ;</li>
 *   <li>l'empreinte de ses CONSTANTES de compilation (les valeurs des
 *       {@code static final} — ECJ et kotlinc les inline chez les
 *       appelants) ;</li>
 *   <li>pour une classe KOTLIN : ses métadonnées {@code @kotlin.Metadata}
 *       (rendues entières par les valeurs d'annotation) et le CORPS de ses
 *       méthodes publiques — les fonctions {@code inline} y recopient leur
 *       corps chez l'appelant.</li>
 * </ul>
 *
 * <p><b>Le fichier ne change QUE si l'ABI change</b> :
 * {@link #writeIfChanged} compare avant d'écrire — la DATE du fichier est
 * l'entrée des oracles d'up-to-date des consommateurs et de leurs états
 * incrémentaux (chantier 2) : stable quand l'ABI est stable, les
 * consommateurs restent À JOUR d'un corps de méthode touché chez le frère.
 * Le dex et l'empaquetage restent liés aux classes RÉELLES (la feuille de
 * route le demande : le pacte ne porte que la compilation).</p>
 */
public final class ModuleAbi {

    private ModuleAbi() {
        // Une méthode de calcul, pas d'état.
    }

    /**
     * L'empreinte d'ABI d'un module : la combinaison triée des empreintes
     * de ses classes — un module sans classes a une empreinte (le monde
     * vide), un fichier illisible échoue FRANCHEMENT (une empreinte fausse
     * épargnerait à tort les consommateurs).
     *
     * @param classesDirs les répertoires de classes du module (java et
     *                    kotlin — les deux font le module).
     * @return l'empreinte SHA-256 hexadécimale.
     * @throws IOException si un fichier de classe est illisible.
     */
    public static String fingerprint(List<Path> classesDirs) throws IOException {
        Map<String, String> perClass = new TreeMap<>();
        for (Path dir : classesDirs) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(dir)) {
                for (Path file : walk.filter(Files::isRegularFile)
                        .filter(f -> f.getFileName().toString()
                                .endsWith(".class")).toList()) {
                    BytecodeAnalysis.Analysis analysis = BytecodeAnalysis
                            .read(file);
                    // Le NOM INTERNE de la classe fait la clé (pas le chemin
                    // du fichier) : une classe déplacée au sein du module
                    // sans changer de paquet ne change pas l'ABI du module.
                    perClass.put(analysis.className(),
                            analysis.abiFingerprint() + '/'
                                    + analysis.constantsFingerprint());
                }
            }
        }
        StringBuilder canonical = new StringBuilder(256);
        for (Map.Entry<String, String> entry : perClass.entrySet()) {
            canonical.append(entry.getKey()).append(' ')
                    .append(entry.getValue()).append('\n');
        }
        return IncrementalState.hash(canonical.toString());
    }

    /**
     * Écrit l'empreinte du module dans son fichier — SI ELLE CHANGE
     * SEULEMENT : la date du fichier est l'entrée des consommateurs, la
     * réécrire à l'identique les réveillerait pour rien (le geste qui
     * défait le chantier). L'écriture est ATOMIQUE (un fichier temporaire
     * puis le remplacement) : un build tué en pleine écriture ne laisse
     * jamais une empreinte tronquée.
     *
     * @param abiFile     le fichier d'empreinte du module.
     * @param classesDirs les répertoires de classes du module.
     * @throws IOException si la lecture ou l'écriture échoue.
     */
    public static void writeIfChanged(Path abiFile, List<Path> classesDirs)
            throws IOException {
        String fingerprint = fingerprint(classesDirs);
        if (Files.isRegularFile(abiFile)) {
            String before = Files.readString(abiFile).trim();
            if (before.equals(fingerprint)) {
                // L'ABI n'a pas bougé : le fichier non plus (sa date est
                // l'entrée des consommateurs).
                return;
            }
        }
        Files.createDirectories(abiFile.getParent());
        Path temporary = abiFile.resolveSibling(
                abiFile.getFileName() + ".part");
        Files.writeString(temporary, fingerprint + "\n");
        Files.move(temporary, abiFile,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    /**
     * Les fichiers d'ABI d'une liste de modules frères — ce que les
     * consommateurs hashent à la place des répertoires de classes (le
     * pacte du chantier 3).
     *
     * @param layout la disposition du projet (le chemin du fichier d'ABI).
     * @param brothers les noms des modules frères.
     * @return les fichiers d'ABI, dans l'ordre des frères.
     */
    public static List<Path> filesOf(ProjectLayout layout, List<String> brothers) {
        List<Path> files = new ArrayList<>();
        for (String brother : brothers) {
            Path file = layout.moduleAbiFile(brother);
            if (!files.contains(file)) {
                files.add(file);
            }
        }
        return files;
    }
}
