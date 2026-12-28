# TapLink Helper (glasses)

The RayNeo launcher force-stops TapLink when it leaves the screen. This small app has no screen,
keeps running in the background, and opens TapLink when the phone controller's **Open TapLink**
button is pressed, waking the display first if needed: over Bluetooth, or over Wi-Fi (UDP 37695) when Bluetooth is down.

It also reports whether the glasses' display is on, so the phone button can read **Wake glasses**
and turn the display on after a power-button or timeout sleep. RayNeo firmware blocks that while
the glasses are off the head; only a hardware key wakes them then.

## One-time setup over adb

The helper has no screen to ask for permissions, so grant them and start it once:

```sh
G=<glasses serial>
adb -s $G install TaplinkX3-Helper.apk
adb -s $G shell pm grant com.TapLinkX3.helper.debug android.permission.BLUETOOTH_CONNECT
adb -s $G shell appops set com.TapLinkX3.helper.debug SYSTEM_ALERT_WINDOW allow
adb -s $G shell am start-foreground-service -n com.TapLinkX3.helper.debug/com.TapLinkX3.helper.HelperService
```

Use `com.TapLinkX3.helper` for the release build. After this it starts on every boot.
