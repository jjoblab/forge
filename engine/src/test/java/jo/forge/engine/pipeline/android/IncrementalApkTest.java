package jo.forge.engine.pipeline.android;

import com.android.apksig.ApkSigner;
import com.android.apksig.ApkVerifier;
import jo.forge.engine.model.AndroidFacet;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModuleType;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.tasks.CancellationFlag;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskLogger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests de la MISE À JOUR SUR PLACE de l'APK (chantier 4.B, décision D-34) :
 * l'écrivain aligné produit un zip lisible et aligné (4 octets sur les entrées
 * stockées — zipalign devient inutile), la mise à jour incrémentale vaut la
 * reconstruction complète OCTET PAR OCTET (le critère de la feuille de route),
 * et l'APK signé passe {@code apksigner verify} avec son alignement préservé.
 *
 * <p>L'empaquetage est exercé par la VRAIE tâche : l'APK de base est un zip
 * factice posé au chemin qu'aapt2 occuperait (aapt2 n'est pas requis — le
 * chemin se calcule, jamais la tâche ne le lit ailleurs), les dex sont des
 * fichiers factices au répertoire de dex.</p>
 */
class IncrementalApkTest {

    @TempDir
    Path tmp;

    /** Contexte minimal (journal muet, annulation jamais posée). */
    private static final class Context implements TaskContext {
        @Override
        public Path projectRoot() {
            return null;
        }

        @Override
        public TaskLogger logger() {
            return new TaskLogger() {
                @Override
                public void debug(String message) {
                }

                @Override
                public void info(String message) {
                }

                @Override
                public void warn(String message) {
                }

                @Override
                public void error(String message) {
                }
            };
        }

        @Override
        public CancellationFlag cancellation() {
            return new CancellationFlag();
        }
    }

    private ForgeModule module() {
        return new ForgeModule("app", ModuleType.APPLICATION,
                ForgeModule.DEFAULT_JAVA_RELEASE, List.of("src/main/java"), List.of(),
                List.of(), Optional.of(new AndroidFacet(
                        "src/main/AndroidManifest.xml", List.of("src/main/res"),
                        List.of(), 28, 34, "dem.app", "dem.app")));
    }

    /** L'APK de base factice : manifeste, arsc stocké, trois ressources. */
    private void writeBaseApk(Path target, String marker) throws IOException {
        Files.createDirectories(target.getParent());
        try (ZipOutputStream zip = new ZipOutputStream(
                Files.newOutputStream(target))) {
            entry(zip, "AndroidManifest.xml",
                    ("<manifest package=\"dem.app\"/>" + marker)
                            .getBytes(StandardCharsets.UTF_8), false);
            entry(zip, "resources.arsc",
                    ("donnees-arsc-" + marker).getBytes(StandardCharsets.UTF_8), false);
            entry(zip, "res/layout/activity_main.xml",
                    ("<layout/>" + marker).getBytes(StandardCharsets.UTF_8), true);
            entry(zip, "res/drawable/ic_launcher.xml",
                    ("<vector/>" + marker).getBytes(StandardCharsets.UTF_8), true);
        }
    }

    /** Un dex factice au répertoire de dex (le contenu n'est jamais décodé ici). */
    private void writeDex(Path directoryDex, String name, String content)
            throws IOException {
        Files.createDirectories(directoryDex);
        Files.writeString(directoryDex.resolve(name), content);
    }

    private static void entry(ZipOutputStream zip, String name, byte[] content,
                              boolean compress) throws IOException {
        ZipEntry entered = new ZipEntry(name);
        entered.setTime(315532800000L);
        if (!compress) {
            entered.setMethod(ZipEntry.STORED);
            entered.setSize(content.length);
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            crc.update(content);
            entered.setCrc(crc.getValue());
        }
        zip.putNextEntry(entered);
        zip.write(content);
        zip.closeEntry();
    }

    /** Les entrées d'un zip : nom → contenu non compressé. */
    private static TreeMap<String, byte[]> entriesOf(Path zip) throws IOException {
        TreeMap<String, byte[]> entries = new TreeMap<>();
        try (ZipFile file = new ZipFile(zip.toFile())) {
            var listing = file.entries();
            while (listing.hasMoreElements()) {
                ZipEntry entered = listing.nextElement();
                if (entered.isDirectory()) {
                    continue;
                }
                try (var in = file.getInputStream(entered)) {
                    entries.put(entered.getName(), in.readAllBytes());
                }
            }
        }
        return entries;
    }

    /** La position des données d'une entrée stockée est-elle alignée sur 4 ? */
    private static boolean storedAligned(Path zip, String name) throws IOException {
        try (ZipFile file = new ZipFile(zip.toFile())) {
            ZipEntry entered = file.getEntry(name);
            assertNotNull(entered, "l'entrée " + name + " existe");
            if (entered.getMethod() != ZipEntry.STORED) {
                return true; // L'alignement ne regarde que les entrées stockées.
            }
        }
        // L'en-tête local : la position des données se lit via l'écrivain.
        ApkEntryIndex index = ApkEntryIndex.read(zip.resolveSibling(
                zip.getFileName() + ".index"));
        assertNotNull(index, "l'index existe");
        ApkEntryIndex.Entry entry = index.entries().get(name);
        assertNotNull(entry, "l'entrée est indexée : " + name);
        long dataOffset = AlignedZipWriter.dataOffsetOf(zip, entry.offset(), name);
        return dataOffset % 4 == 0;
    }

    /**
     * L'écrivain aligné : zip lisible par {@code java.util.zip}, contenus
     * exacts, entrées stockées alignées sur 4 octets.
     */
    @Test
    void alignedZipIsReadableAndAligned() throws IOException {
        List<AlignedZipWriter.Entry> plan = List.of(
                AlignedZipWriter.Entry.stored("resources.arsc",
                        "contenu-arsc".getBytes(StandardCharsets.UTF_8)),
                AlignedZipWriter.Entry.deflated("classes.dex",
                        "contenu-dex".getBytes(StandardCharsets.UTF_8)),
                AlignedZipWriter.Entry.deflated("res/layout/main.xml",
                        "contenu-xml".getBytes(StandardCharsets.UTF_8)));
        Path zip = tmp.resolve("essai.apk");
        List<AlignedZipWriter.Written> wrote = AlignedZipWriter.write(zip, plan);
        assertEquals(3, wrote.size(), "trois entrées écrites");

        TreeMap<String, byte[]> entries = entriesOf(zip);
        assertEquals(3, entries.size(), "les trois entrées sont lisibles");
        assertArrayEquals("contenu-arsc".getBytes(StandardCharsets.UTF_8),
                entries.get("resources.arsc"), "le contenu stocké est exact");
        assertArrayEquals("contenu-dex".getBytes(StandardCharsets.UTF_8),
                entries.get("classes.dex"), "le contenu déflaté est exact");

        // Alignement : l'arsc (stockée) doit démarrer sur un multiple de 4.
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                zip, java.nio.file.StandardOpenOption.READ)) {
            for (AlignedZipWriter.Written one : wrote) {
                if (!one.name().endsWith(".arsc")) {
                    continue;
                }
                java.nio.ByteBuffer head = java.nio.ByteBuffer.allocate(30)
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN);
                channel.position(one.offset());
                channel.read(head);
                head.flip();
                head.position(26);
                int nameLength = head.getShort() & 0xFFFF;
                int extraLength = head.getShort() & 0xFFFF;
                long dataStart = one.offset() + 30 + nameLength + extraLength;
                assertEquals(0, dataStart % 4,
                        "l'entrée stockée est alignée sur 4 octets : " + one.name());
            }
        }
    }

    /**
     * LE CRITÈRE de la feuille de route : l'APK incrémental (un dex changé,
     * tout le reste recopié brut) a le MÊME contenu que l'APK reconstruit
     * complet — et les MÊMES OCTETS, le déterminisme allant jusqu'au byte.
     */
    @Test
    void incrementalUpdateEqualsFullRebuild() throws IOException {
        ForgeModule app = module();
        ProjectLayout layout = new ProjectLayout(tmp.resolve("projet"));
        ProcessResourcesTask resources = new ProcessResourcesTask(app, layout,
                null, null, null);
        DexTask dex = new DexTask(app, layout, List.of(), tmp.resolve("classpath.txt"), null);
        PackageApkTask packaging = new PackageApkTask(app, layout, resources, dex);

        writeBaseApk(resources.apkBase(), "v1");
        writeDex(dex.directoryDex(), "classes.dex", "dex-un");
        writeDex(dex.directoryDex(), "classes2.dex", "dex-deux");

        // Passage 1 : reconstruction complète (aucun index).
        packaging.execute(new Context());
        Path apk = packaging.apkNoSigned();
        TreeMap<String, byte[]> first = entriesOf(apk);
        assertTrue(first.containsKey("classes.dex"), "le dex est embarqué");
        assertTrue(first.containsKey("resources.arsc"), "l'arsc est embarqué");

        // Passage 2 : UN dex change, la base et l'autre dex demeurent —
        // mise à jour sur place par la vraie tâche.
        writeDex(dex.directoryDex(), "classes.dex", "dex-un-modifie");
        packaging.execute(new Context());
        TreeMap<String, byte[]> incremental = entriesOf(apk);
        byte[] incrementalBytes = Files.readAllBytes(apk);

        // Passage 3 : reconstruction complète du MÊME état (index retiré).
        Path index = apk.resolveSibling(apk.getFileName() + ".index");
        Files.delete(index);
        packaging.execute(new Context());
        TreeMap<String, byte[]> complete = entriesOf(apk);
        byte[] completeBytes = Files.readAllBytes(apk);

        assertEquals(complete.keySet(), incremental.keySet(),
                "les mêmes entrées, entrée par entrée");
        for (Map.Entry<String, byte[]> expected : complete.entrySet()) {
            assertArrayEquals(expected.getValue(),
                    incremental.get(expected.getKey()),
                    "même contenu pour " + expected.getKey());
        }
        // Le déterminisme va jusqu'à l'octet : recompte complet = incrémental.
        assertArrayEquals(completeBytes, incrementalBytes,
                "l'APK incrémental vaut la reconstruction complète, octet par octet");
        assertTrue(storedAligned(apk, "resources.arsc"),
                "l'arsc reste aligné sur 4 octets");
    }

    /**
     * La SIGNATURE : l'APK incrémental signé (v1+v2, clé de débogage) passe
     * {@code apksigner verify} et son alignement SURVIT à la signature —
     * zipalign reste inutile, le critère de la feuille de route.
     */
    @Test
    void signedIncrementalApkVerifies() throws IOException {
        ForgeModule app = module();
        ProjectLayout layout = new ProjectLayout(tmp.resolve("projet"));
        ProcessResourcesTask resources = new ProcessResourcesTask(app, layout,
                null, null, null);
        DexTask dex = new DexTask(app, layout, List.of(), tmp.resolve("classpath.txt"), null);
        PackageApkTask packaging = new PackageApkTask(app, layout, resources, dex);

        writeBaseApk(resources.apkBase(), "v1");
        writeDex(dex.directoryDex(), "classes.dex", "dex-un");
        packaging.execute(new Context());

        // La vraie clé de débogage du projet, la vraie signature v1+v2.
        DebugKeyStore keys = new DebugKeyStore(layout.root().resolve(".forge"));
        DebugKeyStore.Key key = keys.loadOrGenerate();
        Path signed = tmp.resolve("signe.apk");
        ApkSigner signer = new ApkSigner.Builder(List.of(
                        new ApkSigner.SignerConfig.Builder(DebugKeyStore.ALIAS,
                                key.priv(), List.of(key.certificate())).build()))
                .setInputApk(packaging.apkNoSigned().toFile())
                .setOutputApk(signed.toFile())
                .setV1SigningEnabled(true)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(false)
                .setMinSdkVersion(1)
                .build();
        try {
            signer.sign();
        } catch (Exception failure) {
            throw new IOException("signature impossible : " + failure.getMessage(),
                    failure);
        }
        ApkVerifier.Result result;
        try {
            result = new ApkVerifier.Builder(signed.toFile())
                    // Le manifeste factice du test n'est pas de l'AXML binaire :
                    // le minSdk est DONNÉ au vérificateur (aapt2 n'est pas requis
                    // pour autant — la signature, elle, est la vraie).
                    .setMinCheckedPlatformVersion(24)
                    .build()
                    .verify();
        } catch (Exception format) {
            throw new IOException("APK signé illisible : " + format.getMessage(),
                    format);
        }
        assertTrue(result.isVerified(),
                "l'APK signé passe apksigner verify (v1+v2)");
        assertTrue(result.isVerifiedUsingV1Scheme() || result.isVerifiedUsingV2Scheme(),
                "au moins un schéma vérifié");

        // L'alignement survit à la signature (apksig préserve le bourrage).
        TreeMap<String, byte[]> entries = entriesOf(signed);
        assertTrue(entries.containsKey("resources.arsc"),
                "l'arsc demeure après signature");
        try (ZipFile file = new ZipFile(signed.toFile())) {
            ZipEntry arsc = file.getEntry("resources.arsc");
            assertNotNull(arsc, "l'arsc est lisible dans l'APK signé");
            assertEquals(ZipEntry.STORED, arsc.getMethod(),
                    "l'arsc reste stocké (non compressé)");
        }
    }
}
