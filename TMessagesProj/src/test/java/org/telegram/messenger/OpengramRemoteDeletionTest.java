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

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import androidx.collection.LongSparseArray;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class OpengramRemoteDeletionTest {

    private File directory;
    private OpengramRemoteDeletion.Hook hook;

    @Before
    public void setUp() throws Exception {
        OpengramRemoteDeletion.resetForTest();
        directory = Files.createTempDirectory("opengram-deletions").toFile();
        directory.deleteOnExit();
        hook = new OpengramRemoteDeletion.Hook();
        hook.clientUserId = 7;
        hook.directory = directory;
        hook.sealer = sealer;
        hook.strongBoxAvailable = true;
        OpengramRemoteDeletion.hook = hook;
    }

    @After
    public void tearDown() {
        OpengramRemoteDeletion.resetForTest();
    }

    private final OpengramSnapshotFile.Sealer sealer = new OpengramSnapshotFile.Sealer() {
        @Override
        public byte[] seal(byte[] aad, byte[] body) {
            int sum = checksum(aad, body);
            byte[] out = new byte[body.length + 5];
            out[0] = (byte) (sum >>> 24);
            out[1] = (byte) (sum >>> 16);
            out[2] = (byte) (sum >>> 8);
            out[3] = (byte) sum;
            out[4] = (byte) (aad == null ? 0 : aad.length);
            System.arraycopy(body, 0, out, 5, body.length);
            return out;
        }

        @Override
        public byte[] open(byte[] aad, byte[] sealed) {
            if (sealed == null || sealed.length < 5 || sealed[4] != (byte) (aad == null ? 0 : aad.length)) {
                throw new IllegalStateException("bad seal");
            }
            byte[] body = new byte[sealed.length - 5];
            System.arraycopy(sealed, 5, body, 0, body.length);
            int sum = checksum(aad, body);
            int stored = ((sealed[0] & 0xff) << 24) | ((sealed[1] & 0xff) << 16) | ((sealed[2] & 0xff) << 8) | (sealed[3] & 0xff);
            if (sum != stored) {
                throw new IllegalStateException("bad seal");
            }
            return body;
        }

        private int checksum(byte[] aad, byte[] body) {
            int sum = 1;
            if (aad != null) {
                for (byte value : aad) {
                    sum = sum * 31 + value;
                }
            }
            if (body != null) {
                for (byte value : body) {
                    sum = sum * 31 + value;
                }
            }
            return sum;
        }
    };

    @Test
    public void roundTripKeepsMessageAndSecretRandomLines() throws Exception {
        File file = tempFile();
        long userId = 42;
        ArrayList<String> records = new ArrayList<>();
        records.add(OpengramRemoteDeletion.messageRecord(-100, 7));
        records.add(OpengramRemoteDeletion.randomRecord(-100, 9001L));
        records.add(OpengramRemoteDeletion.messageRecord(5, -3));
        assertTrue(OpengramRemoteDeletion.writeRecords(file, OpengramSnapshotFile.MODE_PLAINTEXT, userId, records, null));

        OpengramRemoteDeletion.Snapshot snapshot = OpengramRemoteDeletion.readRecords(file, userId, null);
        assertEquals(OpengramSnapshotFile.Status.OK, snapshot.status);
        assertEquals(records, snapshot.records);

        assertTrue(OpengramRemoteDeletion.writeRecords(file, OpengramSnapshotFile.MODE_STRONGBOX, userId, records, sealer));
        OpengramRemoteDeletion.Snapshot sealed = OpengramRemoteDeletion.readRecords(file, userId, sealer);
        assertEquals(OpengramSnapshotFile.Status.OK, sealed.status);
        assertEquals(OpengramSnapshotFile.MODE_STRONGBOX, sealed.mode);
        assertEquals(records, sealed.records);
    }

    @Test
    public void failedWriteLeavesThePreviousFile() throws Exception {
        File file = tempFile();
        long userId = 7;
        ArrayList<String> records = new ArrayList<>();
        records.add(OpengramRemoteDeletion.messageRecord(3, 8));
        assertTrue(OpengramRemoteDeletion.writeRecords(file, OpengramSnapshotFile.MODE_PLAINTEXT, userId, records, null));
        byte[] before = Files.readAllBytes(file.toPath());

        OpengramSnapshotFile.Sealer broken = new OpengramSnapshotFile.Sealer() {
            @Override
            public byte[] seal(byte[] aad, byte[] body) {
                throw new IllegalStateException("seal failed");
            }

            @Override
            public byte[] open(byte[] aad, byte[] sealed) {
                throw new IllegalStateException("open failed");
            }
        };
        assertFalse(OpengramRemoteDeletion.writeRecords(file, OpengramSnapshotFile.MODE_STRONGBOX, userId, records, broken));
        assertArrayEquals(before, Files.readAllBytes(file.toPath()));
        OpengramRemoteDeletion.Snapshot snapshot = OpengramRemoteDeletion.readRecords(file, userId, null);
        assertEquals(OpengramSnapshotFile.Status.OK, snapshot.status);
        assertEquals(records, snapshot.records);
    }

    @Test
    public void corruptLineStopsTheSnapshotFromBeingTrusted() throws Exception {
        File file = tempFile();
        long userId = 9;
        LinkedHashSet<String> peers = new LinkedHashSet<>();
        peers.add(OpengramRemoteDeletion.messageRecord(1, 2));
        peers.add("broken");
        assertTrue(OpengramSnapshotFile.write(file, new OpengramSnapshotFile.Record(OpengramSnapshotFile.MODE_PLAINTEXT, 0, new long[]{userId}, peers), null));

        OpengramRemoteDeletion.Snapshot snapshot = OpengramRemoteDeletion.readRecords(file, userId, null);
        assertEquals(OpengramSnapshotFile.Status.CORRUPT, snapshot.status);
        assertTrue(snapshot.records.isEmpty());
    }

    @Test
    public void localRemovalDropsOnlyThatRecord() throws Exception {
        File file = tempFile();
        long userId = 11;
        String kept = OpengramRemoteDeletion.messageRecord(-20, 4);
        String removed = OpengramRemoteDeletion.messageRecord(-20, 5);
        String randomKept = OpengramRemoteDeletion.randomRecord(-20, 77L);
        ArrayList<String> records = new ArrayList<>();
        records.add(kept);
        records.add(removed);
        records.add(randomKept);
        assertTrue(OpengramRemoteDeletion.writeRecords(file, OpengramSnapshotFile.MODE_PLAINTEXT, userId, records, null));

        records.remove(removed);
        assertTrue(OpengramRemoteDeletion.writeRecords(file, OpengramSnapshotFile.MODE_PLAINTEXT, userId, records, null));
        OpengramRemoteDeletion.Snapshot snapshot = OpengramRemoteDeletion.readRecords(file, userId, null);
        assertEquals(OpengramSnapshotFile.Status.OK, snapshot.status);
        assertEquals(Arrays.asList(kept, randomKept), snapshot.records);
    }

    @Test
    public void fullWipeLeavesNoIds() throws Exception {
        File file = tempFile();
        long userId = 13;
        ArrayList<String> records = new ArrayList<>();
        records.add(OpengramRemoteDeletion.messageRecord(1, 2));
        records.add(OpengramRemoteDeletion.randomRecord(1, 3L));
        assertTrue(OpengramRemoteDeletion.writeRecords(file, OpengramSnapshotFile.MODE_PLAINTEXT, userId, records, null));
        assertTrue(OpengramSnapshotFile.delete(file));

        OpengramRemoteDeletion.Snapshot snapshot = OpengramRemoteDeletion.readRecords(file, userId, null);
        assertEquals(OpengramSnapshotFile.Status.MISSING, snapshot.status);
        assertTrue(snapshot.records.isEmpty());
        assertFalse(file.exists());
    }

    @Test
    public void corruptSnapshotDoesNotTurnTheSettingOn() throws Exception {
        File snapshot = snapshotFile();
        LinkedHashSet<String> peers = new LinkedHashSet<>();
        peers.add("broken");
        assertTrue(OpengramSnapshotFile.write(snapshot, new OpengramSnapshotFile.Record(OpengramSnapshotFile.MODE_PLAINTEXT, 0, new long[]{hook.clientUserId}, peers), null));

        assertFalse(OpengramRemoteDeletion.keeps(0));
        assertFalse(OpengramRemoteDeletion.enable(0, OpengramSnapshotFile.MODE_PLAINTEXT));
        assertFalse(OpengramRemoteDeletion.keeps(0));
        assertFalse(hook.remoteDeletion);
        assertFalse(snapshot.exists());

        assertTrue(OpengramRemoteDeletion.enable(0, OpengramSnapshotFile.MODE_PLAINTEXT));
        assertTrue(OpengramRemoteDeletion.keeps(0));
        assertEquals(OpengramSnapshotFile.MODE_PLAINTEXT, hook.remoteDeletionMode);
    }

    @Test
    public void failedSealDoesNotRecordTheDeletion() throws Exception {
        assertTrue(OpengramRemoteDeletion.enable(0, OpengramSnapshotFile.MODE_PLAINTEXT));
        ArrayList<Integer> kept = new ArrayList<>();
        kept.add(4);
        assertTrue(OpengramRemoteDeletion.markMessages(0, 3L, kept));
        assertTrue(OpengramRemoteDeletion.isMarked(0, 3L, 4));

        File blocked = new File(directory, "not-a-directory");
        assertTrue(blocked.createNewFile());
        hook.directory = blocked;
        ArrayList<Integer> added = new ArrayList<>();
        added.add(5);
        assertFalse(OpengramRemoteDeletion.markMessages(0, 3L, added));
        assertFalse(OpengramRemoteDeletion.isMarked(0, 3L, 5));
        assertTrue(OpengramRemoteDeletion.isMarked(0, 3L, 4));
    }

    @Test
    public void forgetMessagesDropsOnlyThatRecord() {
        assertTrue(OpengramRemoteDeletion.enable(0, OpengramSnapshotFile.MODE_PLAINTEXT));
        ArrayList<Integer> ids = new ArrayList<>();
        ids.add(4);
        ids.add(5);
        assertTrue(OpengramRemoteDeletion.markMessages(0, -20L, ids));
        ArrayList<Integer> removed = new ArrayList<>();
        removed.add(4);
        OpengramRemoteDeletion.forgetMessages(0, -20L, removed);

        assertFalse(OpengramRemoteDeletion.isMarked(0, -20L, 4));
        assertTrue(OpengramRemoteDeletion.isMarked(0, -20L, 5));
        OpengramRemoteDeletion.Snapshot snapshot = OpengramRemoteDeletion.readRecords(snapshotFile(), hook.clientUserId, null);
        assertEquals(Arrays.asList(OpengramRemoteDeletion.messageRecord(-20L, 5)), snapshot.records);
    }

    @Test
    public void disableDeletesTheSnapshotAndHidesMarks() {
        assertTrue(OpengramRemoteDeletion.enable(0, OpengramSnapshotFile.MODE_PLAINTEXT));
        ArrayList<Integer> ids = new ArrayList<>();
        ids.add(8);
        assertTrue(OpengramRemoteDeletion.markMessages(0, 1L, ids));
        OpengramRemoteDeletion.disable(0);

        assertFalse(OpengramRemoteDeletion.keeps(0));
        assertFalse(OpengramRemoteDeletion.isMarked(0, 1L, 8));
        assertFalse(snapshotFile().exists());
        assertEquals(0, hook.remoteDeletionMode);
    }

    @Test
    public void enableStrongBoxRewritesAPlaintextSnapshot() throws Exception {
        ArrayList<String> records = new ArrayList<>();
        records.add(OpengramRemoteDeletion.messageRecord(-100L, 7));
        assertTrue(OpengramRemoteDeletion.writeRecords(snapshotFile(), OpengramSnapshotFile.MODE_PLAINTEXT, hook.clientUserId, records, null));

        assertTrue(OpengramRemoteDeletion.enable(0, OpengramSnapshotFile.MODE_STRONGBOX));
        OpengramRemoteDeletion.Snapshot snapshot = OpengramRemoteDeletion.readRecords(snapshotFile(), hook.clientUserId, sealer);
        assertEquals(OpengramSnapshotFile.Status.OK, snapshot.status);
        assertEquals(OpengramSnapshotFile.MODE_STRONGBOX, snapshot.mode);
        assertEquals(records, snapshot.records);
        assertEquals(OpengramSnapshotFile.MODE_STRONGBOX, hook.remoteDeletionMode);
        assertTrue(OpengramRemoteDeletion.isMarked(0, -100L, 7));
    }

    @Test
    public void keepsFollowsThePreference() {
        assertFalse(OpengramRemoteDeletion.keeps(0));
        assertTrue(OpengramRemoteDeletion.enable(0, OpengramSnapshotFile.MODE_PLAINTEXT));
        assertTrue(OpengramRemoteDeletion.keeps(0));
        hook.remoteDeletion = false;
        assertFalse(OpengramRemoteDeletion.keeps(0));
        assertFalse(OpengramRemoteDeletion.isMarked(0, 1L, 1));
    }

    @Test
    public void keptGroupsMarkedMessagesByDialog() {
        assertTrue(OpengramRemoteDeletion.enable(0, OpengramSnapshotFile.MODE_PLAINTEXT));
        ArrayList<Integer> first = new ArrayList<>();
        first.add(4);
        first.add(5);
        ArrayList<Integer> second = new ArrayList<>();
        second.add(9);
        assertTrue(OpengramRemoteDeletion.markMessages(0, -20L, first));
        assertTrue(OpengramRemoteDeletion.markMessages(0, 3L, second));
        ArrayList<Long> randoms = new ArrayList<>();
        randoms.add(77L);
        assertTrue(OpengramRemoteDeletion.markRandoms(0, -20L, randoms));

        OpengramRemoteDeletion.KeptMessages kept = OpengramRemoteDeletion.kept(0);
        assertEquals(Arrays.asList(4, 5), kept.messages.get(-20L));
        assertEquals(Arrays.asList(9), kept.messages.get(3L));
        assertEquals(Arrays.asList(77L), kept.randoms.get(-20L));
    }

    @Test
    public void channelPushUsesTheChannelDialog() {
        assertEquals(-42L, OpengramRemoteDeletion.deletionDialogId(99L, 42L));
        assertEquals(15L, OpengramRemoteDeletion.deletionDialogId(15L, 0L));
    }

    @Test
    public void historyClearSkipsLocalAndStillServedMessages() {
        assertTrue(OpengramRemoteDeletion.clearedByAvailableMin(5, 10));
        assertFalse(OpengramRemoteDeletion.clearedByAvailableMin(10, 10));
        assertFalse(OpengramRemoteDeletion.clearedByAvailableMin(-3, 10));
        assertFalse(OpengramRemoteDeletion.clearedByAvailableMin(0, 10));
    }

    @Test
    public void unresolvedDeleteIdsAreNotTreatedAsRecorded() {
        LongSparseArray<ArrayList<Integer>> found = new LongSparseArray<>();
        ArrayList<Integer> stored = new ArrayList<>();
        stored.add(1);
        stored.add(2);
        found.put(-5L, stored);
        ArrayList<Integer> requested = new ArrayList<>();
        requested.add(1);
        requested.add(2);
        requested.add(3);
        assertEquals(Arrays.asList(3), OpengramRemoteDeletion.idsNotFound(requested, found));
        assertTrue(OpengramRemoteDeletion.idsNotFound(requested, new LongSparseArray<>()).containsAll(requested));
    }

    @Test
    public void slowSealDoesNotBlockAPublishedLookup() throws Exception {
        assertTrue(OpengramRemoteDeletion.enable(0, OpengramSnapshotFile.MODE_STRONGBOX));
        ArrayList<Integer> kept = new ArrayList<>();
        kept.add(4);
        assertTrue(OpengramRemoteDeletion.markMessages(0, 3L, kept));

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        hook.sealer = new OpengramSnapshotFile.Sealer() {
            @Override
            public byte[] seal(byte[] aad, byte[] body) throws Exception {
                entered.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                return sealer.seal(aad, body);
            }

            @Override
            public byte[] open(byte[] aad, byte[] sealed) throws Exception {
                return sealer.open(aad, sealed);
            }
        };
        ArrayList<Integer> added = new ArrayList<>();
        added.add(5);
        AtomicBoolean saved = new AtomicBoolean();
        Thread writer = new Thread(() -> saved.set(OpengramRemoteDeletion.markMessages(0, 3L, added)));
        writer.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        long started = System.nanoTime();
        assertTrue(OpengramRemoteDeletion.isMarked(0, 3L, 4));
        assertFalse(OpengramRemoteDeletion.isMarked(0, 3L, 5));
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(1));
        release.countDown();
        writer.join(5000);
        assertFalse(writer.isAlive());
        assertTrue(saved.get());
        assertTrue(OpengramRemoteDeletion.isMarked(0, 3L, 4));
        assertTrue(OpengramRemoteDeletion.isMarked(0, 3L, 5));
    }

    @Test
    public void slowerSealKeepsTheEarlierMark() throws Exception {
        assertTrue(OpengramRemoteDeletion.enable(0, OpengramSnapshotFile.MODE_STRONGBOX));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<byte[]> bodies = Collections.synchronizedList(new ArrayList<byte[]>());
        AtomicInteger seals = new AtomicInteger();
        hook.sealer = new OpengramSnapshotFile.Sealer() {
            @Override
            public byte[] seal(byte[] aad, byte[] body) throws Exception {
                bodies.add(Arrays.copyOf(body, body.length));
                if (seals.incrementAndGet() == 1) {
                    entered.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                }
                return sealer.seal(aad, body);
            }

            @Override
            public byte[] open(byte[] aad, byte[] sealed) throws Exception {
                return sealer.open(aad, sealed);
            }
        };
        AtomicBoolean firstSaved = new AtomicBoolean();
        AtomicBoolean secondSaved = new AtomicBoolean();
        ArrayList<Integer> firstIds = new ArrayList<>();
        firstIds.add(1);
        ArrayList<Integer> secondIds = new ArrayList<>();
        secondIds.add(2);
        Thread first = new Thread(() -> firstSaved.set(OpengramRemoteDeletion.markMessages(0, 3L, firstIds)));
        Thread second = new Thread(() -> secondSaved.set(OpengramRemoteDeletion.markMessages(0, 3L, secondIds)));
        first.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        second.start();
        assertTrue(second.getState() != Thread.State.NEW);
        release.countDown();
        first.join(5000);
        second.join(5000);
        assertFalse(first.isAlive());
        assertFalse(second.isAlive());
        assertTrue(firstSaved.get());
        assertTrue(secondSaved.get());

        OpengramRemoteDeletion.Snapshot snapshot = OpengramRemoteDeletion.readRecords(snapshotFile(), hook.clientUserId, hook.sealer);
        assertEquals(OpengramSnapshotFile.Status.OK, snapshot.status);
        assertTrue(snapshot.records.contains(OpengramRemoteDeletion.messageRecord(3L, 1)));
        assertTrue(snapshot.records.contains(OpengramRemoteDeletion.messageRecord(3L, 2)));
        assertTrue(OpengramRemoteDeletion.isMarked(0, 3L, 1));
        assertTrue(OpengramRemoteDeletion.isMarked(0, 3L, 2));
        String last = new String(bodies.get(bodies.size() - 1), StandardCharsets.UTF_8);
        assertTrue(last.contains(OpengramRemoteDeletion.messageRecord(3L, 1)));
        assertTrue(last.contains(OpengramRemoteDeletion.messageRecord(3L, 2)));
    }

    @Test
    public void keepDialogRetainsKickedAndBannedChatsOnlyWhenAntiRecallIsOn() {
        TLRPC.TL_channel kicked = new TLRPC.TL_channel();
        kicked.kicked = true;
        kicked.left = true;
        TLRPC.TL_channelForbidden forbidden = new TLRPC.TL_channelForbidden();
        TLRPC.TL_chatForbidden forbiddenChat = new TLRPC.TL_chatForbidden();
        TLRPC.TL_channel banned = new TLRPC.TL_channel();
        banned.banned_rights = new TLRPC.TL_chatBannedRights();
        banned.banned_rights.view_messages = true;
        TLRPC.TL_channel left = new TLRPC.TL_channel();
        left.left = true;
        TLRPC.TL_channel member = new TLRPC.TL_channel();

        assertFalse(OpengramRemoteDeletion.keepDialog(0, kicked));
        hook.remoteDeletion = true;
        assertTrue(OpengramRemoteDeletion.keepDialog(0, kicked));
        assertTrue(OpengramRemoteDeletion.keepDialog(0, forbidden));
        assertTrue(OpengramRemoteDeletion.keepDialog(0, forbiddenChat));
        assertTrue(OpengramRemoteDeletion.keepDialog(0, banned));
        assertFalse(OpengramRemoteDeletion.keepDialog(0, left));
        assertFalse(OpengramRemoteDeletion.keepDialog(0, member));
        assertFalse(OpengramRemoteDeletion.keepDialog(0, null));
        assertFalse(OpengramRemoteDeletion.keepChatStories(0, 5));
    }

    @Test
    public void corruptSnapshotIsNotWrittenBackEmpty() throws Exception {
        hook.remoteDeletion = true;
        hook.remoteDeletionMode = OpengramSnapshotFile.MODE_PLAINTEXT;
        File snapshot = snapshotFile();
        Files.write(snapshot.toPath(), new byte[]{1, 2, 3, 4});
        byte[] before = Files.readAllBytes(snapshot.toPath());
        ArrayList<Integer> ids = new ArrayList<>();
        ids.add(4);
        assertFalse(OpengramRemoteDeletion.markMessages(0, 3L, ids));
        assertArrayEquals(before, Files.readAllBytes(snapshot.toPath()));
        assertFalse(OpengramRemoteDeletion.isMarked(0, 3L, 4));
    }

    @Test
    public void unloadedMainThreadLookupDoesNotDropAMark() throws Exception {
        assertTrue(OpengramRemoteDeletion.enable(0, OpengramSnapshotFile.MODE_PLAINTEXT));
        ArrayList<Integer> ids = new ArrayList<>();
        ids.add(4);
        assertTrue(OpengramRemoteDeletion.markMessages(0, 3L, ids));
        byte[] before = Files.readAllBytes(snapshotFile().toPath());
        OpengramRemoteDeletion.dropMemoryForTest();
        OpengramRemoteDeletion.forceMainThread = true;

        assertFalse(OpengramRemoteDeletion.ready(0));
        assertFalse(OpengramRemoteDeletion.isMarked(0, 3L, 4));
        assertTrue(OpengramRemoteDeletion.kept(0).isEmpty());
        assertArrayEquals(before, Files.readAllBytes(snapshotFile().toPath()));

        OpengramRemoteDeletion.runPendingLoadForTest();
        assertTrue(OpengramRemoteDeletion.ready(0));
        assertTrue(OpengramRemoteDeletion.isMarked(0, 3L, 4));
        assertEquals(Arrays.asList(4), OpengramRemoteDeletion.kept(0).messages.get(3L));
    }

    private File snapshotFile() {
        return new File(directory, "opengram-deletions-" + hook.clientUserId + ".bin");
    }

    private static File tempFile() throws Exception {
        File file = File.createTempFile("opengram-deletions-", ".bin");
        file.delete();
        file.deleteOnExit();
        return file;
    }
}
