package demo.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Une ligne de la base : le @Entity que le processeur Room lit par KSP. */
@Entity
data class User(@PrimaryKey val id: Long, val name: String)
