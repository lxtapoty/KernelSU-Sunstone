#!/system/bin/sh
# ksu_boot.sh - Three-stage anti-brick handoff script for KernelSU insmod + stage triggers.
# Launched as uid 0 by the DirtyFrag trigger right after bootstrap.ko loads,

export PATH="/system/bin:/vendor/bin:/sbin:/system/xbin:$PATH"

SCRIPT_DIR=$(cd "$(dirname "$0")" 2>/dev/null && pwd)
case "$SCRIPT_DIR" in
    /data/user/*/files|/data/data/*/files)
        APP_FILES="$SCRIPT_DIR"
        ;;
    *)
        APP_FILES="/data/user/0/me.weishu.kernelsu/files"
        ;;
esac

APP_PKG=$(basename "$(dirname "$APP_FILES")" 2>/dev/null)
[ -n "$APP_PKG" ] || APP_PKG="me.weishu.kernelsu"

LOG="$APP_FILES/.ksuboot.log"
ATTEMPT_FILE="$APP_FILES/.ksu_attempt"
LOADED_FILE="$APP_FILES/.ksu_loaded"
STAGES_FILE="$APP_FILES/.ksu_stages"
NOW_FLAG="$APP_FILES/.ksu_now"
LOCK_DIR="$APP_FILES/.ksu_boot.lock"
DISABLE_FLAG="/data/local/tmp/.disable_ksu"
KSU_KO="$APP_FILES/kernelsu.ko"
KSUD="/data/adb/ksud"
RC="/system/bin/runcon u:r:shell:s0"
# Stage scripts must run in the ksu domain. The handoff shell itself is started
# by the bootstrap module's usermodehelper in the init domain; KernelSU's rule
# "allow init ksu process *" lets init enter it with runcon, and ksu holds ALL
# perms so the metamodule's loop mounts work. (From init, `ksud debug su` fails:
# do_grant_root only lets uid 0 through when it is already in the ksu domain.)
RCK="/system/bin/runcon u:r:ksu:s0"
BOOT_ID=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)

LOCK_OWNED=0
KPTR_DIRTY=0
ORIG_KPTR=""

NOW_MODE=0
for arg in "$@"; do
    case "$arg" in
        --now) NOW_MODE=1 ;;
    esac
done

APPU=$(stat -c %u "$APP_FILES" 2>/dev/null | tr -cd '0-9')
if [ -z "$APPU" ]; then
    APPU=$(ls -nd "$APP_FILES" 2>/dev/null | tr -s ' ' | cut -d ' ' -f 3 | tr -cd '0-9')
fi

rotate_log_if_needed() {
    if [ -f "$LOG" ]; then
        _sz=$(wc -c < "$LOG" 2>/dev/null | tr -cd '0-9')
        if [ -n "$_sz" ] && [ "$_sz" -gt 262144 ]; then
            mv -f "$LOG" "$LOG.1" 2>/dev/null || : > "$LOG"
            [ -n "$APPU" ] && chown "$APPU:$APPU" "$LOG.1" 2>/dev/null
            chmod 644 "$LOG.1" 2>/dev/null
        fi
    fi
}

log_msg() {
    _ts=$(date '+%m-%d %H:%M:%S' 2>/dev/null)
    echo "$_ts [ksu_boot] $*" >> "$LOG" 2>/dev/null
    [ -n "$APPU" ] && chown "$APPU:$APPU" "$LOG" 2>/dev/null
    chmod 644 "$LOG" 2>/dev/null
    /system/bin/log -t DFL "ksu_boot: $*" 2>/dev/null || true
}

cleanup_on_exit() {
    if [ "$KPTR_DIRTY" -eq 1 ] && [ -n "$ORIG_KPTR" ]; then
        echo "$ORIG_KPTR" > /proc/sys/kernel/kptr_restrict 2>/dev/null
        KPTR_DIRTY=0
    fi
    if [ "$LOCK_OWNED" -eq 1 ]; then
        rm -rf "$LOCK_DIR" 2>/dev/null
        LOCK_OWNED=0
    fi
}
trap cleanup_on_exit EXIT
trap 'cleanup_on_exit; exit 130' INT
trap 'cleanup_on_exit; exit 143' TERM
trap 'cleanup_on_exit; exit 129' HUP

touch_lock_heartbeat() {
    if [ "$LOCK_OWNED" -eq 1 ] && [ -d "$LOCK_DIR" ]; then
        touch "$LOCK_DIR/pid" "$LOCK_DIR" 2>/dev/null || true
    fi
}

is_old_lock_alive() {
    _old_pid=$(cat "$LOCK_DIR/pid" 2>/dev/null | tr -cd '0-9')
    if [ -z "$_old_pid" ]; then
        sleep 1
        _old_pid=$(cat "$LOCK_DIR/pid" 2>/dev/null | tr -cd '0-9')
    fi
    [ -n "$_old_pid" ] || return 1

    _old_boot=$(cat "$LOCK_DIR/boot_id" 2>/dev/null)
    if [ -n "$BOOT_ID" ] && [ -n "$_old_boot" ] && [ "$_old_boot" != "$BOOT_ID" ]; then
        return 1
    fi

    [ -d "/proc/$_old_pid" ] || return 1
    if [ -r "/proc/$_old_pid/cmdline" ]; then
        tr '\0' ' ' < "/proc/$_old_pid/cmdline" 2>/dev/null | grep -q 'ksu_boot' && return 0
        return 1
    fi
    return 0
}

acquire_lock() {
    # Wait briefly if CE storage ($APP_FILES) is not yet writable before FBE unlock.
    _w=0
    while [ ! -d "$APP_FILES" ] && [ "$_w" -lt 60 ]; do
        sleep 2
        _w=$((_w + 2))
    done

    if mkdir "$LOCK_DIR" 2>/dev/null; then
        LOCK_OWNED=1
    else
        if is_old_lock_alive; then
            _old_pid=$(cat "$LOCK_DIR/pid" 2>/dev/null | tr -cd '0-9')
            log_msg "another ksu_boot.sh instance (pid=${_old_pid:-unknown}) is already active; exiting"
            exit 0
        fi
        log_msg "clearing stale lock dir"
        # Serialize stale takeover: with two boot instances starting at once,
        # both used to see the stale dir, both rm -rf / mkdir LOCK_DIR, and
        # both kept running late-load (observed: every stage log line doubled
        # after an interrupted-handoff boot). LOCK_DIR.reset is an atomic
        # mutex; the loser waits for the winner's LOCK_DIR/pid.
        _acquired=0
        for _t in 1 2 3 4 5 6 7 8 9 10; do
            if mkdir "$LOCK_DIR.reset" 2>/dev/null; then
                if is_old_lock_alive; then
                    rmdir "$LOCK_DIR.reset" 2>/dev/null
                    log_msg "another ksu_boot.sh instance became active; exiting"
                    exit 0
                fi
                rm -rf "$LOCK_DIR" 2>/dev/null
                if mkdir "$LOCK_DIR" 2>/dev/null; then
                    LOCK_OWNED=1
                    _acquired=1
                fi
                rmdir "$LOCK_DIR.reset" 2>/dev/null
                break
            fi
            sleep 1
            if mkdir "$LOCK_DIR" 2>/dev/null; then
                LOCK_OWNED=1
                _acquired=1
                break
            fi
        done
        if [ "$_acquired" -ne 1 ]; then
            log_msg "lock contention detected; exiting"
            exit 0
        fi
    fi
    printf '%s\n' "$$" > "$LOCK_DIR/pid" 2>/dev/null
    [ -n "$BOOT_ID" ] && printf '%s\n' "$BOOT_ID" > "$LOCK_DIR/boot_id" 2>/dev/null
    [ -n "$APPU" ] && chown "$APPU:$APPU" "$LOCK_DIR" "$LOCK_DIR/pid" "$LOCK_DIR/boot_id" 2>/dev/null
    chmod 755 "$LOCK_DIR" 2>/dev/null
    chmod 644 "$LOCK_DIR/pid" "$LOCK_DIR/boot_id" 2>/dev/null
}

write_attempt() {
    _tmp="$APP_FILES/.ksu_attempt.sh.tmp.$$"
    printf '%s\n' "$1" > "$_tmp" 2>/dev/null
    [ -n "$APPU" ] && chown "$APPU:$APPU" "$_tmp" 2>/dev/null
    chmod 644 "$_tmp" 2>/dev/null
    mv -f "$_tmp" "$ATTEMPT_FILE" 2>/dev/null
    [ -n "$APPU" ] && chown "$APPU:$APPU" "$ATTEMPT_FILE" 2>/dev/null
    chmod 644 "$ATTEMPT_FILE" 2>/dev/null
    sync
}

# Records a successful load for the current boot. The app cannot exec su until
# it re-forks after the module is up, so this marker is the only reliable way
# for it to tell "module is loaded, this process is stale" from "no root yet".
write_loaded() {
    _tmp="$APP_FILES/.ksu_loaded.sh.tmp.$$"
    printf '%s\n' "$BOOT_ID" > "$_tmp" 2>/dev/null
    [ -n "$APPU" ] && chown "$APPU:$APPU" "$_tmp" 2>/dev/null
    chmod 644 "$_tmp" 2>/dev/null
    mv -f "$_tmp" "$LOADED_FILE" 2>/dev/null
    [ -n "$APPU" ] && chown "$APPU:$APPU" "$LOADED_FILE" 2>/dev/null
    chmod 644 "$LOADED_FILE" 2>/dev/null
    sync
}

# Records the late-load verdict for this boot.
#
# `ksud late-load` has no interlock with itself: two runs in one boot
# loop-mount the same modules.img with two loop devices, stack a second
# overlay on /system in init's mount namespace, run every module stage script
# twice and non-atomically replace /data/adb/ksud. This file is the manager's
# only licence to skip its own late-load, so it is written atomically and
# always carries the boot_id it belongs to.
#
# mount=none is a *success*: with no metamodule (or no modules.img) there is
# simply nothing to mount, and the manager must not keep retrying.
write_stages() {   # $1 = rc, $2 = overlay state
    _mods=$(ls -1 /data/adb/modules 2>/dev/null | wc -l | tr -cd '0-9')
    [ -n "$_mods" ] || _mods=0
    _up=$(cut -d. -f1 /proc/uptime 2>/dev/null | tr -cd '0-9')
    # Number of mounts tagged source=KSU: the metamodule contract requires that
    # tag, so it doubles as "how many partitions the metamodule actually stacked".
    _ksu=$(awk '$1=="KSU"{n++} END{print n+0}' /proc/1/mounts 2>/dev/null | tr -cd '0-9')
    [ -n "$_ksu" ] || _ksu=0
    _tmp="$APP_FILES/.ksu_stages.sh.tmp.$$"
    printf 'boot_id=%s\nrc=%s\nmount=%s\nmodules=%s\nmeta=%s\nstacked=%s\nuptime=%s\n' \
        "$BOOT_ID" "$1" "$2" "$_mods" "$(metamodule_id)" "$_ksu" "$_up" > "$_tmp" 2>/dev/null
    [ -n "$APPU" ] && chown "$APPU:$APPU" "$_tmp" 2>/dev/null
    chmod 644 "$_tmp" 2>/dev/null
    mv -f "$_tmp" "$STAGES_FILE" 2>/dev/null
    [ -n "$APPU" ] && chown "$APPU:$APPU" "$STAGES_FILE" 2>/dev/null
    chmod 644 "$STAGES_FILE" 2>/dev/null
    sync
}

# overlay = the metamodule really stacked module roots; none = nothing to mount
# (no metamodule / no modules.img / modules disabled).
#
# The metamodule contract (tiann/KernelSU docs, "元模块") requires every mount it
# performs to carry source=KSU precisely so the core can recognise them - so a
# "KSU" token in /proc/1/mounts is the authoritative signal. The older greps are
# kept for metamodules that mount from their own image path.
overlay_state() {
    # Count with awk (the same probe write_stages uses): toybox `grep -q`
    # under the init domain reported no match on a mount that awk saw.
    _n=$(awk '$1=="KSU"{n++} END{print n+0}' /proc/1/mounts 2>/dev/null | tr -cd '0-9')
    if [ -n "$_n" ] && [ "$_n" -gt 0 ] 2>/dev/null; then
        echo overlay
    else
        echo none
    fi
}

# basename of the active metamodule (via /data/adb/metamodule -> modules/<id>).
metamodule_id() {
    _m=$($RCK /system/bin/readlink /data/adb/metamodule 2>/dev/null)
    [ -n "$_m" ] || _m=$(readlink /data/adb/metamodule 2>/dev/null)
    [ -n "$_m" ] || { echo none; return; }
    basename "$_m" 2>/dev/null || echo none
}

read_attempt() {
    _v=$(head -n 1 "$ATTEMPT_FILE" 2>/dev/null | tr -cd '0-9')
    [ -n "$_v" ] || _v=0
    echo "$_v"
}

is_ksu_online() {
    [ -x "$KSUD" ] || return 1
    _ver=$("$KSUD" debug version 2>/dev/null)
    [ $? -eq 0 ] || return 1
    [ -n "$_ver" ] || return 1
    if printf '%s\n' "$_ver" | grep -qiE '(^|[^0-9])0$|not installed|failed|error|denied'; then
        return 1
    fi
    printf '%s\n' "$_ver" | grep -qE '[1-9][0-9]*'
}

cleanup_bootstrap() {
    # Drop the lock *before* unloading the module: rmmod closes the temporary
    # SELinux window, and after that this process can no longer write to the
    # app's private dir (the EXIT trap used to fail silently, leaving a stale
    # lock behind and a strike counter that was never reset).
    if [ "$LOCK_OWNED" -eq 1 ]; then
        rm -rf "$LOCK_DIR" 2>/dev/null
        LOCK_OWNED=0
    fi
    rmmod bootstrap 2>/dev/null || rmmod patcher3 2>/dev/null || true
}

release_mutex() {
    # Failure paths only. The shellcode drops /dev/df23 itself when its own
    # insmod fails, but when this script aborts after bootstrap already
    # loaded, the mutex would otherwise stay set and block every later
    # retry until reboot. Never call this on the success path: clearing
    # the mutex after a good load lets the trigger fire again and spawns
    # duplicate handoffs. CI confines the single removal to this function.
    rm -f /dev/df23 2>/dev/null || true
}

extract_ksud() {
    if [ -x "$KSUD" ]; then
        log_msg "reusing existing executable $KSUD"
        return 0
    fi

    mkdir -p /data/adb 2>/dev/null
    chmod 755 /data/adb 2>/dev/null

    for pkg in "$APP_PKG" me.weishu.kernelsu com.rifsxd.ksunext; do
        [ -n "$pkg" ] || continue
        _p=""
        if [ -x /system/bin/runcon ]; then
            _p=$($RC cmd package path "$pkg" 2>/dev/null | sed -n 's/^package://p' | head -n 1)
        fi
        if [ -z "$_p" ]; then
            _p=$(cmd package path "$pkg" 2>/dev/null | sed -n 's/^package://p' | head -n 1)
        fi
        if [ -z "$_p" ]; then
            _p=$(pm path "$pkg" 2>/dev/null | sed -n 's/^package://p' | head -n 1)
        fi
        [ -n "$_p" ] || continue

        _dir=$(dirname "$_p")
        if [ -f "$_dir/lib/arm64/libksud.so" ]; then
            cp -f "$_dir/lib/arm64/libksud.so" "$KSUD.tmp" 2>/dev/null || continue
            chmod 755 "$KSUD.tmp" 2>/dev/null
            mv -f "$KSUD.tmp" "$KSUD" 2>/dev/null
            log_msg "extracted ksud from $_dir/lib/arm64/libksud.so ($pkg)"
            return 0
        fi
        if [ -f "$_p" ]; then
            if command -v unzip >/dev/null 2>&1; then
                unzip -p "$_p" lib/arm64-v8a/libksud.so > "$KSUD.tmp" 2>/dev/null
            elif [ -x /vendor/bin/toybox_vendor ]; then
                /vendor/bin/toybox_vendor unzip -p "$_p" lib/arm64-v8a/libksud.so > "$KSUD.tmp" 2>/dev/null
            fi
            if [ -s "$KSUD.tmp" ]; then
                chmod 755 "$KSUD.tmp" 2>/dev/null
                mv -f "$KSUD.tmp" "$KSUD" 2>/dev/null
                log_msg "extracted ksud from base.apk ($pkg)"
                return 0
            fi
            rm -f "$KSUD.tmp" 2>/dev/null
        fi
    done

    [ -x "$KSUD" ] && return 0
    return 1
}

acquire_lock
rotate_log_if_needed

# Consume one-shot manual trigger flag ONLY after lock acquisition.
if [ -f "$NOW_FLAG" ]; then
    NOW_MODE=1
    rm -f "$NOW_FLAG" 2>/dev/null
fi

log_msg "start pid=$$ pkg=$APP_PKG now=$NOW_MODE"

# Do NOT clear /dev/df23 here: the shellcode already unlinks it when insmod
# fails, and removing it after a *successful* load lets the still-running
# trigger fire again, which spawns a duplicate ksu_boot.sh and stray insmods.
dmesg > "$APP_FILES/.dmesg.log" 2>/dev/null || true

# Debug-only root channel requested by the manager (it writes .dfdoas_path
# when it is debuggable). Serves the app's uid over a 0600 unix socket so the
# manager does not depend on sucompat accepting its process.
DOAS_BIN=$(cat "$APP_FILES/.dfdoas_path" 2>/dev/null | tr -d '\r\n')
if [ -n "$DOAS_BIN" ] && [ -x "$DOAS_BIN" ]; then
    if command -v setsid >/dev/null 2>&1; then
        setsid "$DOAS_BIN" "$APP_FILES/.dfchan" "$APPU" >>"$LOG" 2>&1 &
    else
        "$DOAS_BIN" "$APP_FILES/.dfchan" "$APPU" >>"$LOG" 2>&1 &
    fi
    log_msg "root channel requested: $DOAS_BIN"
fi

# --- Circuit Breaker 1: Safe Mode & Manual Emergency Disable ---
SAFE1=$(getprop ro.boot.safe_mode 2>/dev/null)
SAFE2=$(getprop persist.sys.safemode 2>/dev/null)
SAFE3=$(getprop ro.sys.safemode 2>/dev/null)
if [ "$SAFE1" = "1" ] || [ "$SAFE2" = "1" ] || [ "$SAFE3" = "1" ] || [ -f "$DISABLE_FLAG" ]; then
    log_msg "BREAKER-1 tripped (safe_mode=$SAFE1/$SAFE2/$SAFE3 disable_flag=$([ -f "$DISABLE_FLAG" ] && echo 1 || echo 0)), aborting"
    release_mutex
    cleanup_bootstrap
    exit 0
fi

# --- Circuit Breaker 2: FBE Unlock Wait (bounded 600s) & 45s Boot-Loop Escape Window ---
if [ "$NOW_MODE" -eq 0 ]; then
    log_msg "waiting for sys.boot_completed=1 and FBE unlock..."
    _waited=0
    while :; do
        touch_lock_heartbeat
        if [ -f "$NOW_FLAG" ]; then
            NOW_MODE=1
            rm -f "$NOW_FLAG" 2>/dev/null
            log_msg "--now flag detected during FBE wait; proceeding immediately"
            break
        fi
        _bc=$(getprop sys.boot_completed 2>/dev/null)
        _ce=$(getprop sys.user.0.ce_available 2>/dev/null)
        if [ "$_bc" = "1" ] && { [ -d /sdcard/Android ] || [ -d /data/media/0/Android ] || [ "$_ce" = "true" ]; }; then
            break
        fi
        if [ -f "$DISABLE_FLAG" ]; then
            log_msg "BREAKER-1 tripped during wait, aborting"
            release_mutex
            cleanup_bootstrap
            exit 0
        fi
        if [ "$_waited" -ge 600 ]; then
            log_msg "ERROR: FBE wait timed out after 600s; aborting cleanly"
            release_mutex
            cleanup_bootstrap
            exit 1
        fi
        sleep 2
        _waited=$((_waited + 2))
    done

    if [ "$NOW_MODE" -eq 0 ]; then
        log_msg "FBE ready; entering 45s escape window..."
        _esc=0
        while [ "$_esc" -lt 45 ]; do
            touch_lock_heartbeat
            if [ -f "$DISABLE_FLAG" ]; then
                log_msg "BREAKER-1 tripped during escape window, aborting"
                release_mutex
                cleanup_bootstrap
                exit 0
            fi
            if [ -f "$NOW_FLAG" ]; then
                rm -f "$NOW_FLAG" 2>/dev/null
                log_msg "--now flag detected during escape window; skipping remaining wait"
                break
            fi
            sleep 3
            _esc=$((_esc + 3))
        done
    fi
else
    log_msg "--now set: skipping boot wait and 45s escape window"
fi

# --- Idempotency Check: Already Online ---
if is_ksu_online; then
    log_msg "KernelSU already online; resetting attempt counter and exiting"
    write_attempt 0
    cleanup_bootstrap
    exit 0
fi

# --- Circuit Breaker 3: Crash Strike Counter (>= 2 trips fuse) ---
COUNT=$(read_attempt)
if [ "$COUNT" -ge 2 ]; then
    log_msg "CRITICAL: BREAKER-3 tripped (.ksu_attempt=$COUNT >= 2), refusing to load kernelsu.ko!"
    release_mutex
    cleanup_bootstrap
    exit 1
fi

if [ ! -f "$KSU_KO" ]; then
    log_msg "ERROR: kernelsu.ko not found at $KSU_KO"
    release_mutex
    cleanup_bootstrap
    exit 1
fi

if ! extract_ksud; then
    log_msg "ERROR: could not find or extract libksud.so from KernelSU Manager"
    release_mutex
    cleanup_bootstrap
    exit 1
fi

# Increment strike counter and force sync BEFORE touching kernel memory.
NEXT_COUNT=$((COUNT + 1))
write_attempt "$NEXT_COUNT"
log_msg "strike counter armed: $COUNT -> $NEXT_COUNT (synced)"

# --- Load kernelsu.ko (idempotent if already present in /proc/modules) ---
INSMOD_RC=0
if grep -q '^kernelsu ' /proc/modules 2>/dev/null; then
    log_msg "kernelsu module already loaded in /proc/modules; skipping insmod"
else
    ORIG_KPTR=$(cat /proc/sys/kernel/kptr_restrict 2>/dev/null)
    [ -n "$ORIG_KPTR" ] || ORIG_KPTR=2
    KPTR_DIRTY=1
    echo 0 > /proc/sys/kernel/kptr_restrict 2>/dev/null

    log_msg "running: $KSUD insmod $KSU_KO"
    "$KSUD" insmod "$KSU_KO" >> "$LOG" 2>&1
    INSMOD_RC=$?

    echo "$ORIG_KPTR" > /proc/sys/kernel/kptr_restrict 2>/dev/null
    KPTR_DIRTY=0
    log_msg "insmod finished rc=$INSMOD_RC (kptr_restrict restored to $ORIG_KPTR)"
    dmesg 2>/dev/null | tail -n 200 >> "$APP_FILES/.dmesg.log" 2>/dev/null || true
fi

if [ "$INSMOD_RC" -ne 0 ]; then
    # EEXIST: the module hides itself from /proc/modules, so the "already loaded"
    # probe above cannot see it. If KernelSU already answers, this is a success
    # and must not burn a strike (two of those would trip the app's breaker).
    if is_ksu_online; then
        log_msg "insmod rc=$INSMOD_RC but KernelSU already responds; treating as loaded"
    else
        log_msg "ERROR: insmod failed rc=$INSMOD_RC; leaving strike counter at $NEXT_COUNT"
        release_mutex
        cleanup_bootstrap
        exit "$INSMOD_RC"
    fi
fi

# --- Trigger KernelSU boot stages in order ---
touch_lock_heartbeat
log_msg "stages begin uptime=$(cut -d' ' -f1 /proc/uptime 2>/dev/null)"
# KernelSU stages must run in the ksu domain, exactly like a normal boot
# (init execs ksud with seclabel u:r:ksu:s0). This handoff shell runs in
# init domain, where SELinux denies the metamodule loop mount
# ("mount: permission denied (are you root?)", avc init loop_device:blk_file
# ioctl). /system/bin/su is a virtual path synthesized by the kernel's
# su_compat feature and is not visible from init, but ksud itself can spawn a
# ksu-domain root shell: `ksud debug su` (verified on device: from shell
# domain it yields uid 0 in u:r:ksu:s0, and the same official commands there
# mount the image and apply overlays into init's mount namespace). Pipe the
# stage command through it, with a direct fallback if the shell exits bad.
# Execute a ksud stage in the ksu domain. This handoff shell runs in the init
# domain (started by the bootstrap usermodehelper), and init-domain processes
# are denied the metamodule loop mount ioctl and cannot read /data/adb/modules
# links; KernelSU's built-in "allow init ksu process *" rule makes runcon the
# clean way in. Fall back to direct if the context change is unavailable.
run_stage() {
    desc="$1"; shift
    if [ -x /system/bin/runcon ]; then
        log_msg "running in ksu domain: $desc"
        $RCK "$@" >> "$LOG" 2>&1
        rc=$?
        if [ "$rc" -eq 0 ]; then
            return 0
        fi
        log_msg "warn: ksu domain stage rc=$rc; retrying direct: $desc"
    fi
    log_msg "running: $desc"
    "$@" >> "$LOG" 2>&1
}
# Official late-load pipeline (metamount + post-mount + service +
# boot-completed, plus sepolicy/system.prop). With the custom-signed ko
# already loaded above, `ksud late-load` skips its embedded-ko load and runs
# the mount/stage pipeline (metamodule image mounts, overlays apply, manager
# restarts itself).
#
# Do NOT also call `ksud post-fs-data` here: on_post_fs_data() runs
# exec_mount_script + post-mount too, so calling both stacks the metamodule's
# overlay twice in one boot with the same upper/work (kernel logs "upperdir
# is in-use ... undefined behavior"). late-load is the single pipeline.
#
# This is the ONLY late-load of the boot. The result is published in
# .ksu_stages so the manager can tell "already done (with or without
# modules)" from "never ran" without guessing from /proc/1/mounts.
wait_ksud_late_load() {
    # `ksud late-load` calls utils::daemonize() (double-fork) before doing any
    # work, so the launched process returns rc=0 immediately while the
    # grandchild is still loading kernelsu.ko / mounting the metamodule /
    # running post-mount and service scripts. Polling its argv ("ksud
    # late-load ...") makes the handoff wait for the real pipeline before
    # judging the mount state: without this the verdict was written ~0.2s
    # before the mount script finished, recording mount=none/stacked=0 on a
    # boot that actually mounted the overlay (and closing the SELinux window
    # early if the stage scripts took longer).
    _w=0
    _limit="$1"
    while [ "$_w" -lt "$_limit" ]; do
        _alive=0
        for _d in /proc/[0-9]*; do
            _c=$(tr '\0' ' ' 2>/dev/null < "$_d/cmdline")
            case "$_c" in
                /data/adb/ksud\ late-load*|ksud\ late-load*) _alive=1; break ;;
            esac
        done
        [ "$_alive" -eq 0 ] && return 0
        touch_lock_heartbeat
        sleep 1
        _w=$((_w + 1))
    done
    log_msg "warn: ksud late-load still running after ${_limit}s wait"
    return 1
}

STAGES_RC=0
run_stage "$KSUD late-load --package-name $APP_PKG" "$KSUD" late-load --package-name "$APP_PKG" || STAGES_RC=$?
wait_ksud_late_load 60 || true
STAGES_MOUNT=$(overlay_state)
log_msg "stages done rc=$STAGES_RC overlay=$STAGES_MOUNT uptime=$(cut -d' ' -f1 /proc/uptime 2>/dev/null)"
write_stages "$STAGES_RC" "$STAGES_MOUNT"

# --- Keep-alive hardening (best effort, never fails the boot) ---
# Doze whitelist + background appops keep HyperOS from freezing the watchdog,
# and an explicit service start covers the case where the boot receiver was
# blocked. Both need Binder, so run them under u:r:shell:s0.
if [ -x /system/bin/cmd ]; then
    if $RC /system/bin/cmd deviceidle whitelist +"$APP_PKG" >/dev/null 2>&1; then
        log_msg "doze whitelist: $APP_PKG"
    else
        log_msg "warn: doze whitelist failed for $APP_PKG"
    fi
    $RC /system/bin/cmd appops set "$APP_PKG" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true
fi
# The service is not exported, so the shell cannot start it directly; poke the
# exported receiver instead (it starts the watchdog as the app itself).
if $RC /system/bin/am broadcast -a com.ghost.df.action.WAKE \
        -n "$APP_PKG/com.ghost.df.BootReceiver" >/dev/null 2>&1; then
    log_msg "watchdog wake broadcast sent"
else
    log_msg "warn: watchdog wake broadcast failed"
fi

# --- Survival Verification (30s) ---
# Keep the SELinux window open until the verdict is written: the strike counter
# reset has to land on disk, which is impossible once rmmod has closed it.
log_msg "waiting 30s survival check before clearing strike counter..."
_surv=0
while [ "$_surv" -lt 30 ]; do
    touch_lock_heartbeat
    sleep 5
    _surv=$((_surv + 5))
done

SURVIVED=1
if is_ksu_online; then
    write_attempt 0
    write_loaded
    log_msg "survival check passed and KSU online; .ksu_attempt reset to 0"
else
    SURVIVED=0
    log_msg "WARNING: survival check ended but KSU not online; keeping .ksu_attempt=$NEXT_COUNT"
fi

# Unload bootstrap LKM after the handoff completes (drops the lock first).
cleanup_bootstrap
log_msg "bootstrap cleanup done"

if [ "$SURVIVED" -eq 1 ]; then
    exit 0
fi
exit 1
