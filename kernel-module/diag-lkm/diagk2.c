#include <linux/module.h>
#include <linux/init.h>
#include <linux/kprobes.h>

static struct kprobe kp = {
    .symbol_name = "kallsyms_lookup_name",
};

static int __init diagk_init(void)
{
    return register_kprobe(&kp);
}

static void __exit diagk_exit(void)
{
    unregister_kprobe(&kp);
}

module_init(diagk_init);
module_exit(diagk_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("DFRoot kprobe diagnostic");
