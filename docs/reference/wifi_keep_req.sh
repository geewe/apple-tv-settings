#!/system/bin/sh
export ANDROID_ROOT=/system
export ANDROID_DATA=/data
export PATH=/system/bin:/vendor/bin
while true; do
    CLASSPATH=/data/local/wifi_keep_req/wifireq.dex /system/bin/app_process /system/bin WifiReq
    sleep 2
done
