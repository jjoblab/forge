package jo.forge.engine.pipeline.android;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Les PRÉBUILTS de l'agent natif (chantier 9, étape 2, D-40) : chaque
 * {@code libforgeswap.so} embarquée dans les APK debug est vérifiée — magie
 * ELF, MACHINE attendue de son ABI (un prébuilt écrasé par un autre est le
 * genre d'erreur qui ne se voit QUE sur l'appareil), et EMPREINTE contre
 * {@code swap/native/sha256.txt} (le contrat du script de reconstruction).
 *
 * <p>L'alignement 16 KiB des segments LOAD (les appareils à pages de 16 KiB
 * refusent un .so aligné 4 Ko — la leçon du prébuilt aapt2) est audité au
 * passage : le programme du test lit l'en-tête du programme ELF.</p>
 */
class SwapNativeTest {

    /** Les machines ELF attendues par ABI (e_machine, offset 18, u2 LE). */
    private static final Map<String, Integer> MACHINES = Map.of(
            "arm64-v8a", 0xB7,   // EM_AARCH64
            "armeabi-v7a", 40,   // EM_ARM
            "x86_64", 62,        // EM_X86_64
            "x86", 3);           // EM_386

    @BeforeAll
    static void laRessourceDoitExister() {
        Assumptions.assumeTrue(SwapLibrary.available(),
                "ressource d'échange absente du classpath (moteur construit "
                        + "sans SDK) — test ignoré");
    }

    @Test
    void chaquePrebuiltEstLElfDeSaMachine() throws IOException {
        for (String abi : SwapLibrary.ABIS) {
            byte[] so = SwapLibrary.nativeOf(abi);
            assertTrue(so.length > 4 && so[0] == 0x7F && so[1] == 'E'
                            && so[2] == 'L' && so[3] == 'F',
                    abi + " : magie ELF absente");
            int machine = (so[18] & 0xFF) | (so[19] & 0xFF) << 8;
            assertEquals(MACHINES.get(abi), machine,
                    abi + " : machine ELF inattendue (" + machine + ")");
        }
    }

    @Test
    void lesSegmentsSontAlignes16Kio() throws IOException {
        for (String abi : SwapLibrary.ABIS) {
            byte[] so = SwapLibrary.nativeOf(abi);
            // EI_CLASS (octet 4) : 1 = ELF32, 2 = ELF64 — les décalages des
            // en-têtes de programme ne sont PAS les mêmes (le premier essai
            // lisait la disposition 64 bits pour les 32 : armeabi-v7a et x86
            // n'y ont AUCUN segment, pris sur le fait).
            int classe = so[4];
            long phoff;
            int phentsize;
            int phnum;
            int offsetAlign;
            if (classe == 2) {
                phoff = u8(so, 32);
                phentsize = u2(so, 54);
                phnum = u2(so, 56);
                offsetAlign = 48; // p_align du programme 64 bits.
            } else {
                phoff = u4(so, 28);
                phentsize = u2(so, 42);
                phnum = u2(so, 44);
                offsetAlign = 28; // p_align du programme 32 bits.
            }
            boolean aligned = false;
            for (int i = 0; i < phnum; i++) {
                int type = u4(so, phoff + (long) phentsize * i);
                if (type != 1) {
                    continue; // PT_LOAD seul porte l'alignement.
                }
                long align = classe == 2
                        ? u8(so, phoff + (long) phentsize * i + offsetAlign)
                        : u4(so, phoff + (long) phentsize * i + offsetAlign);
                assertTrue(align >= 16 * 1024,
                        abi + " : segment LOAD aligné " + align
                                + " < 16 KiB — tué par SIGSEGV sur appareil "
                                + "16 KiB (la leçon du prébuilt aapt2)");
                aligned = true;
            }
            assertTrue(aligned, abi + " : aucun segment LOAD trouvé");
        }
    }

    @Test
    void lesEmpreintesSuiventLeContratDuScript() throws IOException,
            NoSuchAlgorithmException {
        Path contract = Path.of("..", "swap", "native", "sha256.txt")
                .toAbsolutePath().normalize();
        Assumptions.assumeTrue(Files.isRegularFile(contract),
                "contrat d'empreintes introuvable : " + contract);
        Map<String, String> told = new HashMap<>();
        for (String line : Files.readAllLines(contract,
                StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            String[] parts = line.strip().split("\\s+", 2);
            if (parts.length == 2) {
                told.put(Path.of(parts[1]).getFileName().toString(), parts[0]);
            }
        }
        for (String abi : SwapLibrary.ABIS) {
            String expected = told.get(abi + ".so");
            assertNotNull(expected, "l'empreinte de " + abi
                    + ".so manque au contrat : " + told.keySet());
            assertEquals(expected, sha256(SwapLibrary.nativeOf(abi)),
                    abi + " : le prébuilt embarqué a divergé du contrat — "
                            + "reconstruisez par swap/native/build.sh");
        }
    }

    @Test
    void laSourceEtLeScriptDeReconstructionSontAuDepot() {
        assertTrue(Files.isRegularFile(
                        Path.of("..", "swap", "native", "forgeswap.c")),
                "la source C de l'agent est au dépôt");
        assertTrue(Files.isRegularFile(
                        Path.of("..", "swap", "native", "build.sh")),
                "le script de reconstruction est au dépôt");
    }

    /** u2 petit-boutiste. */
    private static int u2(byte[] bytes, long offset) {
        return (bytes[(int) offset] & 0xFF) | (bytes[(int) offset + 1] & 0xFF) << 8;
    }

    /** u4 petit-boutiste. */
    private static int u4(byte[] bytes, long offset) {
        return (bytes[(int) offset] & 0xFF)
                | (bytes[(int) offset + 1] & 0xFF) << 8
                | (bytes[(int) offset + 2] & 0xFF) << 16
                | (bytes[(int) offset + 3] & 0xFF) << 24;
    }

    /** u8 petit-boutiste (borné aux tailles réelles des .so). */
    private static long u8(byte[] bytes, long offset) {
        long value = 0;
        for (int i = 7; i >= 0; i--) {
            value = (value << 8) | (bytes[(int) offset + i] & 0xFF);
        }
        return value;
    }

    /** SHA-256 hexadécimal. */
    private static String sha256(byte[] content) throws NoSuchAlgorithmException {
        byte[] hashed = MessageDigest.getInstance("SHA-256").digest(content);
        StringBuilder hex = new StringBuilder(hashed.length * 2);
        for (byte one : hashed) {
            hex.append(String.format("%02x", one));
        }
        return hex.toString();
    }
}
