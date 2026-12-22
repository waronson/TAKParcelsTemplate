#!/usr/bin/env bash
# Build the tak.gov source-submission zip for a generated parcels plugin, then verify it.
#
#   tools/make_takgov_zip.sh <project-dir> [--atak 5.9.0] [--verify-build <ATAK-CIV-x.y.z-SDK dir>]
#
# tak.gov builds the release APK from this zip and signs it; that build is the only one that
# loads on non-developer ATAK. Build and submit one zip per ATAK version your devices run
# (--atak sets the target; the default is the one in app/build.gradle).
#
# Checks 1-6 (packaging) and S1-S9 (security: secrets, URL tokens, local paths/IPs, data and
# key files, manifest, https, risky code, dependencies, ProGuard) always run, on the zip's
# contents. A plugin with bundled parcel data (source.sqlite.bundled in region.json) has that one
# database in the zip, with a warning. --verify-build also runs check 7: extract the zip to a
# clean folder (no .git), build assembleCivRelease against the SDK, and print the versionCode.
set -euo pipefail

usage() { sed -n '2,14p' "$0"; exit 1; }
[ $# -ge 1 ] || usage
PROJ=$(cd "$1" && pwd); shift
ATAK=""; SDK=""
while [ $# -gt 0 ]; do
  case "$1" in
    --atak) ATAK="$2"; shift 2 ;;
    --verify-build) SDK=$(cd "$2" && pwd); shift 2 ;;
    *) usage ;;
  esac
done

NAME=$(basename "$PROJ")
PARENT=$(dirname "$PROJ")
[[ "$NAME" =~ ^[A-Za-z][A-Za-z0-9]*$ ]] || { echo "Folder name '$NAME' must be letters and digits only (it becomes the APK name)."; exit 1; }
grep -q "rootProject.name = '$NAME'" "$PROJ/settings.gradle" || { echo "settings.gradle rootProject.name must be '$NAME'"; exit 1; }
grep -q "atakplugin.$NAME" "$PROJ/app/proguard-gradle-repackage.txt" || { echo "proguard-gradle-repackage.txt must say atakplugin.$NAME"; exit 1; }
grep -q 'defaultConfig.versionCode = PLUGIN_VERSION_CODE' "$PROJ/app/build.gradle" || { echo "app/build.gradle must use the PLUGIN_VERSION_CODE versionCode"; exit 1; }

# Set the ATAK target for this zip (restored afterwards).
GRADLE="$PROJ/app/build.gradle"
cp "$GRADLE" "$GRADLE.bak"
trap 'mv -f "$GRADLE.bak" "$GRADLE"' EXIT
if [ -n "$ATAK" ]; then
  sed -i.tmp -E "s/(ext.ATAK_VERSION = project.findProperty\('atak'\) \?: ')[0-9.]+(')/\1$ATAK\2/" "$GRADLE" && rm -f "$GRADLE.tmp"
fi
TARGET=$(sed -nE "s/.*ext.ATAK_VERSION = project.findProperty\('atak'\) \?: '([0-9.]+)'.*/\1/p" "$GRADLE")
echo "Plugin $NAME, ATAK target $TARGET"

OUTDIR="$PARENT/$NAME-takgov/ATAK$TARGET"
mkdir -p "$OUTDIR"
ZIP="$OUTDIR/$NAME.zip"
rm -f "$ZIP"

ITEMS=(app/build.gradle app/proguard-gradle.txt app/proguard-gradle-repackage.txt
       app/src/main/AndroidManifest.xml app/src/main/assets/ app/src/main/res/ app/src/main/java/
       template.local.properties README.md gradle/ gradlew gradlew.bat build.gradle
       gradle.properties settings.gradle)
[ -d "$PROJ/app/src/test" ] && ITEMS+=(app/src/test/)
[ -d "$PROJ/app/src/gov" ] && ITEMS+=(app/src/gov/)
ARGS=()
for i in "${ITEMS[@]}"; do ARGS+=("$NAME/$i"); done
(cd "$PARENT" && zip -qr "$ZIP" "${ARGS[@]}" -x "*.DS_Store" "*/.git/*" "*/build/*")

fail=0
check() { if [ "$2" = ok ]; then echo "  [ok]   $1"; else echo "  [FAIL] $1"; fail=1; fi; }
echo "Checks:"
SIZE=$(wc -c < "$ZIP" | tr -d ' ')
# The parcel database, only when region.json asks for it to be bundled.
DATA=""
if grep -qE '"bundled"[[:space:]]*:[[:space:]]*true' "$PROJ/app/src/main/assets/region.json"; then
  DATA=$(cd "$PROJ" && find app/src/main/assets/parcels -type f 2>/dev/null || true)
  if [ "$(echo "$DATA" | grep -c '\.sqlite$')" = 1 ] && [ "$(echo "$DATA" | wc -l | tr -d ' ')" = 1 ] \
      && [ "$(head -c 15 "$PROJ/$DATA")" = "SQLite format 3" ]; then
    check "0 bundled parcel database $(basename "$DATA"), $(( $(wc -c < "$PROJ/$DATA") / 1048576 )) MB" ok
  else
    check "0 source.sqlite.bundled needs exactly one database in app/src/main/assets/parcels (found: ${DATA:-nothing})" bad
    DATA=""
  fi
fi
if [ -n "$DATA" ]; then check "1 size $(( SIZE / 1048576 )) MB (includes the parcel database)" ok
else [ "$SIZE" -lt 3000000 ] && check "1 size $(( SIZE / 1024 )) KB" ok || check "1 size $(( SIZE / 1024 )) KB (should be KB, not MB)" bad; fi
[ -z "$(zipinfo -1 "$ZIP" | grep -v "^$NAME/" || true)" ] && check "2 single root folder $NAME/" ok || check "2 paths outside $NAME/" bad
zipinfo -1 "$ZIP" | grep "gradle/wrapper/gradle-wrapper.jar" >/dev/null && check "3 gradle-wrapper.jar present" ok || check "3 gradle-wrapper.jar missing" bad
[ -z "$(zipinfo -1 "$ZIP" | grep -E '(libs/|takdev)' || true)" ] && check "4 no libs/ or takdev" ok || check "4 libs/ or takdev included" bad
[ "$(zipinfo -1 "$ZIP" | grep -E '\.(jar|aar)$' || true)" = "$NAME/gradle/wrapper/gradle-wrapper.jar" ] && check "5 only jar is the wrapper" ok || check "5 extra jar/aar files" bad
[ "$(zipinfo -1 "$ZIP" | grep -E 'local.properties|keystore' || true)" = "$NAME/template.local.properties" ] && check "6 no local.properties/keystore" ok || check "6 secrets or real local.properties included" bad
if grep -qE 'takrepo.password=[^<]' "$PROJ/template.local.properties"; then check "6b template.local.properties holds a real password" bad; fi

# ---- Security checks: scan exactly what is going to tak.gov (the extracted zip) -----------
echo "Security:"
SEC=$(mktemp -d)
unzip -q "$ZIP" -d "$SEC"
S="$SEC/$NAME"
warn() { echo "  [warn] $1"; }
hits() { grep -rInE -e "$1" "$S" --include='*.java' --include='*.xml' --include='*.gradle' \
          --include='*.json' --include='*.properties' --include='*.txt' --include='*.md' 2>/dev/null \
          | grep -vE -e "${2:-^$}" || true; }

# S1 secrets: private keys, cloud/API tokens, passwords with real values
H=$(hits '-----BEGIN [A-Z ]*PRIVATE KEY|AKIA[0-9A-Z]{16}|ghp_[A-Za-z0-9]{36}|github_pat_|xox[bpas]-|AIza[0-9A-Za-z_-]{35}|sk-[A-Za-z0-9]{20,}|(api[_-]?key|secret|token|passwd|password)["'"'"' ]*[:=]["'"'"' ]*[A-Za-z0-9/+_-]{8,}' \
      'tnttnt|takrepo.password=<|storePassword|keyPassword|getProperty|Password\)|= takrepo(User|Password)')
[ -z "$H" ] && check "S1 no secrets, keys or tokens" ok || { echo "$H" | sed 's/^/         /'; check "S1 possible secrets (above)" bad; }

# S2 ArcGIS/URL tokens embedded in config or code (the plugin must use token-free layers)
H=$(hits '[?&](token|access_token|apikey|api_key|key)=[A-Za-z0-9._-]{8,}')
[ -z "$H" ] && check "S2 no tokens in URLs" ok || { echo "$H" | sed 's/^/         /'; check "S2 URL carries a token (above)" bad; }

# S3 personal / machine info: home paths, private IPs, e-mail addresses
H=$(hits '/Users/[A-Za-z]|/home/[a-z]|C:\\\\Users|\b(10\.[0-9]+|192\.168|172\.(1[6-9]|2[0-9]|3[01]))\.[0-9]+\.[0-9]+\b' \
      'gradle-wrapper|schemas.android.com')
[ -z "$H" ] && check "S3 no local paths or private IPs" ok || { echo "$H" | sed 's/^/         /'; check "S3 local paths / private IPs (above)" bad; }
H=$(hits '[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[a-z]{2,}' 'noreply|example\.(com|gov|org)|@string|@style|@color|@drawable|@id|@layout|@xml|@Override|@interface|android:')
[ -z "$H" ] || { echo "$H" | sed 's/^/         /'; warn "S3b e-mail addresses in the zip (above): intended?"; }

# S4 data files: parcel data (owner names/addresses) rides along only when bundling was asked for
H=$(cd "$S" && find . -type f \( -iname '*.sqlite' -o -iname '*.db' -o -iname '*.gpkg' -o -iname '*.kml' -o -iname '*.kmz' \
      -o -iname '*.shp' -o -iname '*.dbf' -o -iname '*.geojson' -o -iname '*.csv' -o -iname '*.jks' -o -iname '*.p12' \
      -o -iname '*.keystore' -o -iname '*.pem' -o -iname '*.apk' \) | grep -vxF "./${DATA:-none}" || true)
[ -z "$H" ] && check "S4 no ${DATA:+other }data/keystore/APK files" ok || { echo "$H" | sed 's/^/         /'; check "S4 data or key files included (above)" bad; }

[ -z "$DATA" ] || warn "S4b $DATA goes to tak.gov and into the APK. It holds whatever the parcel data holds (owner names, addresses): does your agency allow that?"

# S5 manifest: permissions, backup, cleartext, debuggable, exported components
M="$S/app/src/main/AndroidManifest.xml"
EXTRA=$(grep -oE 'android.permission.[A-Z_]+' "$M" | sort -u | grep -vE 'INTERNET|ACCESS_NETWORK_STATE' || true)
[ -z "$EXTRA" ] && check "S5 permissions: INTERNET + ACCESS_NETWORK_STATE only" ok || warn "S5 extra permissions: $(echo $EXTRA) (justify each in the README)"
grep -q 'android:allowBackup="false"' "$M" && check "S5 allowBackup=false" ok || check "S5 allowBackup must be false" bad
grep -q 'usesCleartextTraffic="true"' "$M" && check "S5 cleartext HTTP enabled" bad || check "S5 no cleartext traffic" ok
grep -q 'android:debuggable="true"' "$M" && check "S5 manifest hard-codes debuggable" bad || check "S5 not debuggable" ok
EXP=$(grep -B2 'android:exported="true"' "$M" | grep -oE 'android:name="[^"]+"' | grep -v 'com.atakmap.app.component' || true)
[ -z "$EXP" ] && check "S5 only the ATAK discovery activity is exported" ok || check "S5 extra exported components: $EXP" bad

# S6 network: every URL https; region.json links/layers https
H=$(hits 'http://[A-Za-z0-9]' 'schemas.android.com|www.apache.org|www.w3.org|xmlpull|opengis.net|xml.org')
[ -z "$H" ] && check "S6 all URLs are https" ok || { echo "$H" | sed 's/^/         /'; check "S6 plain-http URLs (above)" bad; }

# S7 risky code patterns (what tak.gov's Fortify scan flags hardest)
H=$(grep -rnE 'X509TrustManager|HostnameVerifier|ALLOW_ALL_HOSTNAME|setHostnameVerifier|checkServerTrusted|Runtime\.getRuntime\(\)\.exec|ProcessBuilder|addJavascriptInterface|setJavaScriptEnabled\(true\)|DexClassLoader|MODE_WORLD_(READ|WRIT)ABLE|Cipher\.getInstance\("(DES|AES/ECB)|MessageDigest\.getInstance\("(MD5|SHA-?1)"' "$S/app/src" || true)
[ -z "$H" ] && check "S7 no TLS bypass, exec, JS bridge, weak crypto" ok || { echo "$H" | sed 's/^/         /'; check "S7 risky code (above)" bad; }
H=$(grep -rnE 'rawQuery\([^,]*\+|execSQL\([^,]*\+' "$S/app/src" | grep -v 'LIMIT " + ' | grep -v '"SELECT COUNT(\*) FROM parcels WHERE " + where' | grep -v '"SELECT attrs, rings FROM parcels WHERE " + where' || true)
[ -z "$H" ] && check "S7 SQLite queries use bound arguments" ok || { echo "$H" | sed 's/^/         /'; warn "S7 string-built SQL (above): make sure no user text is concatenated"; }

# S8 dependencies beyond the SDK (each one lands in tak.gov's Dependency-Check / SBOM)
DEPS=$(grep -E "^\s*(implementation|api)\s" "$S/app/build.gradle" || true)
[ -z "$DEPS" ] && check "S8 no third-party runtime dependencies" ok || { echo "$DEPS" | sed 's/^/         /'; warn "S8 third-party dependencies (above): check them for CVEs before submitting"; }

# S9 the generated project still has the right ProGuard keep rule (not a leftover)
PKG=$(sed -nE "s/.*namespace '([^']+)'.*/\1/p" "$S/app/build.gradle")
grep -q -- "-keep class $PKG.\*\* { \*; }" "$S/app/proguard-gradle.txt" && check "S9 ProGuard keep rule names $PKG" ok || check "S9 ProGuard keep rule does not name $PKG" bad
rm -rf "$SEC"

if [ -n "$SDK" ]; then
  echo "  7 clean-extract assembleCivRelease against $SDK ..."
  W=$(mktemp -d)
  unzip -q "$ZIP" -d "$W"
  [ -f "$PROJ/local.properties" ] || { echo "    need $PROJ/local.properties (sdk.dir, takdev.plugin or takrepo creds)"; exit 1; }
  grep -v '^sdk.path=' "$PROJ/local.properties" > "$W/$NAME/local.properties"
  echo "sdk.path=$SDK" >> "$W/$NAME/local.properties"
  mkdir -p "$W/$NAME/app/libs" "$W/$NAME/app/build"
  cp "$SDK/main.jar" "$W/$NAME/app/libs/"
  [ -f "$SDK/android_keystore" ] && cp "$SDK/android_keystore" "$W/$NAME/app/build/"
  [ -f "$PROJ/app/build/android_keystore" ] && cp "$PROJ/app/build/android_keystore" "$W/$NAME/app/build/"
  if (cd "$W/$NAME" && ./gradlew -q assembleCivRelease > "$W/build.log" 2>&1); then
    APK=$(ls "$W/$NAME"/app/build/outputs/apk/civ/release/*.apk | head -1)
    AAPT=$(ls -d "${ANDROID_HOME:-$HOME/Library/Android/sdk}"/build-tools/*/ 2>/dev/null | sort -V | tail -1)aapt2
    BADGE=$("$AAPT" dump badging "$APK" 2>/dev/null | head -1 || true)
    check "7 release build OK: $(basename "$APK")" ok
    echo "         $BADGE"
  else
    tail -30 "$W/build.log"
    check "7 release build failed (log above, workdir $W)" bad
  fi
fi

echo
[ $fail -eq 0 ] && echo "Ready: $ZIP" || { echo "Fix the failures above before submitting."; exit 1; }
