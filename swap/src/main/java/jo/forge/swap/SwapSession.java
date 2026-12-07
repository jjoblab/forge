package jo.forge.swap;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Le CŒUR d'une connexion d'échange (chantier 9, étape 2) : lire une demande,
 * résoudre les classes par le chargeur de l'application, redéfinir le lot en
 * UN appel atomique, écrire la réponse.
 *
 * <p>Pur Java SANS Android — la socket et l'agent sont des interfaces fines
 * branchées par le serveur ({@link ForgeSwapServer}) : la session est testée
 * sur JVM contre des faux, le geste appareil reste le geste appareil.</p>
 *
 * <p>Sémantique (décision D-40) : une classe ABSENTE du processus (une classe
 * AJOUTÉE par la modification — le chargeur ne la connaît pas) n'entre PAS
 * dans le lot, elle vaut {@link SwapResponse.Verdict#ABSENT} et l'échange est
 * PARTIEL : l'application serait dans un état mixte, le client retombe sur la
 * réinstallation. Le lot réellement redéfini reste ATOMIQUE : tout ou rien,
 * jamais une moitié de changement.</p>
 */
public final class SwapSession {

    /** Résout un nom binaire en classe chargée (le chargeur de l'application). */
    public interface Resolver {

        /**
         * Charge une classe (sans l'initialiser — la redéfinition n'exige
         * que la liaison).
         *
         * @param binaryName le nom binaire ({@code demo.app.MainActivity}).
         * @return la classe.
         * @throws ClassNotFoundException si le processus ne la connaît pas.
         */
        Class<?> load(String binaryName) throws ClassNotFoundException;
    }

    /** La passerelle vers RedefineClasses de l'agent natif. */
    public interface Redefiner {

        /**
         * Redéfinit le lot en un seul appel atomique.
         *
         * @param classes les classes résolues.
         * @param dexes   le dex porteur de chaque classe (même ordre).
         * @return 0 au succès, sinon le code JVMTI (ou le code négatif de
         *         l'agent — {@link ForgeSwapAgent#describe} le traduit).
         */
        int redefine(Class<?>[] classes, byte[][] dexes);
    }

    private SwapSession() {
        // Une session statique : la connexion porte l'état.
    }

    /**
     * Traite UNE connexion : une demande, une réponse, la connexion est
     * fermée par l'APPELANT (une demande par connexion, le client se connecte
     * à chaque échange).
     *
     * @param in        l'entrée de la connexion.
     * @param out       la sortie de la connexion.
     * @param resolver  le résolveur de classes.
     * @param redefiner la passerelle de redéfinition.
     * @throws IOException flux illisible ou interrompu (la connexion meurt).
     */
    public static void handle(InputStream in, OutputStream out,
                              Resolver resolver, Redefiner redefiner)
            throws IOException {
        SwapRequest request = SwapWire.readRequest(in);
        List<SwapRequest.ClassToRedefine> asked = request.classes();
        SwapResponse.Verdict[] verdicts =
                new SwapResponse.Verdict[asked.size()];
        List<Class<?>> resolved = new ArrayList<>(asked.size());
        List<byte[]> resolvedDexes = new ArrayList<>(asked.size());
        for (int i = 0; i < asked.size(); i++) {
            SwapRequest.ClassToRedefine pair = asked.get(i);
            try {
                resolved.add(resolver.load(pair.binaryName()));
                resolvedDexes.add(
                        request.dexes().get(pair.dexIndex()).content());
                verdicts[i] = SwapResponse.Verdict.REDEFINED; // Optimiste...
            } catch (ClassNotFoundException absent) {
                verdicts[i] = SwapResponse.Verdict.ABSENT; // ...démenti dessous.
            }
        }
        SwapResponse response;
        if (asked.isEmpty()) {
            // Demande vide : rien à définir, réussite sans effet.
            response = new SwapResponse(SwapResponse.Status.OK, 0,
                    List.of(), "");
        } else if (resolved.isEmpty()) {
            // Aucune classe connue du processus : rien à redéfinir.
            response = new SwapResponse(SwapResponse.Status.ERROR, 0,
                    List.of(verdicts),
                    "aucune classe du lot n'est chargée dans le processus — "
                            + "une classe ajoutée ne se redéfinit pas, "
                            + "réinstallez");
        } else {
            Class<?>[] batch = resolved.toArray(new Class<?>[0]);
            byte[][] dexes = resolvedDexes.toArray(new byte[0][]);
            int code = redefiner.redefine(batch, dexes);
            if (code == 0) {
                response = new SwapResponse(
                        resolved.size() == asked.size()
                                ? SwapResponse.Status.OK
                                : SwapResponse.Status.PARTIAL,
                        resolved.size(), List.of(verdicts), "");
            } else {
                for (int i = 0; i < verdicts.length; i++) {
                    if (verdicts[i] != SwapResponse.Verdict.ABSENT) {
                        verdicts[i] = SwapResponse.Verdict.ERROR;
                    }
                }
                response = new SwapResponse(SwapResponse.Status.ERROR, 0,
                        List.of(verdicts), ForgeSwapAgent.describe(code));
            }
        }
        SwapWire.writeResponse(out, response);
    }
}
