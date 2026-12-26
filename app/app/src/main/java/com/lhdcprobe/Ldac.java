package com.lhdcprobe;

/** AOSP LDAC quality indices and sample-rate masks. No Bluetooth permissions needed. */
final class Ldac {
    static final long BEST = 1000L;
    static final long ADAPTIVE = 1003L;
    static final int RATE_44_88 = 1 | 4;
    static final int RATE_48_96 = 2 | 8;
    static final int ALL_RATES = RATE_44_88 | RATE_48_96;

    private Ldac() {}

    static long quality(String key, String[] choices) {
        for (int i = 0; i < choices.length; i++) {
            if (choices[i].equals(key)) return BEST + i;
        }
        return BEST;
    }

    static int preferredRates(long quality, int supported) {
        int available = supported & ALL_RATES;
        if (quality != BEST || available == 0) return 0; // Keep the negotiated rate.
        if ((available & 8) != 0) return 8;
        if ((available & 2) != 0) return 2;
        return (available & 4) != 0 ? 4 : 1;
    }

    static boolean matches(long wanted, int wantedRates, long actual, int rate) {
        if (wanted != actual && !(wanted == ADAPTIVE && actual == 0)) return false;
        if (wanted != BEST || wantedRates == 0) return true;
        int family = (wantedRates & RATE_48_96) != 0 ? RATE_48_96 : RATE_44_88;
        return (family & rate) != 0;
    }

    static String nominal(long quality, int rate) {
        if (quality < BEST || quality >= ADAPTIVE) return null;
        int tier = (int) (quality - BEST);
        int high = 990 - 330 * tier;
        int low = 909 - 303 * tier;
        if (rate == 1 || rate == 4) return String.valueOf(low);
        if (rate == 2 || rate == 8) return String.valueOf(high);
        return high + "/" + low;
    }
}
