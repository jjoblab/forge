package jo.forge.app;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import jo.forge.client.swap.HotSwapClient;
import jo.forge.client.swap.SwapRequest;

/**
 * L'échange à chaud côté coquille (chantier 9, étape 2, décision D-40) : après
 * un build dont le plan d'installation dit DEX SEULS, tenter l'échange AVANT
 * la réinstallation — le changement vit dans l'application lancée sans rien
 * réinstaller, sans relancer l'activité.
 *
 * <p>La socket locale ABSTRAITE (l'espace des noms est commun à l'appareil)
 * relie la coquille au serveur de la bibliothèque injectée
 * ({@code forgeswap-<paquet>}) ; le protocole, la lecture des classes du dex
 * et la lecture du plan vivent dans le module client PUBLIÉ
 * ({@code jo.forge.client.swap}) — la même boîte à outils sert l'application
 * officielle qui consomme Forge.</p>
 *
 * <p>Sémantique Apply Changes assumée : un échange réussi ne touche PAS
 * l'APK installé — l'instantané d'index de l'installation ne bouge pas, le
 * prochain plan le dira honnêtement. La persistance reste la
 * réinstallation.</p>
 */
final class HotSwap {

    /** La déclaration du paquet dans le manifeste fusionné (XML plat). */
    private static final Pattern PACKAGE = Pattern.compile(
            "package\\s*=\\s*\"([^\"]+)\"");

    private final HotSwapClient client = new HotSwapClient(
            HotSwap::connectAbstract);

    private HotSwap() {
        // Fabriqué par essayer().
    }

    /**
     * Tente l'échange d'un build DEX SEULS.
     *
     * @param apk        l'APK du build courant (ses entrées changées y vivent).
     * @param changedDex les dex changés (noms d'entrées, l'ordre du plan).
     * @return le résultat (jamais null).
     */
    static HotSwapClient.Result essayer(Path apk, List<String> changedDex) {
        try {
            String packageName = packageOf(apk);
            if (packageName == null) {
                return new HotSwapClient.Result(
                        HotSwapClient.Outcome.REFUSED, 0, 0,
                        "paquet illisible dans le manifeste fusionné");
            }
            return new HotSwap().client.swap(packageName,
                    dexOf(apk, changedDex));
        } catch (IOException unreadable) {
            return new HotSwapClient.Result(HotSwapClient.Outcome.REFUSED, 0,
                    0, unreadable.getMessage() == null
                            ? unreadable.getClass().getSimpleName()
                            : unreadable.getMessage());
        }
    }

    /**
     * Les octets des dex changés, lus de l'APK du build courant.
     */
    private static List<SwapRequest.Dex> dexOf(Path apk,
                                               List<String> changedDex)
            throws IOException {
        List<SwapRequest.Dex> dexes = new ArrayList<>(changedDex.size());
        try (ZipFile zip = new ZipFile(apk.toFile())) {
            for (String name : changedDex) {
                ZipEntry entry = zip.getEntry(name);
                if (entry == null) {
                    throw new IOException("entrée " + name
                            + " absente de l'APK construit");
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    dexes.add(new SwapRequest.Dex(name, in.readAllBytes()));
                }
            }
        }
        return dexes;
    }

    /**
     * Le paquet de l'application construite : le manifeste FUSNÉ que le
     * moteur écrit à côté de l'APK ({@code intermediates/merged-manifest/
     * <variante>/AndroidManifest.xml}, XML plat, attribut {@code package}
     * injecté par le fusionneur — le manifeste DANS l'APK est binaire aapt2,
     * illisible sans son outil).
     */
    private static String packageOf(Path apk) throws IOException {
        // .../intermediates/apk/debug/unsigned.apk → .../intermediates
        Path intermediates = apk.getParent() == null
                || apk.getParent().getParent() == null
                ? null : apk.getParent().getParent().getParent();
        if (intermediates == null) {
            return null;
        }
        Path manifest = intermediates.resolve("merged-manifest")
                .resolve("debug").resolve("AndroidManifest.xml");
        if (!Files.isRegularFile(manifest)) {
            return null;
        }
        // Files.readString n'est pas dans la bibliothèque désuète minSdk 28
        // (la leçon du chantier 9) : readAllBytes + new String.
        String manifestText = new String(Files.readAllBytes(manifest),
                StandardCharsets.UTF_8);
        Matcher finder = PACKAGE.matcher(manifestText);
        return finder.find() ? finder.group(1) : null;
    }

    /**
     * La connexion à la socket locale ABSTRAITE de l'application ciblée.
     */
    private static HotSwapClient.Connection connectAbstract(String name)
            throws IOException {
        LocalSocket socket = new LocalSocket();
        socket.connect(new LocalSocketAddress(name,
                LocalSocketAddress.Namespace.ABSTRACT));
        return new HotSwapClient.Connection() {
            @Override
            public OutputStream out() throws IOException {
                return socket.getOutputStream();
            }

            @Override
            public InputStream in() throws IOException {
                return socket.getInputStream();
            }

            @Override
            public void close() throws IOException {
                socket.close();
            }
        };
    }
}
