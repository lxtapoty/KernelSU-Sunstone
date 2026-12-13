#include <linux/module.h>
#include <linux/init.h>
#include <linux/kprobes.h>
#include <linux/kmod.h>
#include <linux/moduleparam.h>

typedef unsigned long (*kallsyms_lookup_name_t)(const char *name);
typedef void *(*umh_setup_t)(const char *path, char **argv, char **envp, gfp_t gfp,
                             void *init, void *cleanup, void *data);
typedef int (*umh_exec_t)(void *info, int wait);

static int setup_ok = -1;
module_param(setup_ok, int, 0444);
static int umh_ret = -12345;
module_param(umh_ret, int, 0444);
static int lookup_ok = -1;
module_param(lookup_ok, int, 0444);

static int __init diagumh3_init(void)
{
    struct kprobe kp = { .symbol_name = "kallsyms_lookup_name" };
    kallsyms_lookup_name_t lookup;
    umh_setup_t setup;
    umh_exec_t exec;
    void *info;
    static const char sh[] = "/system/bin/sh";
    static char *argv[] = { (char *)sh, "-c",
        "echo -n 'u:r:init:s0' > /proc/self/attr/exec; "
        "exec /system/bin/sh -c 'id > /data/local/tmp/df_umh_ok; "
        "getenforce >> /data/local/tmp/df_umh_ok'", NULL };
    static char *envp[] = { "PATH=/system/bin", NULL };

    if (register_kprobe(&kp) < 0)
        return -EINVAL;
    lookup = (kallsyms_lookup_name_t)kp.addr;
    unregister_kprobe(&kp);
    setup = (umh_setup_t)lookup("call_usermodehelper_setup");
    exec = (umh_exec_t)lookup("call_usermodehelper_exec");
    lookup_ok = (setup && exec) ? 1 : 0;
    if (!setup || !exec)
        return 0;
    info = setup(sh, argv, envp, GFP_KERNEL, NULL, NULL, NULL);
    setup_ok = info ? 1 : 0;
    if (info) {
        ((struct subprocess_info *)info)->path = sh;
        umh_ret = exec(info, UMH_WAIT_EXEC);
    }
    return 0;
}

static void __exit diagumh3_exit(void)
{
}

module_init(diagumh3_init);
module_exit(diagumh3_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("DFRoot UMH diagnostic 3");
