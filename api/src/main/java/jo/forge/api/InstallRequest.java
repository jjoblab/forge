package jo.forge.api;

/**
 * La demande d'installation d'un APK (protocole 17, D-44) : la tâche
 * {@code installDebug} du moteur a CONSTRUIT le paquet ({@code packageDebug}
 * — signé) ; l'INSTALLATION est le geste de la coquille, qui seule a le
 * contexte de l'activité Android (PackageInstaller) — le moteur, pur Java,
 * la lui DÉLÈGUE par cette trame.
 *
 * <p>Le « non-écart » de la comparaison d'alors reposait sur la mauvaise
 * référence : la tâche {@code installDebug} EXISTE côté AGP (« Installs the
 * Debug build. », vérifié sur sortie réelle). Une coquille qui reçoit cette
 * trame sans savoir l'installer l'ignore sans rompre le canal (la tâche a
 * déjà réussi — le refus honnête vit dans le JOURNAL de la tâche).</p>
 *
 * @param buildId l'identifiant du build qui a produit le paquet.
 * @param apkPath le chemin de l'APK signé à installer (relatif à la racine
 *                du projet).
 */
public record InstallRequest(String buildId, String apkPath) {
}
