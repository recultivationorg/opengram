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

import android.content.Context;
import android.os.Looper;

import androidx.collection.LongSparseArray;

import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;

public final class OpengramRemoteDeletion {

    private static final String FILE_PREFIX = "opengram-deletions-";
    private static final String FILE_SUFFIX = ".bin";
    private static final Object lock = new Object();
    private static final Object writeLock = new Object();
    private static final State[] states = new State[UserConfig.MAX_ACCOUNT_COUNT];
    static File directoryOverride;
    static Hook hook;

    static final class Hook {
        boolean remoteDeletion;
        int remoteDeletionMode;
        long clientUserId;
        boolean strongBoxAvailable;
        OpengramSnapshotFile.Sealer sealer;
        File directory;
    }

    private OpengramRemoteDeletion() {
    }

    public static final class Snapshot {
        public final OpengramSnapshotFile.Status status;
        public final int mode;
        public final List<String> records;

        Snapshot(OpengramSnapshotFile.Status status, int mode, List<String> records) {
            this.status = status;
            this.mode = mode;
            this.records = records == null ? Collections.<String>emptyList() : records;
        }
    }

    public static boolean keeps(int account) {
        return validAccount(account) && preferenceOn(account);
    }

    public static boolean keepDialog(int account, TLRPC.Chat chat) {
        if (!keeps(account) || chat == null) {
            return false;
        }
        if (chat instanceof TLRPC.TL_chatForbidden || chat instanceof TLRPC.TL_channelForbidden || chat instanceof TLRPC.TL_communityForbidden) {
            return true;
        }
        if (chat.kicked) {
            return true;
        }
        return chat.banned_rights != null && chat.banned_rights.view_messages;
    }

    public static boolean keepChatStories(int account, long dialogId) {
        if (dialogId >= 0) {
            return false;
        }
        return keepDialog(account, MessagesController.getInstance(account).getChat(-dialogId));
    }

    public static long deletionDialogId(long dialogId, long channelId) {
        if (channelId != 0) {
            return -channelId;
        }
        return dialogId;
    }

    public static boolean clearedByAvailableMin(int messageId, int availableMinId) {
        return messageId > 0 && messageId < availableMinId;
    }

    public static ArrayList<Integer> idsNotFound(ArrayList<Integer> requested, LongSparseArray<ArrayList<Integer>> found) {
        ArrayList<Integer> missing = new ArrayList<>();
        if (requested == null) {
            return missing;
        }
        for (int i = 0; i < requested.size(); i++) {
            Integer messageId = requested.get(i);
            if (messageId == null || messageId == 0 || containsId(found, messageId)) {
                continue;
            }
            missing.add(messageId);
        }
        return missing;
    }

    public static boolean enable(int account, int mode) {
        if (!validAccount(account)) {
            return false;
        }
        if (mode != OpengramSnapshotFile.MODE_STRONGBOX && mode != OpengramSnapshotFile.MODE_PLAINTEXT) {
            return false;
        }
        long clientUserId = clientUserId(account);
        if (clientUserId <= 0) {
            return false;
        }
        synchronized (writeLock) {
            File target = file(clientUserId);
            Snapshot existing = readRecords(target, clientUserId, sealerFor(clientUserId, OpengramSnapshotFile.MODE_STRONGBOX));
            if (existing.status == OpengramSnapshotFile.Status.OK) {
                if (existing.mode != mode) {
                    if (!strongBoxReady(clientUserId, mode)) {
                        return false;
                    }
                    if (!writeRecords(target, mode, clientUserId, existing.records, sealerFor(clientUserId, mode))) {
                        return false;
                    }
                }
                synchronized (lock) {
                    adopt(stateLocked(account), clientUserId, mode, existing.records, false);
                }
                setPreference(account, true, mode);
            } else if (existing.status != OpengramSnapshotFile.Status.MISSING) {
                OpengramSnapshotFile.delete(target);
                synchronized (lock) {
                    State state = stateLocked(account);
                    state.loaded = false;
                    state.error = false;
                    state.records.clear();
                    state.clientUserId = clientUserId;
                    state.generation++;
                }
                return false;
            } else {
                if (!strongBoxReady(clientUserId, mode)) {
                    return false;
                }
                if (!writeRecords(target, mode, clientUserId, Collections.<String>emptyList(), sealerFor(clientUserId, mode))) {
                    return false;
                }
                synchronized (lock) {
                    adopt(stateLocked(account), clientUserId, mode, Collections.<String>emptyList(), false);
                }
                setPreference(account, true, mode);
            }
        }
        notifyMarked(account);
        return true;
    }

    public static final class KeptMessages {
        public final LongSparseArray<ArrayList<Integer>> messages = new LongSparseArray<>();
        public final LongSparseArray<ArrayList<Long>> randoms = new LongSparseArray<>();

        public boolean isEmpty() {
            return messages.size() == 0 && randoms.size() == 0;
        }
    }

    public static KeptMessages kept(int account) {
        KeptMessages kept = new KeptMessages();
        if (!validAccount(account)) {
            return kept;
        }
        if (!ready(account)) {
            if (onMainThread()) {
                scheduleLoad(account);
                return kept;
            }
            if (!loadSnapshot(account)) {
                return kept;
            }
        }
        synchronized (lock) {
            State state = stateLocked(account);
            if (state.error) {
                return kept;
            }
            for (String record : state.records) {
                if (!validRecord(record)) {
                    continue;
                }
                long dialogId = recordDialog(record);
                long id = recordId(record);
                if (dialogId == 0 || id == 0) {
                    continue;
                }
                if (record.charAt(0) == 'd') {
                    ArrayList<Integer> ids = kept.messages.get(dialogId);
                    if (ids == null) {
                        ids = new ArrayList<>();
                        kept.messages.put(dialogId, ids);
                    }
                    ids.add((int) id);
                } else {
                    ArrayList<Long> ids = kept.randoms.get(dialogId);
                    if (ids == null) {
                        ids = new ArrayList<>();
                        kept.randoms.put(dialogId, ids);
                    }
                    ids.add(id);
                }
            }
        }
        return kept;
    }

    public static void deleteKeptLocally(int account, KeptMessages kept) {
        if (!validAccount(account) || kept == null) {
            return;
        }
        MessagesController controller = MessagesController.getInstance(account);
        for (int i = 0; i < kept.messages.size(); i++) {
            ArrayList<Integer> ids = kept.messages.valueAt(i);
            if (ids == null || ids.isEmpty()) {
                continue;
            }
            controller.deleteMessages(ids, null, null, kept.messages.keyAt(i), 0, true, 0, true);
        }
        ArrayList<Long> randoms = new ArrayList<>();
        for (int i = 0; i < kept.randoms.size(); i++) {
            ArrayList<Long> ids = kept.randoms.valueAt(i);
            if (ids != null) {
                randoms.addAll(ids);
            }
        }
        if (!randoms.isEmpty()) {
            MessagesStorage.getInstance(account).markMessagesAsDeletedByRandoms(randoms);
        }
    }

    public static void disable(int account) {
        if (!validAccount(account)) {
            return;
        }
        long clientUserId = clientUserId(account);
        setPreference(account, false, 0);
        synchronized (writeLock) {
            synchronized (lock) {
                State state = stateLocked(account);
                state.loaded = true;
                state.error = false;
                state.clientUserId = clientUserId;
                state.mode = 0;
                state.records.clear();
                state.generation++;
            }
            if (clientUserId > 0) {
                OpengramSnapshotFile.delete(file(clientUserId));
                if (hook == null) {
                    OpengramStrongBox.forDeletions(clientUserId).deleteKey();
                }
            }
        }
        notifyMarked(account);
    }

    public static void wipe(int account) {
        if (!validAccount(account)) {
            return;
        }
        synchronized (writeLock) {
            long clientUserId;
            int mode;
            File target;
            synchronized (lock) {
                State state = stateLocked(account);
                UserConfig config = UserConfig.getInstance(account);
                clientUserId = config.getClientUserId();
                target = file(clientUserId);
                mode = state.mode;
                if (mode != OpengramSnapshotFile.MODE_STRONGBOX && mode != OpengramSnapshotFile.MODE_PLAINTEXT) {
                    mode = config.remoteDeletionMode == OpengramSnapshotFile.MODE_PLAINTEXT ? OpengramSnapshotFile.MODE_PLAINTEXT : OpengramSnapshotFile.MODE_STRONGBOX;
                }
                state.loaded = true;
                state.error = false;
                state.clientUserId = clientUserId;
                state.records.clear();
                state.generation++;
            }
            if (target != null && target.exists() && !OpengramSnapshotFile.delete(target)) {
                OpengramSnapshotFile.Sealer sealer = mode == OpengramSnapshotFile.MODE_STRONGBOX ? OpengramStrongBox.forDeletions(clientUserId) : null;
                writeRecords(target, mode, clientUserId, Collections.<String>emptyList(), sealer);
            }
        }
        notifyMarked(account);
    }

    public static boolean markMessages(int account, long dialogId, ArrayList<Integer> messageIds) {
        if (dialogId == 0 || messageIds == null || messageIds.isEmpty()) {
            return false;
        }
        ArrayList<String> add = new ArrayList<>();
        for (int i = 0; i < messageIds.size(); i++) {
            Integer messageId = messageIds.get(i);
            if (messageId == null || messageId == 0) {
                continue;
            }
            add.add(messageRecord(dialogId, messageId));
        }
        if (add.isEmpty()) {
            return false;
        }
        return update(account, add, null);
    }

    public static boolean markMessages(int account, LongSparseArray<ArrayList<Integer>> byDialog) {
        if (byDialog == null || byDialog.size() == 0) {
            return false;
        }
        ArrayList<String> add = new ArrayList<>();
        for (int i = 0; i < byDialog.size(); i++) {
            long dialogId = byDialog.keyAt(i);
            ArrayList<Integer> messageIds = byDialog.valueAt(i);
            if (dialogId == 0 || messageIds == null) {
                continue;
            }
            for (int j = 0; j < messageIds.size(); j++) {
                Integer messageId = messageIds.get(j);
                if (messageId == null || messageId == 0) {
                    continue;
                }
                add.add(messageRecord(dialogId, messageId));
            }
        }
        if (add.isEmpty()) {
            return false;
        }
        return update(account, add, null);
    }

    public static boolean markRandoms(int account, long dialogId, ArrayList<Long> randomIds) {
        if (dialogId == 0 || randomIds == null || randomIds.isEmpty()) {
            return false;
        }
        ArrayList<String> add = new ArrayList<>();
        for (int i = 0; i < randomIds.size(); i++) {
            Long randomId = randomIds.get(i);
            if (randomId == null || randomId == 0) {
                continue;
            }
            add.add(randomRecord(dialogId, randomId));
        }
        if (add.isEmpty()) {
            return false;
        }
        return update(account, add, null);
    }

    public static boolean promote(int account, ArrayList<String> randomRecords, ArrayList<String> messageRecords) {
        return update(account, messageRecords, randomRecords);
    }

    public static void forgetMessages(int account, long dialogId, ArrayList<Integer> messageIds) {
        if (dialogId == 0 || messageIds == null || messageIds.isEmpty()) {
            return;
        }
        ArrayList<String> remove = new ArrayList<>();
        for (int i = 0; i < messageIds.size(); i++) {
            Integer messageId = messageIds.get(i);
            if (messageId == null || messageId == 0) {
                continue;
            }
            remove.add(messageRecord(dialogId, messageId));
        }
        update(account, null, remove);
    }

    public static void forgetRandoms(int account, long dialogId, ArrayList<Long> randomIds) {
        if (dialogId == 0 || randomIds == null || randomIds.isEmpty()) {
            return;
        }
        ArrayList<String> remove = new ArrayList<>();
        for (int i = 0; i < randomIds.size(); i++) {
            Long randomId = randomIds.get(i);
            if (randomId == null || randomId == 0) {
                continue;
            }
            remove.add(randomRecord(dialogId, randomId));
        }
        update(account, null, remove);
    }

    public static boolean isMarked(int account, long dialogId, int messageId) {
        if (!keeps(account) || dialogId == 0 || messageId == 0) {
            return false;
        }
        return containsRecord(account, messageRecord(dialogId, messageId));
    }

    public static boolean isMarked(int account, MessageObject message) {
        if (message == null || message.messageOwner == null) {
            return false;
        }
        if (isMarked(account, message.getDialogId(), message.getId())) {
            return true;
        }
        long randomId = message.messageOwner.random_id;
        return randomId != 0 && isMarkedRandom(account, message.getDialogId(), randomId);
    }

    public static boolean randomRecorded(int account, long randomId) {
        if (!keeps(account) || randomId == 0) {
            return false;
        }
        if (!loadSnapshot(account)) {
            return false;
        }
        synchronized (lock) {
            State state = stateLocked(account);
            if (state.error) {
                return false;
            }
            for (String record : state.records) {
                if (isRandomRecord(record, randomId)) {
                    return true;
                }
            }
            return false;
        }
    }

    public static ArrayList<Long> unrecordedRandoms(int account, ArrayList<Long> randomIds, ArrayList<Long> found) {
        ArrayList<Long> missing = new ArrayList<>();
        if (randomIds == null) {
            return missing;
        }
        for (int i = 0; i < randomIds.size(); i++) {
            Long randomId = randomIds.get(i);
            if (randomId == null || randomId == 0 || (found != null && found.contains(randomId))) {
                continue;
            }
            if (!randomRecorded(account, randomId)) {
                missing.add(randomId);
            }
        }
        return missing;
    }

    public static void forgetRandomIds(int account, ArrayList<Long> randomIds) {
        if (!validAccount(account) || randomIds == null || randomIds.isEmpty()) {
            return;
        }
        ArrayList<String> remove = new ArrayList<>();
        synchronized (writeLock) {
            synchronized (lock) {
                State state = stateLocked(account);
                if (state.error) {
                    state.loaded = false;
                }
            }
            if (!loadSnapshot(account)) {
                return;
            }
            synchronized (lock) {
                State state = stateLocked(account);
                if (state.error) {
                    return;
                }
                for (String record : state.records) {
                    for (int i = 0; i < randomIds.size(); i++) {
                        Long randomId = randomIds.get(i);
                        if (randomId != null && isRandomRecord(record, randomId)) {
                            remove.add(record);
                            break;
                        }
                    }
                }
            }
            if (remove.isEmpty()) {
                return;
            }
            update(account, null, remove);
        }
    }

    public static String messageRecord(long dialogId, int messageId) {
        return "d:" + dialogId + ":" + messageId;
    }

    public static String randomRecord(long dialogId, long randomId) {
        return "r:" + dialogId + ":" + randomId;
    }

    public static boolean writeRecords(File file, int mode, long clientUserId, Collection<String> records, OpengramSnapshotFile.Sealer sealer) {
        if (clientUserId <= 0) {
            return false;
        }
        LinkedHashSet<String> peers = new LinkedHashSet<>();
        if (records != null) {
            for (String record : records) {
                if (!validRecord(record)) {
                    return false;
                }
                peers.add(record);
            }
        }
        return OpengramSnapshotFile.write(file, new OpengramSnapshotFile.Record(mode, 0, new long[]{clientUserId}, peers), sealer);
    }

    public static Snapshot readRecords(File file, long clientUserId, OpengramSnapshotFile.Sealer sealer) {
        if (file == null || !file.exists()) {
            return new Snapshot(OpengramSnapshotFile.Status.MISSING, 0, Collections.<String>emptyList());
        }
        OpengramSnapshotFile.ReadResult strong = OpengramSnapshotFile.read(file, OpengramSnapshotFile.MODE_STRONGBOX, sealer);
        OpengramSnapshotFile.ReadResult plain = OpengramSnapshotFile.read(file, OpengramSnapshotFile.MODE_PLAINTEXT, null);
        OpengramSnapshotFile.ReadResult chosen;
        if (strong.status == OpengramSnapshotFile.Status.OK) {
            chosen = strong;
        } else if (plain.status == OpengramSnapshotFile.Status.OK) {
            chosen = plain;
        } else if (strong.status == OpengramSnapshotFile.Status.MISSING || plain.status == OpengramSnapshotFile.Status.MISSING) {
            return new Snapshot(OpengramSnapshotFile.Status.MISSING, 0, Collections.<String>emptyList());
        } else {
            return new Snapshot(OpengramSnapshotFile.Status.CORRUPT, 0, Collections.<String>emptyList());
        }
        if (chosen.record == null || chosen.record.accountIds.length != 1 || chosen.record.accountIds[0] != clientUserId) {
            return new Snapshot(OpengramSnapshotFile.Status.CORRUPT, 0, Collections.<String>emptyList());
        }
        ArrayList<String> records = new ArrayList<>();
        for (String record : chosen.record.peers) {
            if (!validRecord(record)) {
                return new Snapshot(OpengramSnapshotFile.Status.CORRUPT, 0, Collections.<String>emptyList());
            }
            records.add(record);
        }
        return new Snapshot(OpengramSnapshotFile.Status.OK, chosen.record.mode, records);
    }

    public static void preload(int account) {
        if (!validAccount(account) || !keeps(account)) {
            return;
        }
        scheduleLoad(account);
    }

    private static boolean isMarkedRandom(int account, long dialogId, long randomId) {
        if (!validAccount(account) || dialogId == 0 || randomId == 0) {
            return false;
        }
        return keeps(account) && containsRecord(account, randomRecord(dialogId, randomId));
    }

    private static boolean containsRecord(int account, String record) {
        synchronized (lock) {
            State state = stateLocked(account);
            long clientUserId = clientUserId(account);
            if (state.loaded && state.clientUserId == clientUserId && !state.error) {
                return state.records.contains(record);
            }
            if (state.loaded && state.clientUserId == clientUserId && state.error && onMainThread()) {
                return false;
            }
        }
        if (onMainThread()) {
            scheduleLoad(account);
            return false;
        }
        synchronized (lock) {
            State state = stateLocked(account);
            if (state.error) {
                state.loaded = false;
            }
        }
        if (!loadSnapshot(account)) {
            return false;
        }
        synchronized (lock) {
            State state = stateLocked(account);
            return state.loaded && !state.error && state.clientUserId == clientUserId(account) && state.records.contains(record);
        }
    }

    private static boolean update(int account, ArrayList<String> add, ArrayList<String> remove) {
        if (!validAccount(account)) {
            return false;
        }
        boolean wrote = false;
        synchronized (writeLock) {
            synchronized (lock) {
                State state = stateLocked(account);
                if (state.error) {
                    state.loaded = false;
                }
            }
            if (!loadSnapshot(account)) {
                return false;
            }
            boolean repair = false;
            while (true) {
                LinkedHashSet<String> next;
                long clientUserId;
                int mode;
                int generation;
                boolean changed;
                synchronized (lock) {
                    State state = stateLocked(account);
                    if (state.error || !state.loaded) {
                        return false;
                    }
                    next = new LinkedHashSet<>(state.records);
                    changed = applyEdits(next, add, remove);
                    if (!changed && !repair) {
                        return true;
                    }
                    clientUserId = clientUserId(account);
                    if (clientUserId <= 0) {
                        return false;
                    }
                    mode = storedMode(state, account);
                    if (mode == 0 || !strongBoxReady(clientUserId, mode)) {
                        return false;
                    }
                    generation = state.generation;
                }
                if (!writeRecords(file(clientUserId), mode, clientUserId, next, sealerFor(clientUserId, mode))) {
                    return false;
                }
                synchronized (lock) {
                    State state = stateLocked(account);
                    if (state.generation != generation || !state.loaded || state.error || state.clientUserId != clientUserId) {
                        if (repair) {
                            return false;
                        }
                        repair = true;
                        continue;
                    }
                    if (changed) {
                        state.records.clear();
                        state.records.addAll(next);
                        state.mode = mode;
                        state.error = false;
                        state.clientUserId = clientUserId;
                        state.loaded = true;
                        state.generation = generation + 1;
                        wrote = true;
                    }
                    break;
                }
            }
        }
        if (wrote) {
            notifyMarked(account);
        }
        return true;
    }

    private static boolean applyEdits(LinkedHashSet<String> next, ArrayList<String> add, ArrayList<String> remove) {
        boolean changed = false;
        if (remove != null) {
            for (int i = 0; i < remove.size(); i++) {
                if (next.remove(remove.get(i))) {
                    changed = true;
                }
            }
        }
        if (add != null) {
            for (int i = 0; i < add.size(); i++) {
                String record = add.get(i);
                if (!validRecord(record)) {
                    continue;
                }
                if (next.add(record)) {
                    changed = true;
                }
            }
        }
        return changed;
    }

    private static boolean loadSnapshot(int account) {
        synchronized (writeLock) {
            long clientUserId;
            boolean keepRecords;
            synchronized (lock) {
                State state = stateLocked(account);
                clientUserId = clientUserId(account);
                if (state.loaded && state.clientUserId == clientUserId && !state.error) {
                    return true;
                }
                keepRecords = !state.records.isEmpty();
            }
            int mode = preferenceMode(account);
            if (clientUserId <= 0) {
                synchronized (lock) {
                    State state = stateLocked(account);
                    if (state.loaded && state.clientUserId == clientUserId && !state.error) {
                        return true;
                    }
                    state.loaded = true;
                    state.clientUserId = clientUserId;
                    state.mode = mode;
                    state.error = preferenceOn(account);
                    if (!keepRecords) {
                        state.records.clear();
                    }
                    state.generation++;
                    return !state.error;
                }
            }
            Snapshot snapshot = readRecords(file(clientUserId), clientUserId, sealerFor(clientUserId, OpengramSnapshotFile.MODE_STRONGBOX));
            synchronized (lock) {
                State state = stateLocked(account);
                long now = clientUserId(account);
                if (now == clientUserId && state.loaded && state.clientUserId == now && !state.error) {
                    return true;
                }
                if (now != clientUserId) {
                    return false;
                }
                state.clientUserId = clientUserId;
                state.loaded = true;
                if (snapshot.status == OpengramSnapshotFile.Status.OK) {
                    state.mode = snapshot.mode;
                    state.records.clear();
                    state.records.addAll(snapshot.records);
                    state.error = false;
                    state.generation++;
                    return true;
                }
                if (snapshot.status == OpengramSnapshotFile.Status.MISSING) {
                    state.mode = mode;
                    state.records.clear();
                    state.error = false;
                    state.generation++;
                    return true;
                }
                state.mode = mode;
                state.error = true;
                if (!keepRecords) {
                    state.records.clear();
                }
                state.generation++;
                return false;
            }
        }
    }

    private static void scheduleLoad(int account) {
        synchronized (lock) {
            State state = stateLocked(account);
            long clientUserId = clientUserId(account);
            if (state.loaded && state.clientUserId == clientUserId) {
                return;
            }
            if (state.loading) {
                return;
            }
            state.loading = true;
        }
        Runnable load = () -> {
            try {
                loadSnapshot(account);
            } finally {
                synchronized (lock) {
                    stateLocked(account).loading = false;
                }
                notifyMarked(account);
            }
        };
        if (hook != null) {
            pendingLoadForTest = load;
            return;
        }
        Utilities.globalQueue.postRunnable(load);
    }

    public static boolean ready(int account) {
        if (!validAccount(account)) {
            return false;
        }
        synchronized (lock) {
            State state = stateLocked(account);
            return state.loaded && state.clientUserId == clientUserId(account) && !state.error;
        }
    }

    private static boolean onMainThread() {
        if (forceMainThread) {
            return true;
        }
        try {
            Looper main = Looper.getMainLooper();
            return main != null && Looper.myLooper() == main;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean forceMainThread;
    static Runnable pendingLoadForTest;

    static void runPendingLoadForTest() {
        Runnable load = pendingLoadForTest;
        pendingLoadForTest = null;
        if (load != null) {
            load.run();
        }
    }

    static void dropMemoryForTest() {
        for (int i = 0; i < states.length; i++) {
            states[i] = null;
        }
    }

    private static void adopt(State state, long clientUserId, int mode, List<String> records, boolean error) {
        state.loaded = true;
        state.error = error;
        state.clientUserId = clientUserId;
        state.mode = mode;
        state.records.clear();
        if (!error && records != null) {
            state.records.addAll(records);
        }
        state.generation++;
    }

    private static void notifyMarked(int account) {
        if (hook != null) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.remoteDeletionMarked));
    }

    private static boolean preferenceOn(int account) {
        if (hook != null) {
            return hook.remoteDeletion;
        }
        return UserConfig.getInstance(account).remoteDeletion;
    }

    private static int preferenceMode(int account) {
        if (hook != null) {
            return hook.remoteDeletionMode;
        }
        return UserConfig.getInstance(account).remoteDeletionMode;
    }

    private static long clientUserId(int account) {
        if (hook != null) {
            return hook.clientUserId;
        }
        return UserConfig.getInstance(account).getClientUserId();
    }

    private static void setPreference(int account, boolean enabled, int mode) {
        if (hook != null) {
            hook.remoteDeletion = enabled;
            hook.remoteDeletionMode = mode;
            return;
        }
        UserConfig config = UserConfig.getInstance(account);
        config.remoteDeletion = enabled;
        config.remoteDeletionMode = mode;
        config.saveConfig(false);
    }

    private static boolean strongBoxReady(long clientUserId, int mode) {
        if (mode != OpengramSnapshotFile.MODE_STRONGBOX) {
            return mode == OpengramSnapshotFile.MODE_PLAINTEXT;
        }
        if (hook != null) {
            return hook.strongBoxAvailable;
        }
        return OpengramStrongBox.forDeletions(clientUserId).probeKey() == OpengramStrongBox.Probe.AVAILABLE;
    }

    private static OpengramSnapshotFile.Sealer sealerFor(long clientUserId, int mode) {
        if (mode != OpengramSnapshotFile.MODE_STRONGBOX) {
            return null;
        }
        if (hook != null) {
            return hook.sealer;
        }
        return OpengramStrongBox.forDeletions(clientUserId);
    }

    private static int storedMode(State state, int account) {
        int mode = state.mode;
        if (mode != OpengramSnapshotFile.MODE_STRONGBOX && mode != OpengramSnapshotFile.MODE_PLAINTEXT) {
            mode = preferenceMode(account);
        }
        if (mode != OpengramSnapshotFile.MODE_STRONGBOX && mode != OpengramSnapshotFile.MODE_PLAINTEXT) {
            return 0;
        }
        return mode;
    }

    private static boolean containsId(LongSparseArray<ArrayList<Integer>> found, int messageId) {
        if (found == null) {
            return false;
        }
        for (int i = 0; i < found.size(); i++) {
            ArrayList<Integer> ids = found.valueAt(i);
            if (ids != null && ids.contains(messageId)) {
                return true;
            }
        }
        return false;
    }

    private static long recordDialog(String record) {
        int split = record.indexOf(':', 2);
        if (split <= 2) {
            return 0;
        }
        try {
            return Long.parseLong(record.substring(2, split));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static long recordId(String record) {
        int split = record.lastIndexOf(':');
        if (split <= 1 || split >= record.length() - 1) {
            return 0;
        }
        try {
            return Long.parseLong(record.substring(split + 1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static boolean isRandomRecord(String record, long randomId) {
        if (record == null || record.length() < 5 || record.charAt(0) != 'r' || record.charAt(1) != ':') {
            return false;
        }
        int split = record.lastIndexOf(':');
        if (split <= 1 || split >= record.length() - 1) {
            return false;
        }
        try {
            return Long.parseLong(record.substring(split + 1)) == randomId;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    static void resetForTest() {
        hook = null;
        directoryOverride = null;
        forceMainThread = false;
        pendingLoadForTest = null;
        for (int i = 0; i < states.length; i++) {
            states[i] = null;
        }
    }

    private static boolean validRecord(String line) {
        if (line == null || line.length() < 5 || line.charAt(1) != ':') {
            return false;
        }
        char kind = line.charAt(0);
        if (kind != 'd' && kind != 'r') {
            return false;
        }
        int split = line.indexOf(':', 2);
        if (split <= 2 || split >= line.length() - 1 || line.indexOf(':', split + 1) >= 0) {
            return false;
        }
        try {
            Long.parseLong(line.substring(2, split));
            long id = Long.parseLong(line.substring(split + 1));
            if (kind == 'd') {
                return id != 0 && id <= Integer.MAX_VALUE && id >= Integer.MIN_VALUE;
            }
            return id != 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean validAccount(int account) {
        return account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT;
    }

    private static State stateLocked(int account) {
        if (states[account] == null) {
            states[account] = new State();
        }
        return states[account];
    }

    private static File file(long clientUserId) {
        if (clientUserId <= 0) {
            return null;
        }
        File directory = directoryOverride != null ? directoryOverride : (hook != null ? hook.directory : null);
        if (directory == null) {
            Context context = ApplicationLoader.applicationContext;
            if (context == null) {
                return null;
            }
            directory = context.getNoBackupFilesDir();
        }
        return new File(directory, FILE_PREFIX + clientUserId + FILE_SUFFIX);
    }

    private static final class State {
        boolean loaded;
        boolean error;
        boolean loading;
        long clientUserId;
        int mode;
        int generation;
        final LinkedHashSet<String> records = new LinkedHashSet<>();
    }
}
