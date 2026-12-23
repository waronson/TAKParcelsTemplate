"""
Reads polygon shapefiles for import_parcels.py without GDAL: a .shp, or one inside a .zip.
Handles WGS84, NAD83 and Web Mercator coordinates; read_shapefile() returns None for the rest.
"""

import math
import os
import re
import struct
import sys
import zipfile

EARTH = 6378137.0   # metres, the sphere Web Mercator uses


def prj_kind(wkt):
    """"degrees" or "mercator" when the .prj is one this file converts to WGS84, else None.
    NAD83 is used as it is: in the US it is within about 2 m of WGS84."""
    w = re.sub(r"\s+", "", wkt).lower()
    if w.startswith("geogcs[") and re.search(r'datum\["(d_)?(wgs_?1984|north_american_(datum_)?1983)"', w):
        return "degrees" if 'unit["degree"' in w else None
    if w.startswith("projcs[") and ("mercator_auxiliary_sphere" in w or "pseudo-mercator" in w):
        return "mercator"
    return None


def exactly(stream, n, what):
    b = stream.read(n)
    if len(b) != n:
        sys.exit(f"{what} is cut short; download or export it again")
    return b


def dbf_value(raw, kind, decimals, encoding):
    try:
        t = raw.decode(encoding)
    except (UnicodeDecodeError, LookupError):
        t = raw.decode("latin-1")
    t = t.strip(" \0")
    if not t:
        return None
    if kind in "NF":
        try:
            return int(t) if kind == "N" and not decimals else float(t)
        except ValueError:
            try:
                return float(t)
            except ValueError:   # "****": the number did not fit
                return None
    if kind == "D":
        return f"{t[:4]}-{t[4:6]}-{t[6:]}" if len(t) == 8 and t.isdigit() and int(t) else None
    return t


def dbf_rows(stream, encoding, what):
    """One dict per record; None for a deleted record."""
    head = exactly(stream, 32, what)
    count, head_len, row_len = struct.unpack("<IHH", head[4:12])
    desc = exactly(stream, head_len - 32, what)
    fields = []
    for i in range(0, len(desc) - 31, 32):
        if desc[i] == 0x0D:
            break
        name = desc[i:i + 11].split(b"\0")[0].decode("ascii", "replace").strip()
        fields.append((name, chr(desc[i + 11]), desc[i + 16], desc[i + 17]))
    for _ in range(count):
        row = exactly(stream, row_len, what)
        out, at = {}, 1
        for name, kind, length, decimals in fields:
            out[name] = dbf_value(row[at:at + length], kind, decimals, encoding)
            at += length
        yield None if row[:1] == b"*" else out


def shp_rings(stream, kind, what):
    """Rings in WGS84 for each record; None for a record without a shape."""
    head = exactly(stream, 100, what)
    left = struct.unpack(">i", head[24:28])[0] * 2 - 100
    shape = struct.unpack("<i", head[32:36])[0]
    if shape not in (5, 15, 25):   # polygon, polygon Z, polygon M
        sys.exit(f"{what} holds no polygons (shape type {shape})")
    while left > 0:
        size = struct.unpack(">2i", exactly(stream, 8, what))[1] * 2
        rec = exactly(stream, size, what)
        left -= size + 8
        if struct.unpack("<i", rec[:4])[0] == 0:
            yield None
            continue
        parts, points = struct.unpack("<2i", rec[36:44])
        starts = list(struct.unpack(f"<{parts}i", rec[44:44 + 4 * parts])) + [points]
        at = 44 + 4 * parts
        xy = struct.unpack(f"<{2 * points}d", rec[at:at + 16 * points])
        pts = [[xy[i], xy[i + 1]] for i in range(0, len(xy), 2)]
        if kind == "mercator":
            pts = [[math.degrees(x / EARTH), math.degrees(2 * math.atan(math.exp(y / EARTH)) - math.pi / 2)]
                   for x, y in pts]
        yield [pts[a:b] for a, b in zip(starts, starts[1:])]


def layer_inside(path):
    """The one shapefile or geodatabase in a .zip or folder, or None if there is neither."""
    if path.lower().endswith(".zip"):
        try:
            with zipfile.ZipFile(path) as z:
                names = z.namelist()
        except zipfile.BadZipFile:
            sys.exit(f"{path} is not a complete zip file; download it again")
    else:
        names = [os.path.relpath(os.path.join(d, f), path).replace("\\", "/")
                 for d, _, files in os.walk(path) for f in files]
    names = [n for n in names if not n.startswith("__MACOSX/")]
    found = sorted(n for n in names if n.lower().endswith(".shp"))
    if not found:
        found = sorted({m.group(1) for m in (re.match(r"(.*?\.gdb)/", n, re.I) for n in names) if m})
    if len(found) > 1:
        sys.exit(f"{path} holds more than one layer file: {', '.join(found)}. "
                 "Unpack it and pass the one with the parcels.")
    return found[0] if found else None


def read_shapefile(path, member=None):
    """
    Yields (properties, geometry) from path (a .shp), or from the .shp called member in the zip
    at path. Returns None if the coordinates need GDAL.
    """
    archive = zipfile.ZipFile(path) if member else None
    shp = member or path
    if archive:
        names = archive.namelist()
    else:
        folder = os.path.dirname(path)
        names = [os.path.join(folder, f) for f in os.listdir(folder or ".")]

    def part(ext):
        want = os.path.normpath(shp[:-4] + ext).lower()
        return next((n for n in names if os.path.normpath(n).lower() == want), None)

    def opened(ext):
        return archive.open(part(ext)) if archive else open(part(ext), "rb")

    def small(ext):
        if not part(ext):
            return ""
        with opened(ext) as f:
            return f.read().decode("utf-8", "replace").strip()

    if not part(".shp"):
        sys.exit(f"{shp}: no such file")
    if not part(".dbf") or not part(".prj"):
        sys.exit(f"{shp}: its .dbf (attributes) or .prj (coordinate system) file is missing. "
                 "Keep all parts of a shapefile together.")
    kind = prj_kind(small(".prj"))
    if not kind:
        return None
    cpg = small(".cpg").lower()
    encoding = "cp" + cpg if cpg.isdigit() and len(cpg) < 5 else cpg or "utf-8"

    def features():
        end = object()
        uneven = f"{shp}: the .shp and .dbf do not have the same number of records"
        with opened(".shp") as s, opened(".dbf") as d:
            rows = dbf_rows(d, encoding, part(".dbf"))
            for rings in shp_rings(s, kind, part(".shp")):
                row = next(rows, end)
                if row is end:
                    sys.exit(uneven)
                if row is not None:
                    yield row, ({"type": "EsriRings", "coordinates": rings} if rings else None)
            if next(rows, end) is not end:
                sys.exit(uneven)
    return features()
