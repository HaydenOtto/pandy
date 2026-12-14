#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
# Copyright (c) Giancarlo Cammelli
"""Slices the print-sequence test plates with a slicer's official command line and stores the G-code the Kotlin
tests read (shared/src/androidUnitTest/resources/sequence-ENGINE/*.gcode.gz, with manifest.json).

    tools/sequence_fixtures.py [--engine bambu|orca] SLICER PROFILES_BBL_DIR
    tools/sequence_fixtures.py [--engine bambu|orca] SLICER PROFILES_BBL_DIR --random OUT_DIR COUNT [SEED]

SLICER is Bambu Studio's AppRun (2.8, as the plugin's engine) or OrcaSlicer's AppImage (2.5.0), with that release's
own BBL profiles. Every engine the app knows (KNOWN_ENGINES in Engine.kt) needs its folder of plates.

Each plate is a plain 3MF, as Studio writes it: the objects keep their places (the plate settings name the bed type,
and --arrange 0), and they print in the order they are listed. "accepted" plates must slice; "refused" plates must be
refused by Bambu Studio's own by-object check, which the manifest records too.
"""
import gzip
import json
import os
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile

RESOURCES = os.path.join(os.path.dirname(__file__), "..", "shared", "src", "androidUnitTest", "resources")
ENGINE = "bambu"
OUT = os.path.join(RESOURCES, "sequence-bambu")

PRINTERS = {
    # key: (machine preset, process preset, filament preset)
    "X1C": ("Bambu Lab X1 Carbon 0.4 nozzle", "0.28mm Extra Draft @BBL X1C", "Bambu PLA Basic @BBL X1C"),
    "P1S": ("Bambu Lab P1S 0.4 nozzle", "0.28mm Extra Draft @BBL P1P", "Bambu PLA Basic @BBL P1S 0.4 nozzle"),
    "A1": ("Bambu Lab A1 0.4 nozzle", "0.28mm Extra Draft @BBL A1", "Bambu PLA Basic @BBL A1"),
    "A1M": ("Bambu Lab A1 mini 0.4 nozzle", "0.28mm Extra Draft @BBL A1M", "Bambu PLA Basic @BBL A1M"),
    "P2S": ("Bambu Lab P2S 0.4 nozzle", "0.24mm Standard @BBL P2S", "Bambu PLA Basic @BBL P2S"),
    "H2D": ("Bambu Lab H2D 0.4 nozzle", "0.24mm Standard @BBL H2D", "Bambu PLA Basic @BBL H2D"),
}


def load(root, kind, name):
    for d, _, files in os.walk(os.path.join(root, kind)):
        if name + ".json" in files:
            return json.load(open(os.path.join(d, name + ".json")))
    sys.exit(f"preset not found: {kind}/{name}")


def flatten(root, kind, name, overrides=None):
    chain, d = [], load(root, kind, name)
    while True:
        chain.append(d)
        if not d.get("inherits"):
            break
        d = load(root, kind, d["inherits"])
    out = {}
    for d in reversed(chain):
        inc = d.get("include") or []
        for n in [inc] if isinstance(inc, str) else inc:
            out.update({k: v for k, v in load(root, kind, n).items() if k not in ("name", "instantiation", "type")})
        out.update(d)
    out.pop("inherits", None)
    out.pop("include", None)
    out["from"] = "system"
    out.update(overrides or {})
    return out


def box3mf(path, boxes, bed_type="Textured PEI Plate"):
    """boxes: (name, size x, size y, height, centre x, centre y, filament from 1)."""
    res, build, objs = [], [], []
    tri = [(0, 2, 3), (0, 3, 1), (4, 5, 7), (4, 7, 6), (0, 1, 5), (0, 5, 4), (2, 6, 7), (2, 7, 3), (0, 4, 6), (0, 6, 2), (1, 3, 7), (1, 7, 5)]
    for i, (name, sx, sy, h, cx, cy, fil) in enumerate(boxes, 1):
        v = [(x, y, z) for x in (-sx / 2, sx / 2) for y in (-sy / 2, sy / 2) for z in (0, h)]
        vs = "".join(f'<vertex x="{a}" y="{b}" z="{c}"/>' for a, b, c in v)
        ts = "".join(f'<triangle v1="{a}" v2="{b}" v3="{c}"/>' for a, b, c in tri)
        res.append(f'<object id="{i}" name="{name}" type="model"><mesh><vertices>{vs}</vertices><triangles>{ts}</triangles></mesh></object>')
        build.append(f'<item objectid="{i}" transform="1 0 0 0 1 0 0 0 1 {cx} {cy} 0" printable="1"/>')
        objs.append(f'<object id="{i}"><metadata key="name" value="{name}"/><metadata key="extruder" value="{fil}"/>'
                    f'<part id="1" subtype="normal_part"><metadata key="name" value="{name}"/><metadata key="extruder" value="{fil}"/></part></object>')
    model = ('<?xml version="1.0" encoding="UTF-8"?>\n<model unit="millimeter" xml:lang="en-US" '
             'xmlns="http://schemas.microsoft.com/3dmanufacturing/core/2015/02"><resources>' + "".join(res) +
             "</resources><build>" + "".join(build) + "</build></model>")
    instances = "".join(f'<model_instance><metadata key="object_id" value="{i}"/><metadata key="instance_id" value="0"/></model_instance>'
                        for i in range(1, len(boxes) + 1))
    settings = ('<?xml version="1.0" encoding="UTF-8"?>\n<config>' + "".join(objs) +
                f'<plate><metadata key="plater_id" value="1"/><metadata key="bed_type" value="{bed_type}"/>{instances}</plate></config>\n')
    with zipfile.ZipFile(path, "w") as z:
        z.writestr("[Content_Types].xml", '<?xml version="1.0" encoding="UTF-8"?>\n<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="model" ContentType="application/vnd.ms-package.3dmanufacturing-3dmodel+xml"/></Types>')
        z.writestr("_rels/.rels", '<?xml version="1.0" encoding="UTF-8"?>\n<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Target="/3D/3dmodel.model" Id="rel0" Type="http://schemas.microsoft.com/3dmanufacturing/2013/01/3dmodel"/></Relationships>')
        z.writestr("3D/3dmodel.model", model)
        z.writestr("Metadata/model_settings.config", settings)


def radius(m):
    """The toolhead's reach: OrcaSlicer reads extruder_clearance_radius (Bambu's max radius becomes it when it has none)."""
    if ENGINE == "orca" and m.get("extruder_clearance_radius"):
        return float(m["extruder_clearance_radius"])
    return float(m["extruder_clearance_max_radius"])


def layouts(m):
    """The plates for a printer, from its own clearances (machine preset m)."""
    r = radius(m); rod = float(m["extruder_clearance_height_to_rod"])
    lid = float(m["extruder_clearance_height_to_lid"]); dist = float(m.get("extruder_clearance_dist_to_rod", 33))
    xs = [float(p.split("x")[0]) for p in m["printable_area"]]; ys = [float(p.split("x")[1]) for p in m["printable_area"]]
    x0, y0 = min(xs) + 25, min(ys) + 40
    s = 10.0
    mid = min(rod + 6, lid - 2)
    gap = r + 0.6  # edge to edge, just over Bambu Studio's minimum
    cases = {}
    # First a short object, then one taller than the rod (nothing printed after it overlaps it in Y), the tallest last.
    cases["by-object"] = ("by object", [
        ("short", s, s, 8, x0, y0, 1),
        ("mid", s, s, mid, x0, y0 + s + max(gap, dist + 1), 1),
        ("tall", s, s, mid + 15, x0 + s + gap, y0, 1),
    ], "accepted")
    cases["too-close"] = ("by object", [("a", s, s, 8, x0, y0, 1), ("b", s, s, 8, x0 + s + r - 3, y0, 1)], "refused")
    cases["too-tall"] = ("by object", [("tall first", s, s, rod + 6, x0, y0, 1), ("after", s, s, 8, x0 + s + gap, y0, 1)], "refused")
    # Bambu Studio's limits, either side: outlines (r - 0.2) apart, and an object as tall as the rod or the toolhead.
    cases["edge-accepted"] = ("by object", [("a", s, s, 8, x0, y0, 1), ("b", s, s, 8, x0 + s + r - 0.1, y0, 1)], "accepted")
    cases["edge-refused"] = ("by object", [("a", s, s, 8, x0, y0, 1), ("b", s, s, 8, x0 + s + r - 0.3, y0, 1)], "refused")
    # Bambu Studio compares the mesh's single-precision height: 47.4 reads as 47.4000015, over an H2D's rod.
    exact = "accepted" if struct.unpack("f", struct.pack("f", rod))[0] <= rod else "refused"
    cases["rod-exact"] = ("by object", [("rod high", s, s, rod, x0, y0, 1), ("after", s, s, 8, x0 + s + gap, y0, 1)], exact)
    cases["rod-over"] = ("by object", [("over rod", s, s, rod + 0.5, x0, y0, 1), ("after", s, s, 8, x0 + s + gap, y0, 1)], "refused")
    # Taller than the rod, the next object behind it: Bambu Studio counts it level within dist_to_rod, OrcaSlicer
    # within half the reach. Halfway between the two, one engine accepts and the other refuses.
    band = (dist + r / 2) / 2
    cases["rod-band"] = ("by object", [("tall", s, s, rod + 5, x0, y0, 1), ("behind", s, s, 8, x0 + s + gap, y0 + s + band, 1)], "either")
    if lid + 1 < float(m["printable_height"]):
        # Not level in Y with what prints after it, so only the toolhead's height limits it.
        apart = ("after", s, s, 8, x0 + s + gap, y0 + s + max(gap, dist + 1), 1)
        cases["lid-over"] = ("by object", [("over lid", s, s, lid + 1, x0, y0, 1), apart], "refused")
        if lid <= 150:
            cases["lid-under"] = ("by object", [("under lid", s, s, lid - 1, x0, y0, 1), apart], "accepted")
    return cases


def run(appimage, root, key, case, seq, boxes, expect, workdir, manifest, extra_process=None, filaments=1, extra_machine=None):
    machine, process, filament = PRINTERS[key]
    # A fresh folder each time: a kept folder from an earlier run must not lend its result to this one.
    d = os.path.join(workdir, f"{ENGINE}-{key}-{case}")
    shutil.rmtree(d, ignore_errors=True); os.makedirs(d)
    # The X1's first-layer scan runs between objects, where Pandy cannot check it: Studio turns it off by object.
    json.dump(flatten(root, "machine", machine, {"scan_first_layer": "0", **(extra_machine or {})}), open(os.path.join(d, "machine.json"), "w"))
    # No brims unless a case asks for one: Bambu Studio leaves brims out of its by-object check (Pandy does not).
    json.dump(flatten(root, "process", process, {"print_sequence": seq, "compatible_printers": [machine], "brim_type": "no_brim", **(extra_process or {})}), open(os.path.join(d, "process.json"), "w"))
    fil = flatten(root, "filament", filament, {"compatible_printers": [machine]})
    names = []
    for i in range(filaments):
        names.append(f"filament{i + 1}.json")
        # OrcaSlicer refuses a user filament that inherits a system one when loaded this way; Bambu Studio needs it.
        user = {"type": "filament", "from": "User", "inherits": filament, "name": f"case filament {i + 1}", "filament_settings_id": [f"case filament {i + 1}"]}
        json.dump(fil if ENGINE == "orca" else {**fil, **user}, open(os.path.join(d, names[-1]), "w"))
    box3mf(os.path.join(d, "plate.3mf"), boxes)
    p = subprocess.run([appimage, "--load-settings", "machine.json;process.json", "--load-filaments", ";".join(names),
                        "--arrange", "0", "--slice", "0", "--export-3mf", "out.gcode.3mf", "--outputdir", d, "plate.3mf"],
                       cwd=d, capture_output=True, text=True)
    open(os.path.join(d, "log.txt"), "w").write(p.stdout + p.stderr)
    result = json.load(open(os.path.join(d, "result.json"))) if os.path.exists(os.path.join(d, "result.json")) else {}
    ok = result.get("return_code") == 0 and os.path.exists(os.path.join(d, "out.gcode.3mf"))
    # Only the engine's by-object verdict counts as a refusal; any other failure stops the run.
    if not ok and "Object conflicts were detected" not in result.get("error_string", ""):
        sys.exit(f"{key}-{case}: the slicer failed without a by-object verdict ({result.get('error_string') or p.returncode}); see {d}/log.txt")
    got = "accepted" if ok else "refused"
    name = f"{key}-{case}"
    entry = {"printer": key, "case": case, "print_sequence": seq, "expected": expect, "result": got,
             "message": result.get("error_string", p.stderr[-300:]),
             "objects": [{"name": b[0], "size": [b[1], b[2], b[3]], "centre": [b[4], b[5]], "filament": b[6]} for b in boxes]}
    if ok:
        gcode = zipfile.ZipFile(os.path.join(d, "out.gcode.3mf")).read("Metadata/plate_1.gcode")
        with gzip.GzipFile(os.path.join(OUT, name + ".gcode.gz"), "wb", mtime=0) as g:
            g.write(gcode)
        entry["gcode"] = name + ".gcode.gz"
    manifest[name] = entry
    print(f"{name}: {got} (expected {expect}) {entry['message'][:120]}")
    return got == expect or expect == "either"


def random_plates(appimage, root, out, count, seed):
    """Random by-object plates for the differential test (not stored in the repository): Bambu Studio decides each."""
    import random
    global OUT
    OUT = out
    os.makedirs(OUT, exist_ok=True)
    rnd = random.Random(seed)
    manifest = {}
    with tempfile.TemporaryDirectory() as work:
        for n in range(count):
            key = rnd.choice(list(PRINTERS))
            m = flatten(root, "machine", PRINTERS[key][0])
            xs = [float(p.split("x")[0]) for p in m["printable_area"]]; ys = [float(p.split("x")[1]) for p in m["printable_area"]]
            r = radius(m); rod = float(m["extruder_clearance_height_to_rod"]); lid = float(m["extruder_clearance_height_to_lid"])
            boxes = []
            for i in range(rnd.randint(2, 3)):
                sx, sy = rnd.uniform(4, 25), rnd.uniform(4, 25)
                h = rnd.choice([rnd.uniform(1, 4), rnd.uniform(rod - 3, rod + 3), rnd.uniform(5, 30), rnd.uniform(lid - 3, lid + 3) if lid < 120 else 40])
                boxes.append((f"o{i}", round(sx, 2), round(sy, 2), round(h, 2),
                              round(rnd.uniform(min(xs) + 30 + sx / 2, max(xs) - 5 - sx / 2), 2), round(rnd.uniform(min(ys) + 30 + sy / 2, max(ys) - 5 - sy / 2), 2), 1))
            # About half the gaps near the toolhead's reach.
            if rnd.random() < 0.5 and len(boxes) >= 2:
                a, b = boxes[0], boxes[1]
                gap = r + rnd.uniform(-1.5, 1.5)
                bx = a[4] + a[1] / 2 + gap + b[1] / 2
                if bx + b[1] / 2 < max(xs) - 2:
                    boxes[1] = (b[0], b[1], b[2], b[3], round(bx, 2), a[5], 1)
            run(appimage, root, key, f"random-{n}", "by object", boxes, "either", work, manifest)
    json.dump(manifest, open(os.path.join(OUT, "manifest.json"), "w"), indent=1, sort_keys=True)


def main():
    global ENGINE, OUT
    if "--engine" in sys.argv:
        at = sys.argv.index("--engine")
        if at + 1 >= len(sys.argv) or sys.argv[at + 1] not in ("bambu", "orca"):
            sys.exit("--engine takes bambu or orca")
        ENGINE = sys.argv[at + 1]
        OUT = os.path.join(RESOURCES, f"sequence-{ENGINE}")
        del sys.argv[at:at + 2]
    if len(sys.argv) > 3 and sys.argv[3] == "--random":
        # tools/sequence_fixtures.py APPRUN PROFILES --random OUT_DIR COUNT [SEED]
        count = int(sys.argv[5])
        if count <= 0:
            sys.exit("COUNT must be at least 1")
        random_plates(os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2]), sys.argv[4], count, int(sys.argv[6]) if len(sys.argv) > 6 else 1)
        return
    # Absolute: the slicer runs from each job's own folder.
    appimage, root = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])
    keep = os.environ.get("SEQUENCE_FIXTURES_WORK")  # keep the job folders there, to look at the slicer's log
    os.makedirs(OUT, exist_ok=True)
    manifest, good = {}, True
    with tempfile.TemporaryDirectory() as tmp:
        work = keep or tmp
        for key in PRINTERS:
            m = flatten(root, "machine", PRINTERS[key][0])
            for case, (seq, boxes, expect) in layouts(m).items():
                good &= run(appimage, root, key, case, seq, boxes, expect, work, manifest)
        # X1C extras: a plate printed by layer, objects all lower than the nozzle (Bambu Studio then keeps only the
        # nozzle's own clearance between them), and a skirt round each object. Plates with two filaments crash the
        # desktop command line when loaded this way; the corpus test covers them (SequenceFixtureTest.corpusPasses).
        good &= run(appimage, root, "X1C", "by-layer", "by layer",
                    [("low", 10, 10, 4, 100, 100, 1), ("high", 10, 10, 20, 115, 100, 1), ("mid", 10, 10, 12, 100, 115, 1)], "accepted", work, manifest)
        good &= run(appimage, root, "X1C", "by-object-short", "by object",
                    [("s1", 10, 10, 3, 100, 100, 1), ("s2", 10, 10, 3, 100 + 10 + 4.5, 100, 1), ("s3", 10, 10, 3, 100, 100 + 10 + 4.5, 1)],
                    "accepted", work, manifest)
        good &= run(appimage, root, "X1C", "by-object-skirt", "by object",
                    [("k1", 10, 10, 8, 60, 60, 1), ("k2", 10, 10, 8, 60 + 10 + 68 + 9, 60, 1)], "accepted", work, manifest,
                    extra_process={"skirt_loops": "2", "skirt_distance": "3", "skirt_type": "perobject"})
        # A brim: Bambu Studio lets objects with brims as close as those without; Pandy's checks count the brim.
        good &= run(appimage, root, "X1C", "brim-apart", "by object",
                    [("b1", 10, 10, 8, 60, 60, 1), ("b2", 10, 10, 8, 60 + 10 + 68 + 2 * 5 + 1, 60, 1)], "accepted", work, manifest,
                    extra_process={"brim_type": "outer_only", "brim_width": "5"})
        good &= run(appimage, root, "X1C", "brim-close", "by object",
                    [("b1", 10, 10, 8, 60, 60, 1), ("b2", 10, 10, 8, 60 + 10 + 68 + 0.6, 60, 1)], "accepted", work, manifest,
                    extra_process={"brim_type": "outer_only", "brim_width": "5"})
        good &= run(appimage, root, "X1C", "first-layer-scan", "by object",
                    [("s1", 10, 10, 8, 60, 60, 1), ("s2", 10, 10, 8, 60 + 10 + 68.6, 60, 1)], "accepted", work, manifest,
                    extra_machine={"scan_first_layer": "1"})
    json.dump(manifest, open(os.path.join(OUT, "manifest.json"), "w"), indent=1, sort_keys=True)
    sys.exit(0 if good else 1)


if __name__ == "__main__":
    main()
