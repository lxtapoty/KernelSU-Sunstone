#!/bin/bash
# Rebuild patcher3.ko against the exact sunstone 5.4 kernel tree.
# Prerequisites:
#   /root/sunstone-kernel  -- extracted kernel source/build tree
#   /root/Module.symvers   -- exact Module.symvers from the target device
set -e
OBJCOPY=aarch64-linux-gnu-objcopy
WORK=/root/patcher3-lkm
rm -rf "$WORK"
mkdir -p "$WORK"
cp /mnt/e/GHostlock/patcher3.c "$WORK"/
printf 'obj-m += patcher3.o\n' > "$WORK/Makefile"
cp /root/Module.symvers /root/sunstone-kernel/Module.symvers
cd /root/sunstone-kernel
make ARCH=arm64 LLVM=1 CROSS_COMPILE=aarch64-linux-gnu- \
    KERNELRELEASE=5.4.289-qgki-g3dd36cfe40b3 M="$WORK" modules -j"$(nproc)" 2>&1 | tail -n 30
KO="$WORK/patcher3.ko"
$OBJCOPY --strip-unneeded \
    -R .comment -R .note.gnu.property -R .note.Linux -R .note.GNU-stack \
    -R .BTF -R .BTF.base -R .llvm_addrsig -R .hyp.text -R .hyp.bss \
    -R .hyp.rodata -R .hyp.event_ids -R .hyp.patchable_function_entries \
    -R .hyp.data "$KO"
$OBJCOPY --dump-section .modinfo="$WORK/modinfo.bin" "$KO"
python3 - "$WORK/modinfo.bin" <<'PY'
import sys
p = sys.argv[1]
b = open(p, 'rb').read()
old = b'vermagic=5.4.289-qgki-g3dd36cfe40b3+ SMP preempt mod_unload modversions aarch64'
new = b'vermagic=5.4.289-qgki-g3dd36cfe40b3 SMP preempt mod_unload modversions aarch64'
assert old in b, b[:500]
open(p, 'wb').write(b.replace(old, new, 1))
PY
$OBJCOPY --update-section .modinfo="$WORK/modinfo.bin" "$KO"
modinfo "$KO" 2>/dev/null | head -n 8 || true
cp "$KO" /mnt/e/GHostlock/patcher3.ko
