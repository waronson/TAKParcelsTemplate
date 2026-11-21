{{APP_NAME}}


_________________________________________________________________
PURPOSE AND CAPABILITIES

{{APP_NAME}} displays {{REGION}} property parcels on the ATAK map. For the current map
view it draws parcel boundary lines and a labeled center dot for each parcel. Tapping
anywhere inside a parcel opens its details (owner, property location, mailing address,
acreage, assessed and market value, land use and parcel number, as available in the
region's data). A region-wide search finds parcels by owner name, address or parcel
number, best matches first, and "Pan To" re-centers the map on the selected parcel.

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
- Only the current map view is queried; when a view holds more parcels than the per-request
  cap, the plugin draws the first batch and asks the user to zoom in.
