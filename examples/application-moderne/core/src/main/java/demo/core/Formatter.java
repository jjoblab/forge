package demo.core;

/** Le côté Java de la bibliothèque : appelé par le Kotlin du même module. */
public final class Formatter {
    private Formatter() {
    }

    public static String title(String text) {
        return "=== " + text + " ===";
    }

    public static String user(long id, String name) {
        return "#" + id + " — " + name;
    }
}
