package demo.ui

/**
 * Utilitaires d'interface de la bibliothèque : l'application Java consomme
 * cet objet KOTLIN — la tâche de compilation du frère porte le langage du
 * frère (app:compileJava dépend de ui:compileKotlin).
 */
object UiTools {

    fun message(name: String): String = "Salutations de la bibliothèque, $name !"
}
