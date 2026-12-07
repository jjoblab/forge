package javax.lang.model.util;

/**
 * Genre de commentaire de documentation — addition embarquée pour ART
 * (correctif v0.4.9, publication du 2026-12-07 prise en faute).
 *
 * <p>Pourquoi cette classe existe : l'ECJ d'ecj-art (chantier 8.3, ECJ 3.40)
 * implémente l'API {@code javax.lang.model} du JDK 23, qui a gagné l'énumération
 * imbriquée {@code Elements.DocCommentKind} ({@code getDocCommentKind} d'
 * {@code ElementsImpl9} y retourne {@link #TRADITIONAL} pour un javadoc
 * {@code /** …&#42;/} et {@link #END_OF_LINE} pour un commentaire en fin de
 * ligne). Le compilateur RÉFÉRENCE cette classe dans son pool de constantes ;
 * or l'API {@code java.compiler} du jar est extraite du module de la JVM
 * D'ASSEMBLAGE — épinglée JDK 17 en CI, dont le module ignore l'énumération
 * (elle est née au JDK 23). Le garde-fou de l'assemblage
 * ({@code verifyReferencesApi}) a arrêté net la publication v0.4.9 :
 * « classe référencée par le compilateur mais absente du jar API ».</p>
 *
 * <p>Pourquoi ce NOM à dollar : ECJ référence le NOM BINAIRE
 * {@code javax/lang/model/util/Elements$DocCommentKind}. Un type de HAUT
 * NIVEAU nommé {@code Elements$DocCommentKind} produit exactement ce nom
 * binaire — SANS redéfinir l'interface {@code Elements} elle-même : le jar
 * continue de servir le {@code Elements} du module (JDK 17) INTACT, et la
 * classe compilée ici s'y AJOUTE (seul {@code SourceVersion} a le droit de
 * REMPLACER une classe du module — la garde de l'assemblage l'exige).
 * La gamme et l'ordre des constantes suivent l'API publiée du JDK 23.</p>
 *
 * <p>Sur une JVM de bureau, la classe vient du JDK (23+ si le processeur
 * d'annotations la demande) ; cette réécriture ne vit que dans le composant
 * {@code java-compiler} pour ART. Écrite à la main contre l'API publiée
 * (Apache-2.0, voir docs/distribution.md §7) — aucun octet de l'OpenJDK
 * n'est embarqué ici.</p>
 */
public enum Elements$DocCommentKind {

    /** Commentaire de documentation en fin de ligne ({@code /// …}). */
    END_OF_LINE,

    /** Commentaire de documentation traditionnel ({@code /** … &#42;/}). */
    TRADITIONAL
}
