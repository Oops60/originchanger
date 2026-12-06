#!/usr/bin/env python3
"""
Trim Glasmio sfcompose assets down to the symbols this app actually uses.

The AAR ships all ~10473 SF Symbol entries in 75 shards (~72 MB). We only need
a handful, so rebuild the index and shards keeping just the requested names.

Format (verified from GlasmioSfComposeAssets.kt + index.sfc):
    index.sfc  = gzip(text); first line "GSFC1", then
                 "<path>\\t<shard>\\t<offset>\\t<length>" per symbol
    <n>.sfc    = raw concatenated blobs; offset/length index into it
    names.sfc  = gzip(text) name table (kept verbatim)

Usage:
    python trim_sfcompose.py <in_apk_or_dir> <out_dir> <name> [<name> ...]
"""
import gzip
import os
import re
import sys
import zipfile

DIRECTORY = "assets/glasmio/sfcompose"

# 始终保留：SymbolAssetStore 解析索引/资源选择需要它们，删了图标全部不显示。
ALWAYS_KEEP = {
    "symbols/index.json",
    "symbols/resource-selection.json.sfgz",
    "symbols/zzz.json",
}


def load_index(data: bytes):
    text = gzip.decompress(data).decode("utf-8")
    lines = text.splitlines()
    if not lines or lines[0].strip() != "GSFC1":
        raise SystemExit("bad index magic")
    entries = []
    for line in lines[1:]:
        if not line.strip():
            continue
        parts = line.split("\t")
        if len(parts) != 4:
            raise SystemExit(f"bad index line: {line!r}")
        path, shard, off, length = parts
        entries.append((path, int(shard), int(off), int(length)))
    return entries


def wanted_paths(names):
    """Expand requested names to every index path that should be kept.

    A name like 'sparkles' matches sparkles.json plus any locale/emphasis
    variant sharing the stem (sparkles.hi.json, sparkles.2.json, ...), because
    SfIcon picks a variant based on weight/scale/RTL configuration.
    """
    out = set()
    for n in names:
        base = f"symbols/{n}"
        out.add(f"{base}.json")
        out.add(f"{base}.hi.json")
        out.add(f"{base}.ar.json")
        out.add(f"{base}.rtl.json")
    return out


def matches(path: str, stems) -> bool:
    """True when path is 'symbols/<stem>...json' for one of the requested stems.

    Deliberately prefix-based so battery.100percent also keeps
    battery.100percent.bolt.rtl.json etc.  A dot after the stem is required so
    'link' does not pull in 'link.badge', while 'link.badge' still can.
    """
    if not path.startswith("symbols/"):
        return False
    # 库自身需要的元数据条目：缺失会导致 SymbolAssetStore 解析失败，
    # 表现是所有图标静默不显示（SfIcon 的 catch 吞掉异常回退到空格）。
    if path in ALWAYS_KEEP:
        return True
    if not path.endswith(".json"):
        return False
    stem = path[len("symbols/"):-len(".json")]
    for s in stems:
        if stem == s or stem.startswith(s + "."):
            return True
    return False


def main():
    if len(sys.argv) < 4:
        raise SystemExit(__doc__)
    src, out_dir = sys.argv[1], sys.argv[2]
    names = sys.argv[3:]

    # read sources either from an APK zip or a plain directory
    if os.path.isfile(src):
        zf = zipfile.ZipFile(src)
        def read(p):
            return zf.read(f"{DIRECTORY}/{p}")
        shard_files = sorted({n for n in zf.namelist()
                              if n.startswith(DIRECTORY + "/") and n.endswith(".sfc")})
        shard_files = [os.path.basename(n) for n in shard_files]
    else:
        def read(p):
            with open(os.path.join(src, p), "rb") as f:
                return f.read()
        shard_files = sorted(f for f in os.listdir(src) if f.endswith(".sfc"))

    entries = load_index(read("index.sfc"))
    stems = names

    # pull the blob for each kept symbol
    shard_cache = {}
    def shard(n):
        if n not in shard_cache:
            shard_cache[n] = read(f"{n}.sfc")
        return shard_cache[n]

    kept = []
    for path, s, off, length in entries:
        if matches(path, stems):
            kept.append((path, shard(s)[off:off + length]))
    if not kept:
        raise SystemExit("nothing matched")

    # repack into fresh shards of the same size the library expects
    SHARD_SIZE = 1024 * 1024
    os.makedirs(out_dir, exist_ok=True)
    bufs, sizes = [], [0]
    cur, cur_len = bytearray(), 0
    index_lines, meta = ["GSFC1"], []
    for path, blob in kept:
        if cur_len + len(blob) > SHARD_SIZE and cur:
            bufs.append(cur)
            sizes.append(0)
            cur, cur_len = bytearray(), 0
        meta.append((path, len(bufs), cur_len, len(blob)))
        cur += blob
        cur_len += len(blob)
    if cur:
        bufs.append(cur)

    for i, buf in enumerate(bufs):
        with open(os.path.join(out_dir, f"{i}.sfc"), "wb") as f:
            f.write(buf)
    for path, s, off, length in meta:
        index_lines.append(f"{path}\t{s}\t{off}\t{length}")
    with open(os.path.join(out_dir, "index.sfc"), "wb") as f:
        f.write(gzip.compress("\n".join(index_lines).encode("utf-8"), 9))

    # names table is a plain lookup list; keep it as shipped
    with open(os.path.join(out_dir, "names.sfc"), "wb") as f:
        f.write(read("names.sfc"))

    total = sum(len(b) for b in bufs)
    print(f"kept {len(kept)} symbols in {len(bufs)} shard(s), {total} bytes")


if __name__ == "__main__":
    main()
