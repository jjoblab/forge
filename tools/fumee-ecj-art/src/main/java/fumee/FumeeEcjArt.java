package fumee;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Fumée de consommation de l'artefact ecj-art (décision D-42, critère I-A :
 * « l'artefact ecj-art est consommable depuis un projet Gradle vide »).
 *
 * Ce main tourne dans un projet Gradle SANS AUCUN LIEN avec le dépôt Forge :
 * la seule chose qu'il connaît, c'est la coordonnée Maven de l'artefact. Il
 * vérifie que le jar résolu est bien le jar ecj PATCHÉ (shims embarqués,
 * registre EPL présent) et qu'il compile réellement du code Java.
 */
public final class FumeeEcjArt {

    public static void main(String[] args) throws Exception {
        URL jarEcjArt = localiserJarEcjArt();
        System.out.println("artefact résolu : " + jarEcjArt);
        verifierContenu(Path.of(jarEcjArt.toURI()));
        compilerAvec();
        System.out.println("FUMÉE OK : l'artefact jo.forge:ecj-art est consommable et compile du Java.");
    }

    /** Localise le jar ecj-art du classpath via une classe ECJ elle-même. */
    private static URL localiserJarEcjArt() throws Exception {
        Class<?> parser = Class.forName("org.eclipse.jdt.internal.compiler.parser.Parser");
        URL url = parser.getProtectionDomain().getCodeSource().getLocation();
        if (url == null) {
            throw new IllegalStateException("jar ecj-art introuvable sur le classpath");
        }
        return url;
    }

    /** Le jar doit être le jar PATCHÉ : shims + registre, pas de signatures amont. */
    private static void verifierContenu(Path jar) throws Exception {
        boolean shims = false;
        boolean registre = false;
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> entrees = zip.entries();
            while (entrees.hasMoreElements()) {
                String nom = entrees.nextElement().getName();
                if (nom.startsWith("jo/forge/ecjart/compat/") && nom.endsWith(".class")) {
                    shims = true;
                }
                if (nom.equals("META-INF/ECJ-ART-MODIFICATIONS.txt")) {
                    registre = true;
                }
            }
        }
        if (!shims) {
            throw new IllegalStateException("les shims jo.forge.ecjart.compat sont absents : ce n'est pas le jar patché");
        }
        if (!registre) {
            throw new IllegalStateException("META-INF/ECJ-ART-MODIFICATIONS.txt est absent (obligation EPL-2.0)");
        }
        System.out.println("contenu vérifié : shims embarqués + registre EPL-2.0 présent");
    }

    /**
     * Compile une classe de fumée avec l'ECJ du classpath (l'artefact lui-même,
     * sans isolation : dans ce projet Gradle vide, le SEUL ECJ présent est le
     * jar patché — c'est la consommation réelle).
     */
    private static void compilerAvec() throws Exception {
        Path dossier = Files.createTempDirectory("fumee-ecj-art");
        Path source = dossier.resolve("EssaiFumee.java");
        Files.writeString(source, "public class EssaiFumee { public static int carre(int n) { return n * n; } }\n",
                StandardCharsets.UTF_8);
        Path sorties = Files.createDirectories(dossier.resolve("classes"));

        ByteArrayOutputStream console = new ByteArrayOutputStream();
        PrintStream flux = new PrintStream(console, true, StandardCharsets.UTF_8);
        org.eclipse.jdt.internal.compiler.batch.Main main =
                new org.eclipse.jdt.internal.compiler.batch.Main(
                        new PrintWriter(flux, true), new PrintWriter(flux, true), false);
        boolean ok = main.compile(new String[] {
                "-source", "17", "-target", "17", "-nowarn",
                "-d", sorties.toString(), source.toString(),
        });
        if (!ok || !Files.exists(sorties.resolve("EssaiFumee.class"))) {
            throw new IllegalStateException("la compilation de fumée a échoué : " + console);
        }
        System.out.println("compilation de fumée OK : EssaiFumee.class produit par le jar patché");
    }

    private FumeeEcjArt() {
    }
}
