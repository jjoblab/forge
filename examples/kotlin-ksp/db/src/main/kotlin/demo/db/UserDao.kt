package demo.db

import androidx.room.Dao
import androidx.room.Query

/**
 * DAO non suspendus — la plateforme perçue par Room est ANDROID (android.jar
 * au classpath d'analyse) : sur une plateforme JVM seule, Room exigerait des
 * fonctions suspendues (la sémantique KMP réelle).
 */
@Dao
interface UserDao {
    @Query("SELECT * FROM User")
    fun listAll(): List<User>

    @Query("SELECT * FROM User WHERE id = :id")
    fun byId(id: Long): User?
}
