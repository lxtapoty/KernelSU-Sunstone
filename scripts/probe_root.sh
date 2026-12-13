#!/system/bin/sh
# Read-only probe of the temporary root environment.
id
cat /proc/self/attr/current
grep -E 'Cap(Inh|Prm|Eff|Bnd|Amb)|Seccomp' /proc/self/status
echo ---mounts---
mount | grep -E ' /system | /vendor | /product | /data | /dev ' | head -n 10
echo ---write---
for p in /system /vendor /product /data /dev; do
    if [ -w "$p" ]; then echo "$p writable"; else echo "$p not-writable"; fi
done
echo ---su---
ls -l /system/bin/su /system/xbin/su /data/adb 2>&1
echo ---cmd---
cmd activity get-current-user 2>&1
pm list packages 2>&1 | head -n 3
echo ---mounttest---
mkdir -p /data/local/tmp/mnttest
mount -t tmpfs tmpfs /data/local/tmp/mnttest 2>&1 && echo MOUNT_OK && umount /data/local/tmp/mnttest && echo UMOUNT_OK
rmdir /data/local/tmp/mnttest
echo ---ns---
readlink /proc/self/ns/mnt
readlink /proc/1/ns/mnt
echo ---modules---
cat /proc/modules | grep patcher
echo ---boot---
getprop ro.boot.verifiedbootstate
getprop ro.boot.flash.locked
getprop ro.boot.veritymode
