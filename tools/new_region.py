#!/usr/bin/env python3
"""
Check a region config, then generate a ready-to-build ATAK plugin project from this template.

  # validate (and test every URL and field name against the live layers)
  python3 tools/new_region.py --check regions/orange-ny.json
  # also check an offline file built by import_parcels.py
  python3 tools/new_region.py --check regions/orange-ny.json --data orange-ny.sqlite
  # generate ../OrangeParcels (plugin name = folder = APK name; letters and digits only)
  python3 tools/new_region.py regions/orange-ny.json --plugin-name OrangeParcels \
      --package org.orangecountyny.parcels --app-name "Orange Parcels" \
      --org "Orange County Emergency Services"
  # with source.sqlite.bundled, add --data orange-ny.sqlite to put the parcels inside the plugin

Python 3 standard library only.
"""

import argparse
import json
import os
import re
import shutil
import sqlite3
import sys
import urllib.parse
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TEMPLATE_PKG = "com.takparcels.plugin"
UA = "TAKParcels-check/1.0"
LOGICAL = ["id", "zone", "owner", "siteAddress", "mailAddress", "mailCity", "mailZip", "acres",
           "assessedValue", "marketValue", "landUse", "school", "municipality"]
LAYER_SCALE = (500, 50000)   # allowed layer.minScale, as in RegionConfig.java
DEFAULT_SCALE = 15000        # layer.minScale when not given, as in RegionConfig.java
# Files/dirs copied into a generated project (the tak.gov zip set plus tools/docs/regions).
COPY = [
    "app/build.gradle", "app/proguard-gradle.txt", "app/proguard-gradle-repackage.txt",
    "app/src/main/AndroidManifest.xml", "app/src/main/assets", "app/src/main/res",
    "app/src/main/java", "app/src/gov",
    "gradle", "gradlew", "gradlew.bat", "build.gradle", "gradle.properties", "settings.gradle",
    "template.local.properties", ".gitignore", "tools", "docs", "LICENSE", "NOTICE.md",
]

errors, warnings = [], []


def err(msg):
    errors.append(msg)
    print("  ERROR   " + msg)


def warn(msg):
    warnings.append(msg)
    print("  warning " + msg)


def sqlite_name(cfg):
    return (cfg["source"].get("sqlite") or {}).get("file") or cfg["id"] + ".sqlite"


def is_bundled(cfg):
    return (cfg["source"].get("sqlite") or {}).get("bundled") is True


def get(url, params=None):
    if params:
        url = url + ("&" if "?" in url else "?") + urllib.parse.urlencode(params)
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.loads(r.read().decode("utf-8"))


def as_list(v):
    return [] if v is None else (v if isinstance(v, list) else [v])


def placeholders(tpl):
    return re.findall(r"\{(@?[A-Za-z0-9_.:]+)\}", tpl or "")


def check_layer(url, needed, where=None, label="layer"):
    """Confirms a layer is public, polygon-or-not, and has every needed field. Returns field types."""
    try:
        info = get(url, {"f": "json"})
    except Exception as e:
        err(f"{label}: cannot reach {url}: {e}")
        return {}
    if "error" in info:
        err(f"{label}: {url} refused ({info['error'].get('code')}): token-protected or wrong URL")
        return {}
    types = {f["name"]: f["type"] for f in info.get("fields", [])}
    if not types:
        err(f"{label}: {url} is not a layer (no fields). Use the layer URL ending in /<number>.")
        return {}
    missing = [f for f in needed if f not in types]
    if missing:
        err(f"{label}: fields not in the layer: {', '.join(missing)} "
            f"(names are case-sensitive; available: {', '.join(types)})")
    try:
        c = get(url + "/query", {"where": where or "1=1", "returnCountOnly": "true", "f": "json"})
        if "error" in c:
            err(f"{label}: query refused: {c['error']}")
        else:
            print(f"  ok      {label}: {c.get('count'):,} features" + (f" where {where}" if where else ""))
            if where and not c.get("count"):
                err(f"{label}: the where filter matches nothing")
    except Exception as e:
        err(f"{label}: query failed: {e}")
    return types


def check(path, data=None, offline=False):
    print(f"Checking {path}")
    try:
        with open(path, encoding="utf-8") as f:
            cfg = json.load(f)
    except Exception as e:
        err(f"not valid JSON: {e}")
        return None
    for k in ("id", "name", "source", "fields"):
        if k not in cfg:
            err(f"missing \"{k}\"")
    if errors:
        return cfg
    if not re.fullmatch(r"[a-z0-9][a-z0-9-]*", cfg["id"]):
        err("id must be lower-case letters, digits and dashes (it tags shared parcels)")
    fields = cfg["fields"]
    for k in fields:
        if k not in LOGICAL:
            err(f"fields.{k} is not a known field (known: {', '.join(LOGICAL)})")
    if not as_list(fields.get("id")):
        err("fields.id is required (the parcel number)")
    for k in ("owner", "siteAddress"):
        if not fields.get(k):
            warn(f"fields.{k} not mapped; cards and search will be thinner")
    src = cfg["source"]
    stype = src.get("type", "arcgis" if src.get("arcgis") else "sqlite")
    if stype not in ("arcgis", "sqlite", "auto"):
        err('source.type must be "arcgis", "sqlite" or "auto"')
    ag = src.get("arcgis") or {}
    if stype in ("arcgis", "auto") and not ag.get("url"):
        if stype == "arcgis":
            err("source.arcgis.url is required for type arcgis")
        else:
            warn("auto with no arcgis.url means offline-only; type \"sqlite\" says so more clearly")
    sq = src.get("sqlite") or {}
    if "bundled" in sq and type(sq["bundled"]) is not bool:
        err("source.sqlite.bundled must be true or false")
    if is_bundled(cfg):
        if stype == "arcgis":
            err('source.sqlite.bundled needs source.type "sqlite"')
        elif stype == "auto" and ag.get("url"):
            warn("bundled data is always used, so the live layer is only a fallback if the device "
                 "cannot unpack it; type \"sqlite\" never goes online for parcels")
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*\.sqlite", sqlite_name(cfg)):
            err("source.sqlite.file must be a plain name ending in .sqlite when bundled")
    disc = ag.get("discovery")
    if disc:
        try:
            pat = re.compile(disc.get("servicePattern", ""))
            if pat.groups < 1:
                err("discovery.servicePattern needs one (\\d+) capture group")
        except re.error as e:
            err(f"discovery.servicePattern is not a valid regex: {e}")
        if "/rest/services" not in disc.get("folderUrl", ""):
            err("discovery.folderUrl must be an ArcGIS REST folder URL (…/rest/services/<folder>)")

    layer = cfg.get("layer", {})
    if not isinstance(layer, dict):
        err('layer must be an object, e.g. {"minScale": 15000}')
        layer = {}
    for k in layer:
        if k != "minScale":
            warn(f"layer.{k} is not used (known: minScale)")
    scale = layer.get("minScale", DEFAULT_SCALE)
    if type(scale) is not int or not LAYER_SCALE[0] <= scale <= LAYER_SCALE[1]:
        err("layer.minScale must be a whole number from {} to {} (15000 means 1:15,000)".format(*LAYER_SCALE))

    needed = set()
    for k in LOGICAL:
        needed.update(as_list(fields.get(k)))
    search = cfg.get("searchFields") or []
    needed.update(search)
    for x in cfg.get("extraFields") or []:
        if not x.get("field"):
            err("extraFields entries need a \"field\"")
        needed.update(v for v in (x.get("field"), x.get("fallback")) if v)
    for p in placeholders(cfg.get("recordUrl")):
        if p.startswith("@"):
            if p[1:] not in LOGICAL:
                err(f"recordUrl: {{{p}}} is not a logical field")
        else:
            needed.add(p)
    if cfg.get("recordUrl") and not cfg["recordUrl"].startswith("https://"):
        err("recordUrl must be https (the plugin opens it in a browser)")
    for e in cfg.get("enrichments") or []:
        for p in placeholders(e.get("where")) + [x for r in e.get("prefer") or [] for x in placeholders(r.get("equals"))]:
            if p.startswith("@"):
                if p[1:] not in LOGICAL:
                    err(f"enrichment '{e.get('title')}': {{{p}}} is not a logical field")
            else:
                needed.add(p)
    for table, t in (cfg.get("lookups") or {}).items():
        if table not in ("municipality", "landUse"):
            warn(f"lookups.{table} is not used (known tables: municipality, landUse)")
        if not isinstance(t, dict):
            err(f"lookups.{table} must be an object of code -> label")

    if offline:
        print("  (skipping live URL checks)")
    elif ag.get("url"):
        types = check_layer(ag["url"].rstrip("/"), sorted(needed), ag.get("where"), "parcel layer")
        for f in search:
            if types and types.get(f) not in (None, "esriFieldTypeString"):
                err(f"searchFields: {f} is {types.get(f)}; only text fields can be searched")
        for e in cfg.get("enrichments") or []:
            ef = [x for x in [f.get("field") for f in e.get("fields", [])]
                  + [f.get("fallback") for f in e.get("fields", [])]
                  + [r.get("field") for r in e.get("prefer") or []] if x]
            check_layer(e.get("url", "").rstrip("/"), ef, None, f"enrichment '{e.get('title')}'")

    if data:
        try:
            db = sqlite3.connect(f"file:{data}?mode=ro", uri=True)
            meta = dict(db.execute("SELECT key, value FROM meta"))
            n = db.execute("SELECT COUNT(*) FROM parcels").fetchone()[0]
            if meta.get("schema") != "1":
                err(f"{data}: schema {meta.get('schema')} (plugin reads 1)")
            sample = db.execute("SELECT attrs FROM parcels LIMIT 500").fetchall()
            have = set()
            for (a,) in sample:
                have.update(json.loads(a).keys())
            miss = sorted(f for f in needed if f not in have)
            if miss:
                warn(f"{data}: no values for {', '.join(miss)} in the first 500 rows")
            nopid = db.execute("SELECT COUNT(*) FROM parcels WHERE pid IS NULL").fetchone()[0]
            if nopid:
                warn(f"{data}: {nopid:,} parcels have no id (they show, but cannot be shared)")
            print(f"  ok      offline file: {n:,} parcels, imported {meta.get('imported_at')}")
            if meta.get("region") and meta["region"] != cfg.get("id"):
                warn(f"{data} was built for region {meta['region']}, not {cfg.get('id')}")
            want = sqlite_name(cfg)
            if os.path.basename(data) != want and not is_bundled(cfg):
                warn(f"the plugin looks for atak/tools/parcels/{want}; rename the file or set source.sqlite.file")
        except Exception as e:
            err(f"{data}: not a parcel file from import_parcels.py ({e})")
    return cfg


# ---------------------------------------------------------------------------------------------

def xml_escape(s):
    return (s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("'", "\\'").replace('"', '\\"'))


def sub(path, old, new, count=1):
    with open(path, encoding="utf-8") as f:
        s = f.read()
    if old not in s:
        sys.exit(f"template drift: '{old[:60]}' not found in {path}")
    s = s.replace(old, new) if count == 0 else s.replace(old, new, count)
    with open(path, "w", encoding="utf-8") as f:
        f.write(s)


def generate(cfg_path, cfg, a):
    name = a.plugin_name
    if not re.fullmatch(r"[A-Za-z][A-Za-z0-9]*", name):
        sys.exit("--plugin-name must be letters and digits only (it becomes the folder, the APK name "
                 "and a ProGuard package; a dash breaks only the tak.gov release build)")
    pkg = a.package
    if not re.fullmatch(r"[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+", pkg):
        sys.exit("--package must look like org.example.parcels (lower case, dotted, 2+ parts)")
    out = os.path.abspath(a.out or os.path.join(os.path.dirname(ROOT), name))
    if is_bundled(cfg) and not a.data:
        sys.exit("source.sqlite.bundled is true: pass --data <file from import_parcels.py> to bundle")
    if os.path.exists(out):
        sys.exit(f"{out} already exists; pick another --out or remove it")
    app_name = a.app_name or f"{cfg.get('shortName', name)} Parcels"
    version = a.version
    if not re.fullmatch(r"\d+(\.\d+){0,2}", version):
        sys.exit("--version must be like 1.0 or 1.2.3")

    os.makedirs(out)
    for rel in COPY:
        s = os.path.join(ROOT, rel)
        d = os.path.join(out, rel)
        if not os.path.exists(s):
            continue
        if os.path.isdir(s):
            shutil.copytree(s, d, ignore=shutil.ignore_patterns(
                ".DS_Store", "__pycache__", "build", "*.sqlite", "*.sqlite.tmp"))
        else:
            os.makedirs(os.path.dirname(d), exist_ok=True)
            shutil.copy2(s, d)
    os.makedirs(os.path.join(out, "regions"))
    shutil.copy2(cfg_path, os.path.join(out, "regions", os.path.basename(cfg_path)))
    shutil.copy2(cfg_path, os.path.join(out, "app/src/main/assets/region.json"))
    if is_bundled(cfg):
        os.makedirs(os.path.join(out, "app/src/main/assets/parcels"), exist_ok=True)
        shutil.copyfile(a.data, os.path.join(out, "app/src/main/assets/parcels", sqlite_name(cfg)))

    # Java package
    jroot = os.path.join(out, "app/src/main/java")
    old_dir = os.path.join(jroot, *TEMPLATE_PKG.split("."))
    new_dir = os.path.join(jroot, *pkg.split("."))
    tmp = os.path.join(out, ".pkgtmp")
    shutil.move(old_dir, tmp)
    shutil.rmtree(os.path.join(jroot, TEMPLATE_PKG.split(".")[0]))
    os.makedirs(os.path.dirname(new_dir), exist_ok=True)
    shutil.move(tmp, new_dir)
    for dp, _, files in os.walk(new_dir):
        for fn in files:
            if fn.endswith(".java"):
                p = os.path.join(dp, fn)
                with open(p, encoding="utf-8") as f:
                    s = f.read()
                s = s.replace(TEMPLATE_PKG, pkg)
                with open(p, "w", encoding="utf-8") as f:
                    f.write(s)

    sub(os.path.join(out, "app/build.gradle"), f"namespace '{TEMPLATE_PKG}'", f"namespace '{pkg}'")
    sub(os.path.join(out, "app/build.gradle"), 'ext.PLUGIN_VERSION = "1.0"', f'ext.PLUGIN_VERSION = "{version}"')
    sub(os.path.join(out, "app/src/main/assets/plugin.xml"), TEMPLATE_PKG, pkg)
    sub(os.path.join(out, "app/proguard-gradle.txt"), f"-keep class {TEMPLATE_PKG}.** {{ *; }}",
        f"-keep class {pkg}.** {{ *; }}")
    with open(os.path.join(out, "app/proguard-gradle-repackage.txt"), "w") as f:
        f.write(f"-repackageclasses atakplugin.{name}\n")
    sub(os.path.join(out, "settings.gradle"), "rootProject.name = 'TAKParcels'", f"rootProject.name = '{name}'")

    desc = f"Displays {cfg['name']} property parcels (boundary lines and owner/tax details) on the ATAK map"
    strings = os.path.join(out, "app/src/main/res/values/strings.xml")
    with open(strings, encoding="utf-8") as f:
        s = f.read()
    s = re.sub(r'<string name="app_name">[^<]*</string>', f'<string name="app_name">{xml_escape(app_name)}</string>', s)
    s = re.sub(r'<string name="app_desc">[^<]*</string>', f'<string name="app_desc">{xml_escape(desc)}</string>', s)
    with open(strings, "w", encoding="utf-8") as f:
        f.write(s)
    gov = os.path.join(out, "app/src/gov/res/values/strings.xml")
    with open(gov, encoding="utf-8") as f:
        s = f.read()
    s = re.sub(r'<string name="app_desc">[^\\<]*', f'<string name="app_desc">{xml_escape(desc)}', s)
    with open(gov, "w", encoding="utf-8") as f:
        f.write(s)

    # README in tak.gov's expected layout
    with open(os.path.join(ROOT, "docs/PLUGIN_README.template.md"), encoding="utf-8") as f:
        readme = f.read()
    src = cfg["source"]
    ag = src.get("arcgis") or {}
    stype = src.get("type", "arcgis" if ag else "sqlite")
    if stype == "sqlite":
        ag = {}   # never contacted
    hosts = sorted({urllib.parse.urlparse(u).netloc for u in
                    [ag.get("url"), (ag.get("discovery") or {}).get("folderUrl"), cfg.get("recordUrl")]
                    + [e.get("url") for e in cfg.get("enrichments") or []] if u})
    data_line = {
        "arcgis": f"Parcels are read live from the public ArcGIS layer {ag.get('url')}.",
        "sqlite": "Parcels are read from an offline file on the device (see Developer Notes).",
        "auto": "Parcels are read from the offline file when it is on the device, otherwise live "
                f"from the public ArcGIS layer {ag.get('url')}.",
    }.get(stype, "")
    offline = (f"Copy it to\n  atak/tools/parcels/{sqlite_name(cfg)} on the device.")
    if is_bundled(cfg):
        data_line = ("Parcels are read from a database inside the plugin, which is copied to ATAK's "
                     "private storage\non first start. No network is needed for parcels.")
        offline = ("It is bundled as\n  app/src/main/assets/parcels/" + sqlite_name(cfg)
                   + " (not in git). To refresh it, replace that\n  file, raise PLUGIN_VERSION and rebuild.")
    readme = (readme.replace("{{APP_NAME}}", app_name).replace("{{REGION}}", cfg["name"])
              .replace("{{MIN_SCALE}}", f"{(cfg.get('layer') or {}).get('minScale', DEFAULT_SCALE):,}")
              .replace("{{DATA_SOURCE}}", data_line)
              .replace("{{PORTS}}", ("Outbound HTTPS (443) to " + ", ".join(hosts) + ".")
                       if hosts else "None; all data is on the device.")
              .replace("{{ORG}}", a.org or "<your organization>")
              .replace("{{PACKAGE}}", pkg).replace("{{PLUGIN}}", name)
              .replace("{{SQLITE}}", sqlite_name(cfg)).replace("{{OFFLINE_USE}}", offline)
              .replace("{{CONFIG}}", os.path.basename(cfg_path)))
    with open(os.path.join(out, "README.md"), "w", encoding="utf-8") as f:
        f.write(readme)

    leftovers = []
    for dp, _, files in os.walk(os.path.join(out, "app")):
        for fn in files:
            if fn.endswith((".java", ".xml", ".gradle", ".txt")):
                with open(os.path.join(dp, fn), encoding="utf-8", errors="ignore") as f:
                    if TEMPLATE_PKG in f.read():
                        leftovers.append(os.path.relpath(os.path.join(dp, fn), out))
    if leftovers:
        sys.exit("template package left in: " + ", ".join(leftovers))
    print(f"\nGenerated {out}")
    print(f"  plugin {name}  package {pkg}  app name \"{app_name}\"  version {version}")
    if is_bundled(cfg):
        print(f"  bundled {sqlite_name(cfg)}, {os.path.getsize(a.data) / 1e6:.1f} MB")
    print("Next: copy template.local.properties to local.properties and fill it in, then build "
          "(docs/BUILD_AND_RELEASE.md).")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("config")
    ap.add_argument("--check", action="store_true", help="only validate the config")
    ap.add_argument("--offline", action="store_true", help="skip live URL checks")
    ap.add_argument("--data", help="offline .sqlite built by import_parcels.py: checked, and put in "
                    "the plugin when source.sqlite.bundled is true")
    ap.add_argument("--plugin-name", help="letters+digits; folder, APK and ProGuard name, e.g. OrangeParcels")
    ap.add_argument("--package", help="Java package, e.g. org.orangecountyny.parcels")
    ap.add_argument("--app-name", help='name shown in ATAK, e.g. "Orange Parcels"')
    ap.add_argument("--org", help="point of contact for the README")
    ap.add_argument("--version", default="1.0", help="PLUGIN_VERSION (default 1.0)")
    ap.add_argument("--out", help="output folder (default: ../<plugin-name>)")
    a = ap.parse_args()

    cfg = check(a.config, a.data, a.offline)
    print(f"\n{len(errors)} error(s), {len(warnings)} warning(s)")
    if errors:
        sys.exit(1)
    if a.check:
        return
    if not a.plugin_name or not a.package:
        ap.error("--plugin-name and --package are required to generate a project (or pass --check)")
    generate(a.config, cfg, a)


if __name__ == "__main__":
    main()
