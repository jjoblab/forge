#!/usr/bin/env bash
# Reconstruction des prébuilts libforgeswap.so (chantier 9, étape 2, D-40).
#
# Les .so committés sous swap/src/main/resources/native/ sont les SEULS
# fichiers binaires de ce module : le script les régénère à l'identique et met
# à jour swap/native/sha256.txt — le test du moteur (SwapNativeTest) vérifie
# magie ELF + sha256 de chaque prébuilt contre ce fichier.
#
# L'agent n'a AUCUNE dépendance libc (les lots sont alloués par JVMTI) : le
# .so est lié SANS bibliothèque (nostdlib : zéro DT_NEEDED). jni.h vient du
# sysroot du NDK ; jvmti.h n'est PAS un en-tête NDK (l'interface JVMTI d'ART
# suit la JVMTI standard) — il est pris du JDK au moment du script.
#
# Usage : NDK=/chemin/vers/android-ndk JAVA_HOME=/chemin/vers/jdk ./build.sh
# (sans NDK, ANDROID_NDK_HOME est essayée ; sans JAVA_HOME, le java du PATH).
set -euo pipefail

REP="$(cd "$(dirname "$0")" && pwd)"
NDK="${NDK:-${ANDROID_NDK_HOME:-}}"
if [ -z "$NDK" ]; then
    echo "NDK introuvable — posez NDK=/chemin/vers/android-ndk ou ANDROID_NDK_HOME." >&2
    exit 1
fi
if [ ! -x "$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/clang" ]; then
    echo "Chaîne clang absente de $NDK (linux-x86_64 attendu)." >&2
    exit 1
fi
JDK="${JAVA_HOME:-$(dirname "$(dirname "$(command -v java)")")}"
if [ ! -f "$JDK/include/jvmti.h" ]; then
    echo "jvmti.h absent de $JDK/include — posez JAVA_HOME (un JDK complet)." >&2
    exit 1
fi
# Le seul en-tête du JDK : jvmti.h (jni.h vient du sysroot du NDK).
JVMTI_INCLUDE="$(mktemp -d)"
cp "$JDK/include/jvmti.h" "$JVMTI_INCLUDE/"
trap 'rm -rf "$JVMTI_INCLUDE"' EXIT

# Quatre ABI usuelles ; android21 : le plus bas niveau d'API des applications
# cibles (l'agent n'appelle AUCUNE API Android).
# -z max-page-size=16384 : segments LOAD alignés 16 KiB — les appareils à
# pages de 16 KiB refusent un .so aligné 4 Ko (la leçon du prébuilt aapt2).
# -nostdlib : aucune bibliothèque nécessaire, aucun symbole libc.
declare -A CIBLES=(
    [arm64-v8a]=aarch64-linux-android21
    [armeabi-v7a]=armv7a-linux-androideabi21
    [x86_64]=x86_64-linux-android21
    [x86]=i686-linux-android21
)

cd "$REP"
for ABI in arm64-v8a armeabi-v7a x86_64 x86; do
    CIBLE="${CIBLES[$ABI]}"
    "$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/clang" \
        --target="$CIBLE" -shared -fPIC -O2 -std=c11 -Wall -Wextra \
        -nostdlib -I"$JVMTI_INCLUDE" \
        -Wl,-z,max-page-size=16384 \
        -o "../src/main/resources/native/$ABI.so" forgeswap.c
    "$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" \
        "../src/main/resources/native/$ABI.so"
    echo "construit : ../src/main/resources/native/$ABI.so ($CIBLE)"
done

# L'empreinte de chaque prébuilt — le contrat du test du moteur.
sha256sum ../src/main/resources/native/*.so > sha256.txt
echo "empreintes écrites : sha256.txt"
