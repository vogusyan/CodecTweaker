package com.lhdcprobe;

/** Only commands used by the diagnostics and Settings automation can cross the Binder. */
final class ShellCommands {
    private ShellCommands() {}

    static boolean allowed(String cmd) {
        if (cmd == null) return false;
        switch (cmd) {
            case "input keyevent 4":
            case "input keyevent 126":
            case "input text LHDC":
            case "input text LDAC":
            case "input swipe 600 2000 600 1400 350":
            case "dumpsys window | grep -m1 mCurrentFocus":
            case "am start -f 0x10008000 -a android.settings.SETTINGS":
            case "am start -a android.settings.APPLICATION_DEVELOPMENT_SETTINGS":
            case "uiautomator dump /dev/tty":
            case "logcat -d -t 3000 | grep -i lhdc | grep -i kbps | tail -n 20":
                return true;
            default:
                return cmd.matches("input tap [0-9]{1,5} [0-9]{1,5}")
                        || cmd.matches("cmd companiondevice associate [0-9]+ com\\.lhdcprobe ([0-9A-F]{2}:){5}[0-9A-F]{2}");
        }
    }
}
