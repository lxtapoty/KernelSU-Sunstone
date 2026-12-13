#include <linux/module.h>
#include <linux/init.h>
#include <linux/kprobes.h>

typedef unsigned long (*kallsyms_lookup_name_t)(const char *name);

static int __init seltest_init(void)
{
    struct kprobe kp = { .symbol_name = "kallsyms_lookup_name" };
    kallsyms_lookup_name_t lookup;
    unsigned long state;

    if (register_kprobe(&kp) < 0)
        return -EINVAL;
    lookup = (kallsyms_lookup_name_t)kp.addr;
    unregister_kprobe(&kp);
    state = lookup("selinux_state");
    if (!state)
        return -EINVAL;
    *(unsigned char *)state = 0;
    return 0;
}

static void __exit seltest_exit(void)
{
}

module_init(seltest_init);
module_exit(seltest_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("DFRoot SELinux state test");
