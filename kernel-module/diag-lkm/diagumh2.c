#include <linux/module.h>
#include <linux/init.h>
#include <linux/kprobes.h>
#include <linux/kmod.h>

typedef unsigned long (*kallsyms_lookup_name_t)(const char *name);
typedef void *(*umh_setup_t)(const char *path, char **argv, char **envp, gfp_t gfp,
                             void *init, void *cleanup, void *data);
typedef int (*umh_exec_t)(void *info, int wait);

static int __init diagumh_init(void)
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
    if (!setup || !exec)
        return -EINVAL;
    info = setup(sh, argv, envp, GFP_KERNEL, NULL, NULL, NULL);
    if (!info)
        return -EINVAL;
    ((struct subprocess_info *)info)->path = sh;
    exec(info, UMH_WAIT_EXEC);
    return 0;
}

static void __exit diagumh_exit(void)
{
}

module_init(diagumh_init);
module_exit(diagumh_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("DFRoot UMH diagnostic 2");
