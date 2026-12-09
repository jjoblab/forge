package jo.forge.ksppart.compat;

/**
 * Shim de {@code javax.management.NotificationListener} pour ART :
 * l'écouteur du watcher mémoire d'IntelliJ — aucune notification n'arrive
 * (contrairement au composant compilateur Kotlin, le frontal KSP n'a PAS de
 * surface javax servie par ailleurs : le type est shimmé ici même).
 */
public interface NotificationListener {
}
