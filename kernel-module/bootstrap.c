// SPDX-License-Identifier: GPL-2.0
/*
 * bootstrap.c - SELinux window + handoff LKM for KernelSU late-load.
 *
 * The handoff script (ksu_boot.sh) must run as uid 0 from a real root context.
 * KernelSU cannot be installed from a dirty app process, and call_usermodehelper
 * is refused by SELinux on this device (init may not execute app_data_file).
 *
 * This module therefore does exactly one thing: it opens a *time-boxed* SELinux
 * window so the already-rooted caller can exec the script itself.
 *
 *   - patches avc_has_perm() / avc_has_perm_noaudit() to return 0
 *   - the original instructions are saved and written back when either
 *       * the module is removed (ksu_boot.sh rmmod's it after handoff), or
 *       * the fallback timer expires (DF_WINDOW_MS), whichever comes first
 *
 * Unlike the legacy patcher3.ko the relaxation is never permanent: if the
 * script hangs, dies, or is never started, SELinux returns to enforcing
 * behaviour on its own.
 *
 * The caller (libcxx.S shellcode) waits for insmod to finish and only then
 * execve()s "/system/bin/sh -c ... ksu_boot.sh", so the window is guaranteed
 * to be open before the script touches anything.
 */

#include <linux/module.h>
#include <linux/init.h>
#include <linux/kprobes.h>
#include <linux/workqueue.h>
#include <linux/jiffies.h>

typedef unsigned long (*kallsyms_lookup_name_t)(const char *name);
typedef int (*insn_patch_t)(void *addrs[], u32 insns[], int cnt);

/*
 * ksu_boot.sh unloads this module as soon as the handoff is done, and module
 * exit closes the window immediately. The timer is only a backstop for the
 * case where the script dies before it gets there, so it is deliberately long
 * enough to cover a device that is woken by BOOT_COMPLETED but stays locked
 * (the script waits for FBE/CE availability first).
 */
#define DF_WINDOW_MS	1800000	/* 30 minutes */

struct df_patch {
	void *fn;
	u32 orig[3];
	bool active;
};

static insn_patch_t df_insn_patch_text;
static struct df_patch df_avc[2];
static struct delayed_work df_restore_work;

/*
 * Replace the first three instructions with
 *   bti c ; mov x0, #0 ; ret
 * so every permission check reports success.
 */
static __nocfi int df_open(struct df_patch *p)
{
	void *addrs[3];
	u32 insns[3] = { 0xD503245F, 0xD2800000, 0xD65F03C0 };
	const u32 *cur = (const u32 *)p->fn;

	p->orig[0] = cur[0];
	p->orig[1] = cur[1];
	p->orig[2] = cur[2];

	addrs[0] = p->fn;
	addrs[1] = (u8 *)p->fn + 4;
	addrs[2] = (u8 *)p->fn + 8;

	if (df_insn_patch_text(addrs, insns, 3))
		return -EIO;

	p->active = true;
	return 0;
}

static __nocfi void df_close(struct df_patch *p)
{
	void *addrs[3];

	if (!p->active)
		return;

	addrs[0] = p->fn;
	addrs[1] = (u8 *)p->fn + 4;
	addrs[2] = (u8 *)p->fn + 8;

	if (df_insn_patch_text(addrs, p->orig, 3))
		pr_warn("bootstrap: failed to restore %px\n", p->fn);
	else
		p->active = false;
}

static void df_restore_work_fn(struct work_struct *w)
{
	df_close(&df_avc[0]);
	df_close(&df_avc[1]);
	pr_info("bootstrap: SELinux window closed by fallback timer\n");
}

static int __init bootstrap_init(void)
{
	struct kprobe kp = {
		.symbol_name = "kallsyms_lookup_name",
	};
	kallsyms_lookup_name_t lookup;

	if (register_kprobe(&kp) < 0)
		return -EINVAL;
	lookup = (kallsyms_lookup_name_t)kp.addr;
	unregister_kprobe(&kp);
	if (!lookup)
		return -EINVAL;

	/*
	 * The kernel symbol is aarch64_insn_patch_text(); the legacy
	 * patcher3.ko looked up exactly this name. Getting it wrong only shows
	 * up as a failed insmod, so build_bootstrap.sh cross-checks every
	 * runtime lookup against kernel-env/kallsyms.txt.
	 */
	df_insn_patch_text = (insn_patch_t)lookup("aarch64_insn_patch_text");
	if (!df_insn_patch_text) {
		pr_err("bootstrap: aarch64_insn_patch_text not found\n");
		return -ENOENT;
	}

	df_avc[0].fn = (void *)lookup("avc_has_perm");
	df_avc[1].fn = (void *)lookup("avc_has_perm_noaudit");
	if (!df_avc[0].fn || !df_avc[1].fn) {
		pr_err("bootstrap: avc_has_perm symbols not found\n");
		return -ENOENT;
	}

	if (df_open(&df_avc[0]) || df_open(&df_avc[1])) {
		pr_err("bootstrap: failed to patch avc_has_perm\n");
		df_close(&df_avc[0]);
		df_close(&df_avc[1]);
		return -EIO;
	}

	INIT_DELAYED_WORK(&df_restore_work, df_restore_work_fn);
	schedule_delayed_work(&df_restore_work, msecs_to_jiffies(DF_WINDOW_MS));

	pr_info("bootstrap: SELinux window open (%u s)\n", DF_WINDOW_MS / 1000);
	return 0;
}

static void __exit bootstrap_exit(void)
{
	cancel_delayed_work_sync(&df_restore_work);
	df_close(&df_avc[0]);
	df_close(&df_avc[1]);
	pr_info("bootstrap: SELinux window closed\n");
}

module_init(bootstrap_init);
module_exit(bootstrap_exit);

MODULE_LICENSE("GPL");
MODULE_AUTHOR("DF Root");
MODULE_DESCRIPTION("Time-boxed SELinux window for KernelSU late-load handoff");
