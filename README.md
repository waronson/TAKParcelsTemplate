# TAK Parcels Template

Build an ATAK plugin that shows **your county's (or region's) property parcels** on the
map: a layer of boundary lines that appears as you zoom in, owner and assessment details on
tap, region-wide search by owner, address or parcel number, and sharing parcels to other TAK
users.

The plugin code is region-neutral. Everything about your region is one JSON file:
the data source, which attribute holds what, labels, code lookups, and optional extra
layers such as E-911 address points. A worked example for Sullivan County, NY is in
[`regions/sullivan-ny.json`](regions/sullivan-ny.json).

| Parcel details | Search |
|---|---|
| ![Parcel details card next to a highlighted parcel on the map](docs/screenshots/parcel-card-demo.jpg) | ![Search results listing demo parcels, with one parcel outlined on the map](docs/screenshots/search-demo.jpg) |

*Illustrations with demo data: the parcels, owners and imagery are not a real place or person.
The search picture is from an earlier version; the Load and Clear buttons are now a map layer.*

## Using the plugin

Switch the parcel layer on and off in ATAK's **Overlay Manager** (it starts on). Parcels show
when the map is zoomed in past 1:10,000. Set another default for your region with
[`layer.minScale`](docs/REGION_CONFIG.md#layer), or change it on one device in the plugin pane.

## Data you can use

- **A public ArcGIS layer** (ArcGIS Server, Enterprise or ArcGIS Online), read live.
  Most US counties and many states publish parcels this way. Statewide layers work with a
  `where` filter.
- **Your own files**: shapefile, file geodatabase, GeoPackage, KML/KMZ, GeoJSON, CSV
  with WKT. Or a full download of an ArcGIS layer for areas without coverage.
  `tools/import_parcels.py` turns them into an offline file the plugin reads on the
  device, from its storage or [inside the plugin itself](docs/BUILD_AND_RELEASE.md#parcels-inside-the-plugin).
- **Both**: `"type": "auto"` uses the offline file when it is on the device and live data
  otherwise.

## Quick start

```sh
# 1. Find and check your parcel layer, and draft a config
python3 tools/probe_arcgis.py --search "Orange County NY parcels"
python3 tools/probe_arcgis.py <layer URL> --write regions/orange-ny.json \
    --id orange-ny --name "Orange County, NY"
#    ...or look at your own data
python3 tools/import_parcels.py --inspect parcels.shp

# 2. Review the mapping (docs/REGION_CONFIG.md), then validate against the live layer
python3 tools/new_region.py --check regions/orange-ny.json

# 3. Generate your plugin project (../OrangeParcels)
python3 tools/new_region.py regions/orange-ny.json --plugin-name OrangeParcels \
    --package org.orangecountyny.parcels --app-name "Orange Parcels" --org "Your agency"

# 4. Optional offline data
python3 tools/import_parcels.py --config regions/orange-ny.json parcels.shp -o orange-ny.sqlite
#    Do this before step 3 to put it inside the plugin: set source.sqlite.bundled, add --data

# 5. Build, test, then make the tak.gov submission zip (security-checked)
cd ../OrangeParcels && ./gradlew assembleCivDebug
tools/make_takgov_zip.sh . --atak 5.9.0 --verify-build /path/to/ATAK-CIV-5.9.0.x-SDK
```

The tools need only Python 3, plus GDAL (`ogr2ogr`) for geodatabases, some shapefiles and
GeoPackages.

### With Claude Code

Open this folder in [Claude Code](https://claude.com/claude-code) and ask, for example,
*"make a parcels plugin for Orange County, NY"*. The bundled `new-parcels-plugin` skill
(`.claude/skills/`) walks through finding the data, mapping and checking the fields,
generating the project, building, and the release zip.

## Docs

- [docs/REGION_CONFIG.md](docs/REGION_CONFIG.md): every config option.
- [docs/BUILD_AND_RELEASE.md](docs/BUILD_AND_RELEASE.md): SDK setup, dev builds, testing,
  offline data on devices, tak.gov submission, versioning for MDM.

## Important

- A plugin you build yourself loads only in the **developer ATAK** that comes with the
  ATAK-CIV SDK. To run on official ATAK, submit the zip from `tools/make_takgov_zip.sh`
  to tak.gov, which builds and signs it. Do this once per ATAK version you use.
- Parcel data includes owner names and addresses. Never commit offline `.sqlite` files
  or source data, and follow your agency's data-sharing rules when distributing them. Bundled
  parcels go to tak.gov with the source, and into every copy of the APK.
- Live layers must be public (no token). The plugin sends only map-extent and search
  queries to the layer's server. With the layer on and zoomed in, it sends the area being
  viewed each time the map moves. Offline data avoids that.

## Repository layout

```
app/                       ATAK plugin (Java); region.json lives in app/src/main/assets/
regions/                   region configs (sullivan-ny.json = full example)
tools/                     probe, importer, generator, Texas county build, tak.gov zip + checks
docs/                      config reference, build/release guide, generated README template
.claude/skills/            Claude Code skill
```

## License

[GNU General Public License v3.0](LICENSE), with an additional permission under section 7
for combining with the TAK Software. Files that came from the ATAK-CIV SDK plugin template
stay under the TAK Software License Agreement. See [NOTICE.md](NOTICE.md) for both.
Plugins you generate from this template are covered by the same terms.
