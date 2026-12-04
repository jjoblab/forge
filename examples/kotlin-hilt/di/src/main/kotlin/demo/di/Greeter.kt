package demo.di

/** Le service injecté : une interface de bibliothèque. */
interface Greeter {
    fun greet(): String
}

/** L'implémentation fournie par le @Provides de [AppModule]. */
class GreeterImpl(private val message: String) : Greeter {
    override fun greet(): String = message
}
