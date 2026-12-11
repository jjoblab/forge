package jo.forge.engine.bootstrap;

import jo.forge.api.FrameReader;
import jo.forge.api.FrameType;
import jo.forge.api.FrameWriter;
import jo.forge.api.MessageIO;
import jo.forge.engine.server.BuildEngineServer;
import jo.forge.engine.text.Texts;

import java.io.IOException;
import java.io.PrintStream;
import java.util.Arrays;

/**
 * Point d'entrée de la machine virtuelle du moteur.
 *
 * <p>Lancé par la coquille (ou par un test JVM) comme processus enfant :
 * {@code app_process -Xmx…&nbsp;/ jo.forge.engine.bootstrap.EngineMain [options]} avec
 * {@code CLASSPATH} pointant sur les jars dexés du moteur. Le canal de contrôle est
 * stdin/stdout ; stderr est réservé aux diagnostics d'écroulement
 * (décisions D-01 et D-03).</p>
 *
 * <p>Depuis le protocole 8 (v0.4.2), la LANGUE des sorties du moteur est un
 * argument : {@code --lang=fr|en} sur la ligne de lancement (la coquille le
 * construit depuis les préférences de l'utilisateur), la variable
 * d'environnement {@code FORGE_LANG} en repli, le français historique sinon.
 * Une requête de build qui PORTE sa langue ({@code BuildOptions.language})
 * prime sur ce défaut — la coquille de référence l'envoie par build, la
 * ligne de lancement sert les messages hors build et les coquilles
 * anciennes.</p>
 *
 * <p>Depuis l'étape 8, le serveur câblé par défaut est le **vrai moteur de build**
 * ({@link BuildEngineServer} : modèle {@code forge.json}, pipeline Java, empreintes).
 * L'option {@code --fake} conserve le moteur scripté de l'étape 2 (ping, version,
 * builds simulés), utile aux tests de contrat du canal.</p>
 */
public final class EngineMain {

    /**
     * Constructeur privé : classe utilitaire d'entrée.
     */
    private EngineMain() {
    }

    /**
     * Démarre le moteur sur les flux standards.
     *
     * <p>Le CANAL du protocole est stdout, capturé ICI, AVANT toute autre
     * chose : ensuite {@code System.out} est DÉTOURNÉ vers stderr. Pourquoi :
     * des outils embarqués écrivent directement sur stdout — d8 y écrit
     * {@code Info: Stripped invalid locals information…} dès qu'il dexe des
     * classes Kotlin aux tables locales invalides (kotlinx-coroutines le fait,
     * donc TOUT build Compose). Ces octets bruts au milieu des trames
     * longueur-préfixées corrompent le canal : le client lit une longueur
     * folle (« Longueur de trame invalide : 1231971951 », mesuré au chantier 0
     * sur application-compose) et le build meurt côté coquille alors que le
     * moteur continue seul. Détourné vers stderr, le bavardage des outils
     * rejoint les diagnostics — où il est le bienvenu.</p>
     *
     * @param args options : {@code --fake} pour le moteur scripté (tests de
     *             contrat) ; {@code --lang=fr|en} pour la langue DÉFAUT des
     *             sorties du moteur (protocole 8 — une requête qui porte sa
     *             langue prime, la variable d'environnement FORGE_LANG sert
     *             de repli, le français historique sinon).
     */
    public static void main(String[] args) {
        PrintStream channel = System.out;
        PrintStream diagnostics = System.err;
        System.setOut(diagnostics);
        // Le répertoire temporaire UTILISABLE avant tout : sur Android, le
        // défaut (/tmp) n'existe pas pour un processus applicatif et
        // sqlite-jdbc — embarqué par room-compiler — le VALIDE et y extrait
        // sa bibliothèque native (rapport du 2026-12-10 22:50 : le frontend
        // KSP de kotlin-ksp en est mort). Une fois par vie du processus,
        // avant que le moindre processeur ne lise les propriétés.
        Temporaire.garantir(diagnostics);
        languageDefault(args);
        boolean fake = Arrays.asList(args).contains("--fake");
        Runnable server = fake
                ? () -> launchFake(channel, diagnostics)
                : () -> launchReal(channel, diagnostics);
        server.run();
    }

    /**
     * Le défaut de langue du processus : l'argument {@code --lang=fr|en} d'abord,
     * la variable d'environnement {@code FORGE_LANG} ensuite, le français
     * historique sinon (protocole 8). Il sert les messages HORS build (répertoire
     * des tâches, stderr d'écroulement) et les coquilles anciennes qui
     * n'envoient pas la langue ; une requête qui la porte prime.
     */
    private static void languageDefault(String[] args) {
        for (String arg : args) {
            if (arg.startsWith("--lang=")) {
                Texts.setEngineDefault(arg.substring("--lang=".length()));
                return;
            }
        }
        Texts.setEngineDefault(System.getenv("FORGE_LANG"));
    }

    /**
     * Lance le moteur scripté (étape 2).
     */
    private static void launchFake(PrintStream channel, PrintStream diagnostics) {
        FakeEngineServer server = new FakeEngineServer(channel, diagnostics);
        try {
            server.serve(System.in);
            System.exit(0);
        } catch (IOException ioError) {
            diagnostics.println(Texts.engineDefault().channelCrash(ioError.getMessage()));
            System.exit(1);
        } catch (RuntimeException protocolError) {
            diagnostics.println(Texts.engineDefault().protocolErrorCrash(
                    protocolError.getMessage()));
            System.exit(2);
        }
    }

    /**
     * Lance le vrai moteur de build (étape 8 et suivantes).
     */
    private static void launchReal(PrintStream channel, PrintStream diagnostics) {
        BuildEngineServer server = new BuildEngineServer(channel, diagnostics);
        try {
            server.serve(System.in);
            System.exit(0);
        } catch (IOException ioError) {
            diagnostics.println(Texts.engineDefault().channelCrash(ioError.getMessage()));
            System.exit(1);
        } catch (RuntimeException protocolError) {
            diagnostics.println(Texts.engineDefault().protocolErrorCrash(
                    protocolError.getMessage()));
            System.exit(2);
        }
    }
}
