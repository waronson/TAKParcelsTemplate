# Building, testing and releasing

## What you need

- Android Studio or the Android SDK command-line tools with platform 36 and the build
  tools the build asks for (35.0.0), plus JDK 17 or newer (`JAVA_HOME` must point at it).
- The **ATAK-CIV SDK** for each ATAK version your devices run, from
  [tak.gov](https://tak.gov) (free account). Unzip it anywhere. It contains `main.jar`,
  `android_keystore`, `atak-gradle-takdev.jar` and a developer build of ATAK (`atak.apk`).
  Older SDKs also have `mapping.txt`; without it (5.9.0.4), a local release build warns
  "no mapping file could be established" and obfuscates only the plugin.
- A tak.gov account with access to the third-party plugin build pipeline, for releases.

## Local setup

```sh
cp template.local.properties local.properties
```

Edit `local.properties`:

```properties
sdk.dir=/path/to/Android/sdk
# On Windows use forward slashes: C:/Users/me/ATAK-CIV-5.9.0.x-SDK
# Either build offline from the SDK…
takdev.plugin=/path/to/ATAK-CIV-5.9.0.x-SDK/atak-gradle-takdev.jar
sdk.path=/path/to/ATAK-CIV-5.9.0.x-SDK
# …or resolve it from tak.gov's artifactory:
# takrepo.url=https://artifacts.tak.gov/artifactory/maven
# takrepo.user=<username>
# takrepo.password=<password>
```

Then copy the SDK's `main.jar` to `app/libs/` and its `android_keystore` to `app/build/`.
Neither is ever committed or zipped.

## Development builds

```sh
./gradlew assembleCivDebug                  # ATAK target from app/build.gradle (5.9.0)
./gradlew -Patak=5.8.0 assembleCivDebug     # another target: use that SDK's main.jar
adb install -r app/build/outputs/apk/civ/debug/*.apk
```

**A locally built plugin loads only in the developer ATAK** that comes with the SDK
(`atak.apk`). Play Store and official ATAK builds refuse plugins not signed by tak.gov.
Install the SDK's `atak.apk` on a test phone, install your plugin, then in ATAK open
*Settings → Tool Preferences → Plugins* (or the Plugins tool), tap *Sync*, then load it.

Before every submission, also build `assembleCivRelease` locally. Debug builds skip
ProGuard/R8, so release-only failures stay hidden until tak.gov rejects the zip. If the SDK
has no `mapping.txt`, the local release build is not renamed to match official ATAK, so
also test tak.gov's signed APK before you hand it out.

## Test checklist

- Layer: Overlay Manager has one "… Parcels" row. Switching it off removes the parcels, and it
  stays off after an ATAK restart. Repeat this on tak.gov's signed APK: developer ATAK is not
  obfuscated, so it cannot show a toggle that breaks in release builds.
- Zoom: parcels appear on their own when zoomed in past the region's threshold (1:15,000 by
  default) and disappear when zoomed out. Owner names appear closer in. Check this in the
  region itself, not somewhere at another elevation, in portrait and in landscape.
- Pan and follow-me: parcels load as the map moves, without flicker, and the map never stops
  under your finger. Tilt the map (3D) and check that it stays responsive.
- 3D buildings (if your maps have them): outlines and owner names stay visible in front of the
  buildings, from straight above and tilted. ATAK's own icons still draw over the outlines.
- Tap a boundary between two parcels: the list shows each parcel once, by owner name.
- Live: zoom to a dense area (more parcels than one request returns → "Zoom in" warning).
- Offline: on a tablet, zoom out to just inside the threshold in the densest area; there is no
  cap, so check that the map stays responsive.
- Tap inside a parcel → card. Tap Pan To, Back, Share (to another device or a data package).
- Search by owner surname, by street, by parcel id. Tap a result while zoomed out and with the
  layer off: the map goes to the parcel and highlights it. ✕ clears results and highlight.
- Enrichment sections appear (if configured). The record link opens (if configured).
- Offline: put the `.sqlite` in `atak/tools/parcels/` (not needed when bundled), enable
  airplane mode, zoom in + search.
- Bundled data: on first start the pane says "Preparing parcel data…" until the database is
  unpacked, then parcels appear. Restart ATAK: no wait this time. Install an update with newer
  data over it: the new parcels show. Try it on your slowest device and one low on storage.
- Plugin reload, ATAK background/foreground, rotate, switch base map.

## Parcels inside the plugin

Set `"type": "sqlite"` and `"sqlite": { "bundled": true }` in the region config to ship the
offline file inside the APK. Installing the plugin is then all a device needs, which suits
Intune and other MDMs that install apps but don't copy files.

```sh
python3 tools/import_parcels.py --config regions/<id>.json <your data> -o <id>.sqlite
python3 tools/new_region.py regions/<id>.json --data <id>.sqlite --plugin-name <Name> ...
```

The file lands in `app/src/main/assets/parcels/` of the generated project. Git ignores it, so
keep your own copy and put it back after a fresh clone; the build stops if it is missing.

- **First start:** Android can't open a database inside an APK, so the plugin copies it to
  ATAK's private storage. A device needs room for the APK, the unpacked database and 20 MB
  more. Each plugin update replaces the copy.
- **Refreshing the data:** write the new file over the old one in the generated project, raise
  `PLUGIN_VERSION`, and release again through tak.gov. MDMs install only a higher `versionCode`.
- **Uninstalling the plugin** leaves the copy in ATAK's private storage. Clearing ATAK's app
  data or uninstalling ATAK removes it.
- **Who can read it:** the database goes to tak.gov in the source zip, and other apps on a
  device may be able to read an installed APK. Get your agency's approval first, and leave out
  fields you don't need: the importer keeps only the ones the region config names.
- **Upload size:** we don't know tak.gov's limit for the source zip. Try one full-size upload
  early.

## Texas counties in one step

`tools/build_texas_county.py` does everything above for one Texas county: it reads the county's
parcels (fields as in `regions/texas.json`), generates `../<County>Parcels` with the data
inside, and builds the APK. Download the county from
[TxGIO](https://geographic.texas.gov/stratmap/land-parcels.html) and pass the zip as it is:

```sh
python3 tools/build_texas_county.py 48453 --source travis.zip    # FIPS code: Travis County
python3 tools/build_texas_county.py 48453 --source new.zip --replace --plugin-version 1.1
python3 tools/build_texas_county.py 48453 --reuse-data --replace # rebuild from the last data
```

- Choose the shapefile download if there is one. A file geodatabase needs GDAL (QGIS includes it),
  and so does a shapefile that is not in WGS84, NAD83 or Web Mercator.
- It stops if the file holds another county's parcels.
- Without `--source` it downloads from the state's ArcGIS service. In December 2026 that service
  did not allow data queries (its capabilities lack `Data`), and the script says so and stops.

- It finds the ATAK SDK, Android SDK and JDK by itself, or takes `--atak-sdk`, `--android-sdk`
  and `--java-home`. It never installs any of them.
- Set `--package` to your organization's own before the first release, then keep it: Android
  treats another package as another plugin.
- `--replace` deletes the generated project, with any changes made in it. It refuses a folder
  that is a git repository or another county's project.
- It stops if the database is over 200 MB (`--max-mb`). The biggest counties will be.
- The database stays in `build/texas/<code>/`, which git ignores. It holds owner names and
  addresses.

The APK it builds is for the SDK's developer ATAK, like any local build. Release through
tak.gov as below.

## Offline data on devices

Without `bundled`, the plugin looks for the file on the device:

```sh
python3 tools/import_parcels.py --config regions/<id>.json <your data> -o <id>.sqlite
adb push <id>.sqlite /sdcard/atak/tools/parcels/<id>.sqlite
```

For a fleet, use an MDM that can copy files to the same path, or ship it in a data package.
Intune has no built-in way to copy a file to Android storage that we know of; bundle the data
instead. Re-run the importer when your parcel data is refreshed; no plugin
rebuild is needed. The file holds owner names and addresses, so handle it like the
source data.

## Releases (tak.gov)

Only tak.gov can sign a plugin that loads on official ATAK. It builds from a source zip:

```sh
tools/make_takgov_zip.sh . --atak 5.9.0 --verify-build /path/to/ATAK-CIV-5.9.0.x-SDK
tools/make_takgov_zip.sh . --atak 5.8.0 --verify-build /path/to/ATAK-CIV-5.8.0.x-SDK
```

Each run writes `../<Plugin>-takgov/ATAK<ver>/<Plugin>.zip` (about 100-300 KB, plus any
bundled parcel database), runs the
six packaging checks, and with `--verify-build` builds `assembleCivRelease` from a clean
extract of the zip and prints the APK's versionCode. Upload each zip to tak.gov's
third-party plugin pipeline for its ATAK version.

Upload, then read tak.gov's Fortify and Dependency-Check reports before you hand out the
signed APK.

### Versions and MDM (Knox, Intune…)

- `PLUGIN_VERSION` in `app/build.gradle` is the release number. Bump it only for real
  changes. A rebuild for another ATAK version keeps it.
- `versionCode` comes from `PLUGIN_VERSION` **and** the ATAK target (1.2.0 on 5.9.0 →
  `102005090`), never from git. tak.gov builds from a git-less zip, where git-based codes
  collapse to 1 and MDMs refuse the "upgrade".
- Never replace an APK under a release that has already gone out. A new build is a new
  version.
