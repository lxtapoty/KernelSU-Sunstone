#!/usr/bin/env python3
"""
verify_ko.py - Pure-Python static anti-brick validator for sunstone 5.4.289-qgki LKMs.

Checks:
  1. Reads kernel-env/kallsyms.txt and verifies kernel symbol addresses are not all zero
     (ensuring kallsyms was captured with kptr_restrict=0).
  2. Parses ELF64 little-endian .ko directly in Python (no external modinfo/llvm-nm needed):
     - Verifies .modinfo contains the exact target vermagic string.
     - Extracts all SHN_UNDEF symbols from .symtab and verifies 100% presence in kallsyms.txt.
  3. Exits 0 only when all checks pass; exits non-zero on any mismatch or missing symbol.
"""

import argparse
import os
import struct
import sys

EXPECTED_VERMAGIC = "5.4.289-qgki-g3dd36cfe40b3 SMP preempt mod_unload modversions aarch64"

ELF_MAGIC = b"\x7fELF"
ELFCLASS64 = 2
ELFDATA2LSB = 1
SHT_SYMTAB = 2
SHN_UNDEF = 0
STT_SECTION = 3
STT_FILE = 4


def load_kallsyms(path):
    if not os.path.isfile(path):
        raise SystemExit(f"ERROR: kallsyms file not found: {path}")

    symbols = set()
    non_zero_addrs = 0
    total_lines = 0

    with open(path, "r", encoding="utf-8", errors="replace") as f:
        for line in f:
            parts = line.strip().split()
            if len(parts) < 3:
                continue
            total_lines += 1
            addr_str, _sym_type, name = parts[0], parts[1], parts[2]
            if any(c != "0" for c in addr_str):
                non_zero_addrs += 1
            symbols.add(name)

    if total_lines == 0:
        raise SystemExit(f"ERROR: kallsyms file is empty or unparseable: {path}")
    if non_zero_addrs == 0:
        raise SystemExit(
            f"ERROR: all {total_lines} addresses in {path} are 0 "
            "(kallsyms was likely exported with kptr_restrict != 0)"
        )
    return symbols, total_lines, non_zero_addrs


def parse_elf64_ko(ko_path):
    if not os.path.isfile(ko_path):
        raise SystemExit(f"ERROR: kernel module not found: {ko_path}")

    with open(ko_path, "rb") as f:
        data = f.read()

    if len(data) < 64 or data[:4] != ELF_MAGIC:
        raise SystemExit(f"ERROR: not a valid ELF file: {ko_path}")
    if data[4] != ELFCLASS64 or data[5] != ELFDATA2LSB:
        raise SystemExit(f"ERROR: expected ELF64 little-endian (aarch64), got class={data[4]} data={data[5]}")

    e_shoff = struct.unpack_from("<Q", data, 40)[0]
    e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", data, 58)
    if e_shoff == 0 or e_shnum == 0 or e_shentsize < 64:
        raise SystemExit(f"ERROR: missing section headers in {ko_path}")

    sections = []
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        sh_name, sh_type, sh_flags, sh_addr, sh_offset, sh_size, sh_link, sh_info, sh_addralign, sh_entsize = (
            struct.unpack_from("<IIQQQQIIQQ", data, off)
        )
        sections.append({
            "index": i,
            "name_off": sh_name,
            "type": sh_type,
            "offset": sh_offset,
            "size": sh_size,
            "link": sh_link,
            "entsize": sh_entsize,
        })

    if e_shstrndx >= len(sections):
        raise SystemExit(f"ERROR: invalid e_shstrndx={e_shstrndx} in {ko_path}")

    shstr_sec = sections[e_shstrndx]
    shstr_bytes = data[shstr_sec["offset"]: shstr_sec["offset"] + shstr_sec["size"]]

    def read_cstr(blob, offset):
        end = blob.find(b"\x00", offset)
        if end < 0:
            end = len(blob)
        return blob[offset:end].decode("utf-8", errors="replace")

    for sec in sections:
        sec["name"] = read_cstr(shstr_bytes, sec["name_off"])

    # Extract .modinfo entries
    modinfo_entries = []
    for sec in sections:
        if sec["name"] == ".modinfo":
            raw = data[sec["offset"]: sec["offset"] + sec["size"]]
            for item in raw.split(b"\x00"):
                if item:
                    modinfo_entries.append(item.decode("utf-8", errors="replace"))
            break

    # Extract SHN_UNDEF symbols from SHT_SYMTAB
    undef_syms = []
    seen = set()
    for sec in sections:
        if sec["type"] == SHT_SYMTAB:
            strtab_sec = sections[sec["link"]]
            strtab_bytes = data[strtab_sec["offset"]: strtab_sec["offset"] + strtab_sec["size"]]
            entsize = sec["entsize"] if sec["entsize"] >= 24 else 24
            count = sec["size"] // entsize
            for idx in range(count):
                off = sec["offset"] + idx * entsize
                st_name, st_info, _st_other, st_shndx, _st_value, _st_size = struct.unpack_from(
                    "<IBBHQQ", data, off
                )
                sym_type = st_info & 0x0F
                if st_shndx == SHN_UNDEF and st_name != 0 and sym_type not in (STT_SECTION, STT_FILE):
                    name = read_cstr(strtab_bytes, st_name)
                    if name and name not in seen:
                        seen.add(name)
                        undef_syms.append(name)

    return modinfo_entries, undef_syms


def main():
    script_dir = os.path.dirname(os.path.abspath(__file__))
    default_kallsyms = os.path.normpath(os.path.join(script_dir, "..", "kernel-env", "kallsyms.txt"))

    parser = argparse.ArgumentParser(description="Static anti-brick validator for sunstone 5.4.289-qgki .ko modules.")
    parser.add_argument("ko_path", help="Path to the .ko module to verify")
    parser.add_argument("--kallsyms", default=default_kallsyms, help=f"Path to kallsyms.txt (default: {default_kallsyms})")
    parser.add_argument("--vermagic", default=EXPECTED_VERMAGIC, help="Expected vermagic string")
    args = parser.parse_args()

    symbols, total_lines, non_zero = load_kallsyms(args.kallsyms)
    print(f"[kallsyms] loaded {len(symbols)} unique symbols ({non_zero}/{total_lines} non-zero addrs) from {args.kallsyms}")

    modinfo, undef_syms = parse_elf64_ko(args.ko_path)
    vermagics = [e[len("vermagic="):] for e in modinfo if e.startswith("vermagic=")]

    ok = True
    if not vermagics:
        print(f"[FAIL] .modinfo has no vermagic= entry in {args.ko_path}", file=sys.stderr)
        ok = False
    elif vermagics[0] != args.vermagic:
        print(f"[FAIL] vermagic mismatch!", file=sys.stderr)
        print(f"  expected: {args.vermagic}", file=sys.stderr)
        print(f"  actual:   {vermagics[0]}", file=sys.stderr)
        ok = False
    else:
        print(f"[PASS] vermagic exact match: {vermagics[0]}")

    missing = [s for s in undef_syms if s not in symbols]
    print(f"[symbols] checked {len(undef_syms)} SHN_UNDEF symbols; missing={len(missing)}")
    if missing:
        ok = False
        print("[FAIL] missing symbols not found in kallsyms:", file=sys.stderr)
        for s in missing:
            print(f"  - {s}", file=sys.stderr)
    else:
        print("[PASS] 100% of undefined symbols resolved in kallsyms")

    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
