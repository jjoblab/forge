package jo.forge.engine.pipeline.java;

/**
 * La cale ART de {@code trySetAccessible} : ce que le JDK 9 appelle
 * {@code AccessibleObject.trySetAccessible()} et que la plate-forme
 * Android n'A JAMAIS PORTÉ — l'appel direct y meurt de
 * {@code No virtual method trySetAccessible()Z}.
 *
 * <p><b>Le constat</b> (rapport appareil du 2026-12-10 18:43, moteur
 * 0.4.19, SM-A235M Android 14, kotlin-hilt) : le dexage borné a tenu (le
 * build de 335 minutes est mort), le frontal KSP a vécu 5 minutes… puis
 * {@code di:kspDebugKotlin} a échoué sur
 * {@code No virtual method trySetAccessible()Z in class
 * java.lang.reflect.Constructor}. L'appel vient de la FERMETURE DU
 * PROCESSEUR — le {@code dagger-spi} 2.56.2 porte trois lambdas de Room
 * ombrées ({@code typeVarNameConstructor/CompanionInstance/FactoryMethod})
 * qui lisent les noms de variables de types par réflexion. La méthode vit
 * sur la JVM depuis Java 9 ; la plate-forme Android ne l'a JAMAIS adoptée
 * (la référence publique ne la porte pas, l'android.jar du SDK non plus
 * — un vidage ASM des octets du stub le prouve : deux setAccessible et
 * un isAccessible, rien d'autre). La JVM du bac à sable est trop
 * clémente : AUCUN test naïf ne voyait le mur — le harnais
 * {@code ContratArt} (ban c) le dit depuis les octets.</p>
 *
 * <p><b>La cale</b> : {@code setAccessible(true)} est l'API publique
 * (niveau 1) d'où {@code trySetAccessible} dérive — JDK 9 : « essaie de
 * lever le drapeau, répond {@code false} si l'opération est refusée » —
 * jamais d'exception. La cale porte exactement ce contrat :
 * {@link #trySet} essaie, répond {@code true} si posé, {@code false} si
 * refusé, et ne lève JAMAIS.</p>
 *
 * <p><b>Le branchement</b> : {@link PatchProcesseursArt} redirige, au
 * dexage des jars de processeurs, toute invocation
 * {@code X.trySetAccessible()} (X un {@code AccessibleObject}) vers
 * {@code trySet(X)} — le récepteur devient premier argument, la pile est
 * identique, le comportement est le même sur JVM (où la méthode existe
 * et dit la même chose) et sur ART (où la cale la remplace).</p>
 */
public final class AccessibleArt {

    private AccessibleArt() {
    }

    /**
     * Le drapeau accessible de l'objet, tenté sans jamais lever — le
     * contrat de {@code trySetAccessible} du JDK 9, servi par l'API
     * publique d'Android.
     *
     * @param accessible l'objet réfléchi (constructeur, méthode, champ).
     * @return {@code true} si le drapeau est posé, {@code false} si
     *         l'opération est refusée.
     */
    public static boolean trySet(java.lang.reflect.AccessibleObject accessible) {
        try {
            accessible.setAccessible(true);
            return true;
        } catch (RuntimeException refus) {
            // Le JDK répond false sur un refus ; la cale en fait autant.
            return false;
        }
    }
}
