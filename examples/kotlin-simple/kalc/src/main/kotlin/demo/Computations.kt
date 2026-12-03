package demo

/**
 * Utilitaires Kotlin de l'exemple : le module est déclaré "language": "kotlin",
 * ses sources .kt vivent dans src/main/kotlin (convention), le Java du module
 * cohabite dans src/main/java et compile CONTRE les classes Kotlin.
 */
object Computations {

    fun twice(x: Int): Int = x * 2

    fun greet(name: String): String = "Salut, $name !"
}
