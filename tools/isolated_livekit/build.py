"""Build the isolated runtime embedded in the CatRTC Android AAR."""
import argparse
from hashlib import sha256
from io import BytesIO
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

HERE = Path(__file__).resolve().parent
OLD = "com/google/protobuf"
NEW = "com/catrtc/protobuf"
INPUTS = {
    "livekit-android-2.32.0.aar": "716cc74675800ed288a12a52e456c0773e8676a4c44cb56bd2aef29ccc178a76",
    "protobuf-javalite-3.25.9.jar": "e85ac75f2c96543ee1d0087fcfd9a33434cab6913fe29c9e9cfaaf7013cd9520",
}



def pinned(path):
    data = path.read_bytes()
    if sha256(data).hexdigest() != INPUTS[path.name]:
        raise ValueError(f"Unexpected SHA-256 for {path.name}")
    return data


def archive(files):
    out = BytesIO()
    with ZipFile(out, "w") as z:
        for name, data in sorted(files.items()):
            z.writestr(ZipInfo(name), data, compress_type=ZIP_DEFLATED)
    return out.getvalue()


def relocate(data):
    # Both prefixes have the same byte length. Rewrite only UTF-8 constants,
    # including Kotlin descriptors and the dotted reflection names used by Lite.
    if OLD.encode() not in data and b"com.google.protobuf" not in data:
        return data
    if data[:4] != bytes.fromhex("cafebabe") or len(NEW) != len(OLD):
        raise ValueError("Invalid class or package width")
    result = bytearray(data)
    widths = {3: 4, 4: 4, 5: 8, 6: 8, 7: 2, 8: 2, 9: 4, 10: 4, 11: 4,
              12: 4, 15: 3, 16: 2, 17: 4, 18: 4, 19: 2, 20: 2}
    index, pos = 1, 10
    while index < int.from_bytes(data[8:10], "big"):
        tag = data[pos]
        pos += 1
        if tag == 1:
            size = int.from_bytes(data[pos:pos + 2], "big")
            pos += 2
            raw = data[pos:pos + size]
            result[pos:pos + size] = raw.replace(OLD.encode(), NEW.encode()).replace(
                b"com.google.protobuf", b"com.catrtc.protobuf")
            pos += size
        else:
            pos += widths[tag]
        index += 2 if tag in (5, 6) else 1
    if OLD.encode() in result or b"com.google.protobuf" in result:
        raise ValueError("Unresolved Protobuf reference")
    return bytes(result)


def binding(aar, lite):
    with ZipFile(BytesIO(aar)) as z:
        files = {name: z.read(name) for name in z.namelist()}
    classes = {}
    for jar, runtime in [(files["classes.jar"], False), (lite, True)]:
        with ZipFile(BytesIO(jar)) as z:
            for name in z.namelist():
                if name.endswith("/") or (runtime and not name.endswith(".class")):
                    continue  # Do not duplicate the host's .proto resources.
                dest = name.replace(OLD + "/", NEW + "/")
                if dest in classes or (runtime and not dest.startswith(NEW + "/")):
                    raise ValueError(f"Unexpected jar entry {name}")
                payload = z.read(name)
                classes[dest] = relocate(payload) if name.endswith(".class") else payload
    for kind in ("MetricSample", "MetricsBatch"):
        if b"com/catrtc/protobuf/Timestamp" not in classes[f"livekit/LivekitMetrics${kind}.class"]:
            raise ValueError(f"Timestamp missing from {kind}")
    return archive(classes), files["proguard.txt"].replace(
        b"com.google.protobuf", b"com.catrtc.protobuf"), files["lint.jar"]


def build(output, aar, lite):
    jar, rules, lint = binding(pinned(aar), pinned(lite))
    notices = output / "assets" / "catrtc-livekit"
    notices.mkdir(parents=True, exist_ok=True)
    for name in ("livekit.LICENSE", "protobuf.LICENSE", "NOTICE"):
        (notices / name).write_bytes((HERE / name).read_bytes())
    (output / "catrtc-media.jar").write_bytes(jar)
    (output / "consumer.pro").write_bytes(rules)
    (output / "lint.jar").write_bytes(lint)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("aar", type=Path)
    parser.add_argument("lite", type=Path)
    args = parser.parse_args()
    build(args.output, args.aar, args.lite)
