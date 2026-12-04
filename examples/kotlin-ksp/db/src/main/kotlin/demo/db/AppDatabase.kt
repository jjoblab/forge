package demo.db

import androidx.room.Database
import androidx.room.RoomDatabase

/** La base : sa classe AppDatabase_Impl est GÉNÉRÉE par KSP, en Kotlin. */
@Database(entities = [User::class], version = 1, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun userDao(): UserDao
}
