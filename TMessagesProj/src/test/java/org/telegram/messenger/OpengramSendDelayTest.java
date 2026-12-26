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

package org.telegram.messenger;

import org.junit.Before;
import org.junit.Test;

import java.security.SecureRandom;
import java.util.ArrayList;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class OpengramSendDelayTest {

    private FakeDelay delays;
    private FakeScheduler scheduler;
    private FakePolicy policy;
    private OpengramSendDelay.Engine engine;

    @Before
    public void setUp() {
        delays = new FakeDelay();
        scheduler = new FakeScheduler();
        policy = new FakePolicy();
        engine = new OpengramSendDelay.Engine(delays, scheduler, policy);
    }

    @Test
    public void productionDelayStaysBetweenFiveAndFifteenSeconds() {
        SecureRandom random = new SecureRandom();
        for (int i = 0; i < 200; i++) {
            int delay = OpengramSendDelay.productionDelayMs();
            assertTrue(delay >= OpengramSendDelay.MIN_DELAY_MS);
            assertTrue(delay <= OpengramSendDelay.MAX_DELAY_MS);
        }
        int drawn = OpengramSendDelay.MIN_DELAY_MS + random.nextInt(OpengramSendDelay.MAX_DELAY_MS - OpengramSendDelay.MIN_DELAY_MS + 1);
        assertTrue(drawn >= 5000 && drawn <= 15000);
    }

    @Test
    public void disabledSwitchDoesNotQueue() {
        policy.enabled = false;
        RecordingDispatch dispatch = new RecordingDispatch();
        assertEquals(OpengramSendDelay.HOLD_PASS, engine.intercept(0, 10L, 0, false, dispatch));
        assertEquals(0, engine.queuedCount(0));
        assertEquals(0, dispatch.sends);
        assertEquals(0, scheduler.tasks.size());
    }

    @Test
    public void logoutClearsTheQueueWithoutSending() {
        RecordingDispatch first = new RecordingDispatch();
        RecordingDispatch second = new RecordingDispatch();
        assertEquals(OpengramSendDelay.HOLD_QUEUED, engine.intercept(0, 10L, 0, false, first));
        assertEquals(OpengramSendDelay.HOLD_QUEUED, engine.intercept(0, 11L, 0, false, second));
        engine.discard(0);
        assertEquals(0, engine.queuedCount(0));
        assertEquals(0, first.sends);
        assertEquals(0, second.sends);
        assertTrue(first.cleared);
        assertTrue(second.cleared);
    }

    @Test
    public void timerAfterLogoutDoesNotSend() {
        RecordingDispatch dispatch = new RecordingDispatch();
        assertEquals(OpengramSendDelay.HOLD_QUEUED, engine.intercept(0, 10L, 0, false, dispatch));
        Runnable timer = scheduler.tasks.get(0).runnable;
        engine.discard(0);
        timer.run();
        assertEquals(0, dispatch.sends);
        assertTrue(dispatch.cleared);
    }

    @Test
    public void outboundGuardAtReleaseDropsTheSend() {
        RecordingDispatch dispatch = new RecordingDispatch();
        assertEquals(OpengramSendDelay.HOLD_QUEUED, engine.intercept(0, 10L, 0, false, dispatch));
        policy.blocked = true;
        scheduler.fireAll();
        assertEquals(0, dispatch.sends);
        assertTrue(dispatch.cleared);
        assertEquals(0, engine.queuedCount(0));
    }

    @Test
    public void fullQueueRefusesTheNewSend() {
        for (int i = 0; i < OpengramSendDelay.QUEUE_CAP; i++) {
            assertEquals(OpengramSendDelay.HOLD_QUEUED, engine.intercept(0, 10L, 0, false, new RecordingDispatch()));
        }
        RecordingDispatch extra = new RecordingDispatch();
        assertEquals(OpengramSendDelay.HOLD_REFUSED, engine.intercept(0, 10L, 0, false, extra));
        assertEquals(OpengramSendDelay.QUEUE_CAP, engine.queuedCount(0));
        assertEquals(0, extra.sends);
        assertTrue(extra.cleared);
    }

    @Test
    public void invalidDelayDoesNotSend() {
        delays.next = 100;
        RecordingDispatch dispatch = new RecordingDispatch();
        assertEquals(OpengramSendDelay.HOLD_REFUSED, engine.intercept(0, 10L, 0, false, dispatch));
        assertEquals(0, engine.queuedCount(0));
        assertEquals(0, dispatch.sends);
        assertTrue(dispatch.cleared);
    }

    @Test
    public void turningTheSwitchOffReleasesHeldMessagesInOrder() {
        RecordingDispatch first = new RecordingDispatch();
        RecordingDispatch second = new RecordingDispatch();
        assertEquals(OpengramSendDelay.HOLD_QUEUED, engine.intercept(0, 10L, 0, false, first));
        assertEquals(OpengramSendDelay.HOLD_QUEUED, engine.intercept(0, 10L, 0, false, second));
        policy.enabled = false;
        engine.releaseNow(0);
        assertEquals(1, first.sends);
        assertEquals(1, second.sends);
        assertEquals(0, engine.queuedCount(0));
        assertTrue(first.cleared);
        assertTrue(second.cleared);
    }

    @Test
    public void laterMessageWaitsForTheEarlierOneInTheSameDialog() {
        delays.next = 15000;
        RecordingDispatch first = new RecordingDispatch();
        assertEquals(OpengramSendDelay.HOLD_QUEUED, engine.intercept(0, 10L, 0, false, first));
        delays.next = 5000;
        RecordingDispatch second = new RecordingDispatch();
        assertEquals(OpengramSendDelay.HOLD_QUEUED, engine.intercept(0, 10L, 0, false, second));
        scheduler.advance(5000);
        scheduler.fireDue();
        assertEquals(0, first.sends);
        assertEquals(0, second.sends);
        scheduler.advance(10000);
        scheduler.fireDue();
        assertEquals(1, first.sends);
        assertEquals(1, second.sends);
    }

    @Test
    public void cancelDialogDropsTheHeldSendWithoutSending() {
        RecordingDispatch dispatch = new RecordingDispatch();
        assertEquals(OpengramSendDelay.HOLD_QUEUED, engine.intercept(0, 10L, 0, false, dispatch));
        engine.cancelDialog(0, 10L);
        scheduler.fireAll();
        assertEquals(0, dispatch.sends);
        assertTrue(dispatch.cleared);
        assertEquals(0, engine.queuedCount(0));
        assertFalse(engine.hasPending(0, 10L));
    }

    private static final class RecordingDispatch implements OpengramSendDelay.Dispatch {
        int sends;
        boolean cleared;

        @Override
        public void send() {
            sends++;
        }

        @Override
        public void clear() {
            cleared = true;
        }
    }

    private static final class FakeDelay implements OpengramSendDelay.DelaySource {
        int next = 7000;

        @Override
        public int nextDelayMs() {
            return next;
        }
    }

    private static final class FakePolicy implements OpengramSendDelay.Policy {
        boolean enabled = true;
        boolean blocked;
        long userId = 42L;
        boolean active = true;

        @Override
        public boolean enabled(int account) {
            return enabled;
        }

        @Override
        public long clientUserId(int account) {
            return userId;
        }

        @Override
        public boolean accountActive(int account) {
            return active;
        }

        @Override
        public boolean outboundBlocked(int account, long dialogId) {
            return blocked;
        }
    }

    private static final class FakeScheduler implements OpengramSendDelay.Scheduler {
        final ArrayList<Task> tasks = new ArrayList<>();
        long now;

        @Override
        public Object schedule(Runnable runnable, long delayMs) {
            Task task = new Task();
            task.runnable = runnable;
            task.due = now + delayMs;
            tasks.add(task);
            return task;
        }

        @Override
        public void cancel(Object token) {
            tasks.remove(token);
        }

        @Override
        public long now() {
            return now;
        }

        void advance(long ms) {
            now += ms;
        }

        void fireDue() {
            ArrayList<Task> due = new ArrayList<>();
            for (int i = 0; i < tasks.size(); i++) {
                if (tasks.get(i).due <= now) {
                    due.add(tasks.get(i));
                }
            }
            for (int i = 0; i < due.size(); i++) {
                Task task = due.get(i);
                tasks.remove(task);
                task.runnable.run();
            }
        }

        void fireAll() {
            ArrayList<Task> copy = new ArrayList<>(tasks);
            tasks.clear();
            for (int i = 0; i < copy.size(); i++) {
                copy.get(i).runnable.run();
            }
        }

        static final class Task {
            Runnable runnable;
            long due;
        }
    }
}
