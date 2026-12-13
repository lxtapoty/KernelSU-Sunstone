#!/system/bin/sh
# Stop the current temporary root channel and remove its markers.
pkill -f toybox_vendor 2>/dev/null
pkill -f 'dfroot_cmd' 2>/dev/null
rm -f /dev/df23 /dev/df /dev/dfm0 /dev/dfm1 /dev/dfm2 /dev/dfm3 /dev/dfm4 /dev/dfm5 /dev/dfm6
rm -f /dev/dfme0 /dev/dfme1 /dev/dfme2 /dev/dfmw0 /dev/dfmw1
rm -f /dev/dfroot_root_proof /dev/dfroot_cmd /dev/dfroot_out /dev/dfroot_out2 /dev/dfroot_insmod.log
rmmod patcher3 2>/dev/null
rmmod patcher2 2>/dev/null
echo cleanup-done
