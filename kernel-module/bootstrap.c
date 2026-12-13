// SPDX-License-Identifier: GPL-2.0
/*
 * bootstrap.c - Minimal handoff LKM for KernelSU late-load.
 *
 * Unlike the legacy patcher3.c, this module:
 *   - NEVER patches avc_has_perm / avc_has_perm_noaudit (preserves SELinux)
 *   - NEVER creates /dev/dfm* or /dev/dfroot* device nodes
 *   - Launches ksu_boot.sh asynchronously via UMH_WAIT_EXEC (never UMH_WAIT_PROC,
 *     so the 45-second escape window inside ksu_boot.sh cannot block insmod or
 *     trigger a kernel hung_task panic)
 *   - Supports clean rmmod bootstrap after handoff completes.
 */

#include <linux/module.h>
#include <linux/init.h>
#include <linux/kprobes.h>
#include <linux/kmod.h>

typedef unsigned long (*kallsyms_lookup_name_t)(const char *name);
typedef void *(*umh_setup_t)(const char *path, char **argv, char **envp,
			     gfp_t gfp, void *init, void *cleanup, void *data);
typedef int (*umh_exec_t)(void *info, int wait);

static int __init bootstrap_init(void)
{
	struct kprobe kp = {
		.symbol_name = "kallsyms_lookup_name",
	};
	kallsyms_lookup_name_t lookup;
	umh_setup_t setup;
	umh_exec_t exec;
	void *info;
	static const char sh[] = "/system/bin/sh";
	static char *argv[] = {
		(char *)sh,
		"-c",
		/*
		 * Two possible hosts: the standalone com.ghost.df bootstrap app, and
		 * a KernelSU Manager patched with the same Java classes. Try ours
		 * first, then the manager's path, and only run what exists.
		 */
		"for d in /data/user/0/com.ghost.df/files"
		" /data/user/0/me.weishu.kernelsu/files; do"
		" if [ -f $d/ksu_boot.sh ]; then"
		" exec /system/bin/sh $d/ksu_boot.sh >/dev/null 2>&1 &"
		" fi; done",
		NULL,
	};
	static char *envp[] = {
		"HOME=/",
		"PATH=/sbin:/system/bin:/system/xbin:/vendor/bin",
		NULL,
	};

	if (register_kprobe(&kp) < 0)
		return -EINVAL;
	lookup = (kallsyms_lookup_name_t)kp.addr;
	unregister_kprobe(&kp);

	if (!lookup)
		return -EINVAL;

	setup = (umh_setup_t)lookup("call_usermodehelper_setup");
	exec = (umh_exec_t)lookup("call_usermodehelper_exec");
	if (!setup || !exec)
		return -ENOENT;

	info = setup(sh, argv, envp, GFP_KERNEL, NULL, NULL, NULL);
	if (!info)
		return -ENOMEM;

	/*
	 * CRITICAL: Must use UMH_WAIT_EXEC (never UMH_WAIT_PROC).
	 * ksu_boot.sh sleeps for a 45s boot-loop escape window; waiting for
	 * process exit would stall insmod and risk a hung_task kernel panic.
	 */
	exec(info, UMH_WAIT_EXEC);
	return 0;
}

static void __exit bootstrap_exit(void)
{
	/* Intentionally clean so ksu_boot.sh can safely rmmod bootstrap. */
}

module_init(bootstrap_init);
module_exit(bootstrap_exit);

MODULE_LICENSE("GPL");
MODULE_AUTHOR("DF Root");
MODULE_DESCRIPTION("Minimal handoff bootstrap for KernelSU late-load");
