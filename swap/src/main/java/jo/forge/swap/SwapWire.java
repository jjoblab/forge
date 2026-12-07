package jo.forge.swap;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * La moitié SERVEUR du protocole « FSW1 » (chantier 9, étape 2) : LIRE la
 * demande, ÉCRIRE la réponse.
 *
 * <p>L'autre moitié (écrire la demande, lire la réponse) vit dans le module
 * client ({@code jo.forge.client.swap.SwapWire}) — publiée pour les coquilles
 * qui consomment Forge. Le test croisé du client ({@code SwapWireCrossTest})
 * épingle le format à l'OCTET : une écriture cliente relue ici, une réponse
 * d'ici relue là-bas. Les deux moitiés ne se référencent JAMAIS à l'exécution
 * (la bibliothèque injectée ne dépend de RIEN).</p>
 *
 * <p>Format (boutisme RÉSEAU de {@link DataOutputStream}, le même partout) :</p>
 * <pre>
 *   demande  : "FSW1" · u4 nbDex · (utf nom · u4 taille · octets)*
 *              · u4 nbClasses · (utf nomBinaire · u4 indiceDex)*
 *   réponse  : "FSW1" · u1 statut · u4 redéfinies
 *              · u4 nbClasses · (u1 verdict)* · utf message
 * </pre>
 *
 * <p>Bornes de sûreté : la socket est connectable par toute application de
 * l'appareil (l'espace des noms abstraits est commun) — les comptes et tailles
 * délirants sont refusés NÉTTEMENT, jamais alloués.</p>
 */
public final class SwapWire {

    /** La magie du protocole (une version : jamais négociée, jamais mixte). */
    static final String MAGIC = "FSW1";

    /** Au plus 64 dex changés par demande (multidex réels : quelques unités). */
    static final int MAX_DEXES = 64;

    /** Au plus 100 000 classes par demande (un module réel : quelques milliers). */
    static final int MAX_CLASSES = 100_000;

    /** Au plus 128 Mo de dex par demande (un jeu complet dépasse rarement 50). */
    static final int MAX_DEX_BYTES = 128 * 1024 * 1024;

    private SwapWire() {
        // Codec statique : pas d'instanciation.
    }

    /**
     * Lit une demande.
     *
     * @param in le flux de la connexion.
     * @return la demande lue.
     * @throws IOException flux coupé, magie inconnue, bornes franchies.
     */
    public static SwapRequest readRequest(InputStream in) throws IOException {
        DataInputStream data = in instanceof DataInputStream
                ? (DataInputStream) in : new DataInputStream(in);
        verifyMagic(data);
        int nbDex = data.readInt();
        if (nbDex < 0 || nbDex > MAX_DEXES) {
            throw new IOException("compte de dex délirant : " + nbDex);
        }
        List<SwapRequest.Dex> dexes = new ArrayList<>(nbDex);
        long total = 0;
        for (int i = 0; i < nbDex; i++) {
            String name = data.readUTF();
            int size = data.readInt();
            if (size < 0 || size > MAX_DEX_BYTES
                    || (total += size) > MAX_DEX_BYTES) {
                throw new IOException("taille de dex délirante : " + size);
            }
            byte[] content = new byte[size];
            data.readFully(content);
            dexes.add(new SwapRequest.Dex(name, content));
        }
        int nbClasses = data.readInt();
        if (nbClasses < 0 || nbClasses > MAX_CLASSES) {
            throw new IOException("compte de classes délirant : " + nbClasses);
        }
        List<SwapRequest.ClassToRedefine> classes =
                new ArrayList<>(nbClasses);
        for (int i = 0; i < nbClasses; i++) {
            String binaryName = data.readUTF();
            int index = data.readInt();
            if (index < 0 || index >= nbDex) {
                throw new IOException("indice de dex hors bornes : " + index);
            }
            classes.add(new SwapRequest.ClassToRedefine(binaryName, index));
        }
        return new SwapRequest(dexes, classes);
    }

    /**
     * Écrit une réponse.
     *
     * @param out      le flux de la connexion.
     * @param response la réponse.
     * @throws IOException si l'écriture échoue.
     */
    public static void writeResponse(OutputStream out,
                                     SwapResponse response) throws IOException {
        DataOutputStream data = out instanceof DataOutputStream
                ? (DataOutputStream) out : new DataOutputStream(out);
        data.writeBytes(MAGIC);
        data.writeByte(response.status().ordinal());
        data.writeInt(response.redefined());
        data.writeInt(response.verdicts().size());
        for (SwapResponse.Verdict verdict : response.verdicts()) {
            data.writeByte(verdict.ordinal());
        }
        data.writeUTF(response.message());
        data.flush();
    }

    /** La magie, octet par octet (writeBytes ne met AUCUNE longueur). */
    private static void verifyMagic(DataInputStream data) throws IOException {
        for (int i = 0; i < MAGIC.length(); i++) {
            if (data.readUnsignedByte() != MAGIC.charAt(i)) {
                throw new IOException("magie FSW1 absente");
            }
        }
    }
}
