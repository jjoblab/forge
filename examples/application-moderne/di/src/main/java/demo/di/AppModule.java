package demo.di;

import android.content.Context;

import androidx.room.Room;

import javax.inject.Singleton;

import dagger.Module;
import dagger.Provides;
import demo.data.AppDatabase;
import demo.data.UserDao;

/** Fournit la base Room et son DAO — le processeur Dagger valide le graphe. */
@Module
public abstract class AppModule {

    @Provides
    @Singleton
    static AppDatabase database(Context context) {
        return Room.databaseBuilder(context, AppDatabase.class, "forge.db")
                .allowMainThreadQueries()
                .build();
    }

    @Provides
    @Singleton
    static UserDao userDao(AppDatabase database) {
        return database.userDao();
    }
}
