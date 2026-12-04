package demo.data;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.Query;

import java.util.List;

/** Porte d'accès aux utilisateurs — le processeur Room génère UserDao_Impl. */
@Dao
public interface UserDao {
    @Query("SELECT * FROM User ORDER BY id")
    List<User> all();

    @Insert
    void insert(User user);
}
