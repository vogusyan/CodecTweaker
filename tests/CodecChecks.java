package com.lhdcprobe;

/** Run on the host against the compiled release classes and the Android SDK. */
public final class CodecChecks {
    private static int checks;
    private static void check(boolean ok, String description) {
        if (!ok) throw new AssertionError(description);
        checks++;
    }

    public static void main(String[] args) {
        check(DirectorCore.codecTypeFor("LDAC") == 4, "LDAC type");
        check(DirectorCore.s1For("LDAC", Config.defaultQualityFor("LDAC")) == 1000L, "best by default");
        for (int index = 0; index < 4; index++) {
            check(DirectorCore.s1For("LDAC", Config.LDAC_QUALITY[index]) == 1000L + index, "LDAC preset " + index);
        }
        check(DirectorCore.s1For("LHDC V3/V4", Config.DEFAULT_QUALITY) == 0x8003L, "LHDC preserved");
        check(DirectorCore.s1For("LHDC V5", Config.LHDC_QUALITY[4]) == 0x8004L, "LHDC adaptive");
        int preferred = Ldac.preferredRates(1000, 15);
        check(preferred == 8, "prefer 96 kHz");
        check(Ldac.preferredRates(1000, 3) == 2, "48 kHz also supports 990");
        check(Ldac.preferredRates(1000, 1) == 1, "44.1 kHz only");
        check(Ldac.preferredRates(1003, 15) == 0, "leave adaptive sample rate unchanged");
        check(Ldac.matches(1000, preferred, 1000, 2), "accept 48 kHz for 990");
        check(!Ldac.matches(1000, preferred, 1000, 1), "reject fallback to 909 when 990 supported");
        check(!Ldac.matches(1000, preferred, 1003, 8), "detect adaptive fallback");
        check(!Ldac.matches(1000, preferred, 1001, 8), "detect 660 fallback");
        check(!Ldac.matches(1000, preferred, 0x3e80, 8), "reject hex prefix");
        check(Ldac.matches(1003, 0, 0, 1), "default adaptive mode");
        check("909".equals(Ldac.nominal(1000, 4)), "88.2 kHz");
        check("990".equals(Ldac.nominal(1000, 8)), "96 kHz");
        check("606".equals(Ldac.nominal(1001, 1)), "44.1 kHz balanced");
        check("990/909".equals(Ldac.nominal(1000, 0)), "unknown rate");
        check(Ldac.nominal(1003, 8) == null, "adaptive has no fixed rate");
        check("AB:CD:EF:12:34:56".equals(Config.normalizeMac("ab-cd-ef-12-34-56")), "MAC normalization");
        check(Config.normalizeMac("ZZ:00:00:00:00:00") == null, "reject invalid MAC");
        check(ShellCommands.allowed("cmd companiondevice associate 0 com.lhdcprobe AB:CD:EF:12:34:56"), "CDM");
        check(ShellCommands.allowed("input tap 240 1240"), "settings tap");
        check(!ShellCommands.allowed("input tap 1 2; echo unexpected"), "no command chaining");
        check(!ShellCommands.allowed("cmd companiondevice associate 0 other.app AB:CD:EF:12:34:56"), "package check");
        System.out.println(checks + " checks passed");
    }
}
