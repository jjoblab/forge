package demo.core;

/**
 * Salutations de démonstration du module core.
 */
public final class Greetings {

    private Greetings() {
    }

    /**
     * Salue quelqu'un poliment.
     *
     * @param name le nom à saluer.
     * @return la salutation.
     */
    public static String greet(String name) {
        return "Bonjour, " + name + " !";
    }
}
