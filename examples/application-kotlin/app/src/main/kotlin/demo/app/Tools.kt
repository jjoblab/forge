package demo.app

/**
 * Utilitaires Kotlin de l'exemple : gabarit de chaîne (stdlib) et expression
 * when — les dépendances Maven du module servent la compilation et l'exécution.
 */
object Tools {

    fun tagline(greeting: String, name: String): String = "$greeting, $name !"

    fun countOfWords(text: String): Int = when (text.isBlank()) {
        true -> 0
        else -> text.trim().split(Regex("\\s+")).size
    }
}
