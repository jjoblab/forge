package jo.forge.swap;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le format « FSW1 », moitié serveur : la demande relue octet par octet, la
 * réponse écrite — les bornes refusées NÉTTEMENT (la socket est connectable
 * par n'importe quelle application de l'appareil).
 */
class SwapWireTest {

    /** Une demande minime, écrite à la main (le client n'est pas ici). */
    private static byte[] request(int dexCount, String dexName, byte[] dex,
                                  String className, int dexIndex)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream data = new DataOutputStream(bytes);
        data.writeBytes(SwapWire.MAGIC);
        data.writeInt(dexCount);
        data.writeUTF(dexName);
        data.writeInt(dex.length);
        data.write(dex);
        data.writeInt(1);
        data.writeUTF(className);
        data.writeInt(dexIndex);
        return bytes.toByteArray();
    }

    @Test
    void laDemandeSimpleFaitLAlleRetour() throws IOException {
        byte[] dex = {0x64, 0x65, 0x78, 0x0A, 1, 2, 3};
        SwapRequest read = SwapWire.readRequest(new ByteArrayInputStream(
                request(1, "classes3.dex", dex, "demo.app.Main", 0)));
        assertEquals(1, read.dexes().size());
        assertEquals("classes3.dex", read.dexes().get(0).name());
        assertEquals(dex.length, read.dexes().get(0).content().length);
        assertEquals(1, read.classes().size());
        assertEquals("demo.app.Main", read.classes().get(0).binaryName());
        assertEquals(0, read.classes().get(0).dexIndex());
    }

    @Test
    void plusieursDexEtPlusieursClassesDansLOrdre() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream data = new DataOutputStream(bytes);
        data.writeBytes(SwapWire.MAGIC);
        data.writeInt(2);
        data.writeUTF("classes.dex");
        data.writeInt(2);
        data.write(new byte[] {1, 1});
        data.writeUTF("classes2.dex");
        data.writeInt(2);
        data.write(new byte[] {2, 2});
        data.writeInt(3);
        data.writeUTF("demo.A");
        data.writeInt(0);
        data.writeUTF("demo.B");
        data.writeInt(1);
        data.writeUTF("demo.C");
        data.writeInt(1);
        SwapRequest read = SwapWire.readRequest(
                new ByteArrayInputStream(bytes.toByteArray()));
        assertEquals(2, read.dexes().size());
        assertEquals(3, read.classes().size());
        assertEquals("demo.C", read.classes().get(2).binaryName());
        assertEquals(1, read.classes().get(2).dexIndex());
    }

    @Test
    void laMagieInconnueEstRefusee() {
        assertThrows(IOException.class, () -> SwapWire.readRequest(
                new ByteArrayInputStream(new byte[] {1, 2, 3, 4, 0, 0, 0, 0})),
                "une magie absente doit tuer la lecture");
    }

    @Test
    void lesComptesDelirantsSontRefuses() throws IOException {
        byte[] dex = new byte[0];
        assertThrows(IOException.class, () -> SwapWire.readRequest(
                new ByteArrayInputStream(
                        request(-1, "x.dex", dex, "A", 0))),
                "compte de dex négatif");
        assertThrows(IOException.class, () -> SwapWire.readRequest(
                new ByteArrayInputStream(request(
                        SwapWire.MAX_DEXES + 1, "x.dex", dex, "A", 0))),
                "compte de dex au-delà de la borne");
    }

    @Test
    void lIndiceHorsBornesEstRefuse() throws IOException {
        assertThrows(IOException.class, () -> SwapWire.readRequest(
                new ByteArrayInputStream(
                        request(1, "x.dex", new byte[] {1}, "A", 7))),
                "un indice de dex inconnu ne peut pas être servi");
    }

    @Test
    void laReponseSecritCommeLeClientLaRelit() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        SwapWire.writeResponse(out, new SwapResponse(SwapResponse.Status.OK,
                3, List.of(SwapResponse.Verdict.REDEFINED,
                        SwapResponse.Verdict.REDEFINED,
                        SwapResponse.Verdict.REDEFINED), ""));
        java.io.DataInputStream back = new java.io.DataInputStream(
                new ByteArrayInputStream(out.toByteArray()));
        assertEquals("FSW1", new String(new byte[] {
                (byte) back.readUnsignedByte(), (byte) back.readUnsignedByte(),
                (byte) back.readUnsignedByte(), (byte) back.readUnsignedByte()}));
        assertEquals(0, back.readUnsignedByte(), "statut OK (ordinal 0)");
        assertEquals(3, back.readInt(), "trois redéfinies");
        assertEquals(3, back.readInt(), "trois verdicts");
        assertEquals(0, back.readUnsignedByte());
        assertEquals(0, back.readUnsignedByte());
        assertEquals(0, back.readUnsignedByte());
        assertEquals("", back.readUTF());
        assertTrue(back.available() == 0, "aucun octet au-delà du contrat");
    }

    @Test
    void laReponseDErreurPorteSonMessage() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        SwapWire.writeResponse(out, new SwapResponse(SwapResponse.Status.ERROR,
                0, List.of(SwapResponse.Verdict.ERROR,
                        SwapResponse.Verdict.ABSENT),
                "une MÉTHODE a été AJOUTÉE"));
        java.io.DataInputStream back = new java.io.DataInputStream(
                new ByteArrayInputStream(out.toByteArray()));
        for (int i = 0; i < 4; i++) {
            back.readUnsignedByte(); // La magie.
        }
        assertEquals(2, back.readUnsignedByte(), "statut ERROR (ordinal 2)");
        assertEquals(0, back.readInt());
        assertEquals(2, back.readInt());
        assertEquals(2, back.readUnsignedByte(), "verdict ERROR");
        assertEquals(1, back.readUnsignedByte(), "verdict ABSENT");
        assertEquals("une MÉTHODE a été AJOUTÉE", back.readUTF());
    }
}
