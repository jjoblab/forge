package jo.forge.client.swap;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;


/**
 * Le client d'échange à chaud de la coquille (chantier 9, étape 2, décision
 * D-40) : après un build dont le plan d'installation dit DEX SEULS, extraire
 * les classes redéfinies des dex changés, se connecter à la socket abstraite
 * de l'application lancée ({@code forgeswap-<paquet>}), envoyer les paires
 * (nom de classe, dex), lire le verdict.
 *
 * <p>Sémantique Apply Changes assumée : un échange réussi change le code EN
 * MÉMOIRE du processus lancé — l'APK installé, lui, ne bouge pas (le plan
 * d'installation le redira honnêtement au tour suivant). La PERSISTANCE
 * reste la réinstallation : l'échange sert la boucle « modifier, voir »,
 * quand seuls des corps de méthodes ont changé.</p>
 *
 * <p>Pur Java SANS Android : la socket abstraite est une interface
 * {@link Connector} — la coquille Android y branche {@code LocalSocket}
 * (espace de noms abstrait), les tests y branchent des flux en mémoire. Le
 * client publié est autonome (l'application officielle qui consomme Forge
 * l'emporte tel quel).</p>
 */
public final class HotSwapClient {

    /** Le préfixe de la socket (celui de la bibliothèque injectée). */
    static final String SOCKET_PREFIX = "forgeswap-";

    /** La connexion à une socket locale ABSTRAITE (l'espace est commun). */
    public interface Connector {

        /**
         * Se connecte à une socket locale abstraite.
         *
         * @param name le nom ({@code forgeswap-<paquet>}).
         * @return la connexion ouverte.
         * @throws IOException personne n'écoute (l'application ne court pas,
         *                     ou la bibliothèque d'échange n'y vit pas).
         */
        Connection connect(String name) throws IOException;
    }

    /** Une connexion ouverte (flux entrant/sortant, fermeture unique). */
    public interface Connection extends AutoCloseable {

        /** Le flux de la demande. */
        OutputStream out() throws IOException;

        /** Le flux de la réponse. */
        InputStream in() throws IOException;

        @Override
        void close() throws IOException;
    }

    /** Un échange tenté : le verdict de la coquille. */
    public enum Outcome {

        /** Le changement vit dans l'application lancée : rien à réinstaller. */
        APPLIED,

        /** L'application n'écoute pas (elle ne court pas, ou sans échange). */
        NOT_RUNNING,

        /** L'échange a été refusé (le détail est dans le message) : réinstaller. */
        REFUSED
    }

    /** Le résultat d'un échange : le verdict et son détail lisible. */
    public record Result(Outcome outcome, int redefined, int asked,
                         String message) {
    }

    private final Connector connector;

    /** @param connector la fabrique de connexions (LocalSocket sur appareil). */
    public HotSwapClient(Connector connector) {
        this.connector = connector;
    }

    /**
     * Tente l'échange d'un build DEX SEULS.
     *
     * @param packageName  le paquet de l'application ciblée.
     * @param changedDexes les dex changés (nom d'entrée + octets de l'APK
     *                     courant), dans l'ordre du plan.
     * @return le résultat (jamais null) — {@link Outcome#NOT_RUNNING} quand
     *         personne n'écoute, {@link Outcome#REFUSED} sur tout refus
     *         (l'attache, une classe ajoutée, une méthode ajoutée — les
     *         limites d'Apply Changes), {@link Outcome#APPLIED} quand tout
     *         le lot est redéfini.
     */
    public Result swap(String packageName,
                       List<SwapRequest.Dex> changedDexes) {
        List<SwapRequest.ClassToRedefine> asked = new ArrayList<>();
        List<byte[]> contents = new ArrayList<>();
        for (SwapRequest.Dex dex : changedDexes) {
            int index = contents.size();
            contents.add(dex.content());
            try {
                for (String binaryName : DexClassList.binaryNames(
                        dex.content())) {
                    asked.add(new SwapRequest.ClassToRedefine(binaryName,
                            index));
                }
            } catch (IOException unreadable) {
                return new Result(Outcome.REFUSED, 0, 0,
                        "dex changé illisible (" + dex.name() + ") : "
                                + unreadable.getMessage());
            }
        }
        if (asked.isEmpty()) {
            return new Result(Outcome.REFUSED, 0, 0,
                    "aucune classe définie par les dex changés");
        }
        try (Connection connection = connector.connect(
                SOCKET_PREFIX + packageName)) {
            SwapWire.writeRequest(connection.out(),
                    new SwapRequest(changedDexes, asked));
            SwapResponse response = SwapWire.readResponse(connection.in());
            return switch (response.status()) {
                case OK -> new Result(Outcome.APPLIED, response.redefined(),
                        asked.size(), "");
                case PARTIAL -> new Result(Outcome.REFUSED,
                        response.redefined(), asked.size(),
                        "état mixte : " + (asked.size() - response.redefined())
                                + " classe(s) absente(s) du processus"
                                + " (ajoutée ?) — " + response.message());
                case ERROR -> new Result(Outcome.REFUSED, 0, asked.size(),
                        response.message().isBlank()
                                ? "refus de la redéfinition"
                                : response.message());
            };
        } catch (IOException | java.io.UncheckedIOException unreachable) {
            // La connexion refusée est le cas ORDINAIRE (l'application ne
            // court pas) : jamais une erreur, un verdict. Le UncheckedIOException
            // couvre les connecteurs qui enveloppent (le geste lambda).
            String told = unreachable instanceof java.io.UncheckedIOException wrapped
                    && wrapped.getCause() != null
                            ? wrapped.getCause().getMessage()
                            : unreachable.getMessage();
            return new Result(Outcome.NOT_RUNNING, 0, asked.size(), told);
        }
    }
}
