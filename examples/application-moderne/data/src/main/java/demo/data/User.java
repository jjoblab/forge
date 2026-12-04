package demo.data;

import androidx.room.Entity;
import androidx.room.PrimaryKey;

/** Utilisateur de la base Room — entité Java. */
@Entity
public class User {
    @PrimaryKey
    public long id;

    public String name;

    public User() {
    }

    public User(long id, String name) {
        this.id = id;
        this.name = name;
    }
}
