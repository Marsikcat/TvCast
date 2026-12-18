package com.neon.tvcast;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Pairing {
    private static final String PREFIX = "tvcast://pair/v1/";
    private static final Pattern CODE = Pattern.compile(
            Pattern.quote(PREFIX) + "([0-9.]{7,15})/([0-9]{6})");
    final String host;
    final String pin;

    private Pairing(String host, String pin) {
        this.host = host;
        this.pin = pin;
    }

    static String encode(String host, String pin) {
        return isV4(host) && pin.matches("[0-9]{6}") ? PREFIX + host + "/" + pin : null;
    }

    static Pairing decode(String raw) {
        Matcher match = CODE.matcher(raw);
        if (!match.matches() || !isV4(match.group(1))) return null;
        return new Pairing(match.group(1), match.group(2));
    }

    static boolean isV4(String host) {
        if (!host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        for (String part : host.split("\\.")) {
            if (Integer.parseInt(part) > 255) return false;
        }
        return true;
    }
}
