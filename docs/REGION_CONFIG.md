# region.json reference

Everything that makes a parcels plugin "yours" lives in one file:
`app/src/main/assets/region.json`, which `tools/new_region.py` copies in from `regions/`.
The Java code never mentions a county, a field name or a URL.

`regions/sullivan-ny.json` is a complete working example covering every feature.

## Minimal example

```json
{
  "schema": 1,
  "id": "orange-ny",
  "name": "Orange County, NY",
  "source": {
    "type": "arcgis",
    "arcgis": { "url": "https://gis.example.gov/arcgis/rest/services/Parcels/FeatureServer/0" }
  },
  "fields": {
    "id": "PARCEL_ID",
    "owner": "OWNER_NAME",
    "siteAddress": "SITE_ADDR"
  }
}
```

## Top level

| Key | Required | Meaning |
|---|---|---|
| `schema` | yes | Always `1`. |
| `id` | yes | Lower-case letters, digits, dashes. Tags shared parcels so only the same region's plugin reopens them. Also the default offline file name. Don't change it after release. |
| `name` | yes | Full region name, e.g. `"Orange County, NY"`. Card header and descriptions. |
| `shortName` | no | Used in messages ("Pan to Orange County…") and the map group name. Defaults to `name`. |
| `subtitle` | no | Line under the plugin title. |
| `source` | yes | Where parcels come from (below). |
| `layer` | no | When the parcel layer shows (below). |
| `fields` | yes | Which attribute holds each piece of parcel data (below). |
| `labels` | no | Display labels for logical fields. |
| `municipalitySuffix` | no | Appended to the municipality, e.g. `", NY"`. |
| `searchFields` | no | Text attributes searched. Default: the owner, siteAddress, mailAddress and id fields. **Text fields only.** ArcGIS cannot `UPPER()` a number. |
| `extraFields` | no | More rows for the card (below). |
| `recordUrl` | no | Link to the assessor's record page; shows a "View Full Property Record" button. |
| `lookups` | no | Code → label tables (below). |
| `enrichments` | no | Extra layers joined to a tapped parcel, e.g. E-911 points (below). |

## source

```json
"source": {
  "type": "auto",
  "arcgis": {
    "url": "https://…/FeatureServer/0",
    "where": "COUNTY_NAME='Ulster'",
    "maxRecords": 2000,
    "discovery": {
      "folderUrl": "https://…/rest/services/Hosted",
      "servicePattern": "Tax_Roll_Parcels_(\\d{4})",
      "layer": 0
    },
    "versionLabel": "{1} roll"
  },
  "sqlite": { "file": "orange-ny.sqlite", "bundled": false }
}
```

- `type`
  - `arcgis`: live only. Needs network.
  - `sqlite`: offline file only. Works with no network, from any data you have.
  - `auto` (recommended when you have both): uses the offline file if it's on the device, otherwise live. The file is looked for again on every request, so copying it in later just works.
- `arcgis.url`: a **layer** URL (ends in `/FeatureServer/<n>` or `/MapServer/<n>`). It must answer queries **without a token**. ArcGIS Server, Enterprise and ArcGIS Online hosted layers all work. `tools/probe_arcgis.py` checks this.
- `arcgis.where`: optional filter for statewide or multi-county layers.
- `arcgis.maxRecords`: parcels per map-view load (lowered automatically to the server's `maxRecordCount`).
- `arcgis.discovery`: optional. For regions that publish a new service each year. The plugin lists `folderUrl`, picks the service whose name matches `servicePattern` with the highest number in its `(\d+)` group, and switches to it if it's public. `{1}` in `versionLabel` is that number, shown in the status line.
- `sqlite.file`: file name the plugin looks for in `atak/tools/parcels/` on the device. Default `<id>.sqlite`. Build it with `tools/import_parcels.py`. The offline file has no per-load cap: every parcel in view is drawn, so `layer.minScale` is what limits how many that is.
- `sqlite.bundled`: `true` ships the offline file inside the plugin APK, so there is nothing to copy to devices. Default `false`. Use it with `"type": "sqlite"`. The file goes in `app/src/main/assets/parcels/` of the generated project (`new_region.py --data` puts it there), and `atak/tools/parcels/` is ignored. With `auto`, live data is used only if the device can't unpack the bundled file. See [Parcels inside the plugin](BUILD_AND_RELEASE.md#parcels-inside-the-plugin).

## layer

```json
"layer": { "minScale": 15000 }
```

The plugin adds one row, "*shortName* Parcels", to ATAK's Overlay Manager. While it is
switched on, parcels show whenever the map is zoomed in past `1:minScale`, and load as the map
moves. Zoomed out further, or switched off, nothing is drawn or queried.

- `minScale`: whole number from 500 to 50000. Default `15000` (1:15,000). A bigger number
  shows parcels from further out, and loads many more of them: the count grows with the square.

| `minScale` | Quarter-acre lot on screen | Parcels in view, phone | 10" tablet |
|---|---|---|---|
| 5000 | 6 mm | ~180 | ~500 |
| 10000 | 3 mm | ~730 | ~2,000 |
| 15000 | 2 mm | ~1,600 | ~4,500 |
| 25000 | 1.3 mm | ~4,500 | ~12,800 |

Those are estimates for a built-up area. Regions with mostly large rural parcels can use
25000. Owner names show at a third of the number (1:5,000 by default), where they have room.

The scale is the real one, from the camera down to the ground. ATAK's own map scale is measured
from sea level, so over high ground the two differ: at 1,100 m elevation, on a phone held
sideways, ATAK reports about 1:28,000 when the map is really at 1:15,000.

The threshold is part of the plugin. Users can't change it on their device.

## fields

Each value is an attribute name, or a list of names where the first non-empty one wins.
Names are case-sensitive. Leave out anything your data lacks; the card hides it.

| Logical field | Meaning |
|---|---|
| `id` | **Required.** Parcel number (SBL, APN, PIN…). Shown, searched, used for sharing. |
| `zone` | Optional disambiguator when ids repeat across towns (e.g. NY SWIS code). Sent with shared parcels. |
| `owner` | Owner name. Map label and top of the card. |
| `siteAddress` | Physical property location. |
| `mailAddress` | Owner mailing / tax address street line. |
| `mailCity` | Mailing city (and state). |
| `mailZip` | Mailing ZIP, appended to `mailCity` if not already in it. Don't map the *property* ZIP here; use `extraFields`. |
| `acres` | Number. |
| `assessedValue` | Number. Shown as money. |
| `marketValue` | Number. Shown as money. |
| `landUse` | Land-use / property-class code or text. Looked up in `lookups.landUse`. |
| `school` | School district. |
| `municipality` | Town / city / township, or a code looked up in `lookups.municipality`. |

## labels

Defaults: `id` "Parcel ID", `owner` "Owner", `siteAddress` "LOCATION", `mailAddress`
"MAILING / TAX ADDRESS", `municipality` "Municipality", `acres` "Acres", `landUse`
"Land Use", `school` "School District", `assessedValue` "Assessed Value",
`marketValue` "Market Value". Override any of them, e.g. `"labels": {"id": "APN"}`.

## extraFields and enrichment fields

```json
{ "label": "Deed Book", "field": "DEED_BK", "fallback": "BOOK",
  "format": "date|money|number", "style": "warn|dim", "suffix": " sq ft" }
```

Only `label` and `field` are required. `format: date` turns ArcGIS epoch milliseconds into
`yyyy-MM-dd`. `style: warn` is amber text, `dim` is small grey.

## lookups

```json
"lookups": {
  "municipality": { "482000": "Bethel", "4822*": "Callicoon" },
  "landUse": { "210": "1-Family Residence", "2*": "Residential ({code})" }
}
```

An exact key wins; otherwise the longest key ending in `*` whose prefix matches. `{code}`
in a label is replaced by the code. Values with no match show as-is. New York regions can
copy `landUse` from `regions/sullivan-ny.json`, since NY property-class codes are statewide.

## Templates (`recordUrl`, enrichment `where` / `prefer`)

`{ATTR}` is a raw attribute of the parcel; `{@logical}` is a logical value **after**
lookups (so `{@municipality}` is "Bethel", not "482000"). Values are URL-encoded in
`recordUrl` and SQL-quoted in `where`. If any placeholder is empty for a parcel, the link
or join is skipped for that parcel.

```json
"recordUrl": "https://assessor.example.gov/record?apn={PARCEL_ID}"
```

## enrichments

Extra public ArcGIS layers queried when a parcel card opens, each shown as its own section.

```json
{
  "title": "E-911 ADDRESSING",
  "url": "https://…/911_Addressing_Data/FeatureServer/0",
  "where": "ParcelNum='{@municipality} {@id}'",
  "prefer": [ {"field": "FULLADDR", "equals": "{@siteAddress}"},
              {"field": "PrimaryPoint", "equals": "Yes"} ],
  "showCount": true,
  "fields": [ {"label": "E-911 Addr", "field": "FULLADDR"},
              {"label": "ESN", "field": "ESN", "suffix": "  (response zone)"} ]
}
```

`where` must select the related features by attribute. (Spatial joins aren't supported.)
When several match, `prefer` rules pick one in order (case-insensitive equality), else the
first. `showCount` appends "(+N more on parcel)" to the first row.

Good candidates: E-911 address points, zoning, flood zones keyed by parcel id, hydrant or
pre-plan layers keyed by address, fire/EMS districts.
