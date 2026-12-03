package jo.forge.engine.testutil;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.TreeSet;

/**
 * Lecteur des références de classes d'un fichier {@code .class} : parcourt le
 * pool de constantes et collecte les noms internes des entrées
 * {@code CONSTANT_Class} (super-types, signatures, {@code new},
 * {@code instanceof}, fabriques d'invocation dynamique…).
 *
 * <p>Même lecture que l'assemblage des composants ({@code AnalyseurReferences}
 * du module setup, correctif v0.2.6) — reproduite ici parce que le moteur ne
 * dépend pas du setup et que le format du pool de constantes est stable depuis
 * Java 1.0 : aucune bibliothèque d'analyse de bytecode n'est nécessaire. Les
 * types tableaux ({@code [Ljava/lang/String;}) sont réduits à leur type
 * d'élément, les primitifs ignorés.</p>
 *
 * <p>Depuis la v0.2.17, {@link #lireChaînes} expose aussi les CHAÎNES du pool
 * ({@code CONSTANT_Utf8}) — la garde structurelle XML/ART
 * ({@code SurfaceXmlArtTest}) y traque les URI de fonctionnalités Xerces posées
 * hors de {@code DomSûr}.</p>
 */
public final class ClassReferences {

    private ClassReferences() {
    }

    /** Un pool lu : références de classes et chaînes, triées. */
    private record PoolRead(Set<String> references, Set<String> strings) {
    }

    /**
     * Collecte les noms internes des classes référencées par un fichier de
     * classe.
     *
     * @param flux les octets du fichier {@code .class}.
     * @return noms internes normalisés, triés.
     * @throws IOException si le format est inattendu.
     */
    public static Set<String> read(InputStream stream) throws IOException {
        return readPool(stream).references();
    }

    /**
     * Collecte les chaînes ({@code CONSTANT_Utf8}) du pool de constantes d'un
     * fichier de classe : noms, descripteurs… et littéraux de code (les URI de
     * fonctionnalités XML, par exemple).
     *
     * @param flux les octets du fichier {@code .class}.
     * @return chaînes distinctes, triées.
     * @throws IOException si le format est inattendu.
     */
    public static Set<String> readStrings(InputStream stream) throws IOException {
        return readPool(stream).strings();
    }

    /**
     * Lit le pool de constantes d'un fichier de classe : chaque entrée est
     * étiquetée, les long/double en occupent deux.
     *
     * @param flux les octets du fichier {@code .class}.
     * @return le pool réduit (références de classes, chaînes).
     * @throws IOException si le format est inattendu.
     */
    private static PoolRead readPool(InputStream stream) throws IOException {
        DataInputStream entered = new DataInputStream(stream);
        if (entered.readInt() != 0xCAFEBABE) {
            throw new IOException("n'est pas un fichier de classe (magie absente)");
        }
        entered.skipBytes(4); // versions mineure et majeure
        int count = entered.readUnsignedShort();
        // Pool 1-indexé : les entrées long/double en occupent deux.
        String[] strings = new String[count];
        int[] classes = new int[count];
        Set<String> allStrings = new TreeSet<>();
        for (int index = 1; index < count; index++) {
            int label = entered.readUnsignedByte();
            switch (label) {
                case 1 -> { // Utf8
                    int length = entered.readUnsignedShort();
                    byte[] bytes = new byte[length];
                    entered.readFully(bytes);
                    strings[index] = new String(bytes, StandardCharsets.UTF_8);
                    allStrings.add(strings[index]);
                }
                case 7 -> classes[index] = entered.readUnsignedShort(); // Class
                case 3, 4 -> entered.skipBytes(4);   // Integer, Float
                case 5, 6 -> {                      // Long, Double : deux emplacements
                    entered.skipBytes(8);
                    index++;
                }
                case 8, 16, 19, 20 -> entered.skipBytes(2); // String, MethodType, Module, Package
                case 9, 10, 11, 12, 17, 18 -> entered.skipBytes(4); // refs, NameAndType, Dynamic
                case 15 -> entered.skipBytes(3);    // MethodHandle
                default -> throw new IOException(
                        "étiquette de pool inconnue : " + label);
            }
        }
        Set<String> references = new TreeSet<>();
        for (int index = 1; index < count; index++) {
            if (classes[index] > 0 && classes[index] < count
                    && strings[classes[index]] != null) {
                String name = normalize(strings[classes[index]]);
                if (name != null) {
                    references.add(name);
                }
            }
        }
        return new PoolRead(references, allStrings);
    }

    /**
     * Normalise un nom référencé : les types tableaux ({@code [Lpkg/Classe;},
     * {@code [[L…}) sont réduits à leur type d'élément ; les types primitifs
     * ({@code I}, {@code V}…) sont ignorés.
     */
    private static String normalize(String name) {
        while (name.startsWith("[")) {
            name = name.substring(1);
        }
        if (name.startsWith("L") && name.endsWith(";")) {
            return name.substring(1, name.length() - 1);
        }
        return name.contains("/") ? name : null;
    }
}
