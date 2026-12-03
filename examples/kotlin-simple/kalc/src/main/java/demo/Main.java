package demo;

/**
 * Point d'entrée Java de l'exemple : appelle l'objet Kotlin du module — la
 * compilation mixte est le cœur de la démonstration (compileKotlin précède
 * compileJava, les deux langages partagent le répertoire de classes).
 *
 * <p>La méthode s'appelle {@code twice} : {@code double} est un MOT-CLÉ du
 * Java — un identifiant légal en Kotlin y serait impossible à invoquer.</p>
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) {
        System.out.println(Computations.INSTANCE.greet("Forge"));
        System.out.println("doubled=" + Computations.INSTANCE.twice(21));
    }
}
