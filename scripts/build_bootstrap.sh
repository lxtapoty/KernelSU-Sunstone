#!/bin/bash
# Cross-compile bootstrap.ko against the sunstone 5.4.289-qgki kernel tree.
# Environment overrides:
#   KERNEL_DIR  - kernel build tree (default: <repo>/../sunstone-kernel)
#   SYMVERS     - Module.symvers path (default: <repo>/kernel-env/Module.symvers)
#   SRC_C       - bootstrap.c source path (default: <repo>/kernel-module/bootstrap.c)
#   OUT_KO      - output .ko path (default: <repo>/kernel-module/bootstrap.ko)
#   WORK        - temporary build dir (default: ${TMPDIR:-/tmp}/bootstrap-lkm)
#   OBJCOPY     - aarch64 objcopy binary (default: aarch64-linux-gnu-objcopy)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

KERNEL_DIR="${KERNEL_DIR:-$REPO_ROOT/../sunstone-kernel}"
SYMVERS="${SYMVERS:-$REPO_ROOT/kernel-env/Module.symvers}"
SRC_C="${SRC_C:-$REPO_ROOT/kernel-module/bootstrap.c}"
OUT_KO="${OUT_KO:-$REPO_ROOT/kernel-module/bootstrap.ko}"
WORK="${WORK:-${TMPDIR:-/tmp}/bootstrap-lkm}"
OBJCOPY="${OBJCOPY:-aarch64-linux-gnu-objcopy}"
KRELEASE="${KRELEASE:-5.4.289-qgki-g3dd36cfe40b3}"

if [ ! -d "$KERNEL_DIR" ]; then
    echo "ERROR: KERNEL_DIR not found: $KERNEL_DIR" >&2
    exit 1
fi
if [ ! -f "$SYMVERS" ]; then
    echo "ERROR: Module.symvers not found: $SYMVERS" >&2
    exit 1
fi
if [ ! -f "$SRC_C" ]; then
    echo "ERROR: bootstrap.c not found: $SRC_C" >&2
    exit 1
fi

rm -rf "$WORK"
mkdir -p "$WORK"
cp "$SRC_C" "$WORK/bootstrap.c"
printf 'obj-m += bootstrap.o\n' > "$WORK/Makefile"
cp "$SYMVERS" "$KERNEL_DIR/Module.symvers"

cd "$KERNEL_DIR"
make ARCH=arm64 LLVM=1 CROSS_COMPILE=aarch64-linux-gnu- \
    KERNELRELEASE="$KRELEASE" \
    KBUILD_EXTRA_SYMBOLS="$SYMVERS" \
    KBUILD_MODPOST_WARN=1 \
    M="$WORK" modules -j"$(nproc)" 2>&1 | tail -n 30

KO="$WORK/bootstrap.ko"
if [ ! -f "$KO" ]; then
    echo "ERROR: build did not produce $KO" >&2
    exit 1
fi

"$OBJCOPY" --strip-unneeded \
    -R .comment -R .note.gnu.property -R .note.Linux -R .note.GNU-stack \
    -R .BTF -R .BTF.base -R .llvm_addrsig -R .hyp.text -R .hyp.bss \
    -R .hyp.rodata -R .hyp.event_ids -R .hyp.patchable_function_entries \
    -R .hyp.data "$KO"

"$OBJCOPY" --dump-section .modinfo="$WORK/modinfo.bin" "$KO"
python3 - "$WORK/modinfo.bin" "$KRELEASE" <<'PY'
import sys
p, krel = sys.argv[1], sys.argv[2]
b = open(p, 'rb').read()
old = f'vermagic={krel}+ SMP preempt mod_unload modversions aarch64'.encode()
new = f'vermagic={krel} SMP preempt mod_unload modversions aarch64'.encode()
if old in b:
    open(p, 'wb').write(b.replace(old, new, 1))
elif new not in b:
    raise SystemExit(f'Unexpected vermagic in modinfo: {b[:500]!r}')
PY
"$OBJCOPY" --update-section .modinfo="$WORK/modinfo.bin" "$KO"

mkdir -p "$(dirname "$OUT_KO")"
cp "$KO" "$OUT_KO"
echo "Built: $OUT_KO"

# Every symbol the module resolves at runtime is invisible to modpost: a typo
# turns into a failed insmod with no diagnostics (pr_err only reaches dmesg,
# which is unreadable without root on the target device). Cross-check the
# lookup strings against the symbol table dumped from the device kernel.
KSYMS="$REPO_ROOT/kernel-env/kallsyms.txt"
if [ -f "$KSYMS" ]; then
    python3 - "$SRC_C" "$KSYMS" <<'PY'
import re, sys

src, ksyms = sys.argv[1], sys.argv[2]
text = open(src, encoding='utf-8').read()
names = sorted(set(re.findall(r'lookup\("([^"]+)"\)', text))
               | set(re.findall(r'symbol_name\s*=\s*"([^"]+)"', text)))
known = set()
for line in open(ksyms, encoding='utf-8', errors='replace'):
    parts = line.split()
    if len(parts) >= 3:
        known.add(parts[2])

missing = [n for n in names if n not in known]
print(f'[kallsyms] runtime lookups: {len(names)}, missing: {len(missing)}')
for n in names:
    print(f'  {"[ok]     " if n in known else "[MISSING]"} {n}')
if missing:
    raise SystemExit('runtime lookup symbols absent from kallsyms: ' + ', '.join(missing))
PY
else
    echo "WARNING: $KSYMS not found; skipping runtime-lookup check" >&2
fi

if [ -f "$REPO_ROOT/scripts/verify_ko.py" ]; then
    python3 "$REPO_ROOT/scripts/verify_ko.py" "$OUT_KO"
fi
