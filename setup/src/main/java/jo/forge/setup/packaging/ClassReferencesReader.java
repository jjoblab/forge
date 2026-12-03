package jo.forge.setup.packaging;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Lecteur des références de classes d'un jar : parcourt le pool de constantes de
 * chaque fichier {@code .class} et collecte les noms internes des entrées
 * {@code CONSTANT_Class} (super-types, signatures, {@code new}, {@code instanceof}…).
 *
 * <p>Utilisé par l'assemblage du composant {@code java-compiler} (correctif
 * v0.2.6) pour VÉRIFIER que toute classe de l'API {@code java.compiler} référencée
 * par ECJ est bien servie par le jar d'API embarqué — l'assemblage échoue
 * nommément sinon. C'est le garde-fou qui transforme « un ECJ futur référence une
 * classe de plus » en échec lisible de la chaîne de publication, plutôt qu'en
 * {@code NoClassDefFoundError} sur l'appareil de l'utilisateur.</p>
 *
 * <p>Les noms sont normalisés : les types tableaux ({@code [Ljava/lang/String;})
 * sont réduits à leur type d'élément. Ne lit AUCUNE bibliothèque d'analyse
 * bytecode — le format du pool de constantes est stable depuis Java 1.0 et se
 * lit en une passe.</p>
 */
final class ClassReferencesReader {

    private ClassReferencesReader() {
    }

    /**
     * Collecte les noms internes de toutes les classes référencées par les
     * fichiers {@code .class} du jar.
     *
     * @param jar le jar à analyser.
     * @return noms internes normalisés, triés.
     * @throws IOException si le jar ou un fichier de classe est illisible.
     */
    static Set<String> classesReferenced(Path jar) throws IOException {
        Set<String> references = new TreeSet<>();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            for (ZipEntry entered : zip.stream()
                    .filter(e -> !e.isDirectory())
                    .filter(e -> e.getName().endsWith(".class"))
                    .sorted(java.util.Comparator.comparing(ZipEntry::getName))
                    .toList()) {
                references.addAll(classesReferenced(zip.getInputStream(entered)));
            }
        }
        return references;
    }

    /**
     * Collecte les références d'un unique fichier de classe.
     *
     * @param flux les octets du fichier {@code .class}.
     * @return noms internes normalisés.
     * @throws IOException si le format est inattendu.
     */
    static Set<String> classesReferenced(InputStream stream) throws IOException {
        DataInputStream entered = new DataInputStream(stream);
        if (entered.readInt() != 0xCAFEBABE) {
            throw new IOException("n'est pas un fichier de classe (magie absente)");
        }
        entered.skipBytes(4); // versions mineure et majeure
        int count = entered.readUnsignedShort();
        // Pool 1-indexé : les entrées long/double en occupent deux.
        String[] strings = new String[count];
        int[] classes = new int[count];
        for (int index = 1; index < count; index++) {
            int label = entered.readUnsignedByte();
            switch (label) {
                case 1 -> { // Utf8
                    int length = entered.readUnsignedShort();
                    byte[] bytes = new byte[length];
                    entered.readFully(bytes);
                    strings[index] = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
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
                default -> throw new IOException("étiquette de pool inconnue : " + label);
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
        return references;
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
