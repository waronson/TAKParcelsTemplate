#!/usr/bin/env python3
"""
Build an offline parcels plugin for one Texas county, from the state's parcel data to the APK.

  python tools/build_texas_county.py 48453 --source travis.zip     # Travis County (453 works too)
  python tools/build_texas_county.py 48453 --source travis.zip --replace --plugin-version 1.1
  python tools/build_texas_county.py 48453 --reuse-data --replace  # build again from the last data

The county code is the county's FIPS code. --source is the county's land parcels download from
TxGIO (https://geographic.texas.gov/stratmap/land-parcels.html): the .zip as it is, a folder, a
.shp or a .gdb. Geodatabases, and shapefiles in unusual coordinate systems, need GDAL. Without
--source the parcels come from the state's ArcGIS service, which works only while that service
allows data queries.

Steps:
  1. find the ATAK SDK, Android SDK and JDK (before reading anything)
  2. check the source: the file, or the service (source.arcgis.url in regions/texas.json)
  3. write a config for the county
  4. turn the county's parcels into an offline database
  5. generate the plugin project (../<County>Parcels) with the database inside
  6. build the APK, and check that the database in it is complete

The database and county config are kept in build/texas/<code>/. The APK holds owner names and
addresses. A locally built APK loads only in the ATAK SDK's developer ATAK; for official ATAK
submit the project to tak.gov (tools/make_takgov_zip.sh).

Python 3 standard library only.
"""

import argparse
import glob
import hashlib
import json
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import time
import urllib.parse
import urllib.request
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BASE_CONFIG = os.path.join(ROOT, "regions", "texas.json")
UA = "TAKParcels-build/1.0"
COMPILE_SDK = "android-36"      # compileSdk in app/build.gradle
BUILD_TOOLS = "35.0.0"          # what the Android Gradle plugin asks for by default
JDK_RANGE = (17, 24)            # what the Gradle wrapper version runs on
KB_PER_PARCEL = 1.0             # rough, only for the warning before a long download


def die(msg):
    sys.exit("\nERROR: " + msg)


def step(n, msg):
    print(f"\n[{n}/6] {msg}", flush=True)


def slashes(path):
    return os.path.abspath(path).replace("\\", "/")


# ---- arguments ------------------------------------------------------------------------------

def county_code(text):
    """'453' or '48453' -> '48453'. Texas county codes are the odd numbers 001 to 507."""
    m = re.fullmatch(r"(?:48)?(\d{3})", text.strip())
    if not m or int(m.group(1)) % 2 == 0 or int(m.group(1)) > 507:
        raise argparse.ArgumentTypeError(
            f"'{text}' is not a Texas county FIPS code (48001 to 48507, odd numbers; e.g. 48453 for Travis)")
    return "48" + m.group(1)


def matching(pattern, what):
    def parse(text):
        if not re.fullmatch(pattern, text):
            raise argparse.ArgumentTypeError(what)
        return text
    return parse


def parse_args():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("county", type=county_code, help="county FIPS code, e.g. 48453 or 453")
    g = ap.add_argument_group("plugin")
    g.add_argument("--plugin-version", default="1.0", type=matching(r"\d+(\.\d+){0,2}", "must be like 1.0 or 1.2.3"),
                   help="raise it for every release; MDMs install only a higher one (default 1.0)")
    g.add_argument("--plugin-name", type=matching(r"[A-Za-z][A-Za-z0-9]*", "letters and digits only"),
                   help="folder and APK name (default <County>Parcels)")
    g.add_argument("--package", type=matching(r"[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+", "must look like org.example.parcels"),
                   help="Java package; keep it the same for every release (default com.takparcels.tx<code>)")
    g.add_argument("--county-name", help="use this name instead of the service's, e.g. \"DeWitt\"")
    g.add_argument("--org", help="point of contact for the plugin's README")
    g = ap.add_argument_group("build")
    g.add_argument("--variant", choices=("release", "debug"), default="release")
    g.add_argument("--out", help="project folder (default ../<plugin name>)")
    g.add_argument("--replace", action="store_true", help="replace the project an earlier run generated")
    g.add_argument("--atak-sdk", help="ATAK-CIV-x.y.z-SDK folder (default: sdk.path in local.properties, "
                   "or one next to this repo)")
    g.add_argument("--atak", type=matching(r"\d+\.\d+\.\d+", "must be like 5.9.0"),
                   help="ATAK version to build for (default: from the SDK folder's name)")
    g.add_argument("--android-sdk", help="Android SDK folder")
    g.add_argument("--java-home", help=f"JDK {JDK_RANGE[0]} to {JDK_RANGE[1]}")
    g = ap.add_argument_group("data")
    one = g.add_mutually_exclusive_group()
    one.add_argument("--source", metavar="FILE", help="the county's parcels: .zip, folder, .shp, .gdb, "
                     ".geojson...; the service is not contacted")
    one.add_argument("--reuse-data", action="store_true",
                     help="use the database from the last run; the service is not contacted")
    g.add_argument("--max-mb", type=float, default=200, help="stop if the database is bigger (default 200)")
    g.add_argument("--service-url", help="another layer with the same fields (for testing)")
    return ap.parse_args()


# ---- step 1: build tools --------------------------------------------------------------------

def read_properties(path):
    props = {}
    if os.path.isfile(path):
        with open(path, encoding="utf-8") as f:
            for line in f:
                k, sep, v = line.strip().partition("=")
                if sep and not k.startswith("#") and not v.startswith("<"):
                    props[k.strip()] = v.strip().replace("\\:", ":").replace("\\\\", "/")
    return props


def find_atak_sdk(given, props):
    need = ("main.jar", "android_keystore", "atak-gradle-takdev.jar")

    def missing(d):
        return [n for n in need if not os.path.isfile(os.path.join(d, n))]
    chosen = given or props.get("sdk.path")
    if chosen:
        if missing(chosen):
            die(f"{chosen} is not an ATAK SDK folder: no {', '.join(missing(chosen))}")
        return os.path.abspath(chosen)
    beside = os.path.join(os.path.dirname(ROOT), "ATAK-CIV-*")
    found = [d for d in glob.glob(beside) + glob.glob(os.path.join(beside, "ATAK-CIV-*"))
             if os.path.isdir(d) and not missing(d)]
    if len(found) != 1:
        die("pass --atak-sdk <ATAK-CIV-x.y.z-SDK folder>; "
            + ("more than one found: " + ", ".join(found) if found else "none found next to this repo"))
    return os.path.abspath(found[0])


def find_android_sdk(given, props):
    env = os.environ
    tried = [given] if given else [
        props.get("sdk.dir"), env.get("ANDROID_HOME"), env.get("ANDROID_SDK_ROOT"),
        os.path.join(env.get("LOCALAPPDATA", ""), "Android", "Sdk"),
        os.path.expanduser("~/Library/Android/sdk"), os.path.expanduser("~/Android/Sdk")]
    sdk = next((d for d in tried if d and os.path.isdir(os.path.join(d, "platforms"))), None)
    if not sdk:
        die("Android SDK not found; pass --android-sdk <folder>")
    if not os.path.isdir(os.path.join(sdk, "platforms", COMPILE_SDK)):
        die(f"{sdk} has no platforms/{COMPILE_SDK}. Install it in Android Studio's SDK Manager.")
    have = [d for d in os.listdir(os.path.join(sdk, "build-tools"))
            if re.fullmatch(r"\d+\.\d+\.\d+", d)] if os.path.isdir(os.path.join(sdk, "build-tools")) else []

    def key(v):
        return [int(x) for x in v.split(".")]
    newer = sorted((v for v in have if key(v) >= key(BUILD_TOOLS)), key=key)
    if not newer:
        die(f"{sdk} has no build-tools {BUILD_TOOLS} or newer. Install them in Android Studio's SDK Manager.")
    return os.path.abspath(sdk), newer[0]


def java_version(home):
    exe = os.path.join(home, "bin", "java.exe" if os.name == "nt" else "java")
    if not (os.path.isfile(exe) and glob.glob(os.path.join(home, "bin", "javac*"))):
        return 0
    try:
        r = subprocess.run([exe, "-version"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=30)
    except (OSError, subprocess.TimeoutExpired):
        return 0
    m = re.search(r'version "(\d+)', r.stdout.decode("utf-8", "replace"))
    return int(m.group(1)) if m else 0


def find_java(given):
    def ok(home):
        return JDK_RANGE[0] <= java_version(home) <= JDK_RANGE[1]
    if given:
        if not ok(given):
            die(f"--java-home {given} is not a JDK {JDK_RANGE[0]} to {JDK_RANGE[1]}")
        return given
    first = [os.environ.get("JAVA_HOME")]
    if shutil.which("java"):
        first.append(os.path.dirname(os.path.dirname(os.path.realpath(shutil.which("java")))))
    for home in first:
        if home and ok(home):
            return home
    pf = os.environ.get("ProgramFiles", "C:/Program Files")
    places = [pf + p for p in ("/Android/Android Studio/jbr", "/Android/openjdk/*", "/Android/jdk/*",
                               "/Microsoft/jdk-*", "/Eclipse Adoptium/jdk-*", "/Java/jdk*")] + [
        "/Applications/Android Studio.app/Contents/jbr/Contents/Home",
        "/Library/Java/JavaVirtualMachines/*/Contents/Home", "/usr/lib/jvm/*",
        "/opt/android-studio/jbr"]
    good = [(java_version(h), h) for p in places for h in glob.glob(p) if ok(h)]
    if not good:
        die(f"no JDK {JDK_RANGE[0]} to {JDK_RANGE[1]} found; set JAVA_HOME or pass --java-home <folder>")
    return max(good)[1]


# ---- steps 2-4: the parcels ------------------------------------------------------------------

def ask(url, params, tries=4):
    full = url + "?" + urllib.parse.urlencode(params)
    for attempt in range(tries):
        try:
            req = urllib.request.Request(full, headers={"User-Agent": UA})
            with urllib.request.urlopen(req, timeout=90) as r:
                data = json.loads(r.read().decode("utf-8"))
            if "error" in data:
                raise RuntimeError(data["error"])
            return data
        except Exception as e:
            if attempt == tries - 1:
                die(f"the parcel service did not answer: {e}\n  {full}")
            time.sleep(2 * (attempt + 1))


def check_queries_allowed(url):
    """ArcGIS map services answer /query only with the Data capability; "Query" means identify."""
    caps = ask(url, {"f": "json"}).get("capabilities")
    need = "Data" if re.search(r"/MapServer/\d+$", url) else "Query"
    if caps is not None and need not in [c.strip() for c in caps.split(",")]:
        die(f"this service does not allow data queries (it offers \"{caps}\", without \"{need}\"), so parcels "
            f"cannot be downloaded from it:\n  {url}\nDownload the county from "
            "https://geographic.texas.gov/stratmap/land-parcels.html and pass the file with --source.")


def check_file_data(path, source, code):
    """Stops unless the parcels read from a file are this county's. Returns the county's name, if given."""
    db = sqlite3.connect(path)
    try:
        ids = db.execute("SELECT COUNT(pid) FROM parcels").fetchone()[0]
        zones = dict(db.execute("SELECT zone, COUNT(*) FROM parcels GROUP BY zone"))
        names = {json.loads(a).get("county") for (a,) in db.execute("SELECT attrs FROM parcels")}
    finally:
        db.close()
    if not ids:
        die(f"no parcel in {source} has an id, so its fields are not the ones in regions/texas.json. List them with:\n"
            f"  python tools/import_parcels.py --inspect \"{source}\"")
    other = [f"{z} ({n:,})" for z, n in sorted(zones.items(), key=lambda x: -x[1]) if z and z != code]
    if other:
        die(f"{source} has parcels of other counties than {code}: {', '.join(other[:5])}"
            + (f" and {len(other) - 5} more" if len(other) > 5 else ""))
    if code not in zones:
        print(f"  warning: the file has no county codes, so check yourself that it is county {code}")
    names = sorted({tidy_county(str(n)) for n in names if n and str(n).strip()})
    return names[0] if len(names) == 1 else None


def tidy_county(name):
    name = re.sub(r"\s+county$", "", name.strip(), flags=re.I)
    if name.isupper() or name.islower():
        name = re.sub(r"\bMc([a-z])", lambda m: "Mc" + m.group(1).upper(), name.title())
    return name


def county_name(url, where):
    d = ask(url + "/query", {"where": where, "outFields": "county", "returnDistinctValues": "true",
                             "returnGeometry": "false", "f": "json"})
    names = [(f.get("attributes") or {}).get("county") for f in d.get("features", [])]
    names = sorted({tidy_county(n) for n in names if n and n.strip()})
    if len(names) > 1:
        die(f"the service gives this county more than one name ({', '.join(names)}); pass --county-name")
    if not names:
        die("the service has no name for this county; pass --county-name")
    return names[0]


def county_config(base, code, name, url, where):
    cfg = json.loads(json.dumps(base))
    cfg.update(id=f"tx-{code}", name=f"{name} County, TX", shortName=f"{name} County",
               subtitle=f"{name} County TX property parcels")
    cfg["source"]["type"] = "sqlite"
    cfg["source"]["arcgis"].update(url=url, where=where)
    cfg["source"]["sqlite"] = {"file": f"tx-{code}.sqlite", "bundled": True}
    return cfg


def run_tool(script, *args, fail):
    r = subprocess.run([sys.executable, os.path.join(ROOT, "tools", script), *args])
    if r.returncode:
        die(fail)


def parcel_count(path):
    db = sqlite3.connect(path)
    try:
        return db.execute("SELECT COUNT(*) FROM parcels").fetchone()[0]
    finally:
        db.close()


# ---- step 5: the project --------------------------------------------------------------------

def check_project(out, region_id, replace, version):
    """Stops before the download if the project folder can't be used."""
    if not os.path.exists(out):
        return
    if not replace:
        die(f"{out} already exists. Pass --replace to generate it again (with a higher "
            "--plugin-version if that one was released), or --out for another folder.")
    try:
        with open(os.path.join(out, "app/src/main/assets/region.json"), encoding="utf-8") as f:
            found = json.load(f).get("id")
        with open(os.path.join(out, "app/build.gradle"), encoding="utf-8") as f:
            old = re.search(r'ext\.PLUGIN_VERSION = "([\d.]+)"', f.read()).group(1)
    except (OSError, ValueError, AttributeError):
        found = old = None
    if found != region_id:
        die(f"{out} is not the project for {region_id}, so it was not replaced")
    if os.path.exists(os.path.join(out, ".git")):
        die(f"{out} is a git repository, so it was not replaced. Pass --out for another folder.")

    def key(v):
        return ([int(x) for x in v.split(".")] + [0, 0])[:3]
    if key(version) <= key(old):
        print(f"  warning: the project being replaced is version {old} and this one is {version}. "
              "MDMs install only a higher version.")


def set_up_build(out, atak_sdk, android_sdk):
    os.makedirs(os.path.join(out, "app", "libs"), exist_ok=True)
    os.makedirs(os.path.join(out, "app", "build"), exist_ok=True)
    shutil.copyfile(os.path.join(atak_sdk, "main.jar"), os.path.join(out, "app", "libs", "main.jar"))
    shutil.copyfile(os.path.join(atak_sdk, "android_keystore"), os.path.join(out, "app", "build", "android_keystore"))
    with open(os.path.join(out, "local.properties"), "w", encoding="utf-8") as f:
        f.write(f"sdk.dir={slashes(android_sdk)}\n"
                f"takdev.plugin={slashes(os.path.join(atak_sdk, 'atak-gradle-takdev.jar'))}\n"
                f"sdk.path={slashes(atak_sdk)}\n")


# ---- step 6: the APK ------------------------------------------------------------------------

def gradle(out, work, java, build_tools, atak, variant):
    cmd = [os.path.join(out, "gradlew.bat")] if os.name == "nt" else ["sh", os.path.join(out, "gradlew")]
    # Never let Gradle install Android SDK parts by itself.
    cmd += ["--no-daemon", "--console=plain", "-Pandroid.builder.sdkDownload=false"]
    if atak:
        cmd.append("-Patak=" + atak)
    if build_tools != BUILD_TOOLS:
        init = os.path.join(work, "build-tools.gradle")
        with open(init, "w", encoding="utf-8") as f:
            f.write("allprojects { plugins.withId('com.android.application') "
                    f"{{ android.buildToolsVersion = '{build_tools}' }} }}\n")
        cmd += ["-I", init]
    cmd.append(f"assembleCiv{variant.capitalize()}")
    if subprocess.run(cmd, cwd=out, env=dict(os.environ, JAVA_HOME=os.path.abspath(java))).returncode:
        die("the Gradle build failed (above). The data is kept: after fixing the cause, run again "
            "with --reuse-data --replace.")


def sha256(stream):
    h = hashlib.sha256()
    for block in iter(lambda: stream.read(1 << 20), b""):
        h.update(block)
    return h.hexdigest()


def check_apk(folder, data):
    """The APK's path and version code, once the database inside it matches the downloaded one."""
    with open(os.path.join(folder, "output-metadata.json"), encoding="utf-8") as f:
        element = json.load(f)["elements"][0]
    apk = os.path.join(folder, element["outputFile"])
    entry = "assets/parcels/" + os.path.basename(data)
    with zipfile.ZipFile(apk) as z:
        if entry not in z.namelist():
            die(f"{apk} was built without {entry}")
        with z.open(entry) as packed, open(data, "rb") as original:
            if sha256(packed) != sha256(original):
                die(f"the database inside {apk} differs from {data}")
    return apk, element.get("versionCode")


def main():
    a = parse_args()
    if not os.path.isfile(BASE_CONFIG):
        die("regions/texas.json is missing. Run this from the template repo, not a generated project.")
    with open(BASE_CONFIG, encoding="utf-8") as f:
        base = json.load(f)

    step(1, "Finding the build tools")
    props = read_properties(os.path.join(ROOT, "local.properties"))
    atak_sdk = find_atak_sdk(a.atak_sdk, props)
    android_sdk, build_tools = find_android_sdk(a.android_sdk, props)
    java = find_java(a.java_home)
    m = re.search(r"(\d+\.\d+\.\d+)", os.path.basename(atak_sdk))
    atak = a.atak or (m.group(1) if m else None)
    print(f"  ATAK SDK     {atak_sdk}\n  ATAK version {atak or 'default in app/build.gradle'}\n"
          f"  Android SDK  {android_sdk} (build-tools {build_tools})\n  JDK          {java}")

    code = a.county
    where = f"fips='{code}'"
    url = (a.service_url or base["source"]["arcgis"]["url"]).rstrip("/")
    work = os.path.join(ROOT, "build", "texas", code)
    cfg_path = os.path.join(work, f"tx-{code}.json")
    data = os.path.join(work, f"tx-{code}.sqlite")

    def project_folder(name):
        plugin = a.plugin_name or "".join(re.findall(r"[A-Za-z0-9]+", name)) + "Parcels"
        out = os.path.abspath(a.out or os.path.join(os.path.dirname(ROOT), plugin))
        check_project(out, f"tx-{code}", a.replace, a.plugin_version)
        return plugin, out

    name, expected = a.county_name, None
    if a.reuse_data:
        step(2, f"Using the database from the last run for {code}")
        if not (os.path.isfile(data) and os.path.isfile(cfg_path)):
            die(f"there is no finished database in {work}. Run without --reuse-data.")
        with open(cfg_path, encoding="utf-8") as f:
            last = json.load(f)
        name = name or last["shortName"][:-len(" County")]
        url = a.service_url or last["source"]["arcgis"]["url"]
    elif a.source:
        step(2, f"Using {a.source}")
        if not os.path.exists(a.source):
            die(f"{a.source} does not exist")
    else:
        step(2, f"Asking the service about county {code}")
        check_queries_allowed(url)
        expected = ask(url + "/query", {"where": where, "returnCountOnly": "true", "f": "json"}).get("count")
        if not expected:
            die(f"the service has no parcels for county {code}")
        name = name or county_name(url, where)
        print(f"  {name} County: {expected:,} parcels")
        if expected * KB_PER_PARCEL / 1000 > a.max_mb:
            print(f"  warning: that may come to more than {a.max_mb:g} MB (a rough guess). The build stops "
                  "after the download if it does.")
    if name:
        plugin, out = project_folder(name)

    step(3, "Writing the county's config")
    os.makedirs(work, exist_ok=True)

    # New files get temporary names until they are complete, so --reuse-data never mixes runs.
    def write_config(path, county):
        with open(path, "w", encoding="utf-8") as f:
            json.dump(county_config(base, code, county, url, where), f, indent=2, ensure_ascii=False)
            f.write("\n")
    new_cfg, new_data = (cfg_path, data) if a.reuse_data else (cfg_path + ".new", data + ".new")
    write_config(new_cfg, name or code)
    run_tool("new_region.py", "--check", new_cfg, *([] if expected else ["--offline"]),
             fail="the config does not fit the service (above); fix regions/texas.json")

    if a.reuse_data:
        step(4, "Keeping the database")
    else:
        step(4, "Reading the parcels from the file" if a.source else "Downloading the parcels")
        run_tool("import_parcels.py", "--config", new_cfg, a.source or url, "-o", new_data,
                 fail="the parcels could not be read (above). Nothing was built.")
        if a.source:
            found = check_file_data(new_data, a.source, code)
            if not name:
                name = found or die("the file does not give one name for the county; pass --county-name")
                plugin, out = project_folder(name)
                write_config(new_cfg, name)
            print(f"  {name} County")
        os.replace(new_data, data)
        os.replace(new_cfg, cfg_path)
        missing = (expected or 0) - parcel_count(data)
        if missing > 0:
            print(f"  note: {missing:,} of {expected:,} records have no usable outline and were left out")
    size = os.path.getsize(data) / 1e6
    print(f"  {data}: {parcel_count(data):,} parcels, {size:.1f} MB")
    if size > a.max_mb:
        die(f"the database is {size:.1f} MB, over the {a.max_mb:g} MB limit. It is kept: to build anyway, "
            f"run again with --reuse-data --max-mb {int(size) + 1}")

    step(5, f"Generating {plugin}")
    old = None
    if os.path.exists(out):
        old = out + ".old"
        if os.path.exists(old):
            die(f"{old} is left from an interrupted run; move or delete it first")
        try:
            os.rename(out, old)
        except OSError as e:
            die(f"cannot replace {out}; is something using it? ({e})")
    try:
        run_tool("new_region.py", cfg_path, "--offline", "--data", data, "--plugin-name", plugin,
                 "--package", a.package or f"com.takparcels.tx{code}", "--version", a.plugin_version,
                 "--out", out, *(["--org", a.org] if a.org else []), fail="the project was not generated (above)")
        set_up_build(out, atak_sdk, android_sdk)
    except BaseException:
        shutil.rmtree(out, ignore_errors=True)
        if old:   # put the working project back
            os.rename(old, out)
        raise
    if old:
        shutil.rmtree(old, ignore_errors=True)
        if os.path.exists(old):
            print(f"  warning: could not remove all of {old}; delete it yourself")

    step(6, f"Building the {a.variant} APK")
    gradle(out, work, java, build_tools, atak, a.variant)
    apk, version_code = check_apk(os.path.join(out, "app/build/outputs/apk/civ", a.variant), data)

    print(f"\nDone: {name} County, {parcel_count(data):,} parcels\n"
          f"  APK          {os.path.normpath(apk)}\n"
          f"  size         {os.path.getsize(apk) / 1e6:.1f} MB\n"
          f"  version      {a.plugin_version} (versionCode {version_code})\n"
          f"  project      {out}\n"
          "This APK loads only in the ATAK SDK's developer ATAK. For official ATAK, submit it to tak.gov:\n"
          f"  tools/make_takgov_zip.sh \"{slashes(out)}\"" + (f" --atak {atak}" if atak else ""))


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        die("stopped")
