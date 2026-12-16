#!/system/bin/sh
# df-matrix - module auto-mount test matrix (device side, run as root).
#
#   df-matrix.sh apply <case>   stage fixtures under /data/adb; takes effect
#                               on the NEXT boot (mounts happen in the handoff)
#   df-matrix.sh probe          read-only state dump
#   df-matrix.sh reset          remove every fixture
#
# Cases (metamodule x module x image):
#   zero        no metamodule, no modules
#   modonly     regular module, no metamodule        -> nothing may mount
#   metaonly    metamodule only, no regular modules  -> nothing to mount
#   metadir     metamodule + regular module (loose dirs)
#   metaimg     metamodule + regular module content inside ext4 modules.img
#   metadis     metamodule + regular module marked disable
#   metaskip    metamodule + regular module marked skip_mount
#   metabroken  metamodule whose metamount.sh exits 1 + regular module
#   meta2       metamodule + two regular modules
#
# Fixture sources are pushed to /data/local/tmp/df-matrix-src (dfmeta/,
# dfprobe/, modules.img). The image is prebuilt on the PC: busybox here has no
# mke2fs.

MSRC=/data/local/tmp/df-matrix-src
MODS=/data/adb/modules
FILES=/data/user/0/me.weishu.kernelsu/files
LOG=/data/local/tmp/dfmeta.log
STAGES=/data/local/tmp/dfprobe.stages

clean_one() {
    rm -rf "$MODS/$1"
}

reset_all() {
    # Fixture ext4 images are loop-mounted under dfmeta/{mnt,scratch}; detach
    # them before rm -rf or the busy directory (and its loop devices) survives
    # into the next matrix case.
    for _p in "$MODS/dfmeta/mnt" "$MODS/dfmeta/scratch" "$MODS/.rw"; do
        umount -l "$_p" 2>/dev/null || true
    done
    rm -rf "$MODS/.rw"
    for _p in system vendor product system_ext odm; do
        umount -l "/data/local/tmp/dfmnt/$_p" 2>/dev/null || true
    done
    rm -rf /data/local/tmp/dfmnt
    clean_one dfmeta
    clean_one dfprobe
    clean_one dfprobe2
    rm -rf /data/adb/metamodule
    rm -f "$LOG" "$STAGES"
}

install_meta() {
    clean_one dfmeta
    mkdir -p "$MODS/dfmeta"
    cp -r "$MSRC/dfmeta/." "$MODS/dfmeta/"
    chmod 755 "$MODS/dfmeta/metamount.sh" "$MODS/dfmeta/service.sh" 2>/dev/null
    chmod -R a+rX "$MODS/dfmeta" 2>/dev/null
    ln -s /data/adb/modules/dfmeta /data/adb/metamodule
}

install_probe() {   # $1 = id (default dfprobe), $2 = overlay file content
    id="${1:-dfprobe}"
    text="${2:-dfprobe-ok}"
    clean_one "$id"
    mkdir -p "$MODS/$id/system/etc"
    cp "$MSRC/dfprobe/module.prop" "$MODS/$id/module.prop"
    if [ "$id" != "dfprobe" ]; then
        sed -i "s/^id=.*/id=$id/" "$MODS/$id/module.prop" 2>/dev/null || true
    fi
    printf '%s\n' "$text" > "$MODS/$id/system/etc/$id.txt"
    cp "$MSRC/dfprobe/post-fs-data.sh" "$MSRC/dfprobe/post-mount.sh" "$MSRC/dfprobe/service.sh" "$MSRC/dfprobe/boot-completed.sh" "$MODS/$id/"
    chmod 755 "$MODS/$id/"*.sh 2>/dev/null
    chmod -R a+rX "$MODS/$id" 2>/dev/null
}

case "$1" in
probe)
    echo "boot_id=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)"
    echo "uptime=$(cut -d. -f1 /proc/uptime 2>/dev/null)"
    echo "mods=$(ls -1 /data/adb/modules 2>/dev/null | tr '\n' ',' )"
    echo "metamodule=$(readlink /data/adb/metamodule 2>/dev/null)"
    echo "ksu_mounts=$(grep -c -e '^KSU ' -e ' KSU ' /proc/1/mounts 2>/dev/null | tr -cd '0-9')"
    echo "ksu_system_mounts=$(awk '$1=="KSU" && $2=="/system"{n++} END{print n+0}' /proc/1/mounts 2>/dev/null)"
    echo "system_mount=$(grep ' /data/local/tmp/dfmnt/system ' /proc/1/mounts 2>/dev/null | head -n 1)"
    f=/data/local/tmp/dfmnt/system/etc/dfprobe.txt
    [ -f "$f" ] && echo "probe_file=$(cat "$f")" || echo "probe_file=MISSING"
    f=/data/local/tmp/dfmnt/system/etc/dfprobe2.txt
    [ -f "$f" ] && echo "probe_file2=$(cat "$f")" || echo "probe_file2=MISSING"
    echo "stage_log=$(cat "$STAGES" 2>/dev/null | tr '\n' ';')"
    echo "stages_file=$(cat "$FILES/.ksu_stages" 2>/dev/null | tr '\n' ';')"
    echo "meta_log=$(tail -n 12 "$LOG" 2>/dev/null | tr '\n' ';')"
    ;;

apply)
    case "$2" in
    zero) reset_all ;;
    modonly) reset_all; install_probe ;;
    metaonly) reset_all; install_meta ;;
    metadir) reset_all; install_meta; install_probe ;;
    metaimg)
        reset_all; install_meta
        cp "$MSRC/modules.img" "$MODS/dfmeta/modules.img"
        # Module metadata and stage scripts stay in /data/adb/modules/dfprobe
        # (KernelSU runs scripts from there); only the system/ content lives
        # inside modules.img. Without the scripts no post-mount/service hooks
        # ran for this case at all.
        mkdir -p "$MODS/dfprobe"
        cp "$MSRC/dfprobe/module.prop" "$MODS/dfprobe/module.prop"
        cp "$MSRC/dfprobe/post-fs-data.sh" "$MSRC/dfprobe/post-mount.sh" \
           "$MSRC/dfprobe/service.sh" "$MSRC/dfprobe/boot-completed.sh" "$MODS/dfprobe/"
        chmod 755 "$MODS/dfprobe/"*.sh 2>/dev/null
        chmod -R a+rX "$MODS/dfmeta" "$MODS/dfprobe" 2>/dev/null
        ;;
    metadis) reset_all; install_meta; install_probe; touch "$MODS/dfprobe/disable" ;;
    metaskip) reset_all; install_meta; install_probe; touch "$MODS/dfprobe/skip_mount" ;;
    metabroken)
        reset_all; install_meta; install_probe
        printf '#!/system/bin/sh\necho "broken by matrix" >> /data/local/tmp/dfmeta.log\nexit 1\n' > "$MODS/dfmeta/metamount.sh"
        chmod 755 "$MODS/dfmeta/metamount.sh"
        ;;
    meta2) reset_all; install_meta; install_probe dfprobe dfprobe-ok; install_probe dfprobe2 dfprobe2-ok ;;
    *) echo "unknown case $2"; exit 2 ;;
    esac
    sync
    echo "applied $2"
    ls -1 "$MODS" 2>/dev/null
    ;;

reset)
    reset_all
    sync
    echo reset
    ;;
*)
    echo "usage: $0 apply <case>|probe|reset"
    exit 2
    ;;
esac
