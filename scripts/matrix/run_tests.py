#!/usr/bin/env python3
"""Reboot keep-alive suite + module auto-mount matrix for KernelSU-Sunstone.

Runs on the PC (Windows/Linux) and drives the device over adb.

  python run_tests.py normal [count]   # plain reboots, no modules
  python run_tests.py complex          # 5 adverse-environment reboots
  python run_tests.py matrix           # 9 module/metamodule/image cases
  python run_tests.py all              # normal + complex + matrix + clean final

Every reboot waits for sys.boot_completed, root in u:r:ksu:s0, the boot
handoff verdict (.ksu_stages for this boot_id), bootstrap unload, then
records one JSON object into --out (JSONL) and prints a one-line summary.

Results rely only on read-only probes after boot; the only mutations are the
matrix fixture apply/reset commands and enabling/disabling airplane-mode /
low-power between complex reboots.
"""
import argparse
import json
import os
import re
import subprocess
import sys
import time
import pathlib

ADB = os.environ.get("ADB", r"E:\adbputty\app\adb.exe")
DEV = os.environ.get("DEV", "cec322d21222")
FILES = "/data/user/0/me.weishu.kernelsu/files"
MATRIX = "/data/local/tmp/df-matrix.sh"
PKG = "me.weishu.kernelsu"

OUT_DEFAULT = r"E:\GHostlock\ksu-artifacts\v60-tests"


def now():
    return time.strftime("%Y-%m-%d %H:%M:%S")


def run(args, timeout=40):
    try:
        p = subprocess.run(args, capture_output=True, timeout=timeout)
        return p.returncode, p.stdout.decode("utf-8", "replace"), p.stderr.decode("utf-8", "replace")
    except subprocess.TimeoutExpired as e:
        return 124, (e.stdout or b"").decode("utf-8", "replace"), "timeout"


def sh(cmd, timeout=40):
    rc, out, err = run([ADB, "-s", DEV, "shell", cmd], timeout)
    return (out + err).strip()


def su(cmd, timeout=40):
    # Wrap the command in double quotes; callers avoid unescaped double quotes.
    return sh('su -c "' + cmd.replace('"', '\\"') + '"', timeout)


def adb_reboot():
    run([ADB, "-s", DEV, "reboot"], timeout=30)


def manual_open_app(label=None):
    """Stand-in for the user tapping the KernelSU icon after boot.

    HyperOS dispatches BOOT_COMPLETED before AutoStartManagerService applies
    AppOps 10008 (verified: mode is ignore at broadcast time, allow ~12s
    later), so the boot receiver is rejected on this ROM. Per user direction,
    each boot is followed by a manual open (same effect as tapping the icon).
    Retry because right after boot_completed the activity can briefly fail to
    resolve / the user may still need an unlock swipe.
    """
    sh("input keyevent 224; sleep 1; wm dismiss-keyguard; input swipe 540 2200 540 800 200", timeout=20)
    out = ""
    for i in range(15):
        out = sh("am start -n me.weishu.kernelsu/me.weishu.kernelsu.ui.MainActivity", timeout=30)
        if "Starting:" in out and "Error" not in out:
            log("%s: manual open -> %s" % (label or "boot", out.replace("\n", " ")[:120]))
            return True
        if "Activity not started" in out and "Error" not in out:
            log("%s: manual open -> already running" % (label or "boot"))
            return True
        time.sleep(2)
    log("%s: manual open FAILED -> %s" % (label or "boot", out.replace("\n", " ")[:200]))
    return False


def log(msg):
    print("[%s] %s" % (now(), msg), flush=True)


def current_boot_id():
    return sh("cat /proc/sys/kernel/random/boot_id", timeout=10).strip()


def wait_boot_completed(old_boot_id, timeout=300):
    """Wait for a *new* boot, not the stale boot_completed of the boot we left."""
    t0 = time.time()
    last = ""
    while time.time() - t0 < timeout:
        out = sh("echo B=$(getprop sys.boot_completed); echo I=$(cat /proc/sys/kernel/random/boot_id)", timeout=10)
        m_b = re.search(r"B=(\S+)", out)
        m_i = re.search(r"I=([0-9a-f-]{36})", out)
        b = m_b.group(1) if m_b else ""
        i = m_i.group(1) if m_i else ""
        last = "B=%s I=%s" % (b, i)
        if b == "1" and i and i != old_boot_id:
            return True, round(time.time() - t0, 1), i
        time.sleep(3)
    return False, round(time.time() - t0, 1), ""


def wait_root(timeout=300):
    t0 = time.time()
    last = ""
    while time.time() - t0 < timeout:
        last = su("id", timeout=15)
        if "uid=0(root)" in last and "u:r:ksu:s0" in last:
            return True, round(time.time() - t0, 1), last
        time.sleep(5)
    return False, round(time.time() - t0, 1), last


def wait_verdict(boot_id, timeout=120):
    t0 = time.time()
    last = ""
    while time.time() - t0 < timeout:
        last = su("cat %s/.ksu_stages 2>/dev/null" % FILES, timeout=15)
        if ("boot_id=" + boot_id) in last:
            return True, last, round(time.time() - t0, 1)
        time.sleep(3)
    return False, last, round(time.time() - t0, 1)


def wait_bootstrap_gone(timeout=90):
    t0 = time.time()
    last = ""
    while time.time() - t0 < timeout:
        last = su("ls /sys/module/bootstrap 2>/dev/null || echo GONE", timeout=15)
        if "GONE" in last:
            return True, round(time.time() - t0, 1)
        time.sleep(3)
    return False, round(time.time() - t0, 1)


def parse_kv(text):
    d = {}
    for line in text.splitlines():
        if "=" in line:
            k, v = line.split("=", 1)
            d[k.strip()] = v.strip()
    return d


def parse_probe(text):
    d = {}
    for line in text.splitlines():
        if "=" in line:
            k, v = line.split("=", 1)
            d[k.strip()] = v.strip()
    return d


def line_count(path):
    txt = su("wc -l < %s 2>/dev/null || echo 0" % path, timeout=15)
    m = re.search(r"\d+", txt)
    return int(m.group(0)) if m else 0


def read_log_line_count_baselines():
    return {
        "ksuboot": line_count(FILES + "/.ksuboot.log"),
        "exploit": line_count(FILES + "/.exploit.log"),
    }


def tail_lines(path, start_line):
    # start_line = number of lines before the boot
    return su("tail -n +%d %s 2>/dev/null" % (start_line + 1, path), timeout=20)


def collect(label, case, baseline, expected=None):
    """Collect post-boot state. Assumes root + verdict + bootstrap gone already."""
    rec = {"label": label, "case": case, "time": now(), "checks": {}, "raw": {}}
    boot_id = sh("cat /proc/sys/kernel/random/boot_id", timeout=10).strip()
    rec["boot_id"] = boot_id
    rec["uptime"] = sh("cut -d. -f1 /proc/uptime", timeout=10).strip()

    verdict_txt = su("cat %s/.ksu_stages 2>/dev/null" % FILES)
    verdict = parse_kv(verdict_txt)
    rec["verdict"] = verdict
    rec["raw"]["verdict"] = verdict_txt

    rec["raw"]["probe"] = su("sh %s probe" % MATRIX)
    probe = parse_probe(rec["raw"]["probe"])
    rec["probe"] = probe

    rec["raw"]["root_ctx"] = su("cat /proc/self/attr/current")
    rec["raw"]["modules_kernelsu"] = su("grep -c '^kernelsu ' /proc/modules 2>/dev/null || echo 0")
    rec["raw"]["bootstrap"] = su("ls /sys/module/bootstrap 2>/dev/null || echo GONE")
    rec["raw"]["zombies"] = su("grep -l Z /proc/[0-9]*/stat 2>/dev/null | wc -l")
    rec["raw"]["panic_lines"] = su("dmesg | grep -c -e 'Unable to handle' -e 'Kernel panic' -e 'Internal error' -e 'begin_of_crash' -e 'Oops'")
    rec["raw"]["attempt"] = su("cat %s/.ksu_attempt 2>/dev/null" % FILES)
    rec["raw"]["loaded"] = su("cat %s/.ksu_loaded 2>/dev/null" % FILES)
    rec["raw"]["service_fg"] = sh("dumpsys activity services %s | grep -c isForeground=true" % PKG)
    rec["raw"]["job_persisted"] = sh("dumpsys jobscheduler | grep -A 30 'me.weishu.kernelsu/com.ghost.df.DfJobService' | grep -c PERSISTED")
    rec["raw"]["doze_whitelist"] = sh("dumpsys deviceidle whitelist | grep -c %s" % PKG)
    rec["raw"]["dfl_verdict"] = sh("logcat -d -s DFL | grep 'module stages:' | tail -n 5")
    rec["raw"]["dfl_fallback"] = sh("logcat -d -s DFL | grep -c 'no handoff verdict'")
    rec["raw"]["dfl_deployed"] = sh("logcat -d -s DFL | grep -c 'deployed asset'")
    rec["raw"]["dfl_boot_events"] = sh("logcat -d -s DFL | grep 'boot: event=broadcast' | tail -n 8")

    kblog = tail_lines(FILES + "/.ksuboot.log", baseline.get("ksuboot", 0))
    raw_kblog = kblog
    # Slice from the last "start pid=" so a failed previous boot (no su at
    # baseline time -> baseline=0) cannot inflate the late-load count.
    lines = kblog.splitlines()
    idx = -1
    for i, l in enumerate(lines):
        if "[ksu_boot] start pid=" in l:
            idx = i
    if idx >= 0:
        kblog = "\n".join(lines[idx:])
    rec["raw"]["ksuboot_boot"] = raw_kblog
    rec["ksuboot"] = {
        "ksu_domain_post_fs": kblog.count("running in ksu domain: /data/adb/ksud post-fs-data"),
        "ksu_domain_late_load": kblog.count("running in ksu domain: /data/adb/ksud late-load"),
        "old_ksu_shell": kblog.count("running via ksu shell"),
        "domain_warn": kblog.count("warn: ksu domain stage rc="),
        "stages_done": [l for l in kblog.splitlines() if "stages done" in l][-1:],
        "survival_ok": "survival check passed" in kblog,
        "bootstrap_cleanup": "bootstrap cleanup done" in kblog,
        "stale_lock": kblog.count("stale"),
    }
    rec["exploit_boot_tail"] = tail_lines(FILES + "/.exploit.log", baseline.get("exploit", 0))[-1200:]

    # expectations
    exp = expected or {}
    checks = {}

    def want(name, ok, detail=""):
        checks[name] = {"ok": bool(ok), "detail": detail}

    want("verdict_boot_id", verdict.get("boot_id") == boot_id, verdict.get("boot_id", ""))
    want("verdict_rc_0", verdict.get("rc") == "0", verdict.get("rc", ""))
    want("root_ksu_domain", su("id | head -n 1").startswith("uid=0(root)") and "u:r:ksu:s0" in rec["raw"]["root_ctx"], rec["raw"]["root_ctx"])
    # The matrix fixture mounts on /data/local/tmp/dfmnt/<part>, never on
    # /system (overmounting /system in init ns destabilised adbd on sunstone).
    want("no_ksu_mount_on_system", probe.get("ksu_system_mounts", "0") == "0", probe.get("ksu_system_mounts", "?"))
    want("kernelsu_loaded", rec["raw"]["modules_kernelsu"].strip() not in ("", "0"), rec["raw"]["modules_kernelsu"])
    want("bootstrap_gone", "GONE" in rec["raw"]["bootstrap"], rec["raw"]["bootstrap"])
    want("zombies_0", rec["raw"]["zombies"].strip() == "0", rec["raw"]["zombies"])
    want("no_panic", rec["raw"]["panic_lines"].strip() == "0", rec["raw"]["panic_lines"])
    want("attempt_0", rec["raw"]["attempt"].strip() == "0", rec["raw"]["attempt"])
    want("loaded_this_boot", rec["raw"]["loaded"].strip() == boot_id, rec["raw"]["loaded"])
    want("service_foreground", rec["raw"]["service_fg"].strip() not in ("", "0"), rec["raw"]["service_fg"])
    want("job_persisted", rec["raw"]["job_persisted"].strip() not in ("", "0"), rec["raw"]["job_persisted"])
    want("doze_whitelist", rec["raw"]["doze_whitelist"].strip() not in ("", "0"), rec["raw"]["doze_whitelist"])
    want("app_trusts_handoff", ("handoff verdict rc=0 mount=%s" % exp.get("mount", verdict.get("mount", "?"))) in rec["raw"]["dfl_verdict"]
         and "no second late-load" in rec["raw"]["dfl_verdict"], rec["raw"]["dfl_verdict"].splitlines()[-1:] )
    want("no_app_fallback", rec["raw"]["dfl_fallback"].strip() == "0", rec["raw"]["dfl_fallback"])

    want("ksu_domain_stages", rec["ksuboot"]["ksu_domain_post_fs"] == 0
         and rec["ksuboot"]["ksu_domain_late_load"] == 1
         and rec["ksuboot"]["old_ksu_shell"] == 0
         and rec["ksuboot"]["domain_warn"] == 0,
         "post_fs=%s (expect 0) late=%s old=%s warn=%s" % (rec["ksuboot"]["ksu_domain_post_fs"], rec["ksuboot"]["ksu_domain_late_load"],
                                              rec["ksuboot"]["old_ksu_shell"], rec["ksuboot"]["domain_warn"]))
    want("single_metamount", probe.get("meta_log", "").count("metamount start") <= 1,
         "starts=%d" % probe.get("meta_log", "").count("metamount start"))
    overlay_warn = su("dmesg | grep -c 'upperdir is in-use'")
    want("no_overlay_double_mount", overlay_warn.strip() == "0", overlay_warn)
    want("stages_done_rc0", any("stages done rc=0" in l for l in rec["ksuboot"]["stages_done"]), rec["ksuboot"]["stages_done"])
    # The post-rmmod "bootstrap cleanup done" log line is intentionally
    # unwritable (rmmod closes the SELinux write window), so survival is only
    # the survival-check line; bootstrap_gone is verified separately.
    want("survival_ok", rec["ksuboot"]["survival_ok"],
         "survival=%s" % rec["ksuboot"]["survival_ok"])

    if expected:
        if "mount" in exp:
            want("mount", verdict.get("mount") == exp["mount"], verdict.get("mount", ""))
        if "stacked" in exp:
            stacked = int(re.sub(r"\D", "", verdict.get("stacked", "0")) or "0")
            want("stacked", stacked >= exp["stacked"], verdict.get("stacked", ""))
        if "stacked_exact" in exp:
            stacked = int(re.sub(r"\D", "", verdict.get("stacked", "0")) or "0")
            want("stacked_exact", stacked == exp["stacked_exact"], verdict.get("stacked", ""))
        if "probe_file" in exp:
            want("probe_file", probe.get("probe_file") == exp["probe_file"], probe.get("probe_file", ""))
        if "probe_file2" in exp:
            want("probe_file2", probe.get("probe_file2") == exp["probe_file2"], probe.get("probe_file2", ""))
        if "stage_has" in exp:
            want("stage_has", exp["stage_has"] in probe.get("stage_log", ""), probe.get("stage_log", ""))
        if "meta_log_has" in exp:
            want("meta_log_has", exp["meta_log_has"] in probe.get("meta_log", ""), probe.get("meta_log", ""))

    rec["checks"] = checks
    rec["ok"] = all(c["ok"] for c in checks.values())
    rec["failed"] = [k for k, c in checks.items() if not c["ok"]]
    return rec


def reboot_cycle(label, case, pre=None, expected=None, baseline=None):
    if baseline is None:
        baseline = read_log_line_count_baselines()
    if pre:
        pre()
    old_boot = current_boot_id()
    log("reboot %s (from %s)" % (label, old_boot[:8]))
    adb_reboot()
    ok_boot, dt_boot, boot_id = wait_boot_completed(old_boot)
    log("%s: boot_completed=%s (%ss) new id=%s" % (label, ok_boot, dt_boot, boot_id[:8]))
    if not ok_boot:
        return {"label": label, "case": case, "ok": False, "failed": ["boot_completed"], "time": now()}
    manual_open_app(label)
    ok_root, dt_root, last_id = wait_root()
    log("%s: root=%s (%ss) %s" % (label, ok_root, dt_root, last_id[:60]))
    if not ok_root:
        return {"label": label, "case": case, "ok": False, "failed": ["root"], "time": now(), "boot_id": boot_id}
    ok_verdict, vtxt, dt_verdict = wait_verdict(boot_id)
    log("%s: verdict=%s (%ss) %s" % (label, ok_verdict, dt_verdict, vtxt.replace("\n", "; ")))
    ok_gone, dt_gone = wait_bootstrap_gone()
    log("%s: bootstrap_gone=%s (%ss)" % (label, ok_gone, dt_gone))
    exp = expected or {}
    want_verdict = "handoff verdict rc=0 mount=%s" % exp.get("mount", "none")
    app_verdict = ""
    t0 = time.time()
    while time.time() - t0 < 130:
        app_verdict = sh("logcat -d -s DFL | grep 'module stages: handoff verdict' | tail -n 1")
        if want_verdict in app_verdict:
            break
        time.sleep(4)
    log("%s: app_verdict=%s (%ss) %s" % (label, want_verdict in app_verdict, round(time.time() - t0, 1), app_verdict[-120:]))
    time.sleep(4)
    rec = collect(label, case, baseline, expected=expected)
    rec["timings"] = {"boot": dt_boot, "root": dt_root, "verdict": dt_verdict, "bootstrap_gone": dt_gone}
    rec["ok"] = rec["ok"] and ok_root and ok_verdict and ok_gone
    if not rec["ok"]:
        rec["failed"] = sorted(set(rec.get("failed", []) + ([] if ok_root else ["root"]) + ([] if ok_verdict else ["verdict"]) + ([] if ok_gone else ["bootstrap_gone"])))
    log("%s: %s%s" % (label, "PASS" if rec["ok"] else "FAIL", "" if rec["ok"] else " failed=" + ",".join(rec["failed"])))
    return rec


class Recorder:
    def __init__(self, path):
        self.path = pathlib.Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True)

    def save(self, rec):
        with self.path.open("a", encoding="utf-8") as f:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")


def do_normal(recorder, count=5):
    su("sh %s reset" % MATRIX)
    su("rm -f /data/local/tmp/dfmeta.log /data/local/tmp/dfprobe.stages")
    time.sleep(1)
    results = []
    for i in range(1, count + 1):
        rec = reboot_cycle("normal-%d" % i, "zero", expected={"mount": "none", "stacked_exact": 0, "probe_file": "MISSING"})
        recorder.save(rec)
        results.append(rec)
    return results


def do_complex(recorder):
    results = []

    def pre_e1():
        sh("am force-stop %s" % PKG)
        sh("input keyevent 223")
        time.sleep(2)

    def pre_e2():
        sh("cmd connectivity airplane-mode enable")
        sh("input keyevent 223")
        time.sleep(2)

    def pre_e3():
        sh("dumpsys deviceidle force-idle")
        sh("settings put global low_power 1")
        sh("input keyevent 223")
        time.sleep(2)

    def pre_e4():
        sh("cmd connectivity airplane-mode enable")
        sh("am force-stop %s" % PKG)
        sh("dumpsys deviceidle force-idle")
        sh("input keyevent 223")
        time.sleep(2)

    seq = [
        ("complex-1-force-stop-screenoff", pre_e1, None),
        ("complex-2-airplane-offline", pre_e2, lambda: (sh("cmd connectivity airplane-mode disable"), sh("input keyevent 224"))),
        ("complex-3-doze-lowpower", pre_e3, lambda: (sh("settings put global low_power 0"), sh("dumpsys deviceidle unforce"), sh("input keyevent 224"))),
        ("complex-4-combined", pre_e4, lambda: (sh("cmd connectivity airplane-mode disable"), sh("dumpsys deviceidle unforce"), sh("input keyevent 224"))),
    ]
    base = {"mount": "none", "stacked_exact": 0, "probe_file": "MISSING"}
    for label, pre, post in seq:
        rec = reboot_cycle(label, "zero", pre=pre, expected=base)
        recorder.save(rec)
        results.append(rec)
        if post:
            post()
            time.sleep(2)

    # complex-5: interrupt the previous handoff mid escape-window (stale lock takeover)
    label = "complex-5-stale-lock-interrupt"
    baseline = read_log_line_count_baselines()
    old_boot = current_boot_id()
    log("reboot %s (first leg: interrupt at boot_completed+70s, from %s)" % (label, old_boot[:8]))
    adb_reboot()
    ok_boot, dt_boot, id1 = wait_boot_completed(old_boot)
    ok_boot2 = False
    if ok_boot:
        manual_open_app(label + "-leg1")
        time.sleep(70)
        adb_reboot()
        ok_boot2, dt_boot2, boot_id = wait_boot_completed(id1)
        log("%s: second boot_completed=%s (%ss) new id=%s" % (label, ok_boot2, dt_boot2, boot_id[:8]))
        if ok_boot2:
            manual_open_app(label + "-leg2")
    if not ok_boot2:
        rec = {"label": label, "case": "zero", "ok": False, "failed": ["boot_completed"], "time": now()}
        recorder.save(rec)
        results.append(rec)
        return results
    ok_root, dt_root, last_id = wait_root()
    ok_verdict, vtxt, dt_verdict = wait_verdict(boot_id)
    ok_gone, dt_gone = wait_bootstrap_gone()
    log("%s: root=%s (%ss) verdict=%s bootstrap_gone=%s" % (label, ok_root, dt_root, ok_verdict, ok_gone))
    t0 = time.time()
    while time.time() - t0 < 130:
        if "handoff verdict rc=0 mount=none" in sh("logcat -d -s DFL | grep 'module stages: handoff verdict' | tail -n 1"):
            break
        time.sleep(4)
    rec = collect(label, "zero", baseline, expected=base)
    rec["timings"] = {"root": dt_root, "verdict": dt_verdict, "bootstrap_gone": dt_gone}
    rec["ok"] = rec["ok"] and ok_root and ok_verdict and ok_gone
    if not rec["ok"]:
        rec["failed"] = sorted(set(rec.get("failed", []) + ([] if ok_root else ["root"]) + ([] if ok_verdict else ["verdict"]) + ([] if ok_gone else ["bootstrap_gone"])))
    recorder.save(rec)
    results.append(rec)
    log("%s: %s%s" % (label, "PASS" if rec["ok"] else "FAIL", "" if rec["ok"] else " failed=" + ",".join(rec["failed"])))
    return results


CASES = [
    ("zero", {"mount": "none", "stacked_exact": 0, "probe_file": "MISSING", "probe_file2": "MISSING"}),
    ("modonly", {"mount": "none", "stacked_exact": 0, "probe_file": "MISSING", "probe_file2": "MISSING"}),
    ("metaonly", {"mount": "none", "stacked_exact": 0, "probe_file": "MISSING", "probe_file2": "MISSING"}),
    ("metadir", {"mount": "overlay", "stacked": 1, "probe_file": "dfprobe-ok", "probe_file2": "MISSING",
                  "stage_has": "dfprobe post-mount", "meta_log_has": "mounted system"}),
    ("metaimg", {"mount": "overlay", "stacked": 1, "probe_file": "dfprobe-img-ok", "probe_file2": "MISSING",
                  "stage_has": "dfprobe post-mount", "meta_log_has": "mounted system"}),
    ("metadis", {"mount": "none", "stacked_exact": 0, "probe_file": "MISSING", "probe_file2": "MISSING"}),
    ("metaskip", {"mount": "none", "stacked_exact": 0, "probe_file": "MISSING", "probe_file2": "MISSING"}),
    ("metabroken", {"mount": "none", "stacked_exact": 0, "probe_file": "MISSING", "probe_file2": "MISSING"}),
    ("meta2", {"mount": "overlay", "stacked": 1, "probe_file": "dfprobe-ok", "probe_file2": "dfprobe2-ok",
                "stage_has": "dfprobe post-mount", "meta_log_has": "mounted system"}),
]


def do_matrix(recorder):
    results = []
    for case, expected in CASES:
        pre = None
        label = "matrix-" + case
        def make_pre(c=case):
            def p():
                out = su("sh %s apply %s" % (MATRIX, c))
                log("%s: apply %s" % (label, out.replace("\n", " ")))
                time.sleep(1)
            return p
        rec = reboot_cycle(label, case, pre=make_pre(case), expected=expected)
        recorder.save(rec)
        results.append(rec)
    return results


def final_clean(recorder):
    label = "final-clean-baseline"
    baseline = read_log_line_count_baselines()
    su("sh %s reset" % MATRIX)
    su("rm -f /data/local/tmp/dfmeta.log /data/local/tmp/dfprobe.stages")
    time.sleep(1)
    rec = reboot_cycle(label, "zero", expected={"mount": "none", "stacked_exact": 0, "probe_file": "MISSING"})
    recorder.save(rec)
    return [rec]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("mode", choices=["normal", "complex", "matrix", "all"])
    ap.add_argument("--count", type=int, default=5)
    ap.add_argument("--out", default=OUT_DEFAULT)
    args = ap.parse_args()
    outdir = pathlib.Path(args.out)
    outdir.mkdir(parents=True, exist_ok=True)
    rec_path = outdir / ("results_%s_%s.jsonl" % (args.mode, time.strftime("%Y%m%d-%H%M%S")))
    recorder = Recorder(rec_path)
    log("adb=%s dev=%s out=%s" % (ADB, DEV, rec_path))
    results = []
    if args.mode in ("normal", "all"):
        results += do_normal(recorder, args.count)
    if args.mode in ("complex", "all"):
        results += do_complex(recorder)
    if args.mode in ("matrix", "all"):
        results += do_matrix(recorder)
    if args.mode == "all":
        results += final_clean(recorder)
    passed = sum(1 for r in results if r.get("ok"))
    failed = [r for r in results if not r.get("ok")]
    log("DONE %d/%d passed; results=%s" % (passed, len(results), rec_path))
    for r in failed:
        log("FAIL %s: %s" % (r.get("label"), ",".join(r.get("failed", []))))
    return 0 if not failed else 1


if __name__ == "__main__":
    sys.exit(main())
