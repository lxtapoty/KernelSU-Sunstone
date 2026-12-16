#!/system/bin/sh
# dfmeta - minimal overlayfs metamodule used by the mount matrix test.
#
# KernelSU metamodule contract (docs "元模块"):
#   - runs after post-fs-data scripts; env has MODDIR and the KSU_* vars
#   - every mount must carry source "KSU" so the core can recognise it
#   - metadata lives in /data/adb/modules/<id>/ (module.prop, disable,
#     skip_mount); content either sits right there (system/, vendor/, ...) or
#     inside an ext4 image at $MODDIR/modules.img mounted on $MODDIR/mnt
#
# Device quirks this fixture has to work around (both confirmed on sunstone):
#   - /data is f2fs and this kernel's overlayfs rejects f2fs as lower OR upper
#     ("overlayfs: filesystem on '...' not supported")
#   - tmpfs as upper fails under SELinux ("no security xattr handler")
# so every layer overlayfs sees lives on an ext4 loop image, exactly why the
# real meta-overlayfs keeps modules.img. scratch.img is an empty ext4 image
# shipped with the fixture; it holds upper/work and a copy of loose module
# dirs (loose dirs are on f2fs and cannot be lowerdirs directly).
#
# Stability first: this fixture does NOT overmount /system (or any real
# partition). Mounting an overlay over /system inside init's mount namespace
# was observed to break adbd's /system view minutes later on sunstone. The
# matrix therefore exercises the full KernelSU metamodule pipeline
# (module.prop/disable/skip_mount, metamount.sh, source=KSU, image mount, stage
# scripts) against a harmless directory under /data/local/tmp/dfmnt/<part>.

MODDIR="${0%/*}"
LOG=/data/local/tmp/dfmeta.log
IMG="$MODDIR/modules.img"
IMG_MNT="$MODDIR/mnt"
SCRATCH="$MODDIR/scratch.img"
SCRATCH_MNT="$MODDIR/scratch"
RW="$SCRATCH_MNT"
MNT_ROOT=/data/local/tmp/dfmnt

log() { echo "$*" >> "$LOG" 2>/dev/null; }

log "--- metamount start meta=$(basename "$MODDIR") ---"

mount_image() {   # $1 = image, $2 = mnt dir, $3 = tag
    [ -f "$1" ] || return 1
    mkdir -p "$2" 2>/dev/null
    if grep -q " $2 " /proc/mounts 2>/dev/null; then
        return 0
    fi
    if mount -t ext4 -o loop,rw,noatime "$1" "$2" >> "$LOG" 2>&1; then
        log "$3 mounted at $2"
        return 0
    fi
    log "$3 mount FAILED ($1)"
    return 1
}

CONTENT_ROOT=""
if mount_image "$IMG" "$IMG_MNT" image; then
    CONTENT_ROOT="$IMG_MNT"
fi

SCRATCH_READY=0
if mount_image "$SCRATCH" "$SCRATCH_MNT" scratch; then
    SCRATCH_READY=1
fi

for part in system vendor product system_ext odm; do
    [ -d "/$part" ] || continue
    LOWER="/$part"
    n=0
    for mod in /data/adb/modules/*; do
        [ -d "$mod" ] || continue
        id=$(basename "$mod")
        case "$id" in .*) continue ;; esac
        [ "$mod" = "$MODDIR" ] && continue
        [ -f "$mod/module.prop" ] || continue
        if [ -f "$mod/disable" ]; then log "skip $id (disable)"; continue; fi
        if [ -f "$mod/remove" ]; then log "skip $id (remove)"; continue; fi
        if [ -f "$mod/skip_mount" ]; then log "skip $id (skip_mount)"; continue; fi
        dir=""
        if [ -n "$CONTENT_ROOT" ] && [ -d "$CONTENT_ROOT/$id/$part" ]; then
            dir="$CONTENT_ROOT/$id/$part"
        elif [ -d "$mod/$part" ]; then
            dir="$mod/$part"
        fi
        [ -n "$dir" ] || continue
        case "$dir" in
            "$IMG_MNT"/*|"$SCRATCH_MNT"/*) lower="$dir" ;;
            *)
                if [ "$SCRATCH_READY" != "1" ]; then
                    log "no ext4 scratch image; cannot stack $id/$part"
                    continue
                fi
                lower="$SCRATCH_MNT/.loose/$id/$part"
                mkdir -p "$lower" 2>/dev/null
                if [ -d "$lower" ] && [ -z "$(ls -A "$lower" 2>/dev/null)" ]; then
                    cp -a "$dir/." "$lower/" >> "$LOG" 2>&1 || log "copy loose $id/$part FAILED"
                fi
                ;;
        esac
        LOWER="$LOWER:$lower"
        n=$((n + 1))
    done
    [ "$n" -gt 0 ] || continue
    [ "$SCRATCH_READY" = "1" ] || continue
    TARGET="$MNT_ROOT/$part"
    mkdir -p "$TARGET" 2>/dev/null
    if grep -q " $TARGET " /proc/mounts 2>/dev/null; then
        log "$TARGET already mounted; skip"
        continue
    fi
    mkdir -p "$RW/upper_$part" "$RW/work_$part" 2>/dev/null
    if mount -t overlay -o "lowerdir=$LOWER,upperdir=$RW/upper_$part,workdir=$RW/work_$part" KSU "$TARGET" >> "$LOG" 2>&1; then
        log "mounted $part ($n module dirs) at $TARGET lower=$LOWER"
    else
        log "overlay mount FAILED for $part rc=$? target=$TARGET lower=$LOWER"
    fi
done

log "--- metamount done ---"
exit 0
