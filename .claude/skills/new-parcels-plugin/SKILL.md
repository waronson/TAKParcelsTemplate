---
name: new-parcels-plugin
description: Create an ATAK property-parcels plugin for a new county or region from this template — find the region's public ArcGIS parcel layer (or use the user's own shapefile/geodatabase/GeoPackage/KML/GeoJSON/CSV data), map its fields, write regions/<id>.json, generate the renamed plugin project, build it, build offline data, and produce the security-checked tak.gov submission zip. Use when someone wants parcels for their county/region in ATAK, asks to adapt TAK Parcels, or needs to refresh, rebuild or release a generated parcels plugin.
---

# New parcels plugin for a region

You are working in the TAK Parcels template repo. Everything region-specific goes in one
JSON file (`regions/<id>.json`, format in `docs/REGION_CONFIG.md`); the Java never changes
per region. `regions/sullivan-ny.json` is the full worked example. Read both before writing
a config.

Tools (Python 3 standard library only, run from the repo root):

| Tool | Does |
|---|---|
| `tools/probe_arcgis.py` | search ArcGIS Online, list a server's services/layers, check a layer is public, show fields + samples, suggest a mapping, `--write` a draft config |
| `tools/import_parcels.py` | `--inspect` any data file's fields; build the offline `.sqlite` from files or a whole ArcGIS layer |
| `tools/new_region.py` | `--check` a config against the live layers (and `--data` file); generate the renamed project |
| `tools/build_texas_county.py` | Texas only: county FIPS code and TxGIO county download (`--source`) in, bundled-data APK out (runs the tools above, `regions/texas.json`) |
| `tools/make_takgov_zip.sh` | tak.gov zip + packaging checks 1-6 + security checks S1-S9, `--verify-build` = clean release build |

## 1. Ask for the basics (one message)

- Region name, as it should appear (e.g. "Orange County, NY").
- Their data: a public GIS website / ArcGIS URL they know of, and/or files they have
  (shapefile, file geodatabase, GeoPackage, KML, GeoJSON, CSV). "Not sure" is fine.
- Plugin name (letters and digits only, becomes the folder/APK: e.g. `OrangeParcels`),
  display name in ATAK, Java package (their org's reversed domain, e.g.
  `org.orangecountyny.parcels`), point of contact for the README.
- Do devices have reliable data coverage? (no → offline file matters; see step 4)
- How do plugins get onto devices? With Intune, or any MDM that only installs apps, offline
  data should be bundled in the plugin (step 4).

## 2. Find the data

**ArcGIS (preferred: always current, nothing to distribute):**
1. If they gave a URL, run `probe_arcgis.py <url>`. For a server, folder or service, it
   lists children and marks likely parcel services. Drill down to the polygon layer.
2. If not, try `probe_arcgis.py --search "<county> <state> parcels"`. Also try a statewide
   layer (many states publish one, e.g. NY `NYS_Tax_Parcels_Public`) with
   `--where "COUNTY_NAME='X'"`, and the county GIS site's REST endpoint
   (`https://<host>/arcgis/rest/services`). Prefer the county's or state's own service
   over a random user's copy. Check the item owner shown in search results.
3. The layer must answer without a token. If it's token-protected, the user needs a file
   export (step 4) or a public view from their GIS staff.
4. Run `probe_arcgis.py <layer> [--where ...] --write regions/<id>.json --id <id> --name "<Name>"`.

**Files:** run `import_parcels.py --inspect <file>` to see fields and samples. Geodatabases,
GeoPackages and shapefiles not in WGS84, NAD83 or Web Mercator need GDAL (`ogr2ogr`): `brew install gdal` /
`apt install gdal-bin` / OSGeo4W. Other shapefiles, GeoJSON, KML/KMZ and
ArcGIS URLs need nothing. Write
`regions/<id>.json` by hand from the sullivan example with `source.type` `sqlite`.

## 3. Get the mapping right (this is the real work)

The probe's suggestions are a guess. Check every logical field against the **sample
values**, not the names:
- `id` is the parcel number users know (SBL/APN/PIN as printed on tax bills), not
  OBJECTID. If ids repeat across towns, map `zone` to the town code.
- `siteAddress` = where the property is; `mailAddress` = where the owner gets mail. These
  are often swapped or confused. `mailZip` must be the *mailing* ZIP. A property ZIP goes
  in `extraFields`.
- Money and acreage fields must be numeric (or numeric text).
- `searchFields` must be **text** fields (`new_region.py --check` enforces it).
- Codes deserve `lookups`: municipality codes → names, land-use codes → labels (NY regions
  can copy `landUse` from sullivan-ny.json; elsewhere ask for the assessor's code list or
  skip it).
- Ask whether they have related public layers worth joining (`enrichments`): E-911
  address points, zoning, flood zones, fire/EMS districts. Probe each one and find the
  attribute that joins it to the parcel.
- `recordUrl`: if the assessor has a public record page, find its URL pattern and test
  one with a real parcel. It must be https.
- `layer.minScale`: how far in users zoom before parcels show. The default 10000 (1:10,000)
  suits towns and suburbs. Suggest 25000 for mostly rural regions with large parcels, and
  warn that more parcels load at once.
- If the service is republished yearly under new names, set up `discovery`.

Then iterate until clean:

```sh
python3 tools/new_region.py --check regions/<id>.json
```

Show the user a few real parcels the way the card will show them (query 3 by id with
`curl '<layer>/query?where=...&outFields=*&f=json'`) and confirm the fields read right.

## 4. Offline data (if wanted, or if the source is files)

```sh
python3 tools/import_parcels.py --config regions/<id>.json <files or layer URL> -o <id>.sqlite
python3 tools/new_region.py --check regions/<id>.json --data <id>.sqlite
```

The file contains owner names and addresses: never commit it. It reaches devices one of two ways:

- **On the device** (default): copied to `atak/tools/parcels/<id>.sqlite` (adb push, data
  package, or an MDM that can copy files). `source.type: auto` uses the file when present and
  live data otherwise. Refreshing it needs no new plugin.
- **Bundled in the plugin**: `source.type` `sqlite` plus `source.sqlite.bundled: true`, then
  `--data <id>.sqlite` in step 5. Nothing to copy, but the data goes to tak.gov in the source
  zip and is in every APK, and each refresh is a new release. Only bundle when the user says
  their agency allows that. Read "Parcels inside the plugin" in `docs/BUILD_AND_RELEASE.md`.

## 5. Generate the project

```sh
python3 tools/new_region.py regions/<id>.json --plugin-name <Name> --package <pkg> \
    --app-name "<Display Name>" --org "<Org>" [--version 1.0] [--data <id>.sqlite]
```

Generates `../<Name>/` with the package renamed, the config installed, ProGuard rules and
README filled in. Work in the generated project from here on. Don't edit the template.

## 6. Build and test (docs/BUILD_AND_RELEASE.md)

- The user needs the ATAK-CIV SDK from tak.gov for each ATAK version their devices run.
  Help them fill `local.properties` (`sdk.dir`, `takdev.plugin`, `sdk.path`), copy the
  SDK's `main.jar` to `app/libs/` and `android_keystore` to `app/build/`.
- `./gradlew assembleCivDebug` (and `-Patak=5.8.0` etc. for other targets). Compile every
  target the fleet runs; classes differ between ATAK versions.
- **Debug builds load only in the SDK's developer ATAK** (`atak.apk`), never in Play Store
  or official ATAK. Say this plainly before the user tries a phone.
- Walk the test checklist in the build doc with the user. You can't see their phone. Ask
  what they see.
- The parcels are a map layer: users switch it on in Overlay Manager and zoom in past the
  threshold. If someone "sees no parcels", check those two first; the plugin pane says which.
- Plugin UI rules if you change code: dialogs and toasts use `MapView.getMapView().getContext()`,
  never the plugin context; no `Spinner`; anonymous classes, not lambdas, for ATAK's own
  listener interfaces; touch map items on the map thread (`postOnActive`).

## 7. Release zip

```sh
tools/make_takgov_zip.sh ../<Name> --atak 5.9.0 --verify-build /path/to/ATAK-CIV-5.9.0.x-SDK
```

One zip per ATAK version. Every packaging (1-7) and security (S1-S9) check must be `[ok]`.
On a `[FAIL]` fix the cause, never the check. A `[warn]` needs a reason the user agrees with.
With bundled data, check 0 names the database and S4b warns that it goes to tak.gov: confirm it.
Remind the user:
- tak.gov's signed build is the only one that loads on official ATAK; upload each zip to
  the third-party plugin pipeline for its ATAK version.
- Read tak.gov's Fortify and Dependency-Check reports before handing the APK out.
- Bump `PLUGIN_VERSION` only for real changes; never re-release a different APK under
  the same version (MDMs and catalogs pin it).

## Don'ts

- Don't map OBJECTID/FID as the parcel id.
- Don't use a token-protected or someone's personal copy of a layer as a live source.
- Don't commit `local.properties`, keystores, `app/libs/`, `.sqlite` or source data files.
- Don't publish anything or upload to tak.gov on the user's behalf. Hand them the zip.
