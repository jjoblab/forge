package demo.app;

import demo.core.Greetings;
import demo.core.Texts;

/**
 * Point d'entrée de l'exemple : assemble des salutations à partir du module core.
 */
public final class App {

    private App() {
    }

    /**
     * Construit le message de bienvenue de l'application.
     *
     * @param nom nom de l'utilisateur.
     * @return le message complet.
     */
    public static String bienvenue(String name) {
        return Texts.join(" — ", Greetings.greet(name),
                "bienvenue dans l'exemple Forge multi-modules");
    }
}
