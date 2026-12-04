package demo.data;

import androidx.room.Database;
import androidx.room.RoomDatabase;

/** Base Room de l'exemple — le processeur génère AppDatabase_Impl. */
@Database(entities = {User.class}, version = 1, exportSchema = false)
public abstract class AppDatabase extends RoomDatabase {
    public abstract UserDao userDao();
}
