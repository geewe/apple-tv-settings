#!/system/bin/sh
export PATH=/system/bin:/system/xbin:/vendor/bin:$PATH
i=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ $i -lt 120 ]; do
    sleep 1
    i=$((i+1))
done
sleep 30
for n in 1 2 3 4 5 6 7 8; do
    am start-foreground-service -n com.tvbox.appletvsettings/.CastService >/dev/null 2>&1
    sleep 12
    if ps -A -o NAME | grep -xq com.tvbox.appletvsettings; then
        break
    fi
    sleep 5
done
