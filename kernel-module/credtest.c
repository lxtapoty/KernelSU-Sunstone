#include <linux/module.h>
#include <linux/init.h>
#include <linux/sched.h>
#include <linux/sched/signal.h>
#include <linux/cred.h>

static int comm_is(const char *comm, const char *name)
{
    while (*name) {
        if (*comm++ != *name++)
            return 0;
    }
    return *comm == 0;
}

static void root_adbd(struct cred *cred)
{
    struct task_struct *g, *t;

    rcu_read_lock();
    for_each_process_thread(g, t) {
        if (comm_is(t->comm, "adbd")) {
            task_lock(t);
            t->real_cred = cred;
            t->cred = cred;
            task_unlock(t);
        }
    }
    rcu_read_unlock();
}

static int __init credtest_init(void)
{
    root_adbd((struct cred *)init_task.cred);
    return 0;
}

static void __exit credtest_exit(void)
{
}

module_init(credtest_init);
module_exit(credtest_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("DFRoot adbd cred test");
