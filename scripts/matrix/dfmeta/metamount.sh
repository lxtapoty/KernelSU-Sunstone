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
# Safety: lowerdir lists the real partition FIRST (leftmost is topmost in
# overlayfs), so a module can only ADD files; it can never shadow a stock
# system file. Any failure is logged and the partition is left untouched.

MODDIR="${0%/*}"
LOG=/data/local/tmp/dfmeta.log
IMG="$MODDIR/modules.img"
IMG_MNT="$MODDIR/mnt"
RW=/data/adb/modules/.rw

log() { echo "$*" >> "$LOG" 2>/dev/null; }

log "--- metamount start meta=$(basename "$MODDIR") ---"

CONTENT_ROOT=""
if [ -f "$IMG" ]; then
    mkdir -p "$IMG_MNT" 2>/dev/null
    if ! grep -q " $IMG_MNT " /proc/mounts 2>/dev/null; then
        if mount -t ext4 -o loop,rw,noatime "$IMG" "$IMG_MNT" >> "$LOG" 2>&1; then
            log "image mounted at $IMG_MNT"
        else
            log "image mount FAILED (continuing without image)"
        fi
    fi
    if grep -q " $IMG_MNT " /proc/mounts 2>/dev/null; then
        CONTENT_ROOT="$IMG_MNT"
    fi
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
        LOWER="$LOWER:$dir"
        n=$((n + 1))
    done
    [ "$n" -gt 0 ] || continue
    mkdir -p "$RW/$part" "$RW/.$part" 2>/dev/null
    if mount -t overlay -o "lowerdir=$LOWER,upperdir=$RW/$part,workdir=$RW/.$part" KSU "/$part" >> "$LOG" 2>&1; then
        log "mounted $part ($n module dirs) lower=$LOWER"
    else
        log "overlay mount FAILED for $part rc=$? lower=$LOWER"
    fi
done

log "--- metamount done ---"
exit 0
