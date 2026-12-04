package demo.core

/** Le côté Kotlin de la bibliothèque : compose avec le Java du module. */
object Formats {
    fun title(text: String): String = Formatter.title(text)
}
