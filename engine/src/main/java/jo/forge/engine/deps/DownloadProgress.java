package jo.forge.engine.deps;

/**
 * Observateur des téléchargements de la résolution Maven : chaque transfert réseau
 * est visible au fil de l'eau (début, avancement, fin) — la résolution d'un projet
 * Compose, c'est des centaines de requêtes séquentielles, et un silence de plusieurs
 * minutes sur un appareil se lit comme un plantage.
 *
 * <p>Parité assumée avec le moteur de référence : Gradle affiche chaque téléchargement
 * (« Downloading https://… ») et, en console riche, une barre de progression par
 * fichier. Les événements émis ici alimentent le journal du build ET les événements
 * structurés vers la coquille ({@code DownloadEvent}, protocole 2).</p>
 *
 * <p><b>Contrat v0.4.8 (constats B1-B3 du rapport d'analyse)</b> : chaque appel porte
 * un {@link Download} IDENTIFIÉ — ressource TOUJOURS remplie (l'avancement d'un
 * téléchargement se rattache à son fichier, même quand plusieurs tournent en
 * parallèle), coordonnée et dépôt quand ils sont connus, et un identifiant unique
 * par téléchargement. Tout {@link #start} a exactement UNE issue — {@link #end} en
 * cas de succès, {@link #failed} sinon (erreur réseau, intégrité refusée,
 * annulation) : une application ne garde plus jamais un téléchargement « en cours »
 * orphelin.</p>
 *
 * <p>Contrat d'appel : depuis le fil de la résolution (jamais multi-fil) ; aucune
 * méthode ne lève ; l'implémentation doit être rapide (rendu ou mise en file, pas
 * de travail).</p>
 */
public interface DownloadProgress {

    /**
     * Un téléchargement identifié (constats B1-B2) : l'identifiant est unique par
     * téléchargement du processus ; la coordonnée et le dépôt sont vides quand le
     * contexte n'est pas connu (téléchargements internes du transport).
     *
     * @param id             identifiant unique du téléchargement.
     * @param coordinate     coordonnée Maven ({@code g:a:v}), ou chaîne vide.
     * @param repository     dépôt d'origine (URL), ou chaîne vide.
     * @param resource       fichier court (ex. {@code ui-android-1.7.1.aar}).
     * @param totalExpected  taille annoncée en octets, ou {@code -1} si inconnue.
     */
    record Download(long id, String coordinate, String repository,
                    String resource, long totalExpected) {
    }

    /**
     * Un téléchargement démarre.
     *
     * @param download le téléchargement identifié.
     */
    default void start(Download download) {
    }

    /**
     * Avancement d'un téléchargement en cours — émission bornée DANS LE TEMPS
     * (au plus toutes les 250 ms, constat B5 : à 10 Mo/s les anciens seuils
     * d'octets inondaient le canal ; à 20 Ko/s ils laissaient l'application
     * paraître figée) et toujours terminée par l'issue du téléchargement.
     *
     * @param download le téléchargement identifié (ressource remplie).
     * @param read     octets reçus à ce stade.
     */
    default void ahead(Download download, long read) {
    }

    /**
     * Un téléchargement est terminé (fichier posé dans le cache, somme vérifiée).
     *
     * @param download le téléchargement identifié.
     * @param bytes    la taille finale en octets.
     */
    default void end(Download download, long bytes) {
    }

    /**
     * Un téléchargement démarre puis ÉCHOUE (constat B3) : erreur réseau,
     * intégrité refusée ou annulation — l'issue est garantie, l'application
     * peut fermer la barre et dire pourquoi.
     *
     * @param download le téléchargement identifié.
     * @param read     octets reçus au moment de l'échec.
     * @param cause     la cause lisible (jamais nulle).
     */
    default void failed(Download download, long read, String cause) {
    }
}
