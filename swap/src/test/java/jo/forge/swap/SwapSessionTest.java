package jo.forge.swap;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * La session d'échange contre des FAUX (résolveur et redéfinisseur) : les
 * trois statuts, l'atomicité du lot, le verdict des classes ABSENTES.
 */
class SwapSessionTest {

    /** Un faux résolveur : ne connaît que ce qu'on lui dit. */
    private static final class Connu implements SwapSession.Resolver {

        private final List<String> connus;

        Connu(String... connus) {
            this.connus = List.of(connus);
        }

        @Override
        public Class<?> load(String binaryName) throws ClassNotFoundException {
            if (!connus.contains(binaryName)) {
                throw new ClassNotFoundException(binaryName);
            }
            return Object.class; // Le faux n'a pas besoin d'une vraie classe.
        }
    }

    /** Un faux redéfinisseur : renvoie le code posé, capture le lot. */
    private static final class Captif implements SwapSession.Redefiner {

        private int code;
        private int lots;

        Captif(int code) {
            this.code = code;
        }

        @Override
        public int redefine(Class<?>[] classes, byte[][] dexes) {
            lots++;
            assertEquals(classes.length, dexes.length,
                    "le lot est toujours apparié");
            return code;
        }
    }

    /** La demande encodée (moitié cliente, écrite à la main). */
    private static byte[] demande(List<String> connus, String... classes)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        java.io.DataOutputStream data = new java.io.DataOutputStream(bytes);
        data.writeBytes(SwapWire.MAGIC);
        data.writeInt(1);
        data.writeUTF("classes.dex");
        data.writeInt(4);
        data.write(new byte[] {1, 2, 3, 4});
        data.writeInt(classes.length);
        for (String name : classes) {
            data.writeUTF(name);
            data.writeInt(0);
        }
        return bytes.toByteArray();
    }

    /** Une session complète sur des flux en mémoire. */
    private static SwapResponse echanger(byte[] demande,
                                         SwapSession.Resolver resolver,
                                         SwapSession.Redefiner redefiner)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        SwapSession.handle(new ByteArrayInputStream(demande), out, resolver,
                redefiner);
        // La réponse relue par la MOITIÉ SERVEUR (le client la relit par la
        // sienne — le test croisé du client épingle l'accord).
        return relire(out.toByteArray());
    }

    /** Relit une réponse (écrite par SwapWire, relue à la main). */
    private static SwapResponse relire(byte[] reponse) throws IOException {
        java.io.DataInputStream data = new java.io.DataInputStream(
                new ByteArrayInputStream(reponse));
        for (int i = 0; i < 4; i++) {
            data.readUnsignedByte(); // La magie.
        }
        SwapResponse.Status status = SwapResponse.Status.values()[
                data.readUnsignedByte()];
        int redefinies = data.readInt();
        int verdicts = data.readInt();
        SwapResponse.Verdict[] lues = new SwapResponse.Verdict[verdicts];
        for (int i = 0; i < verdicts; i++) {
            lues[i] = SwapResponse.Verdict.values()[data.readUnsignedByte()];
        }
        return new SwapResponse(status, redefinies, List.of(lues),
                data.readUTF());
    }

    @Test
    void leLotCompletReussit() throws IOException {
        Captif agent = new Captif(0);
        SwapResponse response = echanger(
                demande(List.of(), "demo.A", "demo.B"),
                new Connu("demo.A", "demo.B"), agent);
        assertEquals(SwapResponse.Status.OK, response.status());
        assertEquals(2, response.redefined());
        assertEquals(1, agent.lots, "UN appel atomique, pas un par classe");
        assertEquals(SwapResponse.Verdict.REDEFINED,
                response.verdicts().get(0));
        assertEquals(SwapResponse.Verdict.REDEFINED,
                response.verdicts().get(1));
        assertEquals("", response.message());
    }

    @Test
    void uneClasseAbsenteRendLechangePartiel() throws IOException {
        // demo.B est AJOUTÉE par la modification : le chargeur ne la connaît
        // pas — elle sort du lot, l'échange est PARTIEL (état mixte : le
        // client doit réinstaller).
        Captif agent = new Captif(0);
        SwapResponse response = echanger(
                demande(List.of(), "demo.A", "demo.B"),
                new Connu("demo.A"), agent);
        assertEquals(SwapResponse.Status.PARTIAL, response.status());
        assertEquals(1, response.redefined(), "seule la classe connue passe");
        assertEquals(SwapResponse.Verdict.REDEFINED,
                response.verdicts().get(0));
        assertEquals(SwapResponse.Verdict.ABSENT,
                response.verdicts().get(1));
    }

    @Test
    void leRefusJVMTIDitSaLimiteEtNeRedefinitRien() throws IOException {
        // 63 : une méthode AJOUTÉE — la limite d'Apply Changes.
        Captif agent = new Captif(63);
        SwapResponse response = echanger(
                demande(List.of(), "demo.A"),
                new Connu("demo.A"), agent);
        assertEquals(SwapResponse.Status.ERROR, response.status());
        assertEquals(0, response.redefined());
        assertEquals(SwapResponse.Verdict.ERROR,
                response.verdicts().get(0));
        assertEquals(ForgeSwapAgent.describe(63), response.message(),
                "le message est la traduction du code JVMTI");
    }

    @Test
    void unLotEntierementAbsentNeChargePasLAgent() throws IOException {
        Captif agent = new Captif(0);
        SwapResponse response = echanger(
                demande(List.of(), "demo.Nouvelle"),
                new Connu(), agent);
        assertEquals(SwapResponse.Status.ERROR, response.status());
        assertEquals(0, agent.lots,
                "aucun appel de redéfinition pour un lot vide");
        assertEquals(SwapResponse.Verdict.ABSENT,
                response.verdicts().get(0));
    }

    @Test
    void unLotVideEstUneReussiteSansEffet() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        java.io.DataOutputStream data = new java.io.DataOutputStream(bytes);
        data.writeBytes(SwapWire.MAGIC);
        data.writeInt(0);
        data.writeInt(0);
        SwapResponse response = echanger(bytes.toByteArray(),
                new Connu(), new Captif(0));
        assertEquals(SwapResponse.Status.OK, response.status(),
                "une demande vide ne définit rien : réussite");
        assertEquals(0, response.redefined());
    }
}
