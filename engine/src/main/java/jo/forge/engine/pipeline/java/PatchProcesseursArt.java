package jo.forge.engine.pipeline.java;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * <p><b>Le patcheur ART des jars de PROCESSEURS KSP, à l'exécution</b>
 * (rapport appareil du 2026-12-10 18:43, moteur 0.4.19, SM-A235M Android
 * 14, kotlin-hilt) : {@code di:kspDebugKotlin} échouait de
 * {@code No virtual method trySetAccessible()Z in class
 * java.lang.reflect.Constructor} — l'appel vient du {@code dagger-spi}
 * 2.56.2 (trois lambdas de Room ombrées, {@code typeVarName*}) et vise
 * une méthode ABSENTE de la plate-forme Android : elle vit sur la JVM
 * depuis Java 9, la référence publique d'Android ne la porte pas,
 * l'android.jar du SDK non plus. La JVM du bac à sable est trop
 * clémente pour la voir (et javap, pointé sur android.jar, résout
 * java.* depuis SON PROPRE JDK avant le classpath : il la montrait — le
 * vidage ASM des octets du stub dit la vérité : elle n'y est PAS).</p>
 *
 * <p><b>Pourquoi un patcheur À L'EXÉCUTION</b> : le frontal KSP vit dans un
 * COMPOSANT, patché à l'assemblage ({@code PatcheurJar} d'ecj-art, décision
 * D-42) — mais les PROCESSEURS sont des coordonnées Maven libres, résolues
 * sur l'appareil même, au premier build du projet : leur mur se lève là où
 * leur jar arrive. Le geste de D-42 répété au runtime : réécriture CIBLÉE
 * ET MINIMALE — seules les classes qui portent vraiment une invocation
 * visée sont réécrites (les autres entrées recopiées octet pour octet), et
 * le jar sorti est re-scanné avant d'être déclaré bon : toute invocation
 * résiduelle fait échouer l'opération, jamais un build muet.</p>
 *
 * <p><b>La redirection</b> : toute invocation
 * {@code X.trySetAccessible()} ({@code X} un {@code AccessibleObject} —
 * le père ou ses fils réflexifs) devient {@code AccessibleArt.trySet(X)} —
 * le récepteur devient premier argument, la forme de pile est identique
 * ({@code [X] → [Z]}), les frames et maxima ne bougent pas, et le
 * comportement est le même sur JVM (la méthode y existe et dit la même
 * chose) et sur ART (la cale la remplace par l'API publique
 * {@code setAccessible}).</p>
 *
 * <p><b>Le marqueur</b> du pré-tri : l'octet du nom. Une classe dont les
 * octets ne portent pas « trySetAccessible » ne peut pas l'invoquer (le nom
 * vit dans son pool de constantes) — le {@code Invokable} de guava, lui,
 * DÉCLARE sa propre méthode de ce nom qui appelle {@code setAccessible}
 * (l'API publique) : le pré-tri la lit, la passe ASM ne voit AUCUNE
 * invocation visée, elle repart octet pour octet.</p>
 */
public final class PatchProcesseursArt {

    /** Le nom invoqué (la signature du rapport, décrite une seule fois). */
    private static final String NOM = "trySetAccessible";

    /** Le descripteur invoqué : pas d'argument, booléen en retour. */
    private static final String DESCRIPTEUR = "()Z";

    /**
     * Les propriétaires dont l'invocation est visée : le père et les trois
     * fils réflexifs (javac et kotlinc émettent le type déclaré du
     * récepteur, l'un ou l'autre selon le site).
     */
    private static final Set<String> PROPRIÉTAIRES = Set.of(
            "java/lang/reflect/AccessibleObject",
            "java/lang/reflect/Constructor",
            "java/lang/reflect/Method",
            "java/lang/reflect/Field");

    /** La cale cible (même paquet : le chargeur parent la sert). */
    private static final String CALE =
            "jo/forge/engine/pipeline/java/AccessibleArt";

    /** La méthode statique de la cale : récepteur en premier argument. */
    private static final String CALE_MÉTHODE = "trySet";

    /** La forme « récepteur en premier argument » du descripteur amont. */
    private static final String CALE_DESCRIPTEUR =
            "(Ljava/lang/reflect/AccessibleObject;)Z";

    /** Les octets du marqueur de pré-tri (le nom vit au pool de constantes). */
    private static final byte[] MARQUEUR =
            NOM.getBytes(StandardCharsets.US_ASCII);

    private PatchProcesseursArt() {
    }

    /**
     * Le jar porte-t-il UNE SEULE classe à patcher ? Le pré-tri par octets
     * (le nom de la méthode vit dans le pool de constantes de toute classe
     * qui l'invoque — ou le déclare : la passe ASM départage).
     *
     * @param jar le jar assaini des processeurs.
     * @return vrai si au moins une entrée de classe porte les octets du
     *         marqueur.
     * @throws IOException si le jar est illisible.
     */
    static boolean àPatcher(Path jar) throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            for (ZipEntry entrée : zip.stream()
                    .filter(e -> !e.isDirectory())
                    .filter(e -> e.getName().endsWith(".class"))
                    .toList()) {
                if (contient(zip.getInputStream(entrée), MARQUEUR)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Patche le jar : les classes qui portent une invocation visée sont
     * réécrites (invocation redirigée vers la cale), tout le reste est
     * recopié octet pour octet — ressources comprises. La GARDE de sortie :
     * le jar écrit est re-scanné, toute invocation visée résiduelle fait
     * échouer l'opération (d8 n'est plus la seule autorité : la cale aussi
     * doit être rejointe par TOUTES les invocations).
     *
     * @param entrée  le jar assaini des processeurs.
     * @param sortie  le jar patché à écrire (créé, avec ses parents).
     * @param console le journal console (une ligne par jar patché, une
     *                par classe réécrite — jamais un changement muet).
     * @return le nombre de classes réécrites.
     * @throws IOException si la lecture, l'écriture ou la garde échoue.
     */
    static int patcher(Path entrée, Path sortie, List<String> console)
            throws IOException {
        Set<String> patchées = new TreeSet<>();
        Files.createDirectories(sortie.getParent());
        try (ZipFile zip = new ZipFile(entrée.toFile());
                ZipOutputStream flux = new ZipOutputStream(
                         Files.newOutputStream(sortie))) {
            for (ZipEntry item : zip.stream()
                    .filter(e -> !e.isDirectory())
                    .sorted(java.util.Comparator.comparing(ZipEntry::getName))
                    .toList()) {
                byte[] octets = zip.getInputStream(item).readAllBytes();
                if (item.getName().endsWith(".class")
                        && contient(octets, MARQUEUR)) {
                    byte[] réécrit = réécrire(octets, item.getName());
                    if (réécrit != null) {
                        patchées.add(item.getName());
                        octets = réécrit;
                        console.add("ksp (patche ART) : " + item.getName()
                                + " — trySetAccessible redirigé vers la"
                                + " cale AccessibleArt");
                    }
                }
                ZipEntry copie = new ZipEntry(item.getName());
                copie.setTime(item.getTime());
                flux.putNextEntry(copie);
                flux.write(octets);
                flux.closeEntry();
            }
        }
        // La garde : le jar sorti ne porte PLUS AUCUNE invocation visée.
        for (String résiduelle : résiduelles(sortie)) {
            throw new IOException("patche ART incomplète : " + résiduelle
                    + " porte encore trySetAccessible()");
        }
        return patchées.size();
    }

    /**
     * Réécrit une classe : chaque invocation visée devient l'appel statique
     * de la cale. Retourne {@code null} si la classe n'en porte AUCUNE (le
     * marqueur était une déclaration, pas une invocation — guava) : elle
     * repart octet pour octet.
     */
    private static byte[] réécrire(byte[] octets, String nom) {
        ClassReader lecteur = new ClassReader(octets);
        // Copie (flags 0) : la redirection ne change NI la forme de pile
        // ([X] → [Z] des deux côtés) NI les frames NI les maxima — le pool
        // seul s'enrichit de la cale.
        ClassWriter écrivain = new ClassWriter(lecteur, 0);
        boolean[] changé = {false};
        lecteur.accept(new ClassVisitor(Opcodes.ASM9, écrivain) {
            @Override
            public MethodVisitor visitMethod(int accès, String nomMéthode,
                    String descripteur, String signature, String[] exceptions) {
                MethodVisitor amont = super.visitMethod(accès, nomMéthode,
                        descripteur, signature, exceptions);
                return new MethodVisitor(Opcodes.ASM9, amont) {
                    @Override
                    public void visitMethodInsn(int code, String propriétaire,
                            String nom, String descripteur, boolean interface_) {
                        if (code == Opcodes.INVOKEVIRTUAL
                                && NOM.equals(nom)
                                && DESCRIPTEUR.equals(descripteur)
                                && PROPRIÉTAIRES.contains(propriétaire)) {
                            changé[0] = true;
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, CALE,
                                    CALE_MÉTHODE, CALE_DESCRIPTEUR, false);
                        } else {
                            super.visitMethodInsn(code, propriétaire, nom,
                                    descripteur, interface_);
                        }
                    }
                };
            }
        }, 0);
        return changé[0] ? écrivain.toByteArray() : null;
    }

    /**
     * Les entrées du jar qui portent encore une invocation visée (la garde
     * de sortie — le motif de {@code PatcheurJar} répété : jamais un jar
     * déclaré bon qui ne l'est pas).
     */
    private static Set<String> résiduelles(Path jar) throws IOException {
        Set<String> résiduelles = new TreeSet<>();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            for (ZipEntry item : zip.stream()
                    .filter(e -> !e.isDirectory())
                    .filter(e -> e.getName().endsWith(".class"))
                    .sorted(java.util.Comparator.comparing(ZipEntry::getName))
                    .toList()) {
                if (contient(zip.getInputStream(item), MARQUEUR)) {
                    résiduelles.addAll(invocationsVisées(zip, item));
                }
            }
        }
        return résiduelles;
    }

    /** Les invocations visées qui restent dans UNE entrée de classe. */
    private static Set<String> invocationsVisées(ZipFile zip, ZipEntry item)
            throws IOException {
        Set<String> visées = new TreeSet<>();
        new ClassReader(zip.getInputStream(item).readAllBytes()).accept(
                new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public MethodVisitor visitMethod(int accès,
                            String nom, String descripteur, String signature,
                            String[] exceptions) {
                        return new MethodVisitor(Opcodes.ASM9) {
                            @Override
                            public void visitMethodInsn(int code,
                                    String propriétaire, String nomInv,
                                    String desc, boolean interface_) {
                                if (code == Opcodes.INVOKEVIRTUAL
                                        && NOM.equals(nomInv)
                                        && DESCRIPTEUR.equals(desc)
                                        && PROPRIÉTAIRES.contains(propriétaire)) {
                                    visées.add(item.getName() + " : "
                                            + propriétaire + "." + nomInv
                                            + desc);
                                }
                            }
                        };
                    }
                }, 0);
        return visées;
    }

    /** Le flux (ou les octets) contient-il le marqueur ? */
    private static boolean contient(byte[] données, byte[] marqueur) {
        boucle:
        for (int i = 0; i <= données.length - marqueur.length; i++) {
            for (int j = 0; j < marqueur.length; j++) {
                if (données[i + j] != marqueur[j]) {
                    continue boucle;
                }
            }
            return true;
        }
        return false;
    }

    /** Le flux lu porte-t-il le marqueur ? (fermé par l'appelé). */
    private static boolean contient(InputStream flux, byte[] marqueur)
            throws IOException {
        return contient(flux.readAllBytes(), marqueur);
    }
}
