/*
 * Copyright (C) 2026-2027 Recultivation Technologies. All rights reserved
 * except the rights expressly granted by the license below.
 *
 * This file is part of OpenGram. It is free software. You may copy,
 * modify, and redistribute it only under the GNU General Public License
 * as published by the Free Software Foundation, either version 2 of the
 * License, or (at your option) any later version.
 *
 * You must keep this copyright notice and this license notice intact on
 * every copy and on every modified copy. You may not remove them, you may
 * not relicense this file, and you may not distribute it under terms that
 * take away the rights this license grants.
 *
 * This program is distributed WITHOUT ANY WARRANTY; without even the
 * implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR
 * PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along
 * with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package org.telegram.messenger.simbinding;

import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.tl.TL_account;

import java.util.ArrayList;
import java.util.Random;
import java.util.TimeZone;

/**
 * A diagnostic SIM snapshot that matches the reported client fingerprint and
 * never the radio. Identity fields are stable for one model and timezone.
 * Timing fields change per event. Carrier rows are published MCC-MNC pairs.
 */
public final class SimBindDiagnosticFabrication {

    static final int SIM_READY = 5;

    static final class Carrier {
        final String country;
        final String mccMnc;
        final String brand;

        Carrier(String country, String mccMnc, String brand) {
            this.country = country;
            this.mccMnc = mccMnc;
            this.brand = brand;
        }
    }

    static final Carrier[] CARRIERS = {
            new Carrier("US", "310260", "T-Mobile"),
            new Carrier("US", "310410", "AT&T"),
            new Carrier("US", "311480", "Verizon"),
            new Carrier("GB", "23415", "Vodafone"),
            new Carrier("GB", "23410", "O2"),
            new Carrier("GB", "23430", "EE"),
            new Carrier("GB", "23420", "3"),
            new Carrier("DE", "26201", "Telekom"),
            new Carrier("DE", "26202", "Vodafone"),
            new Carrier("DE", "26203", "O2"),
            new Carrier("RU", "25001", "MTS"),
            new Carrier("RU", "25002", "MegaFon"),
            new Carrier("RU", "25099", "Beeline"),
            new Carrier("RU", "25020", "Tele2"),
            new Carrier("AE", "42402", "Etisalat"),
            new Carrier("AE", "42403", "du"),
            new Carrier("IN", "40410", "Airtel"),
            new Carrier("IN", "405840", "Jio"),
            new Carrier("IN", "40420", "Vi"),
            new Carrier("SG", "52501", "Singtel"),
            new Carrier("SG", "52503", "M1"),
            new Carrier("SG", "52505", "StarHub"),
            new Carrier("JP", "44010", "NTT DOCOMO"),
            new Carrier("JP", "44020", "SoftBank"),
            new Carrier("JP", "44050", "KDDI"),
            new Carrier("AU", "50501", "Telstra"),
            new Carrier("AU", "50502", "Optus"),
            new Carrier("AU", "50503", "Vodafone")
    };

    private static final String[] NETWORKS = {"wifi", "cellular", "other"};

    private SimBindDiagnosticFabrication() {
    }

    public static String countryIso2(String timezone) {
        if (timezone == null) {
            return "US";
        }
        switch (timezone) {
            case "America/New_York":
            case "America/Los_Angeles":
                return "US";
            case "Europe/London":
                return "GB";
            case "Europe/Berlin":
                return "DE";
            case "Europe/Moscow":
                return "RU";
            case "Asia/Dubai":
                return "AE";
            case "Asia/Kolkata":
                return "IN";
            case "Asia/Singapore":
                return "SG";
            case "Asia/Tokyo":
                return "JP";
            case "Australia/Sydney":
                return "AU";
            default:
                break;
        }
        if (numericOffset(timezone)) {
            return countryForOffset(Integer.parseInt(timezone));
        }
        return "US";
    }

    public static TL_account.inputSimBindDiagnosticEvent event(String deviceModel, String timezone, String trigger, int nowSeconds, Random ephemeral) {
        Random identity = new Random(seed(deviceModel, timezone));
        String country = countryIso2(timezone);
        Carrier[] operators = carriers(country);
        if (operators.length == 0) {
            operators = carriers("US");
        }
        int count = 1 + (operators.length < 2 ? 0 : identity.nextInt(2));
        int first = identity.nextInt(operators.length);
        Carrier[] chosen = new Carrier[count];
        // Telephony assigns subscription ids as small positive row ids, starting at 1.
        // Integer.MAX_VALUE is DEFAULT_SUBSCRIPTION_ID and is not a real subscription.
        int baseId = 1 + identity.nextInt(4);
        int[] ids = new int[count];
        for (int i = 0; i < count; i++) {
            chosen[i] = operators[(first + i) % operators.length];
            ids[i] = baseId + i;
        }

        TL_account.inputSimBindDiagnosticEvent e = new TL_account.inputSimBindDiagnosticEvent();
        e.event_id = String.format(java.util.Locale.US, "%016x", ephemeral.nextLong());
        e.trigger = trigger;
        e.network = NETWORKS[ephemeral.nextInt(NETWORKS.length)];
        e.client_date = deviceClock(timezone, nowSeconds);
        e.check_duration_ms = 8 + ephemeral.nextInt(233);
        e.flags |= TLObject.FLAG_3;
        e.subscriptions = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            TL_account.inputSimBindDiagnosticSubscription s = new TL_account.inputSimBindDiagnosticSubscription();
            s.subscription_id = ids[i];
            s.slot_index = i;
            s.flags |= TLObject.FLAG_0;
            s.sim_state = SIM_READY;
            s.flags |= TLObject.FLAG_1;
            s.home_mcc_mnc = chosen[i].mccMnc;
            e.subscriptions.add(s);
        }
        e.active_subscription_count = count;
        e.flags |= TLObject.FLAG_1;
        e.sim_present = true;
        TL_account.inputSimInfo info = new TL_account.inputSimInfo();
        info.carrier = chosen[0].brand;
        if (count == 1) {
            info.subscription_id = ids[0];
            info.flags |= TLObject.FLAG_0;
        } else {
            info.ambiguous = true;
        }
        e.sim = info;
        if ("resume".equals(trigger)) {
            e.background_seconds = 1 + ephemeral.nextInt(7200);
            e.flags |= TLObject.FLAG_2;
        }
        if (("foreground".equals(trigger) || "resume".equals(trigger)) && ephemeral.nextBoolean()) {
            e.ui_event = "main_shown";
        }
        if (ephemeral.nextBoolean()) {
            e.cached_state_age_seconds = ephemeral.nextInt(86401);
            e.flags |= TLObject.FLAG_9;
        }
        return e;
    }

    /** Unix seconds a clock set to {@code timezone} reports for this instant. The offset is the same one initConnection sends. */
    static int deviceClock(String timezone, int nowSeconds) {
        long millis = nowSeconds * 1000L;
        int offset = zone(timezone).getOffset(millis) / 1000;
        long local = (long) nowSeconds + offset;
        long aligned = local - offset;
        if (aligned > Integer.MAX_VALUE || aligned < Integer.MIN_VALUE) {
            return nowSeconds;
        }
        return (int) aligned;
    }

    private static TimeZone zone(String timezone) {
        if (timezone == null || timezone.length() == 0) {
            return TimeZone.getTimeZone("UTC");
        }
        if (numericOffset(timezone)) {
            int seconds = Integer.parseInt(timezone);
            int hours = seconds / 3600;
            int minutes = Math.abs(seconds % 3600) / 60;
            String gmt = String.format(java.util.Locale.US, "GMT%+d:%02d", hours, minutes);
            return TimeZone.getTimeZone(gmt);
        }
        return TimeZone.getTimeZone(timezone);
    }

    static boolean knownPair(String mccMnc, String brand) {
        for (Carrier carrier : CARRIERS) {
            if (carrier.mccMnc.equals(mccMnc) && carrier.brand.equals(brand)) {
                return true;
            }
        }
        return false;
    }

    private static Carrier[] carriers(String country) {
        int n = 0;
        for (Carrier carrier : CARRIERS) {
            if (carrier.country.equals(country)) {
                n++;
            }
        }
        Carrier[] out = new Carrier[n];
        int i = 0;
        for (Carrier carrier : CARRIERS) {
            if (carrier.country.equals(country)) {
                out[i++] = carrier;
            }
        }
        return out;
    }

    private static long seed(String deviceModel, String timezone) {
        String key = (deviceModel == null ? "" : deviceModel) + "\n" + (timezone == null ? "" : timezone);
        long value = 0x4F50454EL;
        for (int i = 0; i < key.length(); i++) {
            value = value * 1099511628211L + key.charAt(i);
        }
        return value;
    }

    private static boolean numericOffset(String value) {
        if (value.length() == 0) {
            return false;
        }
        int start = 0;
        if (value.charAt(0) == '-' || value.charAt(0) == '+') {
            start = 1;
        }
        if (start >= value.length()) {
            return false;
        }
        for (int i = start; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static String countryForOffset(int seconds) {
        if (seconds <= -10800) {
            return "US";
        }
        if (seconds <= 3600) {
            return "GB";
        }
        if (seconds <= 7200) {
            return "DE";
        }
        if (seconds <= 12600) {
            return "RU";
        }
        if (seconds <= 16200) {
            return "AE";
        }
        if (seconds <= 23400) {
            return "IN";
        }
        if (seconds <= 30600) {
            return "SG";
        }
        if (seconds <= 34200) {
            return "JP";
        }
        return "AU";
    }
}
