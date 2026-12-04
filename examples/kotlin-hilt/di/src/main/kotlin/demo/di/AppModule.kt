package demo.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Le module Hilt : les @Provides de la bibliothèque, installés au singleton.
 * L'application l'agrège par son @HiltAndroidApp (le composant généré lit
 * les @Module de son classpath d'analyse — les classes de :di y sont).
 */
@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideGreeter(): Greeter = GreeterImpl("Forge injecte")
}
