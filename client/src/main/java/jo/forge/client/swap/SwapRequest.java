package jo.forge.client.swap;

import java.util.List;

/**
 * La DEMANDE d'échange côté coquille (le contrat du protocole « FSW1 »,
 * chantier 9, étape 2) — le jumeau de {@code jo.forge.swap.SwapRequest} qui
 * vit dans la bibliothèque injectée : les DEUX formes sont épinglées à
 * l'octet par le test croisé du module, elles ne se référencent jamais à
 * l'exécution (le client publié est autonome, la bibliothèque injectée
 * n'est publiée nulle part).
 *
 * @param dexes    les dex changés (nom d'entrée + octets), jamais null.
 * @param classes  les paires (nom binaire, indice de dex), jamais null.
 */
public final class SwapRequest {

    /** Un dex changé : son nom d'entrée dans l'APK ({@code classes3.dex}). */
    public record Dex(String name, byte[] content) {

        public Dex {
            content = content == null ? new byte[0] : content.clone();
        }
    }

    /** Une classe à redéfinir : nom binaire + indice du dex qui la porte. */
    public record ClassToRedefine(String binaryName, int dexIndex) {
    }

    private final List<Dex> dexes;
    private final List<ClassToRedefine> classes;

    public SwapRequest(List<Dex> dexes, List<ClassToRedefine> classes) {
        this.dexes = List.copyOf(dexes);
        this.classes = List.copyOf(classes);
    }

    /** Les dex changés. */
    public List<Dex> dexes() {
        return dexes;
    }

    /** Les paires classe-dex, dans l'ordre de la demande. */
    public List<ClassToRedefine> classes() {
        return classes;
    }
}
