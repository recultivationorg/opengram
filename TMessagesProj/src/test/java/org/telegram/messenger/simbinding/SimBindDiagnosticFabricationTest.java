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

import org.junit.Test;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.tl.TL_account;

import java.util.Calendar;
import java.util.Random;
import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

public class SimBindDiagnosticFabricationTest {

    @Test
    public void timezoneSelectsThatCountrysCarriers() {
        assertEquals("DE", SimBindDiagnosticFabrication.countryIso2("Europe/Berlin"));
        assertEquals("IN", SimBindDiagnosticFabrication.countryIso2("Asia/Kolkata"));
        assertEquals("US", SimBindDiagnosticFabrication.countryIso2("America/Los_Angeles"));
        assertEquals("GB", SimBindDiagnosticFabrication.countryIso2("0"));
        TL_account.inputSimBindDiagnosticEvent event = SimBindDiagnosticFabrication.event(
                "GooglePixel 8", "Europe/Berlin", "login", 1_700_000_000, new Random(1));
        assertEquals("DE", countryOf(event));
        for (TL_account.inputSimBindDiagnosticSubscription subscription : event.subscriptions) {
            assertTrue(subscription.home_mcc_mnc.matches("[0-9]{5,6}"));
            assertEquals(SimBindDiagnosticFabrication.SIM_READY, subscription.sim_state);
            assertTrue(subscription.slot_index >= 0 && subscription.slot_index <= 7);
            assertTrue(SimBindDiagnosticFabrication.knownPair(subscription.home_mcc_mnc, brandOf(subscription.home_mcc_mnc)));
        }
        assertTrue(SimBindDiagnosticFabrication.knownPair(event.subscriptions.get(0).home_mcc_mnc, event.sim.carrier));
    }

    @Test
    public void everyFingerprintClaimsAtLeastOneReadySim() {
        String[] zones = {
                "America/New_York", "America/Los_Angeles", "Europe/London", "Europe/Berlin",
                "Europe/Moscow", "Asia/Dubai", "Asia/Kolkata", "Asia/Singapore", "Asia/Tokyo",
                "Australia/Sydney", "0", null
        };
        for (String zone : zones) {
            TL_account.inputSimBindDiagnosticEvent event = SimBindDiagnosticFabrication.event(
                    "GooglePixel 8", zone, "foreground", 1_700_000_000, new Random(2));
            assertTrue(event.sim_present);
            assertTrue(event.active_subscription_count >= 1);
            assertFalse(event.subscriptions.isEmpty());
            assertEquals(event.active_subscription_count, event.subscriptions.size());
            assertEquals(SimBindDiagnosticFabrication.SIM_READY, event.subscriptions.get(0).sim_state);
            assertTrue(event.sim != null);
        }
    }

    @Test
    public void sameFingerprintKeepsTheSameSim() {
        TL_account.inputSimBindDiagnosticEvent first = SimBindDiagnosticFabrication.event(
                "samsungSM-S928B", "Asia/Tokyo", "foreground", 1_700_000_000, new Random(3));
        TL_account.inputSimBindDiagnosticEvent second = SimBindDiagnosticFabrication.event(
                "samsungSM-S928B", "Asia/Tokyo", "background", 1_700_000_100, new Random(9));
        assertEquals(first.subscriptions.size(), second.subscriptions.size());
        assertEquals(first.active_subscription_count, first.subscriptions.size());
        assertTrue(first.sim_present);
        for (int i = 0; i < first.subscriptions.size(); i++) {
            assertEquals(first.subscriptions.get(i).subscription_id, second.subscriptions.get(i).subscription_id);
            assertEquals(first.subscriptions.get(i).home_mcc_mnc, second.subscriptions.get(i).home_mcc_mnc);
            assertTrue(first.subscriptions.get(i).subscription_id >= 1 && first.subscriptions.get(i).subscription_id <= 8);
            assertEquals(i, first.subscriptions.get(i).slot_index);
        }
        if (first.subscriptions.size() == 2) {
            assertTrue(first.subscriptions.get(0).subscription_id < first.subscriptions.get(1).subscription_id);
        }
        assertNotEquals(first.event_id, second.event_id);
        if (first.subscriptions.size() == 1) {
            assertFalse(first.sim.ambiguous);
            assertEquals(first.subscriptions.get(0).subscription_id, first.sim.subscription_id);
        } else {
            assertTrue(first.sim.ambiguous);
            assertNotEquals(first.subscriptions.get(0).home_mcc_mnc, first.subscriptions.get(1).home_mcc_mnc);
        }
    }

    @Test
    public void eventRoundTrips() {
        TL_account.inputSimBindDiagnosticEvent event = SimBindDiagnosticFabrication.event(
                "GooglePixel 9", "Asia/Kolkata", "resume", 1_700_000_000, new Random(4));
        SerializedData data = new SerializedData();
        event.serializeToStream(data);
        SerializedData input = new SerializedData(data.toByteArray());
        TL_account.inputSimBindDiagnosticEvent back = TL_account.inputSimBindDiagnosticEvent.TLdeserialize(input, input.readInt32(true), true);
        assertEquals(event.event_id, back.event_id);
        assertEquals(event.trigger, back.trigger);
        assertEquals(event.subscriptions.size(), back.subscriptions.size());
        assertEquals(event.subscriptions.get(0).home_mcc_mnc, back.subscriptions.get(0).home_mcc_mnc);
        assertEquals(event.sim.carrier, back.sim.carrier);
        assertTrue(back.background_seconds >= 1 && back.background_seconds <= 7200);
        assertEquals(1_700_000_000, event.client_date);
        assertLocalClock(event.client_date, "Asia/Kolkata");
        TL_account.inputSimBindDiagnosticEvent berlin = SimBindDiagnosticFabrication.event(
                "GooglePixel 9", "Europe/Berlin", "foreground", 1_700_000_000, new Random(4));
        assertEquals(event.client_date, berlin.client_date);
        assertLocalClock(berlin.client_date, "Europe/Berlin");
        data.cleanup();
        input.cleanup();
    }

    private static void assertLocalClock(int clientDate, String timezone) {
        TimeZone zone = TimeZone.getTimeZone(timezone);
        Calendar clock = Calendar.getInstance(zone);
        clock.setTimeInMillis(clientDate * 1000L);
        Calendar expected = Calendar.getInstance(zone);
        expected.setTimeInMillis(1_700_000_000L * 1000L);
        assertEquals(expected.get(Calendar.HOUR_OF_DAY), clock.get(Calendar.HOUR_OF_DAY));
        assertEquals(expected.get(Calendar.MINUTE), clock.get(Calendar.MINUTE));
    }

    private static String countryOf(TL_account.inputSimBindDiagnosticEvent event) {
        String mcc = event.subscriptions.get(0).home_mcc_mnc.substring(0, 3);
        for (SimBindDiagnosticFabrication.Carrier carrier : SimBindDiagnosticFabrication.CARRIERS) {
            if (carrier.mccMnc.startsWith(mcc) && carrier.brand.equals(event.sim.carrier)) {
                return carrier.country;
            }
        }
        return "";
    }

    private static String brandOf(String mccMnc) {
        for (SimBindDiagnosticFabrication.Carrier carrier : SimBindDiagnosticFabrication.CARRIERS) {
            if (carrier.mccMnc.equals(mccMnc)) {
                return carrier.brand;
            }
        }
        return "";
    }
}
