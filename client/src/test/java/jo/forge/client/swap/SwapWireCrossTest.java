package jo.forge.client.swap;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * LE TEST CROISÉ (chantier 9, étape 2) : la moitié cliente (ce module,
 * publiée) et la moitié serveur (le module :swap, ressource du moteur,
 * jamais publiée) parlent le MÊME format — une écriture d'ici relue
 * là-bas, une réponse de là-bas relue ici, à l'octet.
 *
 * <p>C'est lui qui tient les deux moitiés ensemble : une divergence de
 * format (un champ renommé, un boutisme, une borne) fait rougir la CI
 * AVANT qu'un appareil ne la rencontre.</p>
 */
class SwapWireCrossTest {

    @Test
    void laDemandeEcriteIciEstLueParLaBibliotheque() throws IOException {
        SwapRequest request = new SwapRequest(
                List.of(new SwapRequest.Dex("classes3.dex",
                        new byte[] {1, 2, 3, 4}),
                        new SwapRequest.Dex("classes4.dex",
                                new byte[] {5, 6})),
                List.of(new SwapRequest.ClassToRedefine("demo.app.Main", 0),
                        new SwapRequest.ClassToRedefine("demo.app.R", 1),
                        new SwapRequest.ClassToRedefine("demo.autre.C", 0)));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        SwapWire.writeRequest(out, request);

        // La relecture par la MOITIÉ SERVEUR (jo.forge.swap, l'injectée).
        jo.forge.swap.SwapRequest read = jo.forge.swap.SwapWire.readRequest(
                new ByteArrayInputStream(out.toByteArray()));
        assertEquals(2, read.dexes().size());
        assertEquals("classes3.dex", read.dexes().get(0).name());
        assertEquals(4, read.dexes().get(0).content().length);
        assertEquals("classes4.dex", read.dexes().get(1).name());
        assertEquals(3, read.classes().size());
        assertEquals("demo.app.Main", read.classes().get(0).binaryName());
        assertEquals(0, read.classes().get(0).dexIndex());
        assertEquals("demo.autre.C", read.classes().get(2).binaryName());
        assertEquals(0, read.classes().get(2).dexIndex());
    }

    @Test
    void laReponseEcriteParLaBibliothequeEstLueIci() throws IOException {
        jo.forge.swap.SwapResponse told =
                new jo.forge.swap.SwapResponse(
                        jo.forge.swap.SwapResponse.Status.PARTIAL, 2,
                        List.of(jo.forge.swap.SwapResponse.Verdict.REDEFINED,
                                jo.forge.swap.SwapResponse.Verdict.REDEFINED,
                                jo.forge.swap.SwapResponse.Verdict.ABSENT),
                        "deux sur trois");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        jo.forge.swap.SwapWire.writeResponse(out, told);

        SwapResponse read = SwapWire.readResponse(
                new ByteArrayInputStream(out.toByteArray()));
        assertEquals(SwapResponse.Status.PARTIAL, read.status());
        assertEquals(2, read.redefined());
        assertEquals(3, read.verdicts().size());
        assertEquals(SwapResponse.Verdict.ABSENT, read.verdicts().get(2));
        assertEquals("deux sur trois", read.message());
    }

    @Test
    void lesStatutsEtVerdictsSontDansLeMemeOrdre() {
        // Les ordinaux SONT le protocole (u1 sur le fil) : les deux énumérations
        // doivent garder le même ordre — pour toujours.
        assertEquals(jo.forge.swap.SwapResponse.Status.OK.ordinal(),
                SwapResponse.Status.OK.ordinal());
        assertEquals(jo.forge.swap.SwapResponse.Status.PARTIAL.ordinal(),
                SwapResponse.Status.PARTIAL.ordinal());
        assertEquals(jo.forge.swap.SwapResponse.Status.ERROR.ordinal(),
                SwapResponse.Status.ERROR.ordinal());
        assertEquals(jo.forge.swap.SwapResponse.Verdict.REDEFINED.ordinal(),
                SwapResponse.Verdict.REDEFINED.ordinal());
        assertEquals(jo.forge.swap.SwapResponse.Verdict.ABSENT.ordinal(),
                SwapResponse.Verdict.ABSENT.ordinal());
        assertEquals(jo.forge.swap.SwapResponse.Verdict.ERROR.ordinal(),
                SwapResponse.Verdict.ERROR.ordinal());
    }

    @Test
    void lesBornesDeLaBibliothequeAcceptentLesDemandesReelles() throws IOException {
        // Une demande à la LIMITE des capacités clientes (64 dex) doit passer
        // les bornes serveur — jamais un échange refusé pour un format sain.
        java.util.List<SwapRequest.Dex> dexes = new java.util.ArrayList<>();
        for (int i = 0; i < 64; i++) {
            dexes.add(new SwapRequest.Dex("classes" + (i + 2) + ".dex",
                    new byte[] {(byte) i}));
        }
        SwapRequest request = new SwapRequest(dexes,
                List.of(new SwapRequest.ClassToRedefine("demo.A", 63)));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        SwapWire.writeRequest(out, request);
        jo.forge.swap.SwapRequest read = jo.forge.swap.SwapWire.readRequest(
                new ByteArrayInputStream(out.toByteArray()));
        assertEquals(64, read.dexes().size());
    }
}
