package jo.forge.engine.pipeline.android;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Lecture des classes DÉFINIES par un fichier {@code .dex} — les descripteurs JVM
 * ({@code Ldemo/app/MainActivity;}) de la table {@code class_defs}.
 *
 * <p>Pourquoi (décision D-19) : le dexage final par bibliothèque produit des
 * {@code classes.dex} indépendants, sans lien entre nom de fichier et classe —
 * l'exactitude se vérifie donc sur les classes réellement DÉFINIES par les dex
 * produits, comme le faisait la présence de {@code <classe>.dex} du mode
 * intermédiaire (un dexeur peut « réussir » en silenciant des classes — leçon du
 * moteur de référence).</p>
 *
 * <p>Analyse minimale : lecture unique en mémoire (un dex de bibliothèque se compte
 * en mégaoctets), en-tête du format Dex (035 à 039 — la disposition des champs lus
 * est commune à toutes), tables {@code string_ids}, {@code type_ids} et
 * {@code class_defs}. Toute incohérence (magic absent, compte ou décalage hors
 * bornes) échoue NOMMÉMENT — jamais de lecture silencieusement vide.</p>
 */
final class DexDefinedClasses {

    /** Taille minimale d'un en-tête dex (112 octets — toutes versions). */
    private static final int SIZE_IN_HEAD = 112;

    /** Taille d'une entrée {@code class_def_item}. */
    private static final int SIZE_CLASS_DEF = 32;

    private DexDefinedClasses() {
        // Utilitaire statique : pas d'instanciation.
    }

    /**
     * Les descripteurs des classes définies par un dex.
     *
     * @param dex le fichier {@code .dex}.
     * @return les descripteurs ({@code Lpaquet/Classe;}), dans l'ordre de la table.
     * @throws IOException si le fichier n'est pas un dex lisible et cohérent.
     */
    static List<String> read(Path dex) throws IOException {
        byte[] bytes = Files.readAllBytes(dex);
        if (bytes.length < SIZE_IN_HEAD) {
            throw new IOException("dex trop court pour un en-tête : " + dex.getFileName());
        }
        if (bytes[0] != 'd' || bytes[1] != 'e' || bytes[2] != 'x' || bytes[3] != '\n') {
            throw new IOException("magic dex absent : " + dex.getFileName());
        }
        int stringCount = u4(bytes, 56);
        int debugStrings = u4(bytes, 60);
        int typeCount = u4(bytes, 64);
        int debugTypes = u4(bytes, 68);
        int nbClasses = u4(bytes, 96);
        int debugClasses = u4(bytes, 100);
        if (nbClasses < 0 || nbClasses > 200000) {
            throw new IOException("compte de class_defs incohérent (" + nbClasses
                    + ") : " + dex.getFileName());
        }
        List<String> descriptors = new ArrayList<>(nbClasses);
        for (int i = 0; i < nbClasses; i++) {
            int idxClazz = u4Bounded(bytes, debugClasses + SIZE_CLASS_DEF * i,
                    SIZE_IN_HEAD, "class_def " + i + " de " + dex.getFileName());
            if (idxClazz < 0 || idxClazz >= typeCount) {
                throw new IOException("class_idx hors table des types (" + idxClazz
                        + "/" + typeCount + ") : " + dex.getFileName());
            }
            int idxDescriptor = u4Bounded(bytes, debugTypes + 4L * idxClazz,
                    SIZE_IN_HEAD, "type_id de " + dex.getFileName());
            if (idxDescriptor < 0 || idxDescriptor >= stringCount) {
                throw new IOException("descriptor_idx hors table des chaînes ("
                        + idxDescriptor + "/" + stringCount + ") : " + dex.getFileName());
            }
            int dataString = u4Bounded(bytes, debugStrings + 4L * idxDescriptor,
                    SIZE_IN_HEAD, "string_id de " + dex.getFileName());
            descriptors.add(stringAt(bytes, dataString, dex.getFileName().toString()));
        }
        return descriptors;
    }

    /**
     * Chaîne MUTF-8 à un {@code string_data_off} : uleb128 de la longueur utf16
     * (ignorée), puis les octets jusqu'au NUL final. Les descripteurs de classes
     * sont ASCII — le décodage UTF-8 suffit (l'écart MUTF-8 ne touche ni l'ASCII,
     * ni le plan BMP usuel).
     */
    private static String stringAt(byte[] bytes, int position, String source)
            throws IOException {
        if (position < 0 || position >= bytes.length) {
            throw new IOException("string_data_off hors bornes (" + position
                    + ") : " + source);
        }
        int curseur = position;
        while ((bytes[curseur] & 0x80) != 0) {
            curseur++;
            if (curseur >= bytes.length) {
                throw new IOException("uleb128 de longueur de chaîne tronqué : " + source);
            }
        }
        curseur++; // Dernier octet de la longueur : les octets de la chaîne suivent.
        int start = curseur;
        while (curseur < bytes.length && bytes[curseur] != 0) {
            curseur++;
        }
        if (curseur >= bytes.length) {
            throw new IOException("chaîne MUTF-8 non terminée : " + source);
        }
        return new String(bytes, start, curseur - start,
                java.nio.charset.StandardCharsets.UTF_8);
    }

    /** u4 non signé à une position (petit-boutiste). */
    private static int u4(byte[] bytes, int position) {
        return (bytes[position] & 0xFF)
                | (bytes[position + 1] & 0xFF) << 8
                | (bytes[position + 2] & 0xFF) << 16
                | (bytes[position + 3] & 0xFF) << 24;
    }

    /** u4 lu et contrôlé : position et cible doivent rester dans le fichier. */
    private static int u4Bounded(byte[] bytes, long position, int minimal, String context)
            throws IOException {
        if (position < minimal || position + 4 > bytes.length) {
            throw new IOException("décalage de table hors bornes (" + position
                    + ", fichier " + bytes.length + " octets) : " + context);
        }
        return u4(bytes, (int) position);
    }
}
