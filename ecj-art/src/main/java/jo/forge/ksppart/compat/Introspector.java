package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.beans.Introspector} pour ART : le seul usage constaté
 * du frontal est {@code decapitalize} — la règle JavaBeans, réimplémentée
 * depuis son contrat documenté : « FooBah devient fooBah, X devient x,
 * mais URL reste URL » (deux majuscules initiales : inchangé).
 */
public final class Introspector {

    private Introspector() {
    }

    /**
     * La règle documentée de JavaBeans : si la chaîne fait plus d'un
     * caractère ET que ses deux premiers sont des majuscules, elle est
     * inchangée ; sinon la première lettre passe en minuscule.
     */
    public static String decapitalize(String name) {
        if (name == null || name.isEmpty()) {
            return name;
        }
        if (name.length() > 1
                && Character.isUpperCase(name.charAt(1))
                && Character.isUpperCase(name.charAt(0))) {
            return name;
        }
        char[] letters = name.toCharArray();
        letters[0] = Character.toLowerCase(letters[0]);
        return new String(letters);
    }
}
