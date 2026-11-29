#!/usr/bin/env python3
"""Check that every component class named in an APK's AndroidManifest.xml
(application, activity, service, receiver, provider) actually exists as a
class in the APK's dex files.

Why: a manifest name that resolves to a non-existent class kills the
process at launch (ClassNotFoundException while instantiating the
Application / Activity) before any app code runs.

Usage: check_apk_manifest.py <apk>
Exit 0 = all component classes exist; exit 1 = mismatches found.
"""
import struct
import sys
import zipfile

COMPONENT_TAGS = {"application", "activity", "activity-alias", "service", "receiver", "provider"}


def read_string_pool(data, off):
    # Chunk header: type(2) headerSize(2) size(4) then ResStringPool_header.
    _, _, _size = struct.unpack_from("<HHI", data, off)
    string_count, _style_count, flags, strings_start, _styles_start = struct.unpack_from(
        "<IIIII", data, off + 8
    )
    utf8 = bool(flags & (1 << 8))
    offsets = struct.unpack_from("<%dI" % string_count, data, off + 28)
    strings = []
    base = off + strings_start
    for o in offsets:
        p = base + o
        if utf8:
            # uleb128 char count, uleb128 byte count, bytes, NUL
            n = data[p]
            p += 1
            if n & 0x80:
                p += 1
            blen = data[p]
            p += 1
            if blen & 0x80:
                blen = ((blen & 0x7F) << 8) | data[p]
                p += 1
            strings.append(data[p:p + blen].decode("utf-8", "replace"))
        else:
            (n,) = struct.unpack_from("<H", data, p)
            p += 2
            if n & 0x8000:
                (n2,) = struct.unpack_from("<H", data, p)
                p += 2
                n = ((n & 0x7FFF) << 16) | n2
            strings.append(data[p:p + 2 * n].decode("utf-16-le", "replace"))
    return strings


def manifest_components(axml):
    """Return list of (tag, name) for component elements in binary XML."""
    strings = None
    results = []
    off = 8  # skip ResXML header
    total = len(axml)
    while off + 8 <= total:
        ctype, _hsize, csize = struct.unpack_from("<HHI", axml, off)
        if csize <= 0:
            break
        if ctype == 0x0001:  # string pool
            strings = read_string_pool(axml, off)
        elif ctype == 0x0102 and strings is not None:  # start element
            (_line, _comment, _ns, name_idx, attr_start, attr_size,
             attr_count) = struct.unpack_from("<IIIIHHH", axml, off + 8)
            tag = strings[name_idx]
            if tag in COMPONENT_TAGS:
                attrs_base = off + 16 + attr_start
                for i in range(attr_count):
                    a = attrs_base + i * attr_size
                    _ans, aname_idx, raw = struct.unpack_from("<III", axml, a)
                    if strings[aname_idx] != "name":
                        continue
                    dtype = axml[a + 15]
                    (dval,) = struct.unpack_from("<I", axml, a + 16)
                    if raw != 0xFFFFFFFF:
                        value = strings[raw]
                    elif dtype == 0x03:  # TYPE_STRING
                        value = strings[dval]
                    else:
                        value = None
                    if value:
                        results.append((tag, value))
        off += csize
    return results


def dex_class_descriptors(dex):
    """All type descriptors (e.g. Lcom/example/Foo;) declared in a dex."""
    string_ids_size, string_ids_off = struct.unpack_from("<II", dex, 56)
    type_ids_size, type_ids_off = struct.unpack_from("<II", dex, 64)
    strings = []
    for i in range(string_ids_size):
        (soff,) = struct.unpack_from("<I", dex, string_ids_off + 4 * i)
        p = soff
        # uleb128 length
        while dex[p] & 0x80:
            p += 1
        p += 1
        end = dex.index(b"\x00", p)
        strings.append(dex[p:end].decode("utf-8", "replace"))
    descriptors = set()
    for i in range(type_ids_size):
        (desc_idx,) = struct.unpack_from("<I", dex, type_ids_off + 4 * i)
        descriptors.add(strings[desc_idx])
    return descriptors


def main():
    apk_path = sys.argv[1]
    with zipfile.ZipFile(apk_path) as z:
        names = z.namelist()
        axml = z.read("AndroidManifest.xml")
        classes = set()
        for n in names:
            if n.startswith("classes") and n.endswith(".dex"):
                classes |= dex_class_descriptors(z.read(n))
    components = manifest_components(axml)
    if not components:
        print("ERROR: no components parsed from manifest")
        return 2
    failures = 0
    for tag, name in components:
        if name.startswith("androidx.") or name.startswith("android."):
            verdict = "external (skipped)"
        else:
            desc = "L" + name.replace(".", "/") + ";"
            if desc in classes:
                verdict = "OK (class exists in dex)"
            else:
                verdict = "MISSING from dex  <-- launch crash"
                failures += 1
        print(f"{tag:12s} {name:55s} {verdict}")
    if failures:
        print(f"\nFAIL: {failures} component class(es) named in the manifest do not exist in the dex")
        return 1
    print("\nPASS: every app component class in the manifest exists in the dex")
    return 0


if __name__ == "__main__":
    sys.exit(main())
