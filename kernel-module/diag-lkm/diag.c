#include <linux/module.h>
#include <linux/init.h>

static int __init diag_init(void)
{
    return 0;
}

static void __exit diag_exit(void)
{
}

module_init(diag_init);
module_exit(diag_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("DFRoot diagnostic module");
