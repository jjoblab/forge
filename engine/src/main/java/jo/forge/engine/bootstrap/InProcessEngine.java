package jo.forge.engine.bootstrap;

import jo.forge.engine.server.BuildEngineServer;
import jo.forge.engine.server.EngineClasspath;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;

/**
 * L'entrée du moteur EN PROCESSUS : le même serveur que
 * {@link EngineMain}, mais sur des flux que l'hôte possède (des tubes), sans
 * {@code app_process} et sans {@code System.exit}.
 *
 * <p><b>Pourquoi</b> (la décision D-01, reconsidérée sur le terrain) : le moteur
 * historique vit dans un {@code app_process} à part — un écroulement ne touche
 * jamais l'interface, mais l'appareil paie un tas de 1024 Mo EN PLUS de celui
 * de l'atelier, du travailleur de compilation et des serveurs LSP. Sur un
 * appareil de 3,5 Go, la somme tuait le travailleur. En processus, le moteur
 * partage le tas de l'atelier : un tas de moins, et le même protocole.</p>
 *
 * <p><b>Le contrat</b> : l'hôte crée un {@code DexClassLoader} (ART) ou un
 * {@code URLClassLoader} (JVM) sur les jars du moteur, charge cette classe et
 * appelle {@link #serve} sur un fil dédié, avec {@code in} et {@code out}
 * reliés aux extrémités d'un {@code Process} adaptateur. Le classpath réel du
 * moteur est posé dans {@link EngineClasspath} AVANT le premier build : les
 * enfants de compilation (fourche, travailleur chaud) le reçoivent au lieu du
 * {@code java.class.path} de l'application hôte, qui ne contient pas les jars
 * du moteur.</p>
 */
public final class InProcessEngine {

    private InProcessEngine() {
    }

    /**
     * Sert le moteur sur les flux donnés, jusqu'à la fermeture de {@code in}.
     *
     * @param in              le canal de contrôle en entrée (les trames de
     *                        l'hôte).
     * @param out             le canal de contrôle en sortie (les trames du
     *                        moteur).
     * @param diagnostics     le journal d'écroulement (jamais les trames).
     * @param engineHome      le répertoire du moteur installé (composants
     *                        aapt2, plate-forme), ou {@code null}.
     * @param engineClasspath le classpath des jars du moteur, pour les
     *                        processus enfants de compilation ; {@code null}
     *                        garde le classpath système.
     * @throws IOException si le canal tombe.
     */
    public static void serve(InputStream in, OutputStream out,
                             PrintStream diagnostics, Path engineHome,
                             String engineClasspath) throws IOException {
        if (engineClasspath != null && !engineClasspath.isBlank()) {
            EngineClasspath.set(engineClasspath);
        }
        new BuildEngineServer(out, diagnostics, engineHome).serve(in);
    }
}
