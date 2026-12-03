package demo.app;

import demo.core.Calculator;

/**
 * Point d'entrée Java de l'exemple : appelle l'objet Kotlin de la
 * bibliothèque — la compilation mixte Kotlin/Java à travers les modules est
 * le cœur de la démonstration.
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) {
        System.out.println(Calculator.INSTANCE.greeting("Forge"));
        System.out.println("2 + 21 = " + Calculator.INSTANCE.add(2, 21));
    }
}
