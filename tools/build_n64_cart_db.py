#!/usr/bin/env python3
"""Build android/app/src/main/assets/n64_cart_db.tsv from mupen64plus.ini and/or TSV overrides.

TSV schema:
  CRC1:CRC2	CODE4	VER	TITLE	REGION	ROM_MB	SAVE_CODE
SAVE_CODE: 0=unknown, 1=EEP4K, 2=EEP16K, 3=SRAM32K, 4=FLASH1M, 5=NONE/CTRLPAK
"""
import argparse
import re
from pathlib import Path

REGION_MAP = {
    "U": "USA", "USA": "USA",
    "J": "Japan", "JAPAN": "Japan",
    "E": "Europe", "EUROPE": "Europe",
    "G": "Germany", "F": "France", "I": "Italy", "S": "Spain",
    "A": "Australia", "K": "Korea", "B": "Brazil",
    "C": "China", "CH": "China",
    "W": "World", "PD": "PD", "JU": "Japan-USA",
    "UE": "USA-Europe", "UJ": "USA-Japan",
}

REGION_ORDER = {"USA": 0, "Europe": 1, "Japan": 2}
BAD_FLAGS = ("[b", "[o", "[h", "[t", "[f", "[T+", "[T-")
MD5_HDR_RE = re.compile(r"^[0-9A-Fa-f]{32}$")
CRC_RE = re.compile(r"([0-9A-Fa-f]{8})[\s\-:]+([0-9A-Fa-f]{8})")
VER_RE = re.compile(r"\(V1\.(\d+)\)", re.IGNORECASE)
REG_RE = re.compile(r"\((U|J|E|G|F|I|S|A|K|B|C|Ch|W|PD|JU|UE|UJ|USA|Japan|Europe)\)")
BRACKET_RE = re.compile(r"\s*\[[^\]]*\]")
UNINVERT_RE = re.compile(r"^([^,]+),\s+(The|A|An)((?:\s+-\s+|:|\s+\().*)?$")

def clean_cell(val: str) -> str:
    return re.sub(r"[\t\r\n]+", " ", val).strip()

def map_save_type(raw: str) -> int:
    s = raw.strip().lower()
    if "eeprom 4" in s or s in ("1", "eep4k"):
        return 1
    if "eeprom 16" in s or s in ("2", "eep16k"):
        return 2
    if "sram" in s or s in ("3", "sram32k"):
        return 3
    if "flash" in s or s in ("4", "flash1m"):
        return 4
    if "controller pak" in s or "mempak" in s or s in ("none", "5", "ctrlpak"):
        return 5
    return 0

def resolve_field(sections, sec, key, seen=None):
    val = sec.get(key, "").strip()
    if val:
        return val
    ref = sec.get("refmd5", "").strip().upper()
    if not ref:
        return ""
    if seen is None:
        seen = set()
    if ref in seen or ref not in sections:
        return ""
    seen.add(ref)
    return resolve_field(sections, sections[ref], key, seen)

def normalize_good_name(raw_name: str):
    ver = ""
    vm = VER_RE.search(raw_name)
    if vm:
        ver = vm.group(1)
    region = ""
    rm = REG_RE.search(raw_name)
    if rm:
        region = REGION_MAP.get(rm.group(1), "")

    title = BRACKET_RE.sub("", raw_name)
    title = VER_RE.sub("", title)
    title = REG_RE.sub("", title, count=1)
    title = re.sub(r"\s+", " ", title).strip(" -")
    um = UNINVERT_RE.match(title)
    if um:
        title = f"{um.group(2)} {um.group(1)}{um.group(3) or ''}"
    return clean_cell(title), region, ver

def parse_mupen64plus_ini(path: Path, include_unofficial: bool):
    sections = {}
    ordered = []
    cur_hdr = None
    cur = {}

    def flush():
        if cur_hdr is not None and cur:
            if MD5_HDR_RE.match(cur_hdr):
                sections[cur_hdr.upper()] = cur
            ordered.append(cur)

    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        s = line.strip()
        if not s or s.startswith(";") or s.startswith("#"):
            continue
        if s.startswith("[") and s.endswith("]"):
            flush()
            cur_hdr = s[1:-1].strip()
            cur = {}
        elif "=" in s:
            k, v = s.split("=", 1)
            cur[k.strip().lower()] = v.strip()
    flush()

    best = {}
    save_by_crc = {}
    for sec in ordered:
        crc_raw = sec.get("crc", "")
        name_raw = sec.get("goodname", "")
        if not crc_raw or not name_raw:
            continue
        if not include_unofficial and any(flag in name_raw for flag in BAD_FLAGS):
            continue
        m = CRC_RE.search(crc_raw)
        if not m:
            continue
        crc_pair = f"{m.group(1).upper()}:{m.group(2).upper()}"
        if crc_pair == "00000000:00000000":
            continue
        title, region, ver = normalize_good_name(name_raw)
        if not title:
            continue
        save_raw = resolve_field(sections, sec, "savetype")
        save_code = map_save_type(save_raw)
        if save_code != 0 and crc_pair not in save_by_crc:
            save_by_crc[crc_pair] = save_code
        is_verified = 1 if "[!]" in name_raw else 0
        score = (is_verified, 1 if save_code != 0 else 0, 1 if ver != "" else 0)
        key = (crc_pair, region)
        row = [crc_pair, "", ver, title, region, "0", save_code]
        prev = best.get(key)
        if prev is None or score > prev[0]:
            best[key] = (score, row)

    out = {}
    for key, (_, row) in best.items():
        if row[6] == 0 and row[0] in save_by_crc:
            row[6] = save_by_crc[row[0]]
        out[key] = row
    return out

def parse_tsv(path: Path):
    rows = {}
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        s = line.strip()
        if not s or s.startswith("#"):
            continue
        cols = s.split("\t")
        if len(cols) < 4 or cols[0].strip().upper() == "CRC1:CRC2":
            continue
        crc = clean_cell(cols[0]).upper()
        code4 = clean_cell(cols[1]).upper()
        ver = clean_cell(cols[2])
        title = clean_cell(cols[3])
        region = clean_cell(cols[4]) if len(cols) > 4 else ""
        rom_mb = clean_cell(cols[5]) if len(cols) > 5 else "0"
        save_code = map_save_type(cols[6]) if len(cols) > 6 else 0
        if crc and title:
            rows[(crc, region)] = [crc, code4, ver, title, region, rom_mb or "0", save_code]
    return rows

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--mupen64plus-ini", type=Path, help="Path to local mupen64plus.ini")
    ap.add_argument("--tsv", type=Path, action="append", default=[], help="Extra/override TSV file(s)")
    ap.add_argument("--include-unofficial", action="store_true", help="Keep hacks/bad/overdumps")
    ap.add_argument("--out", type=Path, default=Path("android/app/src/main/assets/n64_cart_db.tsv"))
    args = ap.parse_args()

    merged = {}
    if args.mupen64plus_ini:
        merged.update(parse_mupen64plus_ini(args.mupen64plus_ini, args.include_unofficial))
    for extra in args.tsv:
        for key, row in parse_tsv(extra).items():
            merged[key] = row

    if not merged:
        raise SystemExit("No entries loaded. Pass --mupen64plus-ini <file> and/or --tsv <file>.")

    args.out.parent.mkdir(parents=True, exist_ok=True)
    ordered_keys = sorted(merged, key=lambda k: (k[0], REGION_ORDER.get(k[1], 3), k[1]))
    with args.out.open("w", encoding="utf-8", newline="\n") as fh:
        fh.write("CRC1:CRC2\tCODE4\tVER\tTITLE\tREGION\tROM_MB\tSAVE_CODE\n")
        for key in ordered_keys:
            r = merged[key]
            fh.write(f"{r[0]}\t{r[1]}\t{r[2]}\t{r[3]}\t{r[4]}\t{r[5]}\t{r[6]}\n")

    with_save = sum(1 for r in merged.values() if r[6] != 0)
    unique_crc = len({k[0] for k in merged})
    print(f"Wrote {len(merged)} rows ({unique_crc} unique CRC pairs, save_type={with_save}) to {args.out}.")

if __name__ == "__main__":
    main()
