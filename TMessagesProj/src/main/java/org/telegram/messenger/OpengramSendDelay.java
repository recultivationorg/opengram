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

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;

/**
 * Holds an immediate send in process memory for a random 5 to 15 seconds.
 * Nothing in this queue is written to preferences, the database, or a file.
 */
public final class OpengramSendDelay {

    public static final int MIN_DELAY_MS = 5000;
    public static final int MAX_DELAY_MS = 15000;
    public static final int QUEUE_CAP = 32;
    public static final int HOLD_PASS = 0;
    public static final int HOLD_QUEUED = 1;
    public static final int HOLD_REFUSED = 2;
    public static final int FORWARD_REFUSED = 23;

    public interface DelaySource {
        int nextDelayMs();
    }

    public interface Scheduler {
        Object schedule(Runnable runnable, long delayMs);
        void cancel(Object token);
        long now();
    }

    public interface Policy {
        boolean enabled(int account);
        long clientUserId(int account);
        boolean accountActive(int account);
        boolean outboundBlocked(int account, long dialogId);
    }

    public interface Dispatch {
        void send();
        void clear();
    }

    public static final class Engine {
        private final DelaySource delays;
        private final Scheduler scheduler;
        private final Policy policy;
        private final Object lock = new Object();
        private final HashMap<Integer, AccountQueue> accounts = new HashMap<>();
        private final ThreadLocal<Boolean> releasing = new ThreadLocal<>();

        public Engine(DelaySource delays, Scheduler scheduler, Policy policy) {
            this.delays = delays;
            this.scheduler = scheduler;
            this.policy = policy;
        }

        public boolean isReleasing() {
            return Boolean.TRUE.equals(releasing.get());
        }

        public int intercept(int account, long dialogId, int scheduleDate, boolean retry, Dispatch dispatch) {
            if (isReleasing()) {
                return HOLD_PASS;
            }
            if (scheduleDate != 0 || retry) {
                return HOLD_PASS;
            }
            if (!policy.enabled(account) || !policy.accountActive(account)) {
                return HOLD_PASS;
            }
            int delayMs;
            try {
                delayMs = delays.nextDelayMs();
            } catch (Throwable ignored) {
                refuse(account, dialogId, dispatch);
                return HOLD_REFUSED;
            }
            if (delayMs < MIN_DELAY_MS || delayMs > MAX_DELAY_MS) {
                refuse(account, dialogId, dispatch);
                return HOLD_REFUSED;
            }
            synchronized (lock) {
                AccountQueue queue = accounts.get(account);
                if (queue == null) {
                    queue = new AccountQueue();
                    accounts.put(account, queue);
                }
                if (queue.entries.size() >= QUEUE_CAP) {
                    refuse(account, dialogId, dispatch);
                    return HOLD_REFUSED;
                }
                Entry entry = new Entry();
                entry.account = account;
                entry.userId = policy.clientUserId(account);
                entry.dialogId = dialogId;
                entry.generation = queue.generation;
                entry.readyAt = scheduler.now() + delayMs;
                entry.dispatch = dispatch;
                queue.entries.add(entry);
                queue.composerDialogs.put(dialogId, Boolean.TRUE);
                final Entry scheduled = entry;
                entry.token = scheduler.schedule(() -> onTimer(scheduled), delayMs);
                return HOLD_QUEUED;
            }
        }

        private void refuse(int account, long dialogId, Dispatch dispatch) {
            clearQuietly(dispatch);
            synchronized (lock) {
                AccountQueue queue = accounts.get(account);
                if (queue != null && !hasDialog(queue, dialogId)) {
                    queue.composerDialogs.remove(dialogId);
                }
            }
        }

        public void releaseNow(int account) {
            ArrayList<Entry> ready = new ArrayList<>();
            synchronized (lock) {
                AccountQueue queue = accounts.get(account);
                if (queue == null) {
                    return;
                }
                while (!queue.entries.isEmpty()) {
                    Entry entry = queue.entries.get(0);
                    if (!take(queue, entry)) {
                        break;
                    }
                    ready.add(entry);
                }
                queue.composerDialogs.clear();
            }
            for (int i = 0; i < ready.size(); i++) {
                dispatchOrDrop(ready.get(i), true);
            }
        }

        public void cancelDialog(int account, long dialogId) {
            ArrayList<Entry> dropped = new ArrayList<>();
            synchronized (lock) {
                AccountQueue queue = accounts.get(account);
                if (queue == null) {
                    return;
                }
                for (int i = queue.entries.size() - 1; i >= 0; i--) {
                    Entry entry = queue.entries.get(i);
                    if (entry.dialogId == dialogId) {
                        queue.entries.remove(i);
                        dropped.add(entry);
                    }
                }
                queue.composerDialogs.remove(dialogId);
                queue.deferredReads.remove(dialogId);
            }
            for (int i = 0; i < dropped.size(); i++) {
                Entry entry = dropped.get(i);
                cancel(entry);
                clearQuietly(entry.dispatch);
                entry.dispatch = null;
                entry.done = true;
            }
        }

        public boolean hasPending(int account, long dialogId) {
            synchronized (lock) {
                AccountQueue queue = accounts.get(account);
                if (queue == null) {
                    return false;
                }
                return queue.composerDialogs.containsKey(dialogId) || hasDialog(queue, dialogId);
            }
        }

        public void deferDialogRead(int account, long dialogId, int maxId, long topicId) {
            synchronized (lock) {
                AccountQueue queue = accounts.get(account);
                if (queue == null) {
                    queue = new AccountQueue();
                    accounts.put(account, queue);
                }
                DeferredRead read = new DeferredRead();
                read.maxId = maxId;
                read.topicId = topicId;
                queue.deferredReads.put(dialogId, read);
            }
        }

        public void discard(int account) {
            ArrayList<Entry> dropped = new ArrayList<>();
            synchronized (lock) {
                AccountQueue queue = accounts.get(account);
                if (queue == null) {
                    return;
                }
                queue.generation++;
                dropped.addAll(queue.entries);
                queue.entries.clear();
                queue.composerDialogs.clear();
                queue.deferredReads.clear();
                accounts.remove(account);
            }
            for (int i = 0; i < dropped.size(); i++) {
                Entry entry = dropped.get(i);
                cancel(entry);
                clearQuietly(entry.dispatch);
                entry.dispatch = null;
                entry.done = true;
            }
        }

        public int queuedCount(int account) {
            synchronized (lock) {
                AccountQueue queue = accounts.get(account);
                return queue == null ? 0 : queue.entries.size();
            }
        }

        public boolean keepComposer(int account, long dialogId) {
            synchronized (lock) {
                AccountQueue queue = accounts.get(account);
                return queue != null && queue.composerDialogs.containsKey(dialogId);
            }
        }

        void markComposer(int account, long dialogId) {
            synchronized (lock) {
                AccountQueue queue = accounts.get(account);
                if (queue == null) {
                    queue = new AccountQueue();
                    accounts.put(account, queue);
                }
                queue.composerDialogs.put(dialogId, Boolean.TRUE);
            }
        }

        public void composerReleased(int account, long dialogId) {
            synchronized (lock) {
                AccountQueue queue = accounts.get(account);
                if (queue == null) {
                    return;
                }
                queue.composerDialogs.remove(dialogId);
            }
        }

        private void onTimer(Entry entry) {
            Entry toSend = null;
            synchronized (lock) {
                AccountQueue queue = accounts.get(entry.account);
                if (queue == null || entry.done || entry.generation != queue.generation) {
                    return;
                }
                if (!queue.entries.contains(entry)) {
                    return;
                }
                if (!policy.enabled(entry.account)) {
                    return;
                }
                entry.timerFired = true;
                Entry head = headForDialog(queue, entry.dialogId);
                if (head != entry) {
                    return;
                }
                if (!take(queue, entry)) {
                    return;
                }
                toSend = entry;
            }
            dispatchOrDrop(toSend, false);
            releaseReadyFollowers(entry.account, entry.dialogId);
        }

        private void releaseReadyFollowers(int account, long dialogId) {
            while (true) {
                Entry next = null;
                synchronized (lock) {
                    AccountQueue queue = accounts.get(account);
                    if (queue == null) {
                        return;
                    }
                    Entry head = headForDialog(queue, dialogId);
                    if (head == null) {
                        queue.composerDialogs.remove(dialogId);
                        return;
                    }
                    if (!head.timerFired && scheduler.now() < head.readyAt) {
                        return;
                    }
                    if (!take(queue, head)) {
                        return;
                    }
                    next = head;
                }
                dispatchOrDrop(next, false);
            }
        }

        private void dispatchOrDrop(Entry entry, boolean switchOff) {
            if (entry == null || entry.done) {
                return;
            }
            entry.done = true;
            Dispatch dispatch = entry.dispatch;
            entry.dispatch = null;
            boolean send = false;
            try {
                if (dispatch == null) {
                    return;
                }
                if (!policy.accountActive(entry.account) || policy.clientUserId(entry.account) != entry.userId) {
                    return;
                }
                if (!switchOff && !policy.enabled(entry.account)) {
                    return;
                }
                if (policy.outboundBlocked(entry.account, entry.dialogId)) {
                    return;
                }
                send = true;
                releasing.set(Boolean.TRUE);
                dispatch.send();
            } catch (Throwable ignored) {
                // Do not log the payload.
            } finally {
                releasing.remove();
                if (dispatch != null) {
                    clearQuietly(dispatch);
                }
                if (send) {
                    composerReleased(entry.account, entry.dialogId);
                    flushDeferredRead(entry.account, entry.dialogId);
                }
            }
        }

        private boolean take(AccountQueue queue, Entry entry) {
            if (entry.done || !queue.entries.remove(entry)) {
                return false;
            }
            cancel(entry);
            return true;
        }

        private void cancel(Entry entry) {
            if (entry.token != null) {
                scheduler.cancel(entry.token);
                entry.token = null;
            }
        }

        private void flushDeferredRead(int account, long dialogId) {
            DeferredRead read;
            synchronized (lock) {
                AccountQueue queue = accounts.get(account);
                if (queue == null || hasDialog(queue, dialogId)) {
                    return;
                }
                read = queue.deferredReads.remove(dialogId);
            }
            if (read == null) {
                return;
            }
            try {
                if (read.topicId == 0) {
                    MessagesController.getInstance(account).markDialogAsRead(dialogId, read.maxId, read.maxId, 0, false, read.topicId, 0, true, 0);
                }
            } catch (Throwable ignored) {
            }
        }

        private static boolean hasDialog(AccountQueue queue, long dialogId) {
            for (int i = 0; i < queue.entries.size(); i++) {
                if (queue.entries.get(i).dialogId == dialogId) {
                    return true;
                }
            }
            return false;
        }

        private static Entry headForDialog(AccountQueue queue, long dialogId) {
            for (int i = 0; i < queue.entries.size(); i++) {
                Entry entry = queue.entries.get(i);
                if (entry.dialogId == dialogId) {
                    return entry;
                }
            }
            return null;
        }

        private static void clearQuietly(Dispatch dispatch) {
            if (dispatch == null) {
                return;
            }
            try {
                dispatch.clear();
            } catch (Throwable ignored) {
            }
        }

        private static final class AccountQueue {
            final ArrayList<Entry> entries = new ArrayList<>();
            final HashMap<Long, Boolean> composerDialogs = new HashMap<>();
            final HashMap<Long, DeferredRead> deferredReads = new HashMap<>();
            int generation = 1;
        }

        private static final class DeferredRead {
            int maxId;
            long topicId;
        }

        private static final class Entry {
            int account;
            long userId;
            long dialogId;
            int generation;
            long readyAt;
            boolean timerFired;
            boolean done;
            Object token;
            Dispatch dispatch;
        }
    }

    private static final Engine PRODUCTION = new Engine(OpengramSendDelay::productionDelayMs, new UiScheduler(), new LivePolicy());

    private OpengramSendDelay() {
    }

    public static int productionDelayMs() {
        try {
            SecureRandom random = new SecureRandom();
            int delay = MIN_DELAY_MS + random.nextInt(MAX_DELAY_MS - MIN_DELAY_MS + 1);
            if (delay < MIN_DELAY_MS || delay > MAX_DELAY_MS) {
                return -1;
            }
            return delay;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    public static int intercept(int account, long dialogId, int scheduleDate, boolean retry, Dispatch dispatch) {
        return PRODUCTION.intercept(account, dialogId, scheduleDate, retry, dispatch);
    }

    public static boolean queued(int hold) {
        return hold == HOLD_QUEUED;
    }

    public static boolean refused(int hold) {
        return hold == HOLD_REFUSED;
    }

    public static void releaseNow(int account) {
        PRODUCTION.releaseNow(account);
        notifyComposer(account, 0);
    }

    public static void discard(int account) {
        PRODUCTION.discard(account);
    }

    public static boolean keepComposer(int account, long dialogId) {
        return PRODUCTION.keepComposer(account, dialogId);
    }

    public static boolean hasPending(int account, long dialogId) {
        return PRODUCTION.hasPending(account, dialogId);
    }

    public static void cancelDialog(int account, long dialogId) {
        PRODUCTION.cancelDialog(account, dialogId);
    }

    public static void deferDialogRead(int account, long dialogId, int maxId, long topicId) {
        PRODUCTION.deferDialogRead(account, dialogId, maxId, topicId);
    }

    public static void armComposer(int account, long dialogId, int scheduleDate) {
        if (scheduleDate != 0) {
            return;
        }
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
            return;
        }
        if (!UserConfig.getInstance(account).delaySending) {
            return;
        }
        PRODUCTION.markComposer(account, dialogId);
    }

    public static void onReleased(int account, long dialogId) {
        PRODUCTION.composerReleased(account, dialogId);
        notifyComposer(account, dialogId);
    }

    private static void notifyComposer(int account, long dialogId) {
        try {
            AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.opengramDelayedSendStarted, dialogId));
        } catch (Throwable ignored) {
        }
    }

    public static void clearParams(SendMessagesHelper.SendMessageParams params) {
        if (params == null) {
            return;
        }
        params.message = null;
        params.caption = null;
        params.path = null;
        params.entities = null;
        params.replyMarkup = null;
        params.params = null;
        params.photo = null;
        params.document = null;
        params.location = null;
        params.user = null;
        params.game = null;
        params.poll = null;
        params.todo = null;
        params.invoice = null;
        params.webPage = null;
        params.mediaWebPage = null;
        params.videoEditedInfo = null;
        params.richMessage = null;
        params.richMessageInputUsers = null;
        params.retryMessageObject = null;
        params.replyToMsg = null;
        params.replyToTopMsg = null;
        params.replyQuote = null;
        params.parentObject = null;
        params.sendAnimationData = null;
        params.replyToStoryItem = null;
        params.sendingStory = null;
        params.sendMessageChatArguments = null;
        params.suggestionParams = null;
        params.pollSendParams = null;
        params.cover = null;
    }

    public static void clearMessages(ArrayList<MessageObject> messages) {
        if (messages == null) {
            return;
        }
        messages.clear();
    }

    private static final class UiScheduler implements Scheduler {
        @Override
        public Object schedule(Runnable runnable, long delayMs) {
            AndroidUtilities.runOnUIThread(runnable, delayMs);
            return runnable;
        }

        @Override
        public void cancel(Object token) {
            if (token instanceof Runnable) {
                AndroidUtilities.cancelRunOnUIThread((Runnable) token);
            }
        }

        @Override
        public long now() {
            return System.currentTimeMillis();
        }
    }

    private static final class LivePolicy implements Policy {
        @Override
        public boolean enabled(int account) {
            if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
                return false;
            }
            return UserConfig.getInstance(account).delaySending;
        }

        @Override
        public long clientUserId(int account) {
            if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
                return 0;
            }
            return UserConfig.getInstance(account).getClientUserId();
        }

        @Override
        public boolean accountActive(int account) {
            return UserConfig.isValidAccount(account);
        }

        @Override
        public boolean outboundBlocked(int account, long dialogId) {
            return OpengramOutboundGuard.reject(account, dialogId);
        }
    }
}
