#!/usr/bin/env python3
"""
Build the plugin's offline parcel file (SQLite) from whatever parcel data you have.

Reads, with no extra software:
  * GeoJSON (.geojson / .json, WGS84)              * KML / KMZ (attributes in ExtendedData)
  * An ArcGIS FeatureServer/MapServer layer URL (downloads every parcel, page by page)
  * Shapefile (.shp, or a .zip or folder with one inside) in WGS84, NAD83 or Web Mercator
Reads anything else GDAL can open (other shapefiles, file geodatabase .gdb or a .zip of one,
GeoPackage .gpkg, MapInfo, CSV with WKT, ...) when `ogr2ogr` is installed
(macOS: brew install gdal; Debian/Ubuntu: apt install gdal-bin; Windows: OSGeo4W or QGIS).
Every input is reprojected to WGS84. A file's field names match the config's in any upper/lower
case, and also when a shapefile has cut them to 10 characters.

Examples:
  # look at the fields first
  python3 tools/import_parcels.py --inspect parcels.shp
  # build the file the plugin reads (field mapping comes from the region config)
  python3 tools/import_parcels.py --config regions/my-county.json parcels.shp -o my-county.sqlite
  # take a live ArcGIS layer offline (for areas without cell coverage)
  python3 tools/import_parcels.py --config regions/my-county.json \
      https://gis.example.gov/arcgis/rest/services/Parcels/FeatureServer/0 -o my-county.sqlite

Then either bundle the output in the plugin (source.sqlite.bundled: new_region.py --data, or -o
app/src/main/assets/parcels/<source.sqlite.file> in a generated project), or copy it to the device
at  <sdcard>/atak/tools/parcels/<source.sqlite.file>.

Output schema (version 1), read by SqliteParcelSource.java:
  meta(key TEXT PRIMARY KEY, value TEXT)  schema, imported_at, source, count, max_half_dx, max_half_dy
  parcels(fid INTEGER PRIMARY KEY, pid TEXT, zone TEXT,
          minx REAL, miny REAL, maxx REAL, maxy REAL, cx REAL, cy REAL,
          search TEXT,   -- the search fields joined with ' | '
          attrs TEXT,    -- JSON object of the attributes the plugin uses
          rings TEXT)    -- JSON [[[lon, lat], ...], ...] of the largest polygon part
"""

import argparse
import datetime
import glob
import json
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
import zipfile

from shapefile_reader import layer_inside, read_shapefile

LOGICAL = ["id", "zone", "owner", "siteAddress", "mailAddress", "mailCity", "mailZip", "acres",
           "assessedValue", "marketValue", "landUse", "school", "municipality"]
UA = "TAKParcels-importer/1.0"


# ---------------------------------------------------------------------------------------------
# Readers: each yields (properties: dict, geometry: GeoJSON dict in WGS84)
# ---------------------------------------------------------------------------------------------

def read_geojson(path):
    with open(path, "r", encoding="utf-8") as f:
        first = f.read(1)
        f.seek(0)
        if first == "\x1e" or path.endswith((".geojsons", ".geojsonl", ".jsonl")):
            for line in f:  # GeoJSON sequence, one feature per line
                line = line.strip().lstrip("\x1e")
                if line:
                    ft = json.loads(line)
                    yield ft.get("properties") or {}, ft.get("geometry")
            return
        data = json.load(f)
    crs = (data.get("crs") or {}).get("properties", {}).get("name", "")
    if crs and not any(t in crs for t in ("4326", "CRS84")):
        sys.exit(f"{path} is in {crs}, not WGS84. Install GDAL so the importer can reproject it, "
                 "or export it again as WGS84 GeoJSON.")
    feats = data.get("features", []) if data.get("type") == "FeatureCollection" else [data]
    for ft in feats:
        yield ft.get("properties") or {}, ft.get("geometry")


def _kml_coords(text):
    pts = []
    for tok in text.split():
        parts = tok.split(",")
        if len(parts) >= 2:
            pts.append([float(parts[0]), float(parts[1])])
    return pts


def _kml_polygons(el, ns):
    polys = []
    for poly in el.iter(ns + "Polygon"):
        rings = []
        outer = poly.find(f"{ns}outerBoundaryIs/{ns}LinearRing/{ns}coordinates")
        if outer is None or not outer.text:
            continue
        rings.append(_kml_coords(outer.text))
        for inner in poly.findall(f"{ns}innerBoundaryIs/{ns}LinearRing/{ns}coordinates"):
            if inner.text:
                rings.append(_kml_coords(inner.text))
        polys.append(rings)
    return polys


def read_kml(path):
    if path.lower().endswith(".kmz"):
        z = zipfile.ZipFile(path)
        name = next((n for n in z.namelist() if n.lower().endswith(".kml")), None)
        if not name:
            sys.exit(f"{path}: no .kml inside the KMZ")
        stream = z.open(name)
    else:
        stream = open(path, "rb")
    ns = ""
    for event, el in ET.iterparse(stream, events=("start", "end")):
        if event == "start":
            if not ns and el.tag.startswith("{"):
                ns = el.tag.split("}")[0] + "}"
            continue
        if el.tag != ns + "Placemark":
            continue
        props = {}
        name = el.find(ns + "name")
        if name is not None and name.text:
            props["name"] = name.text.strip()
        for sd in el.iter(ns + "SimpleData"):
            props[sd.get("name")] = (sd.text or "").strip()
        for d in el.iter(ns + "Data"):
            v = d.find(ns + "value")
            props[d.get("name")] = (v.text or "").strip() if v is not None else ""
        polys = _kml_polygons(el, ns)
        el.clear()
        if polys:
            yield props, {"type": "MultiPolygon", "coordinates": polys}
    stream.close()


def _get_json(url, params=None, tries=4):
    if params:
        url = url + ("&" if "?" in url else "?") + urllib.parse.urlencode(params)
    for attempt in range(tries):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": UA})
            with urllib.request.urlopen(req, timeout=90) as r:
                data = json.loads(r.read().decode("utf-8"))
            if "error" in data:
                raise RuntimeError(f"ArcGIS error: {data['error']}")
            return data
        except Exception:
            if attempt == tries - 1:
                raise
            time.sleep(2 * (attempt + 1))


def read_arcgis(url, where="1=1"):
    url = url.rstrip("/")
    info = _get_json(url, {"f": "json"})
    page = int(info.get("maxRecordCount") or 1000)
    page = max(100, min(page, 2000))
    oid = info.get("objectIdField") or next(
        (f["name"] for f in info.get("fields", []) if f.get("type") == "esriFieldTypeOID"), None)
    paging = (info.get("advancedQueryCapabilities") or {}).get("supportsPagination", False)
    total = _get_json(url + "/query", {"where": where, "returnCountOnly": "true", "f": "json"})["count"]
    print(f"  {total:,} features, page size {page}", file=sys.stderr)
    base = {"where": where, "outFields": "*", "returnGeometry": "true", "outSR": 4326, "f": "json"}

    def emit(feats):
        for ft in feats:
            g = ft.get("geometry") or {}
            if g.get("rings"):
                yield ft.get("attributes") or {}, {"type": "EsriRings", "coordinates": g["rings"]}

    if paging:
        offset = 0
        while offset < total:
            d = _get_json(url + "/query", dict(base, resultOffset=offset, resultRecordCount=page,
                                               orderByFields=oid or ""))
            feats = d.get("features", [])
            if not feats:
                break
            yield from emit(feats)
            offset += len(feats)
            print(f"  {min(offset, total):,}/{total:,}", file=sys.stderr, end="\r")
        if offset < total:
            sys.exit(f"\n{url} sent only {offset:,} of {total:,} features. No database was made; try again.")
    else:  # old servers: page by object id
        ids = sorted(_get_json(url + "/query", {"where": where, "returnIdsOnly": "true",
                                                 "f": "json"}).get("objectIds") or [])
        for i in range(0, len(ids), page):
            chunk = ids[i:i + page]
            d = _get_json(url + "/query", dict(base, objectIds=",".join(map(str, chunk))))
            yield from emit(d.get("features", []))
            print(f"  {min(i + page, len(ids)):,}/{len(ids):,}", file=sys.stderr, end="\r")
    print(file=sys.stderr)


def find_ogr2ogr():
    """ogr2ogr and the environment to run it in. QGIS and OSGeo4W on Windows are not on PATH."""
    exe = shutil.which("ogr2ogr")
    if exe:
        return exe, None
    pf = os.environ.get("ProgramFiles", "C:/Program Files")
    for exe in sorted(glob.glob(pf + "/QGIS*/bin/ogr2ogr.exe"), reverse=True) + glob.glob("C:/OSGeo4W*/bin/ogr2ogr.exe"):
        env, top = dict(os.environ), os.path.dirname(os.path.dirname(exe))
        for names, places in ((("PROJ_LIB", "PROJ_DATA"), ("share/proj",)),
                              (("GDAL_DATA",), ("apps/gdal/share/gdal", "share/gdal"))):
            folder = next((os.path.join(top, p) for p in places if os.path.isdir(os.path.join(top, p))), None)
            for n in names if folder else ():
                env.setdefault(n, folder)
        return exe, env
    return None, None


def read_with_gdal(path, layer=None, member=None):
    exe, env = find_ogr2ogr()
    if not exe:
        sys.exit(f"{path}: this format needs GDAL's ogr2ogr (macOS: brew install gdal; "
                 "Debian/Ubuntu: apt install gdal-bin; Windows: OSGeo4W or QGIS). "
                 "Or export your data as GeoJSON or KML first.")
    tmp = tempfile.mkdtemp(prefix="parcels-")
    out = os.path.join(tmp, "out.geojsonl")
    src = path
    if path.lower().endswith(".zip"):
        src = "/vsizip/" + os.path.abspath(path).replace("\\", "/") + ("/" + member if member else "")
    cmd = [exe, "-f", "GeoJSONSeq", "-t_srs", "EPSG:4326", "-nlt", "PROMOTE_TO_MULTI",
           "-lco", "RS=NO", out, src]
    if layer:
        cmd.append(layer)
    print("  " + " ".join(cmd), file=sys.stderr)
    subprocess.run(cmd, check=True, env=env)
    try:
        yield from read_geojson(out)
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def open_source(src, layer=None, where="1=1"):
    if src.startswith(("http://", "https://")):
        return read_arcgis(src, where)
    low = src.lower()
    if low.endswith((".geojson", ".json", ".geojsonl", ".geojsons", ".jsonl")):
        return read_geojson(src)
    if low.endswith((".kml", ".kmz")):
        return read_kml(src)
    member = None
    if low.endswith(".zip"):
        member = layer_inside(src)
    elif os.path.isdir(src) and not low.endswith(".gdb"):
        inner = layer_inside(src)
        if not inner:
            sys.exit(f"{src}: no shapefile or geodatabase in this folder")
        src = os.path.join(src, inner)
    if (member or src).lower().endswith(".shp") and not layer:
        features = read_shapefile(src, member)
        if features is not None:
            return features
    return read_with_gdal(src, layer, member)


def config_names(features, wanted):
    """Renames a file's fields to the config's: PROP_ID to prop_id, LGL_AREA_U to lgl_area_unit."""
    known = {}
    for props, geom in features:
        keys = tuple(props)
        if keys not in known:
            names = {}
            for w in sorted(wanted):
                if w in props:
                    continue
                hit = [k for k in keys if k.lower() == w.lower()] or \
                      [k for k in keys if len(w) > 10 and k.lower() == w.lower()[:10]]
                if len(hit) == 1 and hit[0] not in wanted and hit[0] not in names:
                    names[hit[0]] = w
            known[keys] = names
        names = known[keys]
        yield ({names.get(k, k): v for k, v in props.items()} if names else props), geom


# ---------------------------------------------------------------------------------------------
# Geometry helpers
# ---------------------------------------------------------------------------------------------

def _area(ring):
    a = 0.0
    for i in range(len(ring)):
        x1, y1 = ring[i - 1][0], ring[i - 1][1]
        x2, y2 = ring[i][0], ring[i][1]
        a += x1 * y2 - x2 * y1
    return abs(a) / 2


def largest_part(geom):
    """Returns the rings of the largest polygon part, coordinates rounded to ~10 cm."""
    if not geom:
        return None
    t, c = geom.get("type"), geom.get("coordinates")
    if t == "Polygon":
        parts = [c]
    elif t == "MultiPolygon":
        parts = c
    elif t == "EsriRings":  # ArcGIS rings: outer rings and holes mixed; keep the largest ring
        parts = [[max(c, key=_area)]] if c else []
    elif t == "GeometryCollection":
        parts = []
        for g in geom.get("geometries", []):
            r = largest_part(g)
            if r:
                parts.append(r)
    else:
        return None
    parts = [p for p in parts if p and len(p[0]) >= 3]
    if not parts:
        return None
    best = max(parts, key=lambda p: _area(p[0]))
    return [[[round(pt[0], 6), round(pt[1], 6)] for pt in ring] for ring in best]


# ---------------------------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------------------------

def text(v):
    if v is None:
        return None
    if isinstance(v, float) and v.is_integer() and abs(v) < 1e15:
        v = int(v)
    s = str(v).strip()
    return None if s == "" or s.lower() == "null" else s


def load_config(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def mapped(cfg, logical):
    v = (cfg.get("fields") or {}).get(logical)
    if v is None:
        return []
    return v if isinstance(v, list) else [v]


def inspect(sources, layer, where, limit=2000):
    fields, n = {}, 0
    for src in sources:
        for props, geom in open_source(src, layer, where):
            n += 1
            for k, v in props.items():
                s = text(v)
                f = fields.setdefault(k, {"filled": 0, "samples": []})
                if s is not None:
                    f["filled"] += 1
                    if len(f["samples"]) < 3 and s not in f["samples"]:
                        f["samples"].append(s[:60])
            if n >= limit:
                break
    print(f"{n} features sampled, {len(fields)} fields\n")
    for k, f in fields.items():
        print(f"  {k:<28} {100 * f['filled'] // max(n, 1):>3}% filled   e.g. {' | '.join(f['samples'])}")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("sources", nargs="+", help="files and/or ArcGIS layer URLs (merged)")
    ap.add_argument("--config", help="region JSON (field mapping, search fields)")
    ap.add_argument("-o", "--output", help="output .sqlite (default: source.sqlite.file from config)")
    ap.add_argument("--layer", help="layer name inside a multi-layer file (GDAL inputs)")
    ap.add_argument("--where", help="ArcGIS download filter, e.g. \"COUNTY='X'\" "
                    "(default: source.arcgis.where from the config, else everything)")
    ap.add_argument("--inspect", action="store_true", help="list fields + sample values and exit")
    ap.add_argument("--all-attributes", action="store_true",
                    help="keep every attribute (default: only the ones the config uses)")
    a = ap.parse_args()

    cfg = load_config(a.config) if a.config else {}
    a.where = a.where or ((cfg.get("source") or {}).get("arcgis") or {}).get("where") or "1=1"
    if a.inspect:
        inspect(a.sources, a.layer, a.where)
        return
    if not a.config:
        ap.error("--config is required to build the file (it says which field is the parcel id, "
                 "which to search, ...). Use --inspect to see the fields first.")

    out = a.output or ((cfg.get("source") or {}).get("sqlite") or {}).get("file") \
        or (cfg.get("id", "parcels") + ".sqlite")
    id_fields, zone_fields = mapped(cfg, "id"), mapped(cfg, "zone")
    if not id_fields:
        sys.exit("The config has no fields.id mapping.")
    search_fields = cfg.get("searchFields") or [f for k in ("owner", "siteAddress", "mailAddress", "id")
                                                for f in mapped(cfg, k)[:1]]
    keep = set()
    for k in LOGICAL:
        keep.update(mapped(cfg, k))
    keep.update(search_fields)
    for x in cfg.get("extraFields") or []:
        keep.update(v for v in (x.get("field"), x.get("fallback")) if v)
    import re
    for tpl in [cfg.get("recordUrl") or ""] + [e.get("where", "") for e in cfg.get("enrichments") or []]:
        keep.update(m for m in re.findall(r"\{([A-Za-z0-9_.:]+)\}", tpl))

    tmp = out + ".tmp"
    if os.path.exists(tmp):
        os.remove(tmp)
    db = sqlite3.connect(tmp)
    db.executescript("""
        PRAGMA journal_mode=OFF; PRAGMA synchronous=OFF;
        CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);
        CREATE TABLE parcels(fid INTEGER PRIMARY KEY, pid TEXT, zone TEXT,
            minx REAL, miny REAL, maxx REAL, maxy REAL, cx REAL, cy REAL,
            search TEXT, attrs TEXT, rings TEXT);
    """)
    n = skipped = 0
    max_dx = max_dy = 0.0
    seen_fields = set()
    for src in a.sources:
        print(f"Reading {src}", file=sys.stderr)
        rows = []
        features = open_source(src, a.layer, a.where)
        if not src.startswith(("http://", "https://")):
            features = config_names(features, keep)
        for props, geom in features:
            seen_fields.update(props.keys())
            rings = largest_part(geom)
            if not rings:
                skipped += 1
                continue
            xs = [p[0] for p in rings[0]]
            ys = [p[1] for p in rings[0]]
            minx, maxx, miny, maxy = min(xs), max(xs), min(ys), max(ys)
            max_dx = max(max_dx, (maxx - minx) / 2)
            max_dy = max(max_dy, (maxy - miny) / 2)
            attrs = props if a.all_attributes else {k: v for k, v in props.items() if k in keep}
            pid = next((text(props.get(f)) for f in id_fields if text(props.get(f))), None)
            zone = next((text(props.get(f)) for f in zone_fields if text(props.get(f))), None)
            search = " | ".join(s for s in (text(props.get(f)) for f in search_fields) if s)
            rows.append((pid, zone, minx, miny, maxx, maxy, (minx + maxx) / 2, (miny + maxy) / 2,
                         search, json.dumps(attrs, separators=(",", ":"), default=str),
                         json.dumps(rings, separators=(",", ":"))))
            if len(rows) >= 5000:
                db.executemany("INSERT INTO parcels(pid,zone,minx,miny,maxx,maxy,cx,cy,search,attrs,rings)"
                               " VALUES (?,?,?,?,?,?,?,?,?,?,?)", rows)
                n += len(rows)
                rows = []
                print(f"  {n:,} parcels", file=sys.stderr, end="\r")
        if rows:
            db.executemany("INSERT INTO parcels(pid,zone,minx,miny,maxx,maxy,cx,cy,search,attrs,rings)"
                           " VALUES (?,?,?,?,?,?,?,?,?,?,?)", rows)
            n += len(rows)
    missing = sorted(f for f in keep if f not in seen_fields)
    if n == 0:
        db.close()
        os.remove(tmp)
        sys.exit("No polygon features found.")
    db.executescript("""
        CREATE INDEX parcels_center ON parcels(cx, cy);
        CREATE INDEX parcels_pid ON parcels(pid, zone);
    """)
    meta = {
        "schema": "1",
        "imported_at": datetime.date.today().isoformat(),
        "source": " + ".join(os.path.basename(s) if not s.startswith("http") else s for s in a.sources),
        "count": str(n),
        # pad by ~10 m so float rounding never drops an edge parcel
        "max_half_dx": repr(max_dx + 1e-4),
        "max_half_dy": repr(max_dy + 1e-4),
        "region": cfg.get("id", ""),
    }
    db.executemany("INSERT INTO meta VALUES (?,?)", meta.items())
    db.commit()
    db.execute("VACUUM")
    db.close()
    os.replace(tmp, out)
    size = os.path.getsize(out) / 1e6
    print(f"\nWrote {out}: {n:,} parcels, {size:.1f} MB"
          + (f", {skipped:,} non-polygon features skipped" if skipped else ""))
    if missing:
        print(f"WARNING: the config names fields the data does not have: {', '.join(missing)}")
    if ((cfg.get("source") or {}).get("sqlite") or {}).get("bundled"):
        print("Bundled data: pass this file to new_region.py --data, or in a generated project put it in\n"
              "app/src/main/assets/parcels/, raise PLUGIN_VERSION in app/build.gradle and rebuild.")
    else:
        print(f"Copy it to the device: <sdcard>/atak/tools/parcels/{os.path.basename(out)}")


if __name__ == "__main__":
    main()
