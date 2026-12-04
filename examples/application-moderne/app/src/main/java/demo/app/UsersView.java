package demo.app;

import demo.core.Formatter;
import demo.data.User;

import java.util.ArrayList;
import java.util.List;

/** Présentation des utilisateurs en Java — le Java et le Kotlin du module
 * coopèrent (compilation jointe), comme dans les vrais projets. */
public final class UsersView {
    private UsersView() {
    }

    public static List<String> lines(List<User> users) {
        List<String> lines = new ArrayList<>();
        for (User user : users) {
            lines.add(Formatter.user(user.id, user.name));
        }
        return lines;
    }
}
