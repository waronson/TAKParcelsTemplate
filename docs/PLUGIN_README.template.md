{{APP_NAME}}


_________________________________________________________________
PURPOSE AND CAPABILITIES

{{APP_NAME}} adds a layer of {{REGION}} property parcels to the ATAK map: parcel boundary
lines and a center dot for each parcel, with the owner's name when zoomed in closer. The
layer is switched on and off in Overlay Manager. Parcels show when the map is zoomed in
past 1:{{MIN_SCALE}}, which can be changed in the plugin pane. Tapping anywhere inside a
parcel opens its details (owner, property location, mailing address, acreage, assessed and
market value, land use and parcel number, as available in the region's data). A
region-wide search finds parcels by owner name, address or parcel number, best matches
first, and goes to the selected parcel.

Parcels can be shared to other TAK users through ATAK's send dialog (direct to a contact
or server, or as a data package). A shared parcel travels as a standard marker plus
boundary shape that any ATAK client can read; recipients who also run this plugin can
reopen the full live parcel card.

{{DATA_SOURCE}}


_________________________________________________________________
STATUS

In development.


_________________________________________________________________
POINT OF CONTACTS

{{ORG}}


_________________________________________________________________
PORTS REQUIRED

{{PORTS}}
No inbound ports. No TAK Server integration.


_________________________________________________________________
EQUIPMENT REQUIRED

Android device running ATAK-CIV.


_________________________________________________________________
EQUIPMENT SUPPORTED

Standard Android ATAK-CIV devices (arm64-v8a, armeabi-v7a).


_________________________________________________________________
COMPILATION

1. Copy template.local.properties to local.properties and set sdk.dir plus your
   tak.gov artifactory credentials (takrepo.user / takrepo.password).
2. Build the release plugin APK:
       ./gradlew assembleCivRelease
   Output: app/build/outputs/apk/civ/release/


_________________________________________________________________
DEVELOPER NOTES

- Generated from the TAK Parcels template. All region settings are in
  app/src/main/assets/region.json (source copy: regions/{{CONFIG}}); see
  docs/REGION_CONFIG.md.
- Package: {{PACKAGE}}
- Offline data: tools/import_parcels.py builds {{SQLITE}} from a shapefile, geodatabase,
  GeoPackage, KML, GeoJSON or a download of the ArcGIS layer. Copy it to
  atak/tools/parcels/{{SQLITE}} on the device.
- License: GPL-3.0 with a section 7 additional permission for the TAK Software (see
  LICENSE and NOTICE.md); SDK-template-derived files remain under the TAK Software License
  Agreement.
- While the layer is on and zoomed in, the area around the current map view is queried each
  time the map comes to rest. When a live view holds more parcels than the per-request cap,
  the plugin draws the first batch and asks the user to zoom in. Offline data has no cap.
