package jo.forge.fidelity;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Le lecteur DEX minimal du banc de fidélité (chantier 5) : pour chaque
 * fichier {@code classes*.dex} d'un APK, la liste des classes avec leurs
 * CHAMPS et MÉTHODES (signatures seules — les CORPS diffèrent forcément entre
 * ECJ et javac, la feuille de route les exclut de la comparaison).
 *
 * <p>Le format DEX est lu directement (en-tête, {@code string_ids},
 * {@code type_ids}, {@code proto_ids}, {@code field_ids}, {@code method_ids},
 * {@code class_defs}, {@code class_data}) — aucun outil externe, la
 * comparaison est déterministe et reproductible. La surface lue est
 * exactement ce que le banc compare, rien de plus.</p>
 */
public final class DexAnalysis {

    private DexAnalysis() {
    }

    /** Une classe dex : son type, ses champs et méthodes déclarés (signatures). */
    public record DexClass(String type, List<String> fields, List<String> methods) {
    }

    /**
     * Toutes les classes de tous les fichiers dex d'un APK, triées par type —
     * la CARTE de classes que le banc compare.
     *
     * @param apk le fichier APK.
     * @return les classes, par type de classe (ex. {@code Lcom/exemple/Main;}).
     * @throws IOException si l'APK ou un dex est illisible.
     */
    public static Map<String, DexClass> classesOf(Path apk) throws IOException {
        Map<String, DexClass> classes = new HashMap<>();
        try (ZipFile zip = new ZipFile(apk.toFile())) {
            List<ZipEntry> entries = zip.stream()
                    .filter(e -> e.getName().matches("classes\\d*\\.dex"))
                    .sorted(java.util.Comparator.comparing(ZipEntry::getName))
                    .map(e -> (ZipEntry) e)
                    .toList();
            for (ZipEntry in : entries) {
                ByteBuffer dex = ByteBuffer.wrap(zip.getInputStream(in).readAllBytes())
                        .order(ByteOrder.LITTLE_ENDIAN);
                classes.putAll(readDex(dex));
            }
        }
        return classes;
    }

    /** proto_id : type de retour et paramètres (indices résolus en types). */
    private record Proto(String result, List<String> parameters) {
    }

    /** field_id : classe porteuse, type, nom. */
    private record FieldRef(String className, String type, String name) {
    }

    /** method_id : classe porteuse, proto, nom. */
    private record MethodRef(String className, Proto proto, String name) {
    }

    /**
     * Lit UN fichier dex : les class_defs et, pour chaque classe, ses champs
     * et méthodes déclarés.
     */
    private static Map<String, DexClass> readDex(ByteBuffer dex) {
        // En-tête : magic (8), checksum (4), signature (23), file_size (4),
        // header_size (4), endian_tag (4)… les compteurs suivent.
        dex.position(56);
        long stringCount = dex.getInt() & 0xFFFFFFFFL;
        int stringsOff = dex.getInt();
        long typeCount = dex.getInt() & 0xFFFFFFFFL;
        int typesOff = dex.getInt();
        long protoCount = dex.getInt() & 0xFFFFFFFFL;
        int protosOff = dex.getInt();
        long fieldCount = dex.getInt() & 0xFFFFFFFFL;
        int fieldsOff = dex.getInt();
        long methodCount = dex.getInt() & 0xFFFFFFFFL;
        int methodsOff = dex.getInt();
        long classDefCount = dex.getInt() & 0xFFFFFFFFL;
        int classDefsOff = dex.getInt();

        String[] strings = new String[(int) stringCount];
        for (int i = 0; i < stringCount; i++) {
            dex.position(stringsOff + 4 * i);
            int offset = dex.getInt();
            strings[i] = readMutf8(dex, offset);
        }
        String[] types = new String[(int) typeCount];
        for (int i = 0; i < typeCount; i++) {
            dex.position(typesOff + 4 * i);
            types[i] = strings[dex.getInt()];
        }
        // protos : (shorty_idx, return_type_idx, parameters_off)
        Proto[] protos = new Proto[(int) protoCount];
        for (int i = 0; i < protoCount; i++) {
            dex.position(protosOff + 12 * i);
            dex.getInt(); // shorty_idx : uint de 4 octets (un short désynchronisait tout)
            String result = types[dex.getInt()];
            int parametersOff = dex.getInt();
            List<String> parameters = new ArrayList<>();
            if (parametersOff != 0) {
                int saved = dex.position();
                dex.position(parametersOff);
                int count = dex.getInt();
                for (int p = 0; p < count; p++) {
                    // type_list : la taille en uint, puis les indices en USHORT.
                    parameters.add(types[dex.getShort() & 0xFFFF]);
                }
                dex.position(saved);
            }
            protos[i] = new Proto(result, parameters);
        }
        // field_ids : (class_idx, type_idx, name_idx)
        FieldRef[] fields = new FieldRef[(int) fieldCount];
        for (int i = 0; i < fieldCount; i++) {
            dex.position(fieldsOff + 8 * i);
            String className = types[dex.getShort() & 0xFFFF];
            String type = types[dex.getShort() & 0xFFFF];
            String name = strings[dex.getInt()];
            fields[i] = new FieldRef(className, type, name);
        }
        // method_ids : (class_idx, proto_idx, name_idx)
        MethodRef[] methods = new MethodRef[(int) methodCount];
        for (int i = 0; i < methodCount; i++) {
            dex.position(methodsOff + 8 * i);
            String className = types[dex.getShort() & 0xFFFF];
            Proto proto = protos[dex.getShort() & 0xFFFF];
            String name = strings[dex.getInt()];
            methods[i] = new MethodRef(className, proto, name);
        }
        // class_defs : (class_idx, access_flags, superclass_idx, interfaces_off,
        // source_file_idx, annotations_off, class_data_off, static_values_off)
        Map<String, DexClass> classes = new LinkedHashMap<>();
        for (int c = 0; c < classDefCount; c++) {
            dex.position(classDefsOff + 32 * c);
            String type = types[dex.getInt()];
            dex.getInt(); // access
            dex.getInt(); // superclass
            dex.getInt(); // interfaces_off
            dex.getInt(); // source_file_idx
            dex.getInt(); // annotations_off
            int classDataOff = dex.getInt();
            List<String> classFields = new ArrayList<>();
            List<String> classMethods = new ArrayList<>();
            if (classDataOff != 0) {
                int saved = dex.position();
                dex.position(classDataOff);
                // class_data_item : QUATRE listes (champs statiques, champs
                // d'instance, méthodes directes, virtuelles) — chacune
                // recommence à un index ABSOLU, les suivants étant des
                // différences BRUTES au précédent (spécification dex : « the
                // index of the first element in a list is represented as the
                // absolute value » — mesuré : les traiter en deux listes
                // continues désynchronisait la dernière classe du dex).
                long staticFieldCount = uleb128(dex);
                long instanceFieldCount = uleb128(dex);
                long directMethodCount = uleb128(dex);
                long virtualMethodCount = uleb128(dex);
                readFields(dex, fields, type, staticFieldCount, classFields);
                readFields(dex, fields, type, instanceFieldCount, classFields);
                readMethods(dex, methods, type, directMethodCount, classMethods);
                readMethods(dex, methods, type, virtualMethodCount, classMethods);
                dex.position(saved);
            }
            classFields.sort(String::compareTo);
            classMethods.sort(String::compareTo);
            classes.put(type, new DexClass(type, classFields, classMethods));
        }
        return classes;
    }

    /** Une liste d'encoded_field : premier index ABSOLU, suivants en différences. */
    private static void readFields(ByteBuffer dex, FieldRef[] fields, String type,
                                   long count, List<String> of) {
        long index = 0;
        for (int i = 0; i < count; i++) {
            long diff = uleb128(dex);
            uleb128(dex); // access_flags : hors comparaison (signatures seules)
            index = i == 0 ? diff : index + diff;
            FieldRef field = fields[(int) index];
            if (field.className().equals(type)) {
                of.add(field.type() + " " + field.name());
            }
        }
    }

    /** Une liste d'encoded_method : premier index ABSOLU, suivants en différences. */
    private static void readMethods(ByteBuffer dex, MethodRef[] methods, String type,
                                     long count, List<String> of) {
        long index = 0;
        for (int i = 0; i < count; i++) {
            long diff = uleb128(dex);
            uleb128(dex); // access_flags
            uleb128(dex); // code_off
            index = i == 0 ? diff : index + diff;
            MethodRef method = methods[(int) index];
            if (method.className().equals(type)) {
                of.add(method.name() + "("
                        + String.join("", method.proto().parameters()) + ")"
                        + method.proto().result());
            }
        }
    }

    /**
     * Une chaîne MUTF-8 du dex : longueur uleb128 puis les octets (le 0xC0 0x80
     * encodé du NUL, les paires de substitution décodées naïvement — pour la
     * COMPARAISON, l'identité octet à octet des chaînes suffit, on ne décode
     * pas les substituts).
     */
    private static String readMutf8(ByteBuffer dex, int offset) {
        dex.position(offset);
        int length = (int) uleb128(dex);
        byte[] bytes = new byte[length];
        dex.get(bytes);
        // Le terminateur nul attendu par la spec : consommé silencieusement.
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static long uleb128(ByteBuffer dex) {
        long result = 0;
        int shift = 0;
        int b;
        do {
            b = dex.get() & 0xFF;
            result |= (long) (b & 0x7F) << shift;
            shift += 7;
        } while ((b & 0x80) != 0);
        return result;
    }
}
