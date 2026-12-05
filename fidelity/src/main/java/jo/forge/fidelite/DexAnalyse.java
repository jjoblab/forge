package jo.forge.fidelite;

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
public final class DexAnalyse {

    private DexAnalyse() {
    }

    /** Une classe dex : son type, ses champs et méthodes déclarés (signatures). */
    public record ClasseDex(String type, List<String> champs, List<String> methodes) {
    }

    /**
     * Toutes les classes de tous les fichiers dex d'un APK, triées par type —
     * la CARTE de classes que le banc compare.
     *
     * @param apk le fichier APK.
     * @return les classes, par type de classe (ex. {@code Lcom/exemple/Main;}).
     * @throws IOException si l'APK ou un dex est illisible.
     */
    public static Map<String, ClasseDex> classesDe(Path apk) throws IOException {
        Map<String, ClasseDex> classes = new HashMap<>();
        try (ZipFile zip = new ZipFile(apk.toFile())) {
            List<ZipEntry> entrees = zip.stream()
                    .filter(e -> e.getName().matches("classes\\d*\\.dex"))
                    .sorted(java.util.Comparator.comparing(ZipEntry::getName))
                    .map(e -> (ZipEntry) e)
                    .toList();
            for (ZipEntry entree : entrees) {
                ByteBuffer dex = ByteBuffer.wrap(zip.getInputStream(entree).readAllBytes())
                        .order(ByteOrder.LITTLE_ENDIAN);
                classes.putAll(lireDex(dex));
            }
        }
        return classes;
    }

    /** proto_id : type de retour et paramètres (indices résolus en types). */
    private record Proto(String retour, List<String> parametres) {
    }

    /** field_id : classe porteuse, type, nom. */
    private record ChampRef(String classe, String type, String nom) {
    }

    /** method_id : classe porteuse, proto, nom. */
    private record MethodeRef(String classe, Proto proto, String nom) {
    }

    /**
     * Lit UN fichier dex : les class_defs et, pour chaque classe, ses champs
     * et méthodes déclarés.
     */
    private static Map<String, ClasseDex> lireDex(ByteBuffer dex) {
        // En-tête : magic (8), checksum (4), signature (23), file_size (4),
        // header_size (4), endian_tag (4)… les compteurs suivent.
        dex.position(56);
        long nbStrings = dex.getInt() & 0xFFFFFFFFL;
        int stringsOff = dex.getInt();
        long nbTypes = dex.getInt() & 0xFFFFFFFFL;
        int typesOff = dex.getInt();
        long nbProtos = dex.getInt() & 0xFFFFFFFFL;
        int protosOff = dex.getInt();
        long nbFields = dex.getInt() & 0xFFFFFFFFL;
        int fieldsOff = dex.getInt();
        long nbMethods = dex.getInt() & 0xFFFFFFFFL;
        int methodsOff = dex.getInt();
        long nbClassDefs = dex.getInt() & 0xFFFFFFFFL;
        int classDefsOff = dex.getInt();

        String[] strings = new String[(int) nbStrings];
        for (int i = 0; i < nbStrings; i++) {
            dex.position(stringsOff + 4 * i);
            int offset = dex.getInt();
            strings[i] = lireMutf8(dex, offset);
        }
        String[] types = new String[(int) nbTypes];
        for (int i = 0; i < nbTypes; i++) {
            dex.position(typesOff + 4 * i);
            types[i] = strings[dex.getInt()];
        }
        // protos : (shorty_idx, return_type_idx, parameters_off)
        Proto[] protos = new Proto[(int) nbProtos];
        for (int i = 0; i < nbProtos; i++) {
            dex.position(protosOff + 12 * i);
            dex.getInt(); // shorty_idx : uint de 4 octets (un short désynchronisait tout)
            String retour = types[dex.getInt()];
            int parametersOff = dex.getInt();
            List<String> parametres = new ArrayList<>();
            if (parametersOff != 0) {
                int sauve = dex.position();
                dex.position(parametersOff);
                int nb = dex.getInt();
                for (int p = 0; p < nb; p++) {
                    // type_list : la taille en uint, puis les indices en USHORT.
                    parametres.add(types[dex.getShort() & 0xFFFF]);
                }
                dex.position(sauve);
            }
            protos[i] = new Proto(retour, parametres);
        }
        // field_ids : (class_idx, type_idx, name_idx)
        ChampRef[] champs = new ChampRef[(int) nbFields];
        for (int i = 0; i < nbFields; i++) {
            dex.position(fieldsOff + 8 * i);
            String classe = types[dex.getShort() & 0xFFFF];
            String type = types[dex.getShort() & 0xFFFF];
            String nom = strings[dex.getInt()];
            champs[i] = new ChampRef(classe, type, nom);
        }
        // method_ids : (class_idx, proto_idx, name_idx)
        MethodeRef[] methodes = new MethodeRef[(int) nbMethods];
        for (int i = 0; i < nbMethods; i++) {
            dex.position(methodsOff + 8 * i);
            String classe = types[dex.getShort() & 0xFFFF];
            Proto proto = protos[dex.getShort() & 0xFFFF];
            String nom = strings[dex.getInt()];
            methodes[i] = new MethodeRef(classe, proto, nom);
        }
        // class_defs : (class_idx, access_flags, superclass_idx, interfaces_off,
        // source_file_idx, annotations_off, class_data_off, static_values_off)
        Map<String, ClasseDex> classes = new LinkedHashMap<>();
        for (int c = 0; c < nbClassDefs; c++) {
            dex.position(classDefsOff + 32 * c);
            String type = types[dex.getInt()];
            dex.getInt(); // access
            dex.getInt(); // superclass
            dex.getInt(); // interfaces_off
            dex.getInt(); // source_file_idx
            dex.getInt(); // annotations_off
            int classDataOff = dex.getInt();
            List<String> champsClasse = new ArrayList<>();
            List<String> methodesClasse = new ArrayList<>();
            if (classDataOff != 0) {
                int sauve = dex.position();
                dex.position(classDataOff);
                // class_data_item : QUATRE listes (champs statiques, champs
                // d'instance, méthodes directes, virtuelles) — chacune
                // recommence à un index ABSOLU, les suivants étant des
                // différences BRUTES au précédent (spécification dex : « the
                // index of the first element in a list is represented as the
                // absolute value » — mesuré : les traiter en deux listes
                // continues désynchronisait la dernière classe du dex).
                long nbChampsStatiques = uleb128(dex);
                long nbChampsInstance = uleb128(dex);
                long nbMethodesDirectes = uleb128(dex);
                long nbMethodesVirtuelles = uleb128(dex);
                lireChamps(dex, champs, type, nbChampsStatiques, champsClasse);
                lireChamps(dex, champs, type, nbChampsInstance, champsClasse);
                lireMethodes(dex, methodes, type, nbMethodesDirectes, methodesClasse);
                lireMethodes(dex, methodes, type, nbMethodesVirtuelles, methodesClasse);
                dex.position(sauve);
            }
            champsClasse.sort(String::compareTo);
            methodesClasse.sort(String::compareTo);
            classes.put(type, new ClasseDex(type, champsClasse, methodesClasse));
        }
        return classes;
    }

    /** Une liste d'encoded_field : premier index ABSOLU, suivants en différences. */
    private static void lireChamps(ByteBuffer dex, ChampRef[] champs, String type,
                                   long nombre, List<String> dans) {
        long index = 0;
        for (int i = 0; i < nombre; i++) {
            long diff = uleb128(dex);
            uleb128(dex); // access_flags : hors comparaison (signatures seules)
            index = i == 0 ? diff : index + diff;
            ChampRef champ = champs[(int) index];
            if (champ.classe().equals(type)) {
                dans.add(champ.type() + " " + champ.nom());
            }
        }
    }

    /** Une liste d'encoded_method : premier index ABSOLU, suivants en différences. */
    private static void lireMethodes(ByteBuffer dex, MethodeRef[] methodes, String type,
                                     long nombre, List<String> dans) {
        long index = 0;
        for (int i = 0; i < nombre; i++) {
            long diff = uleb128(dex);
            uleb128(dex); // access_flags
            uleb128(dex); // code_off
            index = i == 0 ? diff : index + diff;
            MethodeRef methode = methodes[(int) index];
            if (methode.classe().equals(type)) {
                dans.add(methode.nom() + "("
                        + String.join("", methode.proto().parametres()) + ")"
                        + methode.proto().retour());
            }
        }
    }

    /**
     * Une chaîne MUTF-8 du dex : longueur uleb128 puis les octets (le 0xC0 0x80
     * encodé du NUL, les paires de substitution décodées naïvement — pour la
     * COMPARAISON, l'identité octet à octet des chaînes suffit, on ne décode
     * pas les substituts).
     */
    private static String lireMutf8(ByteBuffer dex, int offset) {
        dex.position(offset);
        int longueur = (int) uleb128(dex);
        byte[] octets = new byte[longueur];
        dex.get(octets);
        // Le terminateur nul attendu par la spec : consommé silencieusement.
        return new String(octets, StandardCharsets.UTF_8);
    }

    private static long uleb128(ByteBuffer dex) {
        long resultat = 0;
        int decalage = 0;
        int octet;
        do {
            octet = dex.get() & 0xFF;
            resultat |= (long) (octet & 0x7F) << decalage;
            decalage += 7;
        } while ((octet & 0x80) != 0);
        return resultat;
    }
}
