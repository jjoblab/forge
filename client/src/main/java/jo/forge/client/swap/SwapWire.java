package jo.forge.client.swap;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * La moitié CLIENTE du protocole « FSW1 » (chantier 9, étape 2, décision
 * D-40) : ÉCRIRE la demande, LIRE la réponse.
 *
 * <p>L'autre moitié (lire la demande, écrire la réponse) vit dans la
 * bibliothèque injectée aux applications ({@code jo.forge.swap.SwapWire},
 * ressource du moteur) — le test croisé
 * ({@code jo.forge.client.swap.SwapWireCrossTest}) épingle le format à
 * l'OCTET : une écriture d'ici relue là-bas, une réponse de là-bas relue
 * ici. Les deux moitiés ne se référencent JAMAIS à l'exécution.</p>
 *
 * <p>Format (boutisme RÉSEAU de {@link DataOutputStream} — le même partout) :</p>
 * <pre>
 *   demande  : "FSW1" · u4 nbDex · (utf nom · u4 taille · octets)*
 *              · u4 nbClasses · (utf nomBinaire · u4 indiceDex)*
 *   réponse  : "FSW1" · u1 statut · u4 redéfinies
 *              · u4 nbClasses · (u1 verdict)* · utf message
 * </pre>
 */
public final class SwapWire {

    /** La magie du protocole (celle de la bibliothèque injectée). */
    static final String MAGIC = "FSW1";

    private SwapWire() {
        // Codec statique : pas d'instanciation.
    }

    /**
     * Écrit une demande.
     *
     * @param out     le flux de la connexion.
     * @param request la demande.
     * @throws IOException si l'écriture échoue.
     */
    public static void writeRequest(OutputStream out, SwapRequest request)
            throws IOException {
        DataOutputStream data = out instanceof DataOutputStream
                ? (DataOutputStream) out : new DataOutputStream(out);
        data.writeBytes(MAGIC);
        data.writeInt(request.dexes().size());
        for (SwapRequest.Dex dex : request.dexes()) {
            data.writeUTF(dex.name());
            byte[] content = dex.content();
            data.writeInt(content.length);
            data.write(content);
        }
        data.writeInt(request.classes().size());
        for (SwapRequest.ClassToRedefine pair : request.classes()) {
            data.writeUTF(pair.binaryName());
            data.writeInt(pair.dexIndex());
        }
        data.flush();
    }

    /**
     * Lit une réponse.
     *
     * @param in le flux de la connexion.
     * @return la réponse lue.
     * @throws IOException flux coupé ou magie inconnue.
     */
    public static SwapResponse readResponse(InputStream in) throws IOException {
        DataInputStream data = in instanceof DataInputStream
                ? (DataInputStream) in : new DataInputStream(in);
        for (int i = 0; i < MAGIC.length(); i++) {
            if (data.readUnsignedByte() != MAGIC.charAt(i)) {
                throw new IOException("magie FSW1 absente de la réponse");
            }
        }
        SwapResponse.Status status =
                SwapResponse.Status.values()[data.readUnsignedByte()];
        int redefined = data.readInt();
        int count = data.readInt();
        if (count < 0 || count > 100_000) {
            throw new IOException("compte de verdicts délirant : " + count);
        }
        List<SwapResponse.Verdict> verdicts = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            verdicts.add(SwapResponse.Verdict.values()[data.readUnsignedByte()]);
        }
        return new SwapResponse(status, redefined, verdicts, data.readUTF());
    }
}
