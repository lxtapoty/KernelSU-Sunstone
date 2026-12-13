#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

KERNEL_DIR="${KERNEL_DIR:-${REPO_ROOT}/../sunstone-kernel}"
KSU_DIR="${KSU_DIR:-${REPO_ROOT}/../KernelSU}"
SYMVERS_PATH="${SYMVERS_PATH:-${REPO_ROOT}/kernel-env/Module.symvers}"
KALLSYMS_PATH="${KALLSYMS_PATH:-${REPO_ROOT}/kernel-env/kallsyms.txt}"
PATCH_FILE="${PATCH_FILE:-${REPO_ROOT}/kernel-module/ksu-5.4.289-qgki.patch}"
OUT_KO="${OUT_KO:-${REPO_ROOT}/kernel-module/kernelsu.ko}"
KERNELRELEASE="${KERNELRELEASE:-5.4.289-qgki-g3dd36cfe40b3}"

if [ ! -d "${KERNEL_DIR}" ]; then
    echo "ERROR: KERNEL_DIR not found: ${KERNEL_DIR}" >&2
    exit 1
fi
if [ ! -d "${KSU_DIR}/kernel" ]; then
    echo "ERROR: KSU_DIR/kernel not found: ${KSU_DIR}/kernel" >&2
    exit 1
fi
if [ ! -f "${SYMVERS_PATH}" ]; then
    echo "ERROR: Module.symvers not found: ${SYMVERS_PATH}" >&2
    exit 1
fi

# 1. Ensure SELinux generated headers exist (required by KernelSU selinux/rules.c & sepolicy.c)
if [ ! -f "${KERNEL_DIR}/security/selinux/flask.h" ] || [ ! -f "${KERNEL_DIR}/security/selinux/av_permissions.h" ]; then
    echo "[build_kernelsu] Generating SELinux flask.h and av_permissions.h..."
    if [ ! -x "${KERNEL_DIR}/scripts/selinux/genheaders/genheaders" ]; then
        make -C "${KERNEL_DIR}" ARCH=arm64 LLVM=1 LLVM_IAS=1 \
            CROSS_COMPILE=aarch64-linux-gnu- \
            KERNELRELEASE="${KERNELRELEASE}" \
            scripts/selinux/genheaders/genheaders
    fi
    "${KERNEL_DIR}/scripts/selinux/genheaders/genheaders" \
        "${KERNEL_DIR}/security/selinux/flask.h" \
        "${KERNEL_DIR}/security/selinux/av_permissions.h"
fi

# 2. Apply 5.4.289-qgki compatibility patch if not already applied
if [ -f "${PATCH_FILE}" ]; then
    if git -C "${KSU_DIR}" apply --reverse --check "${PATCH_FILE}" >/dev/null 2>&1; then
        echo "[build_kernelsu] Patch already applied: ${PATCH_FILE}"
    else
        echo "[build_kernelsu] Applying 5.4.289-qgki patch: ${PATCH_FILE}"
        git -C "${KSU_DIR}" apply "${PATCH_FILE}"
    fi
fi

# 3. Cross-compile kernelsu.ko (official me.weishu.kernelsu manager signature defaults)
echo "[build_kernelsu] Building kernelsu.ko against ${KERNEL_DIR} (KERNELRELEASE=${KERNELRELEASE})..."
make -C "${KERNEL_DIR}" \
    ARCH=arm64 \
    LLVM=1 \
    LLVM_IAS=1 \
    CROSS_COMPILE=aarch64-linux-gnu- \
    KERNELRELEASE="${KERNELRELEASE}" \
    CONFIG_KSU=m \
    ${KSU_PACKAGE_NAME:+KSU_PACKAGE_NAME="${KSU_PACKAGE_NAME}"} \
    ${KSU_EXPECTED_SIZE:+KSU_EXPECTED_SIZE="${KSU_EXPECTED_SIZE}"} \
    ${KSU_EXPECTED_HASH:+KSU_EXPECTED_HASH="${KSU_EXPECTED_HASH}"} \
    KBUILD_EXTRA_SYMBOLS="${SYMVERS_PATH}" \
    KBUILD_MODPOST_WARN=1 \
    M="${KSU_DIR}/kernel" \
    modules -j"$(nproc)"

# 4. Copy & strip debug info (preserving symbol tables, relocations, .modinfo, __versions)
cp "${KSU_DIR}/kernel/kernelsu.ko" "${OUT_KO}"
if command -v aarch64-linux-gnu-strip >/dev/null 2>&1; then
    aarch64-linux-gnu-strip --strip-debug "${OUT_KO}"
elif command -v llvm-strip >/dev/null 2>&1; then
    llvm-strip --strip-debug "${OUT_KO}"
fi

echo "[build_kernelsu] Output: ${OUT_KO} ($(stat -c%s "${OUT_KO}") bytes)"

# 5. Anti-brick static verification
python3 "${REPO_ROOT}/scripts/verify_ko.py" \
    --kallsyms "${KALLSYMS_PATH}" \
    "${OUT_KO}"
