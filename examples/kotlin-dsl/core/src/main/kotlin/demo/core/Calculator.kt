package demo.core

/**
 * Utilitaires de calcul de l'exemple : l'objet est testé par le VRAI test
 * Jupiter du source set de test (src/test/kotlin) — la convention d'un
 * module Kotlin donne src/main/kotlin ET src/test/kotlin.
 */
object Calculator {

    fun add(a: Int, b: Int): Int = a + b

    fun greeting(name: String): String = "Bonjour, $name !"
}
