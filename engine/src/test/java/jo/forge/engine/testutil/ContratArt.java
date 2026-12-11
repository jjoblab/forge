package jo.forge.engine.testutil;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Le harnais « vrai mobile ART » (la demande du 2026-12-10 : que le bac à
 * sable JVM agisse comme l'appareil) : l'AUDIT des références d'un jar
 * contre la surface de liaison d'un Android RÉEL, ici l'android.jar d'une
 * plate-forme du SDK.
 *
 * <p><b>Pourquoi un harnais</b> : le terrain du 2026-12-10 18:43 (moteur
 * 0.4.19, SM-A235M Android 14, kotlin-hilt) —
 * « No virtual method trySetAccessible()Z in Constructor ». La méthode
 * existe depuis Java 9 : sur la JVM du bac à sable, AUCUN test naïf ne
 * voyait le mur. Elle est ABSENTE de la plate-forme Android (la référence
 * publique ne la porte pas — une API Java 9 que libcore n'a jamais
 * adoptée) : l'android.jar du SDK ne la porte pas NON PLUS, et c'est LÀ
 * que le harnais la voit mourir, comme l'appareil l'a dite.</p>
 *
 * <p><b>La leçon javap</b> (constat de l'écriture même de ce harnais) :
 * {@code javap -cp android.jar java.lang.reflect.AccessibleObject} y
 * montrait {@code public final boolean trySetAccessible()} — résolu
 * depuis le JDK qui fait tourner javap, PAS depuis le jar du classpath
 * (un vidage ASM du fichier dit la vérité : deux setAccessible et un
 * isAccessible, rien d'autre). Le bac à sable se ment à lui-même quand
 * ses outils préfèrent leur JDK : l'audit lit les OCTETS des fichiers de
 * classe, sans préférence — c'est ce qui le rend « appareil ».</p>
 *
 * <p><b>Le contrat audité</b> : pour chaque invocation d'un jar qui vivra
 * dexé sur l'appareil (les processeurs KSP), (1) le propriétaire vit dans
 * la surface de la plate-forme, (2) la méthode y vit — déclarée par le
 * propriétaire ou un ancêtre. Les classes non plate-forme (bibliothèques
 * du jar) ne sont pas auditées : elles se résolvent entre elles.</p>
 *
 * <p>ASM, pas de réanalyse maison : le moteur porte déjà le réécrivain
 * (même version que le patcheur runtime), l'audit lit ce que le
 * chargeur lira — le pool réel des classes réelles.</p>
 */
public final class ContratArt {

    /**
     * Une référence qui ne passera PAS la liaison de l'appareil : le jar
     * qui la porte, l'entrée de classe qui l'émet, la référence, et le
     * motif lisible.
     *
     * @param jar          le jar auditée (nom de fichier, pour le message).
     * @param entrée       l'entrée de classe qui porte la référence.
     * @param propriétaire le propriétaire invoqué (nom interne).
     * @param nom          le nom de la méthode invoquée.
     * @param descripteur  le descripteur JVM de la méthode invoquée.
     * @param motif        le motif du refus lisible.
     */
    public record Trouve(String jar, String entrée, String propriétaire,
                        String nom, String descripteur, String motif) {

        /** La référence lisible, pour les messages. */
        public String référence() {
            return propriétaire + "." + nom + descripteur;
        }
    }

    /**
     * La surface de liaison d'une plate-forme : les classes de l'android.jar
     * donné, leurs méthodes déclarées, leurs liens d'héritage — ce qu'un
     * chargeur d'appareil peut résoudre.
     */
    public static final class Surface {

        private final Map<String, Classe> classes = new HashMap<>();

        private Surface() {
        }

        /**
         * Charge la surface depuis l'android.jar d'une plate-forme (le
         * SDK : {@code platforms/android-34/android.jar}).
         *
         * @param androidJar le jar de la plate-forme.
         * @return la surface chargée.
         * @throws IOException si le jar est illisible.
         */
        public static Surface charger(Path androidJar) throws IOException {
            return charger(List.of(androidJar));
        }

        /**
         * Charge la surface depuis une liste de jars (le PREMIER gagne sur
         * les classes dupliquées — l'ordre du classpath) : la plate-forme
         * d'un android.jar, ou la FERMETURE des bibliothèques auditées —
         * le chargeur de l'appareil résout les unes PUIS les autres.
         *
         * @param jars les jars de la surface, dans l'ordre.
         * @return la surface chargée.
         * @throws IOException si un jar est illisible.
         */
        public static Surface charger(List<Path> jars) throws IOException {
            Surface surface = new Surface();
            for (Path jar : jars) {
                try (ZipFile zip = new ZipFile(jar.toFile())) {
                    for (ZipEntry entrée : zip.stream()
                            .filter(e -> !e.isDirectory())
                            .filter(e -> e.getName().endsWith(".class"))
                            .sorted(java.util.Comparator.comparing(
                                    ZipEntry::getName))
                            .toList()) {
                        new ClassReader(zip.getInputStream(entrée)
                                .readAllBytes())
                                .accept(new ClassVisitor(Opcodes.ASM9) {
                                    String nom;
                                    String superClasse;
                                    List<String> interfaces;
                                    final Set<String> méthodes =
                                            new HashSet<>();

                                    @Override
                                    public void visit(int version, int accès,
                                            String nom, String signature,
                                            String superClasse,
                                            String[] interfaces) {
                                        this.nom = nom;
                                        this.superClasse = superClasse;
                                        this.interfaces = interfaces == null
                                                ? List.of()
                                                : List.of(interfaces);
                                    }

                                    @Override
                                    public MethodVisitor visitMethod(
                                            int accès, String nom,
                                            String descripteur,
                                            String signature,
                                            String[] exceptions) {
                                        méthodes.add(nom + descripteur);
                                        return null;
                                    }

                                    @Override
                                    public void visitEnd() {
                                        surface.classes.put(nom, new Classe(
                                                superClasse, interfaces,
                                                méthodes));
                                    }
                                }, ClassReader.SKIP_CODE);
                    }
                }
            }
            return surface;
        }

        /** La classe vit-elle dans la surface ? */
        public boolean existe(String classe) {
            return classes.containsKey(classe);
        }

        /**
         * La classe qui DÉCLARE la méthode demandée (le propriétaire ou un
         * ancêtre — la marche de la liaison), ou {@code null} si la marche
         * ne la trouve pas. Les ancêtres se cherchent dans CETTE surface,
         * puis dans les surfaces de repli données (la marche d'un chargeur
         * : la bibliothèque, puis son parent — la plate-forme).
         */
        public String déclarante(String propriétaire, String nom,
                String descripteur, Surface... replis) {
            Set<String> vues = new HashSet<>();
            List<String> pile = new ArrayList<>(List.of(propriétaire));
            while (!pile.isEmpty()) {
                String courante = pile.remove(pile.size() - 1);
                if (courante == null || !vues.add(courante)) {
                    continue;
                }
                Classe classe = classes.get(courante);
                if (classe == null) {
                    for (Surface repli : replis) {
                        classe = repli.classes.get(courante);
                        if (classe != null) {
                            break;
                        }
                    }
                }
                if (classe == null) {
                    continue; // Hors surfaces : le pas suivant la dit.
                }
                if (classe.méthodes.contains(nom + descripteur)) {
                    return courante;
                }
                pile.add(classe.superClasse);
                pile.addAll(classe.interfaces);
            }
            return null;
        }
    }

    /** Une classe de la surface : ses liens, ses méthodes déclarées. */
    private record Classe(String superClasse, List<String> interfaces,
                          Set<String> méthodes) {
    }

    /** Les préfixes de la plate-forme : leurs classes se résolvent en elle. */
    private static final List<String> PRÉFIXES_PLATEFORME = List.of(
            "java/", "javax/", "android/", "dalvik/", "sun/", "jdk/",
            "org/w3c/", "org/xml/", "org/json/", "org/xmlpull/",
            "org/apache/harmony/");

    private ContratArt() {
    }

    /**
     * Audite les jars contre la plate-forme : chaque invocation de méthode
     * se résout comme le chargeur de l'appareil la résoudra — le
     * propriétaire dans la PLATE-FORME d'abord (le parent du chargeur),
     * sinon dans la FERMETURE auditée (les jars eux-mêmes) ; une
     * référence introuvable aux deux ne passera pas la liaison.
     *
     * @param jars          les jars à auditer (ceux qui vivront dexés sur
     *                      l'appareil) — ils servent AUSSI de surface de
     *                      résolution des bibliothèques (javax.inject du
     * *                            hilt vit là, pas dans la plate-forme).
     * @param plateforme    la surface de la plate-forme cible.
     * @return les références qui ne passeront pas la liaison, triées.
     * @throws IOException si un jar est illisible.
     */
    public static List<Trouve> auditer(List<Path> jars, Surface plateforme)
            throws IOException {
        Surface fermeture = Surface.charger(jars);
        List<Trouve> trouvées = new ArrayList<>();
        for (Path jar : jars) {
            if (!Files.isRegularFile(jar)) {
                continue;
            }
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                for (ZipEntry entrée : zip.stream()
                        .filter(e -> !e.isDirectory())
                        .filter(e -> e.getName().endsWith(".class"))
                        .filter(e -> !e.getName().equals("module-info.class"))
                        .sorted(java.util.Comparator.comparing(ZipEntry::getName))
                        .toList()) {
                    auditClasse(jar.getFileName().toString(), entrée.getName(),
                            zip.getInputStream(entrée).readAllBytes(),
                            plateforme, fermeture, trouvées);
                }
            }
        }
        return trouvées;
    }

    /** L'audit d'UNE classe : ses invocations, contre les deux surfaces. */
    private static void auditClasse(String jar, String entrée, byte[] octets,
            Surface plateforme, Surface fermeture, List<Trouve> trouvées) {
        new ClassReader(octets).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int accès, String nom,
                    String descripteur, String signature,
                    String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int code, String propriétaire,
                            String nom, String descripteur,
                            boolean interface_) {
                        if (propriétaire == null
                                || !plateforme(propriétaire)) {
                            // Une classe de bibliothèque (pas de
                            // plate-forme par le nom) se résout entre les
                            // jars — le contrat ne la regarde pas.
                            return;
                        }
                        if (!plateforme.existe(propriétaire)) {
                            // Plate-forme par le NOM, absente de la
                            // SURFACE : javax.inject vit dans la fermeture
                            // (un jar Maven, pas une classe Android) — le
                            // chargeur la résout là.
                            if (fermeture.existe(propriétaire)
                                    && fermeture.déclarante(propriétaire,
                                            nom, descripteur, plateforme)
                                            != null) {
                                return;
                            }
                            trouvées.add(new Trouve(jar, entrée, propriétaire,
                                    nom, descripteur,
                                    "classe absente de la plate-forme"));
                            return;
                        }
                        if (plateforme.déclarante(propriétaire, nom,
                                descripteur) == null) {
                            trouvées.add(new Trouve(jar, entrée, propriétaire,
                                    nom, descripteur,
                                    "méthode absente de la plate-forme"));
                        }
                    }
                };
            }
        }, 0);
    }

    /** Le propriétaire vit-il dans la plate-forme ? */
    private static boolean plateforme(String propriétaire) {
        for (String préfixe : PRÉFIXES_PLATEFORME) {
            if (propriétaire.startsWith(préfixe)) {
                return true;
            }
        }
        return false;
    }

    /** Les trouvées, lisibles : une par ligne, pour le journal d'un banc. */
    public static List<String> lignes(List<Trouve> trouvées) {
        Map<String, List<String>> parMotif = new LinkedHashMap<>();
        for (Trouve trouve : trouvées) {
            parMotif.computeIfAbsent(trouve.motif(), cle -> new ArrayList<>())
                    .add(trouve.jar() + " ! " + trouve.entrée() + " : "
                            + trouve.référence());
        }
        List<String> lignes = new ArrayList<>();
        for (Map.Entry<String, List<String>> motif : parMotif.entrySet()) {
            lignes.add(motif.getKey() + " (" + motif.getValue().size()
                    + ") :");
            for (String détail : motif.getValue()) {
                lignes.add("  " + détail);
            }
        }
        return lignes;
    }
}
