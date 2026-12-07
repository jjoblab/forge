package jo.forge.engine.pipeline.android;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Les DÉCORATIONS DEBUG du manifeste fusionné (chantier 9, étape 2, D-40) :
 * débogable posé seulement si le manifeste ne dit rien, fournisseur
 * d'échange à l'autorité du PAQUET, jamais deux fois le même.
 */
class ManifestDecorationTest {

    @TempDir
    Path temporary;

    private Path manifest(String application) throws IOException {
        Path file = temporary.resolve("AndroidManifest.xml");
        String corps = application == null
                ? ""
                : "<application " + application + "></application>";
        Files.writeString(file, """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="demo.app">
                    %s
                </manifest>
                """.formatted(corps));
        return file;
    }

    @Test
    void debogableEtFournisseurPourUnManifesteNu() throws IOException {
        Path file = manifest("android:label=\"@string/app_name\"");
        ManifestMerger.decorateDebug(file, "demo.app", true);
        String decorated = Files.readString(file);
        assertTrue(decorated.contains("android:debuggable=\"true\""),
                "débogable posé : " + decorated);
        assertTrue(decorated.contains("jo.forge.swap.ForgeSwapProvider")
                        && decorated.contains("android:authorities=\"demo.app.forgeswap\"")
                        && decorated.contains("android:exported=\"false\""),
                "le fournisseur est armé à l'autorité du paquet : " + decorated);
    }

    @Test
    void laValeurExpliciteDeLApplicationGagne() throws IOException {
        Path file = manifest(
                "android:label=\"@string/app_name\" android:debuggable=\"false\"");
        ManifestMerger.decorateDebug(file, "demo.app", true);
        String decorated = Files.readString(file);
        assertFalse(decorated.contains("android:debuggable=\"true\""),
                "jamais de surcharge d'une valeur explicite : " + decorated);
        assertTrue(decorated.contains("jo.forge.swap.ForgeSwapProvider"),
                "le fournisseur reste armé : " + decorated);
    }

    @Test
    void sansBibliothequeLeFournisseurNestPasDeclares() throws IOException {
        Path file = manifest("android:label=\"@string/app_name\"");
        ManifestMerger.decorateDebug(file, "demo.app", false);
        String decorated = Files.readString(file);
        assertTrue(decorated.contains("android:debuggable=\"true\""),
                "débogable reste le geste d'AGP : " + decorated);
        assertFalse(decorated.contains("forgeswap"),
                "sans bibliothèque, jamais de fournisseur fantôme : " + decorated);
    }

    @Test
    void jamaisDeuxFoisLeMemeFournisseur() throws IOException {
        Path file = manifest("android:label=\"@string/app_name\"");
        ManifestMerger.decorateDebug(file, "demo.app", true);
        ManifestMerger.decorateDebug(file, "demo.app", true);
        String decorated = Files.readString(file);
        assertTrue(decorated.indexOf("jo.forge.swap.ForgeSwapProvider")
                        == decorated.lastIndexOf("jo.forge.swap.ForgeSwapProvider"),
                "la décoration est idempotente : " + decorated);
    }

    @Test
    void unApplicationAbsentEstCree() throws IOException {
        Path file = manifest(null);
        ManifestMerger.decorateDebug(file, "demo.app", true);
        String decorated = Files.readString(file);
        assertTrue(decorated.contains("<application")
                && decorated.contains("jo.forge.swap.ForgeSwapProvider"),
                "le fournisseur vit dans <application> créé au besoin : "
                        + decorated);
    }
}
