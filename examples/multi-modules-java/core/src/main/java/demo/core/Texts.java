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
     * @param separator séparateur inséré entre les mots.
     * @param words      mots à joindre.
     * @return la chaîne jointe.
     */
    public static String join(String separator, String... words) {
        return String.join(separator, words);
    }
}
