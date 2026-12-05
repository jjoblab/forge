package jo.forge.fidelite;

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
public final class CompareApk {

    private CompareApk() {
    }

    /** Un écart : l'axe et le détail lisible (une ligne, localisé si possible). */
    public record Ecart(String axe, String detail) {
    }

    /** Le résultat d'une comparaison : les écarts, par axe puis en liste. */
    public record Resultat(List<Ecart> ecarts, int nbClassesReference,
                           int nbClassesForge) {

        /** Vrai quand AUCUN axe ne rapporte d'écart. */
        public boolean identique() {
            return ecarts.isEmpty();
        }

        /** Les écarts d'un axe. */
        public List<Ecart> deAxe(String axe) {
            return ecarts.stream().filter(e -> e.axe().equals(axe)).toList();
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
    public static Resultat comparer(Path apkReference, Path apkForge, Path aapt2)
            throws IOException, InterruptedException {
        List<Ecart> ecarts = new ArrayList<>();

        // --- Axis classes : la carte sémantique des dex ---
        Map<String, DexAnalyse.ClasseDex> classesReference =
                DexAnalyse.classesDe(apkReference);
        Map<String, DexAnalyse.ClasseDex> classesForge = DexAnalyse.classesDe(apkForge);
        comparaisonClasses(classesReference, classesForge, ecarts);

        // --- Entrées : la base des axes contenus / ressources / natif ---
        Map<String, String> empreintesReference = empreintes(apkReference);
        Map<String, String> empreintesForge = empreintes(apkForge);
        Set<String> entrees = new TreeSet<>(empreintesReference.keySet());
        entrees.addAll(empreintesForge.keySet());

        List<String> resReference = new ArrayList<>();
        List<String> resForge = new ArrayList<>();
        for (String entree : entrees) {
            String reference = empreintesReference.get(entree);
            String forge = empreintesForge.get(entree);
            if (entree.startsWith("res/")) {
                // Noms seulement : le binaire XML dépend de la version d'aapt2,
                // la table arsc (dump) porte la sémantique.
                if (reference != null) {
                    resReference.add(entree);
                }
                if (forge != null) {
                    resForge.add(entree);
                }
                continue;
            }
            if (entree.startsWith("lib/")) {
                if (reference == null) {
                    ecarts.add(new Ecart("natif", "bibliothèque absente de Forge : "
                            + entree));
                } else if (forge == null) {
                    ecarts.add(new Ecart("natif", "bibliothèque absente de la"
                            + " référence : " + entree));
                } else if (!reference.equals(forge)) {
                    ecarts.add(new Ecart("natif", "empreinte différente : " + entree));
                }
                continue;
            }
            if (reference == null) {
                ecarts.add(new Ecart("contenus", "entrée absente de Forge : " + entree));
            } else if (forge == null) {
                ecarts.add(new Ecart("contenus", "entrée absente de la référence : "
                        + entree));
            } else if (!reference.equals(forge)
                    && !entree.equals("AndroidManifest.xml")
                    && !entree.equals("resources.arsc")
                    && !entree.matches("classes\\d*\\.dex")) {
                ecarts.add(new Ecart("contenus", "empreinte différente : " + entree));
            }
        }
        Set<String> resSeulementReference = new TreeSet<>(resReference);
        resSeulementReference.removeAll(resForge);
        Set<String> resSeulementForge = new TreeSet<>(resForge);
        resSeulementForge.removeAll(resReference);
        for (String nom : resSeulementReference) {
            ecarts.add(new Ecart("ressources", "fichier res/ absent de Forge : " + nom));
        }
        for (String nom : resSeulementForge) {
            ecarts.add(new Ecart("ressources", "fichier res/ absent de la référence : "
                    + nom));
        }

        // --- Manifeste et table arsc : dumps du MÊME aapt2, comparés en texte ---
        if (aapt2 != null && Files.isExecutable(aapt2)) {
            comparerDumps(ecarts, "manifeste", aapt2, apkReference, apkForge,
                    "xmltree", "--file", "AndroidManifest.xml");
            comparerDumps(ecarts, "ressources", aapt2, apkReference, apkForge,
                    "resources");
        }
        ecarts.sort(java.util.Comparator.comparing(Ecart::axe)
                .thenComparing(Ecart::detail));
        return new Resultat(ecarts, classesReference.size(), classesForge.size());
    }

    /** Les écarts de la carte de classes : manquantes, ajoutées, divergentes. */
    private static void comparaisonClasses(Map<String, DexAnalyse.ClasseDex> reference,
                                           Map<String, DexAnalyse.ClasseDex> forge,
                                           List<Ecart> ecarts) {
        Set<String> manquantes = new TreeSet<>(reference.keySet());
        manquantes.removeAll(forge.keySet());
        for (String type : manquantes) {
            ecarts.add(new Ecart("classes", "classe absente de Forge : " + type));
        }
        Set<String> ajoutees = new TreeSet<>(forge.keySet());
        ajoutees.removeAll(reference.keySet());
        for (String type : ajoutees) {
            ecarts.add(new Ecart("classes", "classe absente de la référence : " + type));
        }
        for (Map.Entry<String, DexAnalyse.ClasseDex> commune : reference.entrySet()) {
            DexAnalyse.ClasseDex classeForge = forge.get(commune.getKey());
            if (classeForge == null) {
                continue;
            }
            List<String> champsManquants = new ArrayList<>(commune.getValue().champs());
            champsManquants.removeAll(classeForge.champs());
            for (String champ : champsManquants) {
                ecarts.add(new Ecart("classes", "champ manquant dans Forge : "
                        + commune.getKey() + " · " + champ));
            }
            List<String> champsAjoutes = new ArrayList<>(classeForge.champs());
            champsAjoutes.removeAll(commune.getValue().champs());
            for (String champ : champsAjoutes) {
                ecarts.add(new Ecart("classes", "champ absent de la référence : "
                        + commune.getKey() + " · " + champ));
            }
            List<String> methodesManquantes = new ArrayList<>(commune.getValue().methodes());
            methodesManquantes.removeAll(classeForge.methodes());
            for (String methode : methodesManquantes) {
                ecarts.add(new Ecart("classes", "méthode manquante dans Forge : "
                        + commune.getKey() + " · " + methode));
            }
            List<String> methodesAjoutees = new ArrayList<>(classeForge.methodes());
            methodesAjoutees.removeAll(commune.getValue().methodes());
            for (String methode : methodesAjoutees) {
                ecarts.add(new Ecart("classes", "méthode absente de la référence : "
                        + commune.getKey() + " · " + methode));
            }
        }
    }

    /**
     * Les empreintes SHA-256 des entrées d'un APK, HORS signatures v1 (chaque
     * côté signe avec sa clé de débogage — écart par construction).
     */
    private static Map<String, String> empreintes(Path apk) throws IOException {
        Map<String, String> empreintes = new LinkedHashMap<>();
        try (ZipFile zip = new ZipFile(apk.toFile())) {
            for (ZipEntry entree : zip.stream().toList()) {
                String nom = entree.getName();
                if (nom.startsWith("META-INF/")
                        && (nom.endsWith(".SF") || nom.endsWith(".RSA")
                        || nom.endsWith(".EC") || nom.equals("META-INF/MANIFEST.MF"))) {
                    continue;
                }
                empreintes.put(nom, empreinte(zip.getInputStream(entree)));
            }
        }
        return empreintes;
    }

    /** Compare le dump aapt2 (normalisé : lignes triées) des deux APK. */
    private static void comparerDumps(List<Ecart> ecarts, String axe, Path aapt2,
                                      Path apkReference, Path apkForge,
                                      String... sousCommande)
            throws IOException, InterruptedException {
        List<String> lignesReference = dump(aapt2, apkReference, sousCommande);
        List<String> lignesForge = dump(aapt2, apkForge, sousCommande);
        Set<String> reference = new TreeSet<>(lignesReference);
        Set<String> forge = new TreeSet<>(lignesForge);
        Set<String> seulementReference = new TreeSet<>(reference);
        seulementReference.removeAll(forge);
        Set<String> seulementForge = new TreeSet<>(forge);
        seulementForge.removeAll(reference);
        for (String ligne : seulementReference) {
            ecarts.add(new Ecart(axe, "absent de Forge : " + ligne));
        }
        for (String ligne : seulementForge) {
            ecarts.add(new Ecart(axe, "absent de la référence : " + ligne));
        }
    }

    /** Le dump aapt2 d'un APK, lignes nettoyées (espaces multiples). */
    private static List<String> dump(Path aapt2, Path apk, String... sousCommande)
            throws IOException, InterruptedException {
        List<String> commande = new ArrayList<>();
        commande.add(aapt2.toString());
        commande.add("dump");
        commande.addAll(List.of(sousCommande));
        commande.add(apk.toString());
        ProcessBuilder builder = new ProcessBuilder(commande);
        builder.redirectErrorStream(false);
        Process process = builder.start();
        List<String> lignes = new ArrayList<>();
        try (var lecture = new java.io.BufferedReader(
                new java.io.InputStreamReader(process.getInputStream(),
                        StandardCharsets.UTF_8))) {
            String ligne;
            while ((ligne = lecture.readLine()) != null) {
                String nettoyee = ligne.strip().replaceAll("\\s+", " ");
                if (!nettoyee.isEmpty()) {
                    lignes.add(nettoyee);
                }
            }
        }
        if (process.waitFor() != 0) {
            throw new IOException("aapt2 dump " + String.join(" ", sousCommande)
                    + " a échoué (code " + process.exitValue() + ") sur " + apk);
        }
        return lignes;
    }

    /** SHA-256 d'un flux (hexadécimal). */
    private static String empreinte(InputStream flux) throws IOException {
        try {
            MessageDigest condense = MessageDigest.getInstance("SHA-256");
            byte[] tampon = new byte[8192];
            int lu;
            while ((lu = flux.read(tampon)) >= 0) {
                condense.update(tampon, 0, lu);
            }
            StringBuilder hexa = new StringBuilder();
            for (byte octet : condense.digest()) {
                hexa.append(String.format("%02x", octet));
            }
            return hexa.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IOException("SHA-256 indisponible", impossible);
        }
    }

    /** Les axes de la comparaison, pour les rapports. */
    public static List<String> axes() {
        return List.of("classes", "manifeste", "ressources", "contenus", "natif");
    }
}
