package demo.core;

/**
 * Petits utilitaires de texte, pour l'exemple multi-modules.
 */
public final class Texts {

    private Texts() {
    }

    /**
     * Joint des mots avec un séparateur.
     *
     * @param separateur séparateur inséré entre les mots.
     * @param mots       mots à joindre.
     * @return la chaîne jointe.
     */
    public static String join(String separator, String... words) {
        return String.join(separator, words);
    }
}
