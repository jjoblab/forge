package jo.forge.swap;

import java.util.List;

/**
 * La DEMANDE d'échange (le contrat du protocole « FSW1 », chantier 9, étape 2) :
 * les dex changés et, pour chaque classe à redéfinir, le nom BINNAIRE
 * ({@code demo.app.MainActivity}) et l'indice du dex qui la porte.
 *
 * <p>Le MÊME dex peut servir plusieurs classes (un dex multidex définit des
 * dizaines de classes) : l'indice évite de le transporter autant de fois —
 * ART accepte qu'un « octet de classe » de RedefineClasses soit un DEX qui
 * définit d'autres classes, seule celle nommée dans la paire compte.</p>
 *
 * <p>Pur modèle sans dépendance Android : testé sur JVM, partagé par les deux
 * moitiés du protocole (l'écriture vit chez le client, la lecture ici —
 * le test croisé du module client épingle le format à l'octet).</p>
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
