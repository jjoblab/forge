package jo.forge.engine.diag;

/**
 * Messages honnêtes pour les erreurs graves ({@code java.lang.Error}) des tâches
 * et du moteur — correctif v0.2.6, causes racines dépliées en v0.2.19.
 *
 * <p>Constat à l'origine : le crash d'ECJ sur ART
 * ({@code Failed resolution of: Ljavax/lang/model/SourceVersion;}) était affiché
 * « probablement un manque de mémoire : réessayez en mode basse mémoire » — un
 * {@link LinkageError} n'est pas un manque de mémoire, et le mauvais conseil
 * envoyait l'utilisateur sur une fausse piste. La mémoire n'est qu'UNE cause
 * possible d'erreur grave ; chaque famille a désormais son message et son
 * conseil, sans spéculation.</p>
 *
 * <p><b>Causes racines dépliées</b> (v0.2.19, rapport appareil v0.2.18) : la
 * régression a tué {@code processResources} d'un {@code ExceptionInInitializerError}
 * dont le message était VIDE sur ART — l'exception portée dedans (une
 * {@code PatternSyntaxException} nommant le motif fautif et l'index) n'était
 * jamais montrée, et le rapport ne disait rien de plus que « signalez le
 * problème ». Désormais la CHAÎNE des causes est dépliée dans le message :
 * classe racine, message racine, et première trame du moteur — l'appareil
 * s'autodiagnostique au lieu d'exiger une reproduction côté bureau.</p>
 */
public final class SevereErrorMessages {

    /** Plafond du message de la cause racine (un message d'ICU ou d'un parseur peut être long). */
    private static final int CAP_MESSAGE = 300;

    private SevereErrorMessages() {
    }

    /**
     * Rédige le message d'une erreur grave pour le contexte donné (tâche ou
     * build), classée par famille réelle, cause racine dépliée.
     *
     * @param erreur   l'erreur à décrire.
     * @param contexte où elle s'est produite (ex. {@code core:compileJava}).
     * @return le message honnête, avec le conseil adapté à la famille.
     */
    public static String pour(Throwable error, String context) {
        String cause = inHead(error);
        String preamble = "Erreur grave dans " + context + " (" + cause + ")";
        String root = stringCauses(error);
        if (error instanceof OutOfMemoryError) {
            return preamble + root + " — mémoire insuffisante :"
                    + " réessayez en mode basse mémoire";
        }
        if (error instanceof LinkageError) {
            // NoClassDefFoundError, ExceptionInInitializerError,
            // NoSuchMethodError, VerifyError… : une classe ou un membre manque
            // — ou un INITIALISEUR STATIQUE a levé — sur le classpath du
            // moteur. Deux familles réelles : un COMPOSANT incomplet
            // (téléchargement interrompu — l'assistant répare), ou une API ou
            // une SÉMANTIQUE de bureau divergente qu'ART ne porte pas (v0.2.13
            // : javax.xml.stream/StAX ; v0.2.15 : java.lang.ProcessHandle dans
            // l'explosion d'AAR ; v0.2.18 : regex compilée par ICU qui refuse
            // l'accolade orpheline qu'OpenJDK tolère). Ce n'est PAS un problème
            // de mémoire ; la cause racine dépliée dit laquelle.
            return preamble + root + " — classe ou membre manquant sur le"
                    + " classpath du moteur (ou initialiseur statique en échec)"
                    + " : composant probablement incomplet (réparation par"
                    + " l'assistant d'installation) ou API de bureau absente"
                    + " d'ART — signalez le problème avec le rapport de diagnostic";
        }
        if (error instanceof StackOverflowError) {
            return preamble + root + " — pile d'exécution épuisée (récursion),"
                    + " signalez le problème avec le rapport de diagnostic";
        }
        return preamble + root;
    }

    /**
     * L'en-tête entre parenthèses : le message de l'erreur s'il existe, son nom
     * de classe sinon (sur ART, un {@code ExceptionInInitializerError} n'a PAS
     * de message — c'était tout ce que le rapport v0.2.18 montrait).
     */
    private static String inHead(Throwable error) {
        return error.getMessage() == null
                ? error.getClass().getSimpleName() : error.getMessage();
    }

    /**
     * Déplie la chaîne des causes ({@code getCause()}, et
     * {@code getException()} d'un {@code ExceptionInInitializerError}) jusqu'à
     * la racine : « — cause racine Classe : message — levée à Trame ».
     *
     * <p>La trame retenue est la première du moteur ({@code jo.forge.}) dans
     * la pile de la racine — le point du NÔTRE qui a déclenché, pas un
     * interne de plate-forme. Vide si l'erreur n'a pas de cause (le message
     * reste alors exactement celui d'avant v0.2.19).</p>
     */
    private static String stringCauses(Throwable error) {
        Throwable root = error.getCause();
        if (root == null && error instanceof ExceptionInInitializerError) {
            // Le porteur historique de l'exception d'initialisation (souvent
            // absent de getCause() sur ART).
            root = ((ExceptionInInitializerError) error).getException();
        }
        while (root != null && root.getCause() != null) {
            root = root.getCause(); // Jusqu'à la RACINE, pas au premier étage.
        }
        if (root == null) {
            return "";
        }
        StringBuilder text = new StringBuilder(" — cause racine ")
                .append(root.getClass().getName());
        if (root.getMessage() != null) {
            String message = root.getMessage().strip();
            if (message.length() > CAP_MESSAGE) {
                message = message.substring(0, CAP_MESSAGE) + "…";
            }
            text.append(" : ").append(message.replace('\n', ' '));
        }
        String frame = frameEngine(root);
        if (frame != null) {
            text.append(" — levée à ").append(frame);
        }
        return text.toString();
    }

    /** La première trame du moteur dans la pile de la cause racine. */
    private static String frameEngine(Throwable root) {
        StackTraceElement[] frames = root.getStackTrace();
        if (frames == null) {
            return null;
        }
        for (StackTraceElement frame : frames) {
            if (frame.getClassName().startsWith("jo.forge.")) {
                return frame.toString();
            }
        }
        return null;
    }
}
