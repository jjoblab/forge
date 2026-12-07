package jo.forge.client.swap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Lecture des classes DÉFINIES par un fichier {@code .dex} — le jumeau CLIENT
 * de l'analyseur D-19 du moteur ({@code DexDefinedClasses}, lecture minimale
 * de l'en-tête dex : tables {@code string_ids}, {@code type_ids} et
 * {@code class_defs}).
 *
 * <p>Pourquoi la coquille en a besoin (chantier 9, étape 2, D-40) : après un
 * verdict DEX SEULS du plan d'installation, le client envoie les classes
 * DÉFINIES par chaque dex changé — c'est la connaissance classe-par-unité du
 * moteur (chantier 4), lisible directement dans le dex produit. Le moteur ne
 * peut pas partager sa classe : la coquille ne dépend que des artefacts
 * publiés ({@code jo.forge:client}), la lecture est donc répliquée ici — le
 * format dex est un contrat public et figé.</p>
 *
 * <p>Toute incohérence (magic absent, compte ou décalage hors bornes) échoue
 * NOMMÉMENT — jamais de lecture silencieusement vide.</p>
 */
public final class DexClassList {

    /** Taille minimale d'un en-tête dex (112 octets — toutes versions). */
    private static final int SIZE_IN_HEAD = 112;

    /** Taille d'une entrée {@code class_def_item}. */
    private static final int SIZE_CLASS_DEF = 32;

    private DexClassList() {
        // Utilitaire statique : pas d'instanciation.
    }

    /**
     * Les noms BINAIRES des classes définies par un dex.
     *
     * @param dex les octets du dex.
     * @return les noms ({@code demo.app.MainActivity}), dans l'ordre de la
     *         table.
     * @throws IOException si le contenu n'est pas un dex lisible.
     */
    public static List<String> binaryNames(byte[] dex) throws IOException {
        List<String> descriptors = descriptors(dex);
        List<String> names = new ArrayList<>(descriptors.size());
        for (String descriptor : descriptors) {
            if (descriptor.length() < 3 || !descriptor.startsWith("L")
                    || !descriptor.endsWith(";")) {
                throw new IOException("descripteur de classe inattendu : "
                        + descriptor);
            }
            names.add(descriptor.substring(1, descriptor.length() - 1)
                    .replace('/', '.'));
        }
        return names;
    }

    /** Les descripteurs JVM ({@code Ldemo/app/MainActivity;}) de la table. */
    private static List<String> descriptors(byte[] bytes) throws IOException {
        if (bytes.length < SIZE_IN_HEAD) {
            throw new IOException("dex trop court pour un en-tête");
        }
        if (bytes[0] != 'd' || bytes[1] != 'e' || bytes[2] != 'x'
                || bytes[3] != '\n') {
            throw new IOException("magic dex absent");
        }
        int stringCount = u4(bytes, 56);
        int debugStrings = u4(bytes, 60);
        int typeCount = u4(bytes, 64);
        int debugTypes = u4(bytes, 68);
        int nbClasses = u4(bytes, 96);
        int debugClasses = u4(bytes, 100);
        if (nbClasses < 0 || nbClasses > 200000) {
            throw new IOException("compte de class_defs incohérent ("
                    + nbClasses + ")");
        }
        List<String> descriptors = new ArrayList<>(nbClasses);
        for (int i = 0; i < nbClasses; i++) {
            int idxClazz = u4Bounded(bytes, debugClasses + SIZE_CLASS_DEF * i,
                    SIZE_IN_HEAD, "class_def " + i);
            if (idxClazz < 0 || idxClazz >= typeCount) {
                throw new IOException("class_idx hors table des types ("
                        + idxClazz + "/" + typeCount + ")");
            }
            int idxDescriptor = u4Bounded(bytes, debugTypes + 4L * idxClazz,
                    SIZE_IN_HEAD, "type_id");
            if (idxDescriptor < 0 || idxDescriptor >= stringCount) {
                throw new IOException("descriptor_idx hors table des chaînes ("
                        + idxDescriptor + "/" + stringCount + ")");
            }
            int dataString = u4Bounded(bytes,
                    debugStrings + 4L * idxDescriptor, SIZE_IN_HEAD,
                    "string_id");
            descriptors.add(stringAt(bytes, dataString));
        }
        return descriptors;
    }

    /**
     * Les classes définies par un fichier dex du disque.
     *
     * @param file le fichier {@code .dex}.
     * @return les noms binaires.
     * @throws IOException lecture impossible ou dex incohérent.
     */
    public static List<String> binaryNamesOf(Path file) throws IOException {
        return binaryNames(Files.readAllBytes(file));
    }

    /** Chaîne MUTF-8 à un {@code string_data_off} (descripteurs ASCII). */
    private static String stringAt(byte[] bytes, int position)
            throws IOException {
        if (position < 0 || position >= bytes.length) {
            throw new IOException("string_data_off hors bornes (" + position
                    + ")");
        }
        int curseur = position;
        while ((bytes[curseur] & 0x80) != 0) {
            curseur++;
            if (curseur >= bytes.length) {
                throw new IOException("uleb128 de longueur tronqué");
            }
        }
        curseur++;
        int start = curseur;
        while (curseur < bytes.length && bytes[curseur] != 0) {
            curseur++;
        }
        if (curseur >= bytes.length) {
            throw new IOException("chaîne MUTF-8 non terminée");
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
    private static int u4Bounded(byte[] bytes, long position, int minimal,
                                 String context) throws IOException {
        if (position < minimal || position + 4 > bytes.length) {
            throw new IOException("décalage de table hors bornes (" + position
                    + ", " + bytes.length + " octets) : " + context);
        }
        return u4(bytes, (int) position);
    }
}
