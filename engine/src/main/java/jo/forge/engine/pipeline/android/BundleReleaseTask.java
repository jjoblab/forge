package jo.forge.engine.pipeline.android;

import com.android.apksig.ApkSigner;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskIO;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Tâche {@code <module>:bundleRelease} (chantier 7, décision D-37) : l'AAB —
 * le format de PUBLICATION du Play Store, assemblé sur l'appareil.
 *
 * <p>La matière première : la liaison PROTO de {@code aapt2 link
 * --proto-format} ({@code linkResourcesBundle} — le manifeste et les
 * ressources en protobuf, la matière binaire du bundle) et les dex
 * MINIFIÉS de la tâche R8 (ou ceux du dex debug quand la minification
 * n'est pas demandée). L'assemblage suit la disposition du bundle :</p>
 * <pre>
 *   base/manifest/AndroidManifest.xml   (proto — l'entrée du Play)
 *   base/resources.pb                   (la table de ressources proto)
 *   base/res/**                         (ressources en proto-XML)
 *   base/assets/**                      (assets du module et des AAR)
 *   base/dex/classes.dex…               (le programme minifié)
 *   BundleConfig.pb                     (la configuration — minimale, encodée)
 * </pre>
 *
 * <p>La signature du bundle est une signature JAR (v1 — le geste de
 * {@code jarsigner} : le Play vérifie le manifeste signé, pas un bloc APK),
 * posée par apksig avec la MÊME clé que la signature release (le
 * signingConfig du modèle, les mots de passe par l'environnement — voir
 * {@link SignApkTask}).</p>
 *
 * <p>Sortie : {@code outputs/bundle/release/<module>-release.aab}.</p>
 */
public final class BundleReleaseTask implements Task {

    /** Version du code de cette tâche. */
    static final String TASK_VERSION = "1";

    private final ForgeModule module;
    private final ProjectLayout layout;
    /** La liaison PROTO (ressources et manifeste en protobuf). */
    private final ProcessResourcesTask linkBundle;
    /** Le répertoire des dex à embarquer (minifiés, ou du dex debug). */
    private final Path dexDirectory;
    /** Les dépendances dures (la chaîne amont). */
    private final List<String> dependencies;

    /**
     * Crée la tâche de bundle.
     *
     * @param module      module application.
     * @param layout      disposition du projet.
     * @param linkBundle  la tâche de liaison proto (format bundle).
     * @param dexDirectory le répertoire des dex à embarquer.
     * @param dependencies dépendances dures (liaison, minification/dex).
     */
    public BundleReleaseTask(ForgeModule module, ProjectLayout layout,
                             ProcessResourcesTask linkBundle, Path dexDirectory,
                             List<String> dependencies) {
        this.module = module;
        this.layout = layout;
        this.linkBundle = linkBundle;
        this.dexDirectory = dexDirectory;
        this.dependencies = List.copyOf(dependencies);
    }

    @Override
    public String name() {
        return module.name() + ":bundleRelease";
    }

    @Override
    public List<String> dependencies() {
        return dependencies;
    }

    @Override
    public TaskIO io() {
        return new TaskIO(List.of(linkBundle.apkBase()), List.of(dexDirectory),
                Map.of("module", module.name()),
                List.of(bundle()), TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        Path exited = bundle();
        Files.createDirectories(exited.getParent());
        Path temporary = exited.resolveSibling(exited.getFileName() + ".part");

        // 1. Le squelette : les entrées de la liaison proto, RELAYÉES à leur
        //    place de bundle (manifeste, table, ressources, assets).
        TreeMap<String, byte[]> entries = new TreeMap<>();
        try (ZipInputStream zip = new ZipInputStream(
                Files.newInputStream(linkBundle.apkBase()))) {
            ZipEntry entered;
            while ((entered = zip.getNextEntry()) != null) {
                if (entered.isDirectory()) {
                    continue;
                }
                String name = entered.getName();
                if (name.equals("AndroidManifest.xml")) {
                    entries.put("base/manifest/AndroidManifest.xml",
                            zip.readAllBytes());
                } else if (name.equals("resources.pb")) {
                    entries.put("base/resources.pb", zip.readAllBytes());
                } else if (name.startsWith("res/") || name.startsWith("assets/")) {
                    entries.put("base/" + name, zip.readAllBytes());
                }
                // Le reste (resources.arsc, dex éventuel de la liaison) : la
                // liaison proto n'en produit pas pour ce qui nous intéresse.
            }
        }
        if (!entries.containsKey("base/manifest/AndroidManifest.xml")) {
            throw new IOException(context.texts().bundleManifestMissing(
                    module.name()));
        }

        // 2. Les dex : minifiés (ou du debug), en base/dex/.
        List<Path> filesDex = new ArrayList<>();
        try (DirectoryStream<Path> walk = Files.newDirectoryStream(
                dexDirectory, "classes*.dex")) {
            walk.forEach(filesDex::add);
        }
        filesDex.sort(Comparator.comparingInt(BundleReleaseTask::indexDex));
        if (filesDex.isEmpty()) {
            throw new IOException(context.texts()
                    .dexMissingAtPackaging(dexDirectory.toString()));
        }
        int index = 0;
        for (Path fileDex : filesDex) {
            entries.put("base/dex/" + nameDex(index++),
                    Files.readAllBytes(fileDex));
        }

        // 3. BundleConfig.pb : la configuration minimale, encodée à la main
        //    (le format protobuf filaire — Bundletool{version} du champ 1).
        entries.put("BundleConfig.pb", bundleConfig());

        // 4. L'assemblage (entrées triées, horodatage fixe — déterminisme).
        try (ZipOutputStream zip = new ZipOutputStream(
                Files.newOutputStream(temporary))) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                ZipEntry entered = new ZipEntry(entry.getKey());
                entered.setTime(315532800000L);
                zip.putNextEntry(entered);
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }

        // 5. La signature JAR du bundle (le geste de jarsigner — v1 seule,
        //    avec la clé release : le Play lit le manifeste signé).
        signBundle(temporary, context);

        try {
            Files.move(temporary, exited, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException stepAtomic) {
            Files.move(temporary, exited, StandardCopyOption.REPLACE_EXISTING);
        }
        context.logger().lifecycle(context.texts().bundleAssembled(
                exited.getFileName().toString(),
                context.texts().readableSize(Files.size(exited))));
    }

    /** Le bundle signé (outputs/bundle/release/<module>-release.aab). */
    Path bundle() {
        return layout.outputsDir(module.name()).resolve("bundle")
                .resolve(ProjectLayout.VARIANT_RELEASE)
                .resolve(ProjectLayout.flatModuleName(module.name())
                        + "-release.aab");
    }

    /**
     * BundleConfig.pb minimale, encodée à la main : le filaire protobuf du
     * message {@code BundleConfig { Bundletool bundletool = 1; }} avec
     * {@code Bundletool { string version = 2; }} portant la version du
     * moteur — les numéros de champs du proto public de bundletool
     * (vérifiés contre la classe {@code Config$Bundletool} embarquée :
     * version vit au champ 2).
     */
    private static byte[] bundleConfig() {
        String version = jo.forge.engine.EngineVersion.CURRENT;
        byte[] text = version.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] inner = new byte[2 + text.length];
        inner[0] = 0x12; // champ 2 (version), filaire 2
        inner[1] = (byte) text.length;
        System.arraycopy(text, 0, inner, 2, text.length);
        byte[] outer = new byte[2 + inner.length];
        outer[0] = 0x0A; // champ 1 (bundletool), filaire 2
        outer[1] = (byte) inner.length;
        System.arraycopy(inner, 0, outer, 2, inner.length);
        return outer;
    }

    /**
     * La signature JAR (v1) du bundle : apksig avec la clé de la VARIANTE —
     * la même configuration que la signature de l'APK release (le signingConfig
     * du modèle, la clé de débogage sinon, AVERTISSEMENT DIT).
     */
    private void signBundle(Path target, TaskContext context) throws IOException {
        // Le signeur lit un FICHIER et écrit un FICHIER : le provisoire signé
        // remplace le provisoire non signé.
        Path signed = Files.createTempFile(target.getParent(), "bundle-", ".part");
        ApkSigner.SignerConfig config;
        if (module.android().orElseThrow().release().signingStoreFile() != null) {
            config = new SignApkTask(module, layout, null,
                    ProjectLayout.VARIANT_RELEASE, "signRelease")
                    .releaseConfigForBundle(context);
        } else {
            context.logger().warn(context.texts().releaseSignedWithDebugKey(
                    module.name()));
            DebugKeyStore keys = new DebugKeyStore(layout.root().resolve(".forge"));
            DebugKeyStore.Key key = keys.loadOrGenerate();
            config = new ApkSigner.SignerConfig.Builder(
                    DebugKeyStore.ALIAS, key.priv(), List.of(key.certificate()))
                    .build();
        }
        ApkSigner signer = new ApkSigner.Builder(List.of(config))
                .setInputApk(target.toFile())
                .setOutputApk(signed.toFile())
                .setV1SigningEnabled(true)
                .setV2SigningEnabled(false)
                .setV3SigningEnabled(false)
                .setMinSdkVersion(1)
                .build();
        try {
            signer.sign();
        } catch (Exception failure) {
            throw new IOException(context.texts().bundleSigningFailed(
                    module.name(), failure.getMessage()), failure);
        }
        Files.move(signed, target, StandardCopyOption.REPLACE_EXISTING);
    }

    /** L'indice numérique d'un nom {@code classes.dex} / {@code classes2.dex}… */
    private static int indexDex(Path file) {
        String name = file.getFileName().toString();
        if (name.equals("classes.dex")) {
            return 0;
        }
        try {
            return Integer.parseInt(name.substring("classes".length(),
                    name.length() - ".dex".length()));
        } catch (NumberFormatException stepIndex) {
            return Integer.MAX_VALUE;
        }
    }

    /** Nom bundle du i-ème dex : {@code classes.dex}, {@code classes2.dex}… */
    private static String nameDex(int index) {
        return index == 0 ? "classes.dex" : "classes" + (index + 1) + ".dex";
    }
}
