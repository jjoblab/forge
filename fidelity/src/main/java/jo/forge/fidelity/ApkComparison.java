package jo.forge.fidelity;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * L'outil de comparaison de deux APK (chantier 5) : celui de GRADLE (la
 * référence) et celui de FORGE. Cinq axes, chacun listant ses écarts — la
 * comparaison est SÉMANTIQUE là où les compilateurs diffèrent forcément
 * (bytecode ECJ contre javac : les CORPS de méthodes sont exclus, les
 * SIGNATURES seules comptent) et BYTE à byte là où le contenu doit être
 * identique (assets, ressources Java).
 *
 * <p>Axes :</p>
 * <ul>
 *   <li><b>classes</b> — la carte des classes dex (champs et méthodes,
 *       signatures) : manquantes, ajoutées, divergentes ;</li>
 *   <li><b>manifeste</b> — le dump {@code aapt2 dump xmltree} du manifeste
 *       fusionné, normalisé (l'ORDRE des attributs d'un dump est stable pour
 *       un même aapt2 ; les deux APK sont dumpés par le MÊME outil) ;</li>
 *   <li><b>ressources</b> — le dump {@code aapt2 dump resources} (la table
 *       arsc : noms, types, configurations, valeurs) et la LISTE des entrées
 *       {@code res/} (les binaires XML dépendent de la version d'aapt2, les
 *       noms non) ;</li>
 *   <li><b>contenus</b> — empreinte SHA-256 des entrées hors signatures,
 *       dex, arsc et {@code res/} : {@code assets/}, {@code kotlin/},
 *       {@code META-INF/services/}… ce qui doit être identique OCTET pour
 *       OCTET ;</li>
 *   <li><b>natif</b> — les bibliothèques {@code lib/<abi>/*.so}, présence et
 *       empreinte.</li>
 * </ul>
 *
 * <p>Les signatures d'APK ({@code META-INF/*.SF|*.RSA|*.EC}, {@code
 * MANIFEST.MF}) sont exclues : chaque côté signe avec SA clé de débogage,
 * c'est un écart PAR CONSTRUCTION, pas un défaut.</p>
 */
public final class ApkComparison {

    private ApkComparison() {
    }

    /** Un écart : l'axe et le détail lisible (une ligne, localisé si possible). */
    public record Deviation(String axis, String detail) {
    }

    /** Le résultat d'une comparaison : les écarts, par axe puis en liste. */
    public record Result(List<Deviation> deviations, int referenceClassCount,
                           int forgeClassCount) {

        /** Vrai quand AUCUN axe ne rapporte d'écart. */
        public boolean identical() {
            return deviations.isEmpty();
        }

        /** Les écarts d'un axe. */
        public List<Deviation> ofAxis(String axis) {
            return deviations.stream().filter(e -> e.axis().equals(axis)).toList();
        }
    }

    /**
     * Compare deux APK.
     *
     * @param apkReference l'APK construit par Gradle.
     * @param apkForge     l'APK construit par Forge.
     * @param aapt2        le binaire aapt2 qui dumpE manifeste et ressources.
     * @return les écarts (vide = IDENTIQUE).
     * @throws IOException si un APK est illisible.
     * @throws InterruptedException si un dump aapt2 est interrompu.
     */
    public static Result compare(Path apkReference, Path apkForge, Path aapt2)
            throws IOException, InterruptedException {
        List<Deviation> deviations = new ArrayList<>();

        // --- Axis classes : la carte sémantique des dex ---
        Map<String, DexAnalysis.DexClass> classesReference =
                DexAnalysis.classesOf(apkReference);
        Map<String, DexAnalysis.DexClass> classesForge = DexAnalysis.classesOf(apkForge);
        classComparison(classesReference, classesForge, deviations);

        // --- Entrées : la base des axes contenus / ressources / natif ---
        Map<String, String> referenceFingerprints = fingerprints(apkReference);
        Map<String, String> forgeFingerprints = fingerprints(apkForge);
        Set<String> entries = new TreeSet<>(referenceFingerprints.keySet());
        entries.addAll(forgeFingerprints.keySet());

        List<String> dumpReference = new ArrayList<>();
        List<String> dumpForge = new ArrayList<>();
        for (String entry : entries) {
            String reference = referenceFingerprints.get(entry);
            String forge = forgeFingerprints.get(entry);
            if (entry.startsWith("res/")) {
                // Noms seulement : le binaire XML dépend de la version d'aapt2,
                // la table arsc (dump) porte la sémantique.
                if (reference != null) {
                    dumpReference.add(entry);
                }
                if (forge != null) {
                    dumpForge.add(entry);
                }
                continue;
            }
            if (entry.startsWith("lib/")) {
                if (reference == null) {
                    deviations.add(new Deviation("natif", "bibliothèque absente de Forge : "
                            + entry));
                } else if (forge == null) {
                    deviations.add(new Deviation("natif", "bibliothèque absente de la"
                            + " référence : " + entry));
                } else if (!reference.equals(forge)) {
                    deviations.add(new Deviation("natif", "empreinte différente : " + entry));
                }
                continue;
            }
            if (reference == null) {
                deviations.add(new Deviation("contenus", "entrée absente de Forge : " + entry));
            } else if (forge == null) {
                deviations.add(new Deviation("contenus", "entrée absente de la référence : "
                        + entry));
            } else if (!reference.equals(forge)
                    && !entry.equals("AndroidManifest.xml")
                    && !entry.equals("resources.arsc")
                    && !entry.matches("classes\\d*\\.dex")) {
                deviations.add(new Deviation("contenus", "empreinte différente : " + entry));
            }
        }
        Set<String> dumpReferenceOnly = new TreeSet<>(dumpReference);
        dumpReferenceOnly.removeAll(dumpForge);
        Set<String> dumpForgeOnly = new TreeSet<>(dumpForge);
        dumpForgeOnly.removeAll(dumpReference);
        for (String name : dumpReferenceOnly) {
            deviations.add(new Deviation("ressources", "fichier res/ absent de Forge : " + name));
        }
        for (String name : dumpForgeOnly) {
            deviations.add(new Deviation("ressources", "fichier res/ absent de la référence : "
                    + name));
        }

        // --- Manifeste et table arsc : dumps du MÊME aapt2, comparés en texte ---
        if (aapt2 != null && Files.isExecutable(aapt2)) {
            compareDumps(deviations, "manifeste", aapt2, apkReference, apkForge,
                    "xmltree", "--file", "AndroidManifest.xml");
            compareDumps(deviations, "ressources", aapt2, apkReference, apkForge,
                    "resources");
        }
        deviations.sort(java.util.Comparator.comparing(Deviation::axis)
                .thenComparing(Deviation::detail));
        return new Result(deviations, classesReference.size(), classesForge.size());
    }

    /** Les écarts de la carte de classes : manquantes, ajoutées, divergentes. */
    private static void classComparison(Map<String, DexAnalysis.DexClass> reference,
                                           Map<String, DexAnalysis.DexClass> forge,
                                           List<Deviation> deviations) {
        Set<String> missing = new TreeSet<>(reference.keySet());
        missing.removeAll(forge.keySet());
        for (String type : missing) {
            deviations.add(new Deviation("classes", "classe absente de Forge : " + type));
        }
        Set<String> added = new TreeSet<>(forge.keySet());
        added.removeAll(reference.keySet());
        for (String type : added) {
            deviations.add(new Deviation("classes", "classe absente de la référence : " + type));
        }
        for (Map.Entry<String, DexAnalysis.DexClass> common : reference.entrySet()) {
            DexAnalysis.DexClass forgeClass = forge.get(common.getKey());
            if (forgeClass == null) {
                continue;
            }
            List<String> missingFields = new ArrayList<>(common.getValue().fields());
            missingFields.removeAll(forgeClass.fields());
            for (String field : missingFields) {
                deviations.add(new Deviation("classes", "champ manquant dans Forge : "
                        + common.getKey() + " · " + field));
            }
            List<String> addedFields = new ArrayList<>(forgeClass.fields());
            addedFields.removeAll(common.getValue().fields());
            for (String field : addedFields) {
                deviations.add(new Deviation("classes", "champ absent de la référence : "
                        + common.getKey() + " · " + field));
            }
            List<String> missingMethods = new ArrayList<>(common.getValue().methods());
            missingMethods.removeAll(forgeClass.methods());
            for (String method : missingMethods) {
                deviations.add(new Deviation("classes", "méthode manquante dans Forge : "
                        + common.getKey() + " · " + method));
            }
            List<String> addedMethods = new ArrayList<>(forgeClass.methods());
            addedMethods.removeAll(common.getValue().methods());
            for (String method : addedMethods) {
                deviations.add(new Deviation("classes", "méthode absente de la référence : "
                        + common.getKey() + " · " + method));
            }
        }
    }

    /**
     * Les empreintes SHA-256 des entrées d'un APK, HORS signatures v1 (chaque
     * côté signe avec sa clé de débogage — écart par construction).
     */
    private static Map<String, String> fingerprints(Path apk) throws IOException {
        Map<String, String> fingerprints = new LinkedHashMap<>();
        try (ZipFile zip = new ZipFile(apk.toFile())) {
            for (ZipEntry entry : zip.stream().toList()) {
                String name = entry.getName();
                if (name.startsWith("META-INF/")
                        && (name.endsWith(".SF") || name.endsWith(".RSA")
                        || name.endsWith(".EC") || name.equals("META-INF/MANIFEST.MF"))) {
                    continue;
                }
                fingerprints.put(name, fingerprint(zip.getInputStream(entry)));
            }
        }
        return fingerprints;
    }

    /** Compare le dump aapt2 (normalisé : lignes triées) des deux APK. */
    private static void compareDumps(List<Deviation> deviations, String axis, Path aapt2,
                                      Path apkReference, Path apkForge,
                                      String... subcommand)
            throws IOException, InterruptedException {
        List<String> referenceLines = dump(aapt2, apkReference, subcommand);
        List<String> forgeLines = dump(aapt2, apkForge, subcommand);
        Set<String> reference = new TreeSet<>(referenceLines);
        Set<String> forge = new TreeSet<>(forgeLines);
        Set<String> referenceOnly = new TreeSet<>(reference);
        referenceOnly.removeAll(forge);
        Set<String> forgeOnly = new TreeSet<>(forge);
        forgeOnly.removeAll(reference);
        for (String line : referenceOnly) {
            deviations.add(new Deviation(axis, "absent de Forge : " + line));
        }
        for (String line : forgeOnly) {
            deviations.add(new Deviation(axis, "absent de la référence : " + line));
        }
    }

    /** Le dump aapt2 d'un APK, lignes nettoyées (espaces multiples). */
    private static List<String> dump(Path aapt2, Path apk, String... subcommand)
            throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(aapt2.toString());
        command.add("dump");
        command.addAll(List.of(subcommand));
        command.add(apk.toString());
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(false);
        Process process = builder.start();
        List<String> lines = new ArrayList<>();
        try (var reading = new java.io.BufferedReader(
                new java.io.InputStreamReader(process.getInputStream(),
                        StandardCharsets.UTF_8))) {
            String line;
            while ((line = reading.readLine()) != null) {
                String cleaned = line.strip().replaceAll("\\s+", " ");
                if (!cleaned.isEmpty()) {
                    lines.add(cleaned);
                }
            }
        }
        if (process.waitFor() != 0) {
            throw new IOException("aapt2 dump " + String.join(" ", subcommand)
                    + " a échoué (code " + process.exitValue() + ") sur " + apk);
        }
        return lines;
    }

    /** SHA-256 d'un flux (hexadécimal). */
    private static String fingerprint(InputStream stream) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = stream.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IOException("SHA-256 indisponible", impossible);
        }
    }

    /** Les axes de la comparaison, pour les rapports. */
    public static List<String> axes() {
        return List.of("classes", "manifeste", "ressources", "contenus", "natif");
    }
}
