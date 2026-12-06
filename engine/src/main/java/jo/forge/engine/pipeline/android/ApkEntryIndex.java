package jo.forge.engine.pipeline.android;

import jo.forge.json.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.TreeMap;

/**
 * L'index d'un APK empaqueté (chantier 4.B, décision D-34) — le fichier voisin
 * {@code unsigned.apk.index} qui mémorise, entrée par entrée, l'empreinte du
 * CONTENU non compressé, la méthode, les tailles et la position d'en-tête local
 * du build précédent. C'est lui qui rend la mise à jour sur place possible :
 * une entrée de même contenu est RECOPIÉE BRUTE (octets compressés d'origine),
 * sans décompression ni recompression.
 *
 * <p>Honnêteté : un index absent, illisible ou d'un autre format vaut
 * {@code null} — l'appelant reconstruit l'APK complet, jamais un résultat
 * déduit d'un index qui mentirait. L'index n'est PAS une sortie de l'oracle :
 * sa perte ne coûte qu'une reconstruction complète, la prochaine mise à jour
 * le réécrit.</p>
 *
 * <p>Le groupe d'une entrée ({@code b} base aapt2, {@code d} dex,
 * {@code j} ressource Java) sert au raccuci « APK de base inchangé » : quand
 * l'empreinte du FICHIER de base est la même, ses entrées ne sont même pas
 * relues — le fichier entier n'a pas changé, ses entrées non plus.</p>
 */
final class ApkEntryIndex {

    /** La version du format de l'index. */
    private static final int FORMAT = 1;

    /** L'empreinte du fichier APK de base (aapt2) du build indexé. */
    private final String apkBaseSha256;

    /** Les entrées indexées, par nom (triées — l'ordre du fichier). */
    private final TreeMap<String, Entry> entries;

    /**
     * Une entrée indexée.
     *
     * @param name           le nom de l'entrée.
     * @param group          le groupe ({@code b} base, {@code d} dex, {@code j} Java).
     * @param sha256         l'empreinte du contenu NON COMPRESSÉ.
     * @param method         la méthode (0 stockée, 8 déflatée).
     * @param crc            le CRC-32 du contenu non compressé.
     * @param size           la taille non compressée.
     * @param compressedSize la taille des octets portés.
     * @param offset         la position de l'en-tête local dans l'APK.
     */
    record Entry(String name, String group, String sha256, int method, long crc,
                 long size, long compressedSize, long offset) {
    }

    ApkEntryIndex(String apkBaseSha256, TreeMap<String, Entry> entries) {
        this.apkBaseSha256 = apkBaseSha256;
        this.entries = entries;
    }

    String apkBaseSha256() {
        return apkBaseSha256;
    }

    TreeMap<String, Entry> entries() {
        return entries;
    }

    /**
     * Lit un index : {@code null} si le fichier est absent, illisible ou d'un
     * autre format — l'appelant reconstruit alors l'APK complet.
     *
     * @param file le fichier d'index.
     * @return l'index, ou {@code null}.
     */
    static ApkEntryIndex read(Path file) {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            Object parsed = Json.parse(Files.readString(file, StandardCharsets.UTF_8));
            if (!(parsed instanceof Map<?, ?> root)
                    || !(root.get("format") instanceof Number format)
                    || format.intValue() != FORMAT) {
                return null;
            }
            if (!(root.get("apkBase") instanceof String apkBase)
                    || !(root.get("entries") instanceof Map<?, ?> mapped)) {
                return null;
            }
            TreeMap<String, Entry> entries = new TreeMap<>();
            for (Map.Entry<?, ?> entry : mapped.entrySet()) {
                if (!(entry.getKey() instanceof String name)
                        || !(entry.getValue() instanceof Map<?, ?> fields)) {
                    return null;
                }
                if (!(fields.get("g") instanceof String group)
                        || !(fields.get("sha") instanceof String sha)
                        || !(fields.get("m") instanceof Number method)
                        || !(fields.get("crc") instanceof Number crc)
                        || !(fields.get("size") instanceof Number size)
                        || !(fields.get("csize") instanceof Number csize)
                        || !(fields.get("off") instanceof Number off)) {
                    return null;
                }
                entries.put(name, new Entry(name, group, sha, method.intValue(),
                        crc.longValue(), size.longValue(), csize.longValue(),
                        off.longValue()));
            }
            return new ApkEntryIndex(apkBase, entries);
        } catch (IOException | RuntimeException unreadable) {
            return null; // Illisible : reconstruction complète, honnête.
        }
    }

    /**
     * Écrit l'index (atomiquement) à côté de l'APK.
     *
     * @param file le fichier d'index.
     * @throws IOException si l'écriture échoue.
     */
    void write(Path file) throws IOException {
        Map<String, Object> root = new java.util.LinkedHashMap<>();
        root.put("format", FORMAT);
        root.put("apkBase", apkBaseSha256);
        Map<String, Object> mapped = new TreeMap<>();
        for (Map.Entry<String, Entry> entry : entries.entrySet()) {
            Map<String, Object> fields = new java.util.LinkedHashMap<>();
            fields.put("g", entry.getValue().group());
            fields.put("sha", entry.getValue().sha256());
            fields.put("m", entry.getValue().method());
            fields.put("crc", entry.getValue().crc());
            fields.put("size", entry.getValue().size());
            fields.put("csize", entry.getValue().compressedSize());
            fields.put("off", entry.getValue().offset());
            mapped.put(entry.getKey(), fields);
        }
        root.put("entries", mapped);
        Path temporary = file.resolveSibling(file.getFileName() + ".part");
        Files.writeString(temporary, Json.write(root));
        try {
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException stepAtomic) {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
