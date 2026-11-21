#!/usr/bin/env python3
"""
Find and check an ArcGIS parcel layer, and draft a region config for it.

  # search ArcGIS Online for public parcel layers
  python3 tools/probe_arcgis.py --search "Orange County NY parcels"
  # list the layers/services under a server, folder or service URL
  python3 tools/probe_arcgis.py https://gis.example.gov/arcgis/rest/services
  # check one layer: public? page size? fields + samples + suggested mapping
  python3 tools/probe_arcgis.py https://gis.example.gov/arcgis/rest/services/Parcels/FeatureServer/0
  # same, and write a draft config to edit
  python3 tools/probe_arcgis.py <layer-url> --write regions/my-county.json --id my-county \
      --name "My County, ST"

Python 3 standard library only.
"""

import argparse
import collections
import json
import re
import sys
import urllib.parse
import urllib.request

UA = "TAKParcels-probe/1.0"

# Logical field -> regexes tried against the lower-cased field name and alias, best first.
HINTS = collections.OrderedDict([
    ("id", [r"^(print_?key|sbl|apn|pin|parcel_?id|parcelid|parcel_?no|parcel_?num(ber)?|parcelnumb|"
            r"tax_?id|taxpin|prop_?id|gpin|pid|account|acct_?num|parcel)$",
            r"parcel.*(id|num|no)", r"(apn|pin|sbl)"]),
    ("zone", [r"^(swis|muni_?code|twp_?code|district_?code|county_?code)$"]),
    ("owner", [r"^(owner_?name|ownername|owner1?|own_?name|ownnme|own1|name1|ownername1|owner_?1)$",
               r"owner"]),
    ("siteAddress", [r"^(site_?addr(ess)?|situs(_?addr(ess)?)?|prop(erty)?_?addr(ess)?|parcel_?loc|parcel_?addr(ess)?|"
                     r"loc_?addr(ess)?|full_?addr(ess)?|location|address|siteaddress|physical_?addr(ess)?)$",
                     r"(situs|site).*addr", r"prop.*addr"]),
    ("mailAddress", [r"^(mail_?addr(ess)?(_?1)?|mailing_?addr(ess)?|street_?add|own(er)?_?addr(ess)?(_?1)?|"
                     r"mail_?add1|mailadd|mail_?street)$", r"mail.*addr"]),
    ("mailCity", [r"^(mail_?city(_?st(ate)?)?|city_?state|mailing_?city|own(er)?_?city|mail_?cty)$",
                  r"mail.*city"]),
    ("mailZip", [r"^(mail_?zip(code)?|mailing_?zip|own(er)?_?zip)$"]),
    ("acres", [r"^(acres|acreage|calc_?acres?|gis_?acres?|deed_?acres?|acre|tot_?acres|ac)$", r"acre"]),
    ("assessedValue", [r"^(total_?av|tot_?assess(ed)?|assess(ed)?_?val(ue)?|assd_?val|total_?assess(ment)?|"
                       r"assessed|av_?total|taxable_?val(ue)?)$", r"assess"]),
    ("marketValue", [r"^(full_?marke?t?|market_?val(ue)?|mkt_?val(ue)?|fmv|just_?val(ue)?|"
                     r"total_?val(ue)?|appraised_?val(ue)?|tot_?val)$", r"market", r"apprais"]),
    ("landUse", [r"^(prop_?class|land_?use|landuse|use_?code|usecode|luc|class|propclass|"
                 r"land_?use_?code|use_?desc|property_?class|dor_?uc)$", r"(land_?use|class)"]),
    ("school", [r"^(sch_?code|school(_?dist(rict)?)?|schooldist|sch_?dist|school_?code)$", r"school"]),
    ("municipality", [r"^(muni(cipality)?|town(ship)?|city|juris(diction)?|twp|muni_?name|"
                      r"town_?name|city_?name|swis)$", r"(muni|town|juris)"]),
])

STRINGY = {"esriFieldTypeString", "esriFieldTypeGUID", "esriFieldTypeGlobalID"}


def get(url, params=None):
    if params:
        url = url + ("&" if "?" in url else "?") + urllib.parse.urlencode(params)
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.loads(r.read().decode("utf-8"))


def search(q):
    d = get("https://www.arcgis.com/sharing/rest/search",
            {"q": f'{q} (type:"Feature Service" OR type:"Map Service")', "num": 25, "f": "json",
             "sortField": "numviews", "sortOrder": "desc"})
    for it in d.get("results", []):
        if it.get("access") != "public":
            continue
        print(f"- {it.get('title')}  [{it.get('type')}, owner {it.get('owner')}]")
        print(f"    {it.get('url')}")
    print("\nOpen a URL with this tool to list its layers, then probe the polygon layer.")


def list_children(url, d):
    base = url.rstrip("/")
    if "layers" in d:  # a service
        for l in d.get("layers", []):
            print(f"  {base}/{l['id']}   {l.get('name')}  ({l.get('geometryType', '?')})")
        return
    root = base[:base.index("/rest/services") + len("/rest/services")] if "/rest/services" in base else base
    for f in d.get("folders", []):
        print(f"  folder  {root}/{f}")
    for s in d.get("services", []):
        flag = "  <-- parcels?" if re.search(r"parcel|tax|cadast|property|assess|roll", s["name"], re.I) else ""
        print(f"  {root}/{s['name']}/{s['type']}{flag}")


def suggest(fields, samples):
    used, out = set(), collections.OrderedDict()
    for logical, pats in HINTS.items():
        best = None
        for pat in pats:
            for f in fields:
                n = f["name"]
                if n in used or f["type"] in ("esriFieldTypeGeometry", "esriFieldTypeOID"):
                    continue
                if f["name"].lower().startswith("shape"):
                    continue
                if re.search(pat, n.lower()) or re.search(pat, (f.get("alias") or "").lower()):
                    if samples.get(n, {}).get("filled", 0) > 0:
                        best = n
                        break
            if best:
                break
        if best:
            out[logical] = best
            used.add(best)
    return out


def probe(url, args):
    url = url.rstrip("/")
    d = get(url, {"f": "json"})
    if "error" in d:
        code = d["error"].get("code")
        sys.exit(f"NOT PUBLIC / error {code}: {d['error'].get('message')}. "
                 "The plugin only reads token-free layers; use the importer with a file export instead.")
    if "fields" not in d:
        print(f"{url} is a server/folder/service. Children:")
        list_children(url, d)
        return

    print(f"Layer: {d.get('name')}   geometry: {d.get('geometryType')}")
    if d.get("geometryType") != "esriGeometryPolygon":
        print("WARNING: not a polygon layer; parcels must be polygons.")
    caps = d.get("capabilities", "")
    adv = d.get("advancedQueryCapabilities") or {}
    print(f"maxRecordCount: {d.get('maxRecordCount')}   capabilities: {caps}   "
          f"pagination: {adv.get('supportsPagination')}   orderBy: {adv.get('supportsOrderBy')}")
    where = args.where or "1=1"
    cnt = get(url + "/query", {"where": where, "returnCountOnly": "true", "f": "json"})
    if "error" in cnt:
        sys.exit(f"Query refused: {cnt['error']}  -> not usable live; use the importer with an export.")
    print(f"features: {cnt.get('count'):,}" + (f" matching {where}" if args.where else "")
          + "  (public query OK, no token)")
    if not cnt.get("count"):
        sys.exit("No features match; check --where.")
    ext = d.get("extent") or {}
    sr = (ext.get("spatialReference") or {}).get("latestWkid") or (ext.get("spatialReference") or {}).get("wkid")
    print(f"native spatial reference: {sr} (plugin asks for WGS84, server reprojects)")

    s = get(url + "/query", {"where": where, "outFields": "*", "returnGeometry": "false",
                             "resultRecordCount": 200, "f": "json"})
    feats = s.get("features", [])
    samples = {}
    for f in d["fields"]:
        vals = [ft["attributes"].get(f["name"]) for ft in feats]
        filled = [v for v in vals if v not in (None, "", " ")]
        ex = []
        for v in filled:
            sv = str(v)[:40]
            if sv not in ex:
                ex.append(sv)
            if len(ex) == 3:
                break
        samples[f["name"]] = {"filled": len(filled), "ex": ex}
    print(f"\nFields (fill rate over {len(feats)} sample features):")
    for f in d["fields"]:
        sm = samples[f["name"]]
        t = f["type"].replace("esriFieldType", "")
        alias = f" \"{f['alias']}\"" if f.get("alias") and f["alias"] != f["name"] else ""
        print(f"  {f['name']:<24}{alias:<26} {t:<8} {100 * sm['filled'] // max(len(feats), 1):>3}%  "
              f"{' | '.join(sm['ex'])}")

    sug = suggest(d["fields"], samples)
    types = {f["name"]: f["type"] for f in d["fields"]}
    print("\nSuggested mapping (CHECK every line against the samples above):")
    for k, v in sug.items():
        print(f"  {k:<14} -> {v}")
    missing = [k for k in HINTS if k not in sug]
    if missing:
        print(f"  not found: {', '.join(missing)}")
    search_fields = [sug[k] for k in ("owner", "siteAddress", "mailAddress", "id")
                     if k in sug and types.get(sug[k]) in STRINGY]
    print(f"  searchFields   -> {search_fields}   (text fields only; numbers break UPPER())")

    if args.write:
        lid = args.id or re.sub(r"[^a-z0-9]+", "-", (args.name or d.get("name", "region")).lower()).strip("-")
        name = args.name or d.get("name", "Parcels")
        cfg = collections.OrderedDict([
            ("schema", 1), ("id", lid), ("name", name),
            ("shortName", name.split(",")[0]),
            ("subtitle", f"{name} property parcels"),
            ("source", collections.OrderedDict([
                ("type", "auto"),
                ("arcgis", collections.OrderedDict(
                    [("url", url)] + ([("where", args.where)] if args.where else [])
                    + [("maxRecords", min(2000, d.get("maxRecordCount") or 2000))])),
                ("sqlite", {"file": f"{lid}.sqlite"})])),
            ("fields", sug),
            ("labels", collections.OrderedDict([("id", "Parcel ID")])),
            ("municipalitySuffix", ""),
            ("searchFields", search_fields),
            ("extraFields", []),
            ("lookups", {}),
            ("enrichments", []),
        ])
        with open(args.write, "w", encoding="utf-8") as f:
            f.write(json.dumps(cfg, indent=2, ensure_ascii=False) + "\n")
        print(f"\nWrote draft {args.write}. Review the mapping, labels, lookups and enrichments "
              "(docs/REGION_CONFIG.md), then: python3 tools/new_region.py --check " + args.write)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("url", nargs="?", help="ArcGIS server, folder, service or layer URL")
    ap.add_argument("--search", help="search ArcGIS Online for public layers")
    ap.add_argument("--write", help="write a draft region config here")
    ap.add_argument("--id", help="region id for the draft (letters, digits, dashes)")
    ap.add_argument("--name", help='region display name, e.g. "Orange County, NY"')
    ap.add_argument("--where", help="filter for multi-county/statewide layers, e.g. \"COUNTY_NAME='Ulster'\"")
    a = ap.parse_args()
    if a.search:
        search(a.search)
    elif a.url:
        probe(a.url, a)
    else:
        ap.print_help()


if __name__ == "__main__":
    main()
