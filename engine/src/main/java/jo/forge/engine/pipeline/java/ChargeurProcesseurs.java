package jo.forge.engine.pipeline.java;

import com.android.tools.r8.CompilationFailedException;
import com.android.tools.r8.D8Command;
import com.android.tools.r8.Diagnostic;
import com.android.tools.r8.DiagnosticsHandler;
import com.android.tools.r8.OutputMode;
import jo.forge.engine.text.Texts;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Le chargeur des jars de processeurs KSP (chantier du rapport du 2026-12-09,
 * deuxième session) : sur la JVM de développement, le chargeur d'URLs
 * historique ; <strong>sur ART, les jars des processeurs sont DEXÉS par le d8
 * du moteur</strong> puis servis par un {@code DexClassLoader}.
 *
 * <p>Le mur documenté depuis v0.2.14 (« les octets .class d'un jar ne se
 * définissent PAS sur l'appareil ») fermait la génération : un projet
 * kotlin-hilt n'y construisait jamais, la tâche mourait d'un échec de
 * chargeur. La levée du mur suit la voie que le moteur dexait déjà pour les
 * bibliothèques :</p>
 * <ul>
 *   <li><b>fusion dédoublonnée</b> des jars de processeurs (le PREMIER gagne) :
 *       deux processeurs partagent souvent des fermetures transitives
 *       (guava, javax.inject) et d8 refuse les classes définies deux fois ;
 *       {@code module-info.class}, les classes multi-release
 *       ({@code META-INF/versions/…}) et les CLASSFILES VIDES sont écartés
 *       (mêmes règles que le jar assaini pour le dex des bibliothèques) — le
 *       rapport coquille du 2026-12-10 (kotlin-hilt, moteur 0.4.17) : d8 y
 *       mourrait de « Invalid empty classfile », l'artefact
 *       {@code listenablefuture-1.0} porte un {@code ListenableFuture.class}
 *       de ZÉRO octet (un marqueur de conflit Maven, pas une classe) ;</li>
 *   <li><b>dexage in-process</b> (le d8 du moteur, {@code DexIndexed},
 *       {@code minApi 26} — l'appareil qui exécute le moteur) ;</li>
 *   <li><b>jar read-only</b> (règle W^X d'Android 14 : jamais un fichier à la
 *       fois inscriptible et exécutable) ;</li>
 *   <li><b>cache par somme</b> du contenu fusionné : une fermeture identique
 *       re-téléchargée ne re-dexe rien ;</li>
 *   <li><b>{@code DexClassLoader}</b> dont le parent est le moteur (par
 *       réflexion : la classe n'existe que sur ART) — l'API KSP et la stdlib
 *       vivent DEXÉES dans le moteur, la délégation parent-d'abord les sert ;
 *       les classes des processeurs vivent dans le fils.</li>
 * </ul>
 *
 * <p>Le descripteur {@code META-INF/services} se lit toujours sur les jars
 * ORIGINAUX (les ressources ne survivent pas au dexage) — voir
 * {@code KspRunner.fournisseurs}.</p>
 */
public final class ChargeurProcesseurs {

    /**
     * La taille minimale d'un classfile VALIDE (magie CAFEBABE + versions) :
     * ce qui est plus court ne peut être qu'un marqueur vide ou un tronqué —
     * d8 refuse les deux (« Invalid empty classfile »).
     */
    static final int EN_TÊTE_MINIMAL = 8;

    private ChargeurProcesseurs() {
    }

    /**
     * Le chargeur des jars donnés, dans la langue du build : chargeur d'URLs
     * sur la JVM de développement, jar dexé + {@code DexClassLoader} sur
     * l'appareil. Un échec de dexage est un échec FRANC : le message dit la
     * cause et nomme le module.
     *
     * @param module  le module concerné (messages).
     * @param jars    les jars à charger (frontal éventuel + processeurs).
     * @param parent  le chargeur du moteur (API KSP, stdlib — dexées).
     * @param tmp     le répertoire de travail (cache des jars dexés).
     * @param console le journal console du passage (diagnostics d8 discrets).
     * @param texts   le catalogue des messages.
     * @return le chargeur prêt (à fermer côté JVM).
     */
    public static ClassLoader chargeur(String module, List<Path> jars,
            ClassLoader parent, Path tmp, List<String> console, Texts texts) {
        List<Path> présents = new ArrayList<>();
        for (Path jar : jars) {
            if (Files.isRegularFile(jar)) {
                présents.add(jar);
            }
        }
        if (!EcjCompiler.onArt()) {
            java.net.URL[] urls = présents.stream()
                    .map(jar -> {
                        try {
                            return jar.toUri().toURL();
                        } catch (java.net.MalformedURLException impossible) {
                            throw new IllegalStateException(impossible);
                        }
                    })
                    .toArray(java.net.URL[]::new);
            return new java.net.URLClassLoader(urls, parent);
        }
        try {
            Path jarDexé = jarDexé(présents, tmp, console);
            // DexClassLoader n'existe que sur ART : la réflexion compile sur
            // la JVM et ne s'exécute que là où elle a un sens.
            Class<?> classe = Class.forName("dalvik.system.DexClassLoader");
            return (ClassLoader) classe
                    .getConstructor(String.class, String.class, String.class,
                            ClassLoader.class)
                    .newInstance(jarDexé.toString(), null, null, parent);
        } catch (Exception échec) {
            throw new IllegalStateException(texts.kspDexageImpossible(module,
                    cause(échec)));
        }
    }

    /**
     * Le jar DEXÉ des processeurs, mis en cache par somme du contenu fusionné
     * (une fermeture identique ne re-dexe jamais). Testable sur la JVM : d8 y
     * tourne in-process, exactement comme pour le dex des bibliothèques.
     *
     * @param jars      les jars des processeurs.
     * @param cacheRoot la racine du cache (créée au besoin).
     * @param console   le journal console (diagnostics d8 discrets).
     * @return le chemin du jar read-only contenant les classes dexées.
     * @throws IOException si la fusion ou le dexage échoue.
     */
    static Path jarDexé(List<Path> jars, Path cacheRoot, List<String> console)
            throws IOException {
        String somme = somme(jars);
        Path cible = cacheRoot.resolve(somme).resolve("processeurs.jar");
        if (Files.isRegularFile(cible)) {
            return cible; // Cache : la fermeture a déjà été dexée.
        }
        Path atelier = cible.resolveSibling("atelier");
        removeTree(atelier);
        Files.createDirectories(atelier);
        Path fusion = fusionDédoublonnée(jars, atelier.resolve("entree.jar"));
        Path dexes = atelier.resolve("dexes");
        Files.createDirectories(dexes);
        D8Command.Builder commande = D8Command.builder(discret(console))
                .addProgramFiles(fusion)
                .setMinApiLevel(26)
                .setOutput(dexes, OutputMode.DexIndexed);
        try {
            com.android.tools.r8.D8.run(commande.build());
        } catch (CompilationFailedException échec) {
            throw new IOException("d8 a refusé les processeurs dexés : "
                    + échec.getMessage(), échec);
        }
        assembler(dexes, cible);
        // Règle W^X (Android 14) : le jar porteur de code n'est JAMAIS
        // inscriptible — lecture seule avant le chargement.
        cible.toFile().setReadOnly();
        return cible;
    }

    /**
     * La fusion des jars, classes DÉDOUBLONNÉES (le premier gagne), sans
     * {@code module-info.class}, sans classes multi-release, sans CLASSFILES
     * VIDES : d8 refuse les définitions multiples, les versions de plate-forme
     * multiples, et les classfiles de moins de 8 octets (« Invalid empty
     * classfile » — un en-tête de classfile est 8 octets au minimum : magie
     * CAFEBABE + versions ; les marqueurs de conflit Maven en ZÉRO octet ne
     * sont pas des classes, aucun ART n'en voudrait).
     *
     * @param jars  les jars d'entrée (l'ordre est l'ordre de résolution).
     * @param cible le jar fusionné à écrire.
     * @return {@code cible}.
     * @throws IOException si un jar est illisible.
     */
    static Path fusionDédoublonnée(List<Path> jars, Path cible) throws IOException {
        Files.createDirectories(cible.getParent());
        Set<String> vues = new HashSet<>();
        try (ZipOutputStream sortie = new ZipOutputStream(
                Files.newOutputStream(cible))) {
            for (Path jar : jars) {
                if (!Files.isRegularFile(jar)) {
                    continue;
                }
                try (ZipFile zip = new ZipFile(jar.toFile())) {
                    var entrées = zip.entries();
                    while (entrées.hasMoreElements()) {
                        ZipEntry entrée = entrées.nextElement();
                        String nom = entrée.getName();
                        if (entrée.isDirectory() || !nom.endsWith(".class")) {
                            continue; // Les ressources restent aux jars originaux.
                        }
                        if (nom.equals("module-info.class")
                                || nom.startsWith("META-INF/versions/")) {
                            continue; // Mêmes règles que le jar assaini pour d8.
                        }
                        long taille = entrée.getSize();
                        if (taille >= 0 && taille < EN_TÊTE_MINIMAL) {
                            continue; // Classfile VIDE ou tronqué — le marqueur
                            // de conflit Maven (listenablefuture-1.0) : d8 y
                            // mourrait de « Invalid empty classfile » (rapport
                            // coquille du 2026-12-10). Taille inconnue (-1) :
                            // l'entrée reste, d8 sera l'autorité.
                        }
                        if (!vues.add(nom)) {
                            continue; // Le PREMIER gagne (fermetures partagées).
                        }
                        sortie.putNextEntry(new ZipEntry(nom));
                        try (InputStream lu = zip.getInputStream(entrée)) {
                            lu.transferTo(sortie);
                        }
                        sortie.closeEntry();
                    }
                }
            }
        }
        return cible;
    }

    /** Les diagnostics d8 du dexage des processeurs : discrets, au journal console. */
    private static DiagnosticsHandler discret(List<String> console) {
        return new DiagnosticsHandler() {
            @Override
            public void info(Diagnostic diagnostic) {
                console.add("d8 (processeurs) : " + diagnostic.getDiagnosticMessage());
            }

            @Override
            public void warning(Diagnostic diagnostic) {
                console.add("d8 (processeurs) : " + diagnostic.getDiagnosticMessage());
            }

            @Override
            public void error(Diagnostic diagnostic) {
                throw new IllegalStateException(
                        "d8 (processeurs) : " + diagnostic.getDiagnosticMessage());
            }
        };
    }

    /** Assemble les dex produits en un jar (classes.dex, classes2.dex, …). */
    private static void assembler(Path dexes, Path cible) throws IOException {
        List<Path> fichiers = new ArrayList<>();
        try (var parcourus = Files.list(dexes)) {
            parcourus.filter(f -> f.getFileName().toString().endsWith(".dex"))
                    .sorted().forEach(fichiers::add);
        }
        if (fichiers.isEmpty()) {
            throw new IOException("aucun dex produit pour " + cible);
        }
        try (ZipOutputStream sortie = new ZipOutputStream(
                Files.newOutputStream(cible))) {
            for (Path dex : fichiers) {
                sortie.putNextEntry(new ZipEntry(dex.getFileName().toString()));
                Files.copy(dex, sortie);
                sortie.closeEntry();
            }
        }
    }

    /** La somme de contenu d'une liste de jars (l'ordre compte : clé de cache). */
    private static String somme(List<Path> jars) throws IOException {
        try {
            MessageDigest condensé = MessageDigest.getInstance("SHA-256");
            for (Path jar : jars) {
                condensé.update(jar.toString().getBytes(
                        java.nio.charset.StandardCharsets.UTF_8));
                condensé.update(Files.readAllBytes(jar));
            }
            StringBuilder hex = new StringBuilder();
            for (byte octet : condensé.digest()) {
                hex.append(Character.forDigit((octet >> 4) & 0xF, 16))
                        .append(Character.forDigit(octet & 0xF, 16));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Le message lisible d'une cause (premier maillon qui parle). */
    private static String cause(Exception échec) {
        for (Throwable maillon = échec; maillon != null;
                maillon = maillon.getCause() == maillon ? null : maillon.getCause()) {
            if (maillon.getMessage() != null && !maillon.getMessage().isBlank()) {
                return maillon.getMessage();
            }
        }
        return échec.getClass().getSimpleName();
    }

    /** Supprime un arbre (l'atelier d'un dexage précédent). */
    private static void removeTree(Path racine) throws IOException {
        if (!Files.exists(racine)) {
            return;
        }
        try (var parcours = Files.walk(racine)) {
            parcours.sorted(java.util.Comparator.reverseOrder())
                    .forEach(f -> {
                        try {
                            Files.deleteIfExists(f);
                        } catch (IOException indélétable) {
                            // Un reste indélégable ne bloque pas : l'atelier
                            // sera reconstruit à côté (somme différente).
                        }
                    });
        }
    }
}
