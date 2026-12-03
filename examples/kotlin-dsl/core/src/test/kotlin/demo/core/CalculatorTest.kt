package demo.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Vrai test Jupiter de l'exemple : la tâche core:test le compile puis
 * l'exécute (JUnit 5 découvert sur le classpath de test — junit-jupiter en
 * testImplementation, junit-platform-launcher en testRuntimeOnly).
 */
class CalculatorTest {

    @Test
    fun additionWorks() {
        assertEquals(4, Calculator.add(2, 2))
    }

    @Test
    fun greetingIsPolite() {
        assertEquals("Bonjour, Forge !", Calculator.greeting("Forge"))
    }
}
