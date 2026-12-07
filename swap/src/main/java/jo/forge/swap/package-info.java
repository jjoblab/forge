/**
 * La bibliothèque d'échange à chaud (chantier 9, étape 2, décision D-40) —
 * injectée par le moteur dans les APK DEBUG des projets construits.
 *
 * <p>Elle vit en RESSOURCE du jar du moteur ({@code /swap/classes.jar} et
 * {@code /swap/native/<abi>.so} — le motif de {@code /apt-runner.jar}) et
 * n'est publiée nulle part : les classes de l'application hôte ne doivent
 * RIEN connaître de Forge. Le paquet {@code jo.forge.swap} entre dans l'APK
 * par le dex que {@code PackageApkTask} pose en fin de séquence multidex,
 * et le fournisseur démarre au lancement par le manifeste fusionné.</p>
 *
 * <p>Trois couches, une seule frontière Android :</p>
 * <ul>
 *   <li>le contrat ({@link SwapRequest}, {@link SwapResponse}, la moitié
 *       SERVEUR de {@link SwapWire} et la session {@link SwapSession}) — pur
 *       Java, testé sur JVM, l'autre moitié du protocole vit dans le module
 *       client (publiée pour les coquilles) et le test croisé y épingle le
 *       format à l'octet ;</li>
 *   <li>l'agent {@link ForgeSwapAgent} — System.load puis attache JVMTI
 *       (API 28+, applications débogables), la passerelle vers
 *       RedefineClasses de {@code libforgeswap.so} ;</li>
 *   <li>l'amorce Android ({@link ForgeSwapProvider} le point d'entrée du
 *       manifeste, {@link ForgeSwapServer} la socket abstraite
 *       {@code forgeswap-<paquet>}) — fine, sans logique, testée sur
 *       l'appareil.</li>
 * </ul>
 */
package jo.forge.swap;
