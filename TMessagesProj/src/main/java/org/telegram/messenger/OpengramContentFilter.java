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

import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

public final class OpengramContentFilter {

    public static final int MAX_KEYWORDS = 32;
    public static final int MAX_KEYWORD_LENGTH = 48;
    public static final int MAX_CHANNELS = 256;
    public static final int MAX_EXCLUSIONS = 256;
    static final String CHANNEL_PREFIX = "\u007F";
    static final String EXCLUDE_PREFIX = "\u007E";

    private static final int ACCOUNT_SLOTS = 4;
    private static final String FILE_PREFIX = "opengram-filter-";
    private static final String FILE_SUFFIX = ".bin";
    private static final int KEYWORDS_ADD = 0;
    private static final int KEYWORDS_REMOVE = 1;
    private static final int KEYWORDS_REPLACE = 2;
    private static final int DIALOG_ADD_CHANNEL = 3;
    private static final int DIALOG_REMOVE_CHANNEL = 4;
    private static final int DIALOG_ADD_EXCLUSION = 5;
    private static final int DIALOG_REMOVE_EXCLUSION = 6;
    private static final Object lock = new Object();
    private static final Object writeLock = new Object();
    private static final State[] states = new State[ACCOUNT_SLOTS];
    static File directoryOverride;
    static Hook hook;

    static final class Hook {
        boolean messageFilter;
        int messageFilterMode;
        long clientUserId;
        boolean strongBoxAvailable;
        OpengramSnapshotFile.Sealer sealer;
        File directory;
    }

    public enum Phase {
        DISABLED,
        READY,
        ERROR,
        LOADING
    }

    public static final class Snapshot {
        public final OpengramSnapshotFile.Status status;
        public final List<String> keywords;
        public final List<Long> channels;
        public final List<Long> exclusions;

        Snapshot(OpengramSnapshotFile.Status status, List<String> keywords) {
            this(status, keywords, Collections.<Long>emptyList(), Collections.<Long>emptyList());
        }

        Snapshot(OpengramSnapshotFile.Status status, List<String> keywords, List<Long> channels) {
            this(status, keywords, channels, Collections.<Long>emptyList());
        }

        Snapshot(OpengramSnapshotFile.Status status, List<String> keywords, List<Long> channels, List<Long> exclusions) {
            this.status = status;
            this.keywords = keywords == null ? Collections.<String>emptyList() : keywords;
            this.channels = channels == null ? Collections.<Long>emptyList() : channels;
            this.exclusions = exclusions == null ? Collections.<Long>emptyList() : exclusions;
        }
    }

    private static final class State {
        boolean loaded;
        boolean error;
        boolean loading;
        long clientUserId;
        int mode;
        int generation;
        final ArrayList<String> keywords = new ArrayList<>();
        final ArrayList<String> folded = new ArrayList<>();
        final ArrayList<Long> channels = new ArrayList<>();
        final ArrayList<Long> exclusions = new ArrayList<>();

        void clear() {
            loaded = false;
            error = false;
            loading = false;
            clientUserId = 0;
            mode = 0;
            generation++;
            keywords.clear();
            folded.clear();
            channels.clear();
            exclusions.clear();
        }

        void fail(long clientUserId, int mode) {
            loaded = true;
            error = true;
            this.clientUserId = clientUserId;
            this.mode = mode;
            generation++;
            keywords.clear();
            folded.clear();
            channels.clear();
            exclusions.clear();
        }

        void replaceKeywords(Collection<String> next) {
            keywords.clear();
            folded.clear();
            if (next == null) {
                return;
            }
            for (String keyword : next) {
                if (keyword == null) {
                    continue;
                }
                keywords.add(keyword);
                if (!keyword.isEmpty()) {
                    folded.add(foldYo(keyword.toLowerCase(Locale.ROOT)));
                }
            }
        }

        void replaceChannels(Collection<Long> next) {
            channels.clear();
            if (next == null) {
                return;
            }
            for (Long channelId : next) {
                if (channelId != null && channelId < 0 && !channels.contains(channelId)) {
                    channels.add(channelId);
                }
            }
        }

        void replaceExclusions(Collection<Long> next) {
            exclusions.clear();
            if (next == null) {
                return;
            }
            for (Long dialogId : next) {
                if (dialogId != null && dialogId != 0 && !DialogObject.isEncryptedDialog(dialogId) && !exclusions.contains(dialogId)) {
                    exclusions.add(dialogId);
                }
            }
        }
    }

    private OpengramContentFilter() {
    }

    public static List<String> parseKeywords(String raw) {
        ArrayList<String> keywords = new ArrayList<>();
        if (raw == null || raw.isEmpty()) {
            return keywords;
        }
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        int start = 0;
        for (int i = 0; i <= raw.length(); i++) {
            if (i != raw.length() && raw.charAt(i) != ',') {
                continue;
            }
            String token = raw.substring(start, i).replace('\n', ' ').replace('\r', ' ').trim();
            start = i + 1;
            if (token.isEmpty() || token.length() > MAX_KEYWORD_LENGTH || token.charAt(0) == CHANNEL_PREFIX.charAt(0) || token.charAt(0) == EXCLUDE_PREFIX.charAt(0)) {
                continue;
            }
            if (!seen.add(token.toLowerCase(Locale.ROOT))) {
                continue;
            }
            keywords.add(token);
            if (keywords.size() == MAX_KEYWORDS) {
                break;
            }
        }
        return keywords;
    }

    private static final String[][] PLURAL_PAIRS = {
        {"child", "children"},
        {"person", "people"},
        {"man", "men"},
        {"woman", "women"},
        {"mouse", "mice"},
        {"goose", "geese"},
        {"tooth", "teeth"},
        {"foot", "feet"},
        {"ox", "oxen"},
        {"knife", "knives"},
        {"life", "lives"},
        {"wife", "wives"},
        {"wolf", "wolves"},
        {"leaf", "leaves"},
        {"half", "halves"},
        {"calf", "calves"},
        {"loaf", "loaves"},
        {"self", "selves"},
        {"shelf", "shelves"},
        {"thief", "thieves"},
        {"elf", "elves"},
        {"sheaf", "sheaves"},
        {"bus", "buses"}
    };

    private static final String[] UNCHANGED_WORDS = {
        "series", "species", "news", "this", "his", "its", "plus", "thus"
    };

    private static final String[][] RUSSIAN_PAIRS = {
        {"человек", "люди"},
        {"ребенок", "дети"},
        {"друг", "друзья"},
        {"брат", "братья"},
        {"стул", "стулья"},
        {"сын", "сыновья"},
        {"муж", "мужья"},
        {"дерево", "деревья"},
        {"перо", "перья"},
        {"лист", "листья"},
        {"глаз", "глаза"},
        {"дом", "дома"},
        {"город", "города"},
        {"номер", "номера"},
        {"учитель", "учителя"},
        {"доктор", "доктора"},
        {"профессор", "профессора"},
        {"берег", "берега"},
        {"лес", "леса"},
        {"снег", "снега"},
        {"поезд", "поезда"},
        {"адрес", "адреса"},
        {"директор", "директора"},
        {"паспорт", "паспорта"},
        {"цвет", "цвета"},
        {"голос", "голоса"},
        {"вечер", "вечера"},
        {"мастер", "мастера"},
        {"сосед", "соседи"},
        {"черт", "черти"},
        {"чудо", "чудеса"},
        {"небо", "небеса"},
        {"мать", "матери"},
        {"дочь", "дочери"},
        {"имя", "имена"},
        {"время", "времена"},
        {"племя", "племена"},
        {"семя", "семена"},
        {"знамя", "знамена"},
        {"стремя", "стремена"},
        {"пламя", "пламена"},
        {"вымя", "вымена"},
        {"темя", "темена"},
        {"бремя", "бремена"}
    };

    private static final String[] RUSSIAN_INDECLINABLE = {
        "кофе", "кафе", "метро", "пальто", "кино", "радио", "бюро", "депо", "какао", "такси", "меню", "шоссе", "ателье"
    };

    public static boolean matchesText(CharSequence text, Collection<String> keywords) {
        if (text == null || text.length() == 0 || keywords == null || keywords.isEmpty()) {
            return false;
        }
        String haystack = foldYo(text.toString().toLowerCase(Locale.ROOT));
        for (String keyword : keywords) {
            if (keyword == null || keyword.isEmpty()) {
                continue;
            }
            if (keywordMatches(haystack, foldYo(keyword.toLowerCase(Locale.ROOT)))) {
                return true;
            }
        }
        return false;
    }

    private static String foldYo(String value) {
        if (value.indexOf('ё') < 0) {
            return value;
        }
        return value.replace('ё', 'е');
    }

    private static boolean keywordMatches(String haystackLower, String keywordLower) {
        if (!lettersAndSpaces(keywordLower)) {
            return haystackLower.contains(keywordLower);
        }
        ArrayList<String> words = letterWords(keywordLower);
        if (words.isEmpty()) {
            return haystackLower.contains(keywordLower);
        }
        return phraseMatches(haystackLower, words);
    }

    private static boolean lettersAndSpaces(String keyword) {
        boolean letter = false;
        for (int i = 0; i < keyword.length(); i++) {
            char c = keyword.charAt(i);
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t') {
                continue;
            }
            if (!Character.isLetter(c)) {
                return false;
            }
            letter = true;
        }
        return letter;
    }

    private static ArrayList<String> letterWords(String text) {
        ArrayList<String> words = new ArrayList<>();
        int start = -1;
        for (int i = 0; i <= text.length(); i++) {
            boolean letter = i < text.length() && Character.isLetter(text.charAt(i));
            if (letter && start < 0) {
                start = i;
            } else if (!letter && start >= 0) {
                words.add(text.substring(start, i));
                start = -1;
            }
        }
        return words;
    }

    private static boolean phraseMatches(String haystack, ArrayList<String> words) {
        for (int i = 0; i < haystack.length(); i++) {
            if (!Character.isLetter(haystack.charAt(i))) {
                continue;
            }
            if (i > 0 && Character.isLetter(haystack.charAt(i - 1))) {
                continue;
            }
            if (phraseAt(haystack, i, words)) {
                return true;
            }
        }
        return false;
    }

    private static boolean phraseAt(String haystack, int start, ArrayList<String> words) {
        int pos = start;
        for (int w = 0; w < words.size(); w++) {
            if (w > 0) {
                if (pos >= haystack.length() || !Character.isWhitespace(haystack.charAt(pos))) {
                    return false;
                }
                while (pos < haystack.length() && Character.isWhitespace(haystack.charAt(pos))) {
                    pos++;
                }
            }
            int end = pos;
            while (end < haystack.length() && Character.isLetter(haystack.charAt(end))) {
                end++;
            }
            if (end == pos) {
                return false;
            }
            String found = haystack.substring(pos, end);
            if (w == words.size() - 1) {
                if (!sameWord(words.get(w), found)) {
                    return false;
                }
            } else if (!found.equals(words.get(w))) {
                return false;
            }
            pos = end;
        }
        return true;
    }

    private static boolean sameWord(String keywordWord, String found) {
        if (keywordWord.equals(found)) {
            return true;
        }
        if (isCyrillicWord(keywordWord)) {
            return russianSame(keywordWord, found);
        }
        if (!isLatinWord(keywordWord)) {
            return false;
        }
        String pair = pairOf(keywordWord);
        if (pair != null) {
            return pair.equals(found);
        }
        if (keywordWord.length() < 3 || isUnchanged(keywordWord)) {
            return false;
        }
        String plural = pluralize(keywordWord);
        if (plural != null && !isUnchanged(plural) && plural.equals(found)) {
            return true;
        }
        String singular = singularize(keywordWord);
        return singular != null && singular.equals(found);
    }

    private static boolean isLatinWord(String word) {
        if (word.isEmpty()) {
            return false;
        }
        for (int i = 0; i < word.length(); i++) {
            char c = word.charAt(i);
            if (c < 'a' || c > 'z') {
                return false;
            }
        }
        return true;
    }

    private static boolean isCyrillicWord(String word) {
        if (word.isEmpty()) {
            return false;
        }
        for (int i = 0; i < word.length(); i++) {
            char c = word.charAt(i);
            if (c < 'а' || c > 'я') {
                return false;
            }
        }
        return true;
    }

    private static boolean russianSame(String keyword, String found) {
        if (!isCyrillicWord(found)) {
            return false;
        }
        if (russianPaired(keyword, found)) {
            return true;
        }
        if (keyword.length() < 2 || found.length() < 2) {
            return false;
        }
        String plural = russianPlural(keyword);
        if (plural != null && plural.equals(found)) {
            return true;
        }
        String other = russianPlural(found);
        return other != null && other.equals(keyword);
    }

    private static boolean russianPaired(String a, String b) {
        for (int i = 0; i < RUSSIAN_PAIRS.length; i++) {
            String left = RUSSIAN_PAIRS[i][0];
            String right = RUSSIAN_PAIRS[i][1];
            if ((a.equals(left) && b.equals(right)) || (a.equals(right) && b.equals(left))) {
                return true;
            }
        }
        return false;
    }

    private static boolean russianReplacesRegular(String word) {
        if (isRussianIndeclinable(word)) {
            return true;
        }
        for (int i = 0; i < RUSSIAN_PAIRS.length; i++) {
            if (word.equals(RUSSIAN_PAIRS[i][1])) {
                return true;
            }
            if (word.equals(RUSSIAN_PAIRS[i][0]) && !"лист".equals(word)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isRussianIndeclinable(String word) {
        for (int i = 0; i < RUSSIAN_INDECLINABLE.length; i++) {
            if (word.equals(RUSSIAN_INDECLINABLE[i])) {
                return true;
            }
        }
        return false;
    }

    private static String russianPlural(String word) {
        if (word.length() < 2 || russianReplacesRegular(word)) {
            return null;
        }
        char last = word.charAt(word.length() - 1);
        if (last == 'ы' || last == 'и') {
            return null;
        }
        char prev = word.charAt(word.length() - 2);
        String stem = word.substring(0, word.length() - 1);
        if (last == 'а') {
            return stem + (hushingOrVelar(prev) ? "и" : "ы");
        }
        if (last == 'я') {
            return stem + "и";
        }
        if (last == 'о') {
            return stem + "а";
        }
        if (last == 'е') {
            return stem + (prev == 'ц' || hushingOrVelar(prev) ? "а" : "я");
        }
        if (last == 'ь' || last == 'й') {
            return stem + "и";
        }
        if (isRussianConsonant(last)) {
            return word + (hushingOrVelar(last) ? "и" : "ы");
        }
        return null;
    }

    private static boolean hushingOrVelar(char c) {
        return c == 'г' || c == 'к' || c == 'х' || c == 'ж' || c == 'ч' || c == 'ш' || c == 'щ';
    }

    private static boolean isRussianConsonant(char c) {
        return c == 'б' || c == 'в' || c == 'г' || c == 'д' || c == 'ж' || c == 'з'
            || c == 'к' || c == 'л' || c == 'м' || c == 'н' || c == 'п' || c == 'р'
            || c == 'с' || c == 'т' || c == 'ф' || c == 'х' || c == 'ц' || c == 'ч'
            || c == 'ш' || c == 'щ';
    }

    private static String pairOf(String word) {
        for (int i = 0; i < PLURAL_PAIRS.length; i++) {
            if (word.equals(PLURAL_PAIRS[i][0])) {
                return PLURAL_PAIRS[i][1];
            }
            if (word.equals(PLURAL_PAIRS[i][1])) {
                return PLURAL_PAIRS[i][0];
            }
        }
        return null;
    }

    private static boolean isUnchanged(String word) {
        for (int i = 0; i < UNCHANGED_WORDS.length; i++) {
            if (word.equals(UNCHANGED_WORDS[i])) {
                return true;
            }
        }
        return false;
    }

    private static boolean consonantY(String word) {
        if (word.length() < 2 || word.charAt(word.length() - 1) != 'y') {
            return false;
        }
        char prev = word.charAt(word.length() - 2);
        return prev != 'a' && prev != 'e' && prev != 'i' && prev != 'o' && prev != 'u';
    }

    private static String pluralize(String word) {
        if (consonantY(word)) {
            return word.substring(0, word.length() - 1) + "ies";
        }
        if (word.endsWith("ch") || word.endsWith("sh") || word.endsWith("x") || word.endsWith("z") || word.endsWith("ss")) {
            if (word.endsWith("es")) {
                return null;
            }
            return word + "es";
        }
        if (word.endsWith("s") && !word.endsWith("ss")) {
            return word + "es";
        }
        if (word.endsWith("s")) {
            return null;
        }
        return word + "s";
    }

    private static String singularize(String word) {
        if (word.endsWith("ies") && word.length() > 4) {
            char prev = word.charAt(word.length() - 4);
            if (prev != 'a' && prev != 'e' && prev != 'i' && prev != 'o' && prev != 'u') {
                return word.substring(0, word.length() - 3) + "y";
            }
        }
        if (word.endsWith("es") && word.length() > 3) {
            String stem = word.substring(0, word.length() - 2);
            if (stem.endsWith("ss") || stem.endsWith("sh") || stem.endsWith("ch") || stem.endsWith("x") || stem.endsWith("z") || endsWithSingleS(stem)) {
                return stem;
            }
        }
        if (word.endsWith("s") && !word.endsWith("ss") && word.length() > 3) {
            return word.substring(0, word.length() - 1);
        }
        return null;
    }

    private static boolean endsWithSingleS(String word) {
        if (word.length() < 2 || !word.endsWith("s") || word.endsWith("ss")) {
            return false;
        }
        char prev = word.charAt(word.length() - 2);
        return prev == 'a' || prev == 'e' || prev == 'i' || prev == 'o' || prev == 'u';
    }

    public static boolean messageMatches(MessageObject message, Collection<String> keywords) {
        if (message == null || keywords == null || keywords.isEmpty()) {
            return false;
        }
        ArrayList<String> folded = new ArrayList<>(keywords.size());
        for (String keyword : keywords) {
            if (keyword == null || keyword.isEmpty()) {
                continue;
            }
            folded.add(foldYo(keyword.toLowerCase(Locale.ROOT)));
        }
        return messageMatchesPrepared(message, folded);
    }

    private static boolean messageMatchesPrepared(MessageObject message, List<String> keywords) {
        if (message == null || keywords == null || keywords.isEmpty()) {
            return false;
        }
        TLRPC.Message owner = message.messageOwner;
        if (owner == null) {
            return matchesPrepared(message.messageText, keywords);
        }
        boolean labeledMedia = owner.media != null && !(owner.media instanceof TLRPC.TL_messageMediaEmpty);
        if (!labeledMedia && matchesPrepared(message.messageText, keywords)) {
            return true;
        }
        if (matchesPrepared(owner.message, keywords)) {
            return true;
        }
        if (owner.media instanceof TLRPC.TL_messageMediaPoll) {
            TLRPC.TL_messageMediaPoll pollMedia = (TLRPC.TL_messageMediaPoll) owner.media;
            if (pollMedia.poll != null) {
                if (pollMedia.poll.question != null && matchesPrepared(pollMedia.poll.question.text, keywords)) {
                    return true;
                }
                ArrayList<TLRPC.PollAnswer> answers = pollMedia.poll.answers;
                if (answers != null) {
                    for (int i = 0; i < answers.size(); i++) {
                        TLRPC.PollAnswer answer = answers.get(i);
                        if (answer != null && answer.text != null && matchesPrepared(answer.text.text, keywords)) {
                            return true;
                        }
                    }
                }
            }
            if (pollMedia.results != null && matchesPrepared(pollMedia.results.solution, keywords)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesPrepared(CharSequence text, List<String> foldedKeywords) {
        if (text == null || text.length() == 0 || foldedKeywords == null || foldedKeywords.isEmpty()) {
            return false;
        }
        String haystack = foldYo(text.toString().toLowerCase(Locale.ROOT));
        for (int i = 0; i < foldedKeywords.size(); i++) {
            String keyword = foldedKeywords.get(i);
            if (keyword != null && keywordMatches(haystack, keyword)) {
                return true;
            }
        }
        return false;
    }

    public static boolean appliesToDialog(boolean encrypted, boolean broadcastChannel, boolean bot) {
        if (encrypted) {
            return false;
        }
        return broadcastChannel || bot;
    }

    public static boolean writeKeywords(File file, int mode, long clientUserId, Collection<String> keywords, OpengramSnapshotFile.Sealer sealer) {
        return writeFilter(file, mode, clientUserId, keywords, Collections.<Long>emptyList(), sealer);
    }

    public static boolean writeFilter(File file, int mode, long clientUserId, Collection<String> keywords, Collection<Long> channels, OpengramSnapshotFile.Sealer sealer) {
        return writeFilter(file, mode, clientUserId, keywords, channels, Collections.<Long>emptyList(), sealer);
    }

    public static boolean writeFilter(File file, int mode, long clientUserId, Collection<String> keywords, Collection<Long> channels, Collection<Long> exclusions, OpengramSnapshotFile.Sealer sealer) {
        LinkedHashSet<String> peers = new LinkedHashSet<>();
        if (keywords != null) {
            for (String keyword : keywords) {
                if (keyword == null) {
                    continue;
                }
                String token = keyword.replace('\n', ' ').replace('\r', ' ').trim();
                if (token.isEmpty() || token.length() > MAX_KEYWORD_LENGTH || token.charAt(0) == CHANNEL_PREFIX.charAt(0) || token.charAt(0) == EXCLUDE_PREFIX.charAt(0)) {
                    continue;
                }
                if (!peers.add(token)) {
                    continue;
                }
                if (peers.size() == MAX_KEYWORDS) {
                    break;
                }
            }
        }
        int channelCount = 0;
        if (channels != null) {
            for (Long channelId : channels) {
                if (channelId == null || channelId >= 0) {
                    continue;
                }
                if (!peers.add(CHANNEL_PREFIX + channelId)) {
                    continue;
                }
                channelCount++;
                if (channelCount == MAX_CHANNELS) {
                    break;
                }
            }
        }
        int exclusionCount = 0;
        if (exclusions != null) {
            for (Long dialogId : exclusions) {
                if (dialogId == null || dialogId == 0 || DialogObject.isEncryptedDialog(dialogId)) {
                    continue;
                }
                if (!peers.add(EXCLUDE_PREFIX + dialogId)) {
                    continue;
                }
                exclusionCount++;
                if (exclusionCount == MAX_EXCLUSIONS) {
                    break;
                }
            }
        }
        return OpengramSnapshotFile.write(file, new OpengramSnapshotFile.Record(mode, 0L, new long[]{clientUserId}, peers), sealer);
    }

    public static Snapshot readKeywords(File file, int mode, long clientUserId, OpengramSnapshotFile.Sealer sealer) {
        OpengramSnapshotFile.ReadResult read = OpengramSnapshotFile.read(file, mode, sealer);
        if (read.status != OpengramSnapshotFile.Status.OK || read.record == null) {
            return new Snapshot(read.status, Collections.<String>emptyList());
        }
        if (read.record.accountIds.length != 1 || read.record.accountIds[0] != clientUserId) {
            return new Snapshot(OpengramSnapshotFile.Status.CORRUPT, Collections.<String>emptyList());
        }
        ArrayList<String> keywords = new ArrayList<>();
        ArrayList<Long> channels = new ArrayList<>();
        ArrayList<Long> exclusions = new ArrayList<>();
        for (String peer : read.record.peers) {
            if (peer == null || peer.indexOf('\n') >= 0 || peer.indexOf('\r') >= 0) {
                return new Snapshot(OpengramSnapshotFile.Status.CORRUPT, Collections.<String>emptyList());
            }
            if (peer.startsWith(CHANNEL_PREFIX)) {
                Long channelId = parseChannelId(peer);
                if (channelId == null) {
                    return new Snapshot(OpengramSnapshotFile.Status.CORRUPT, Collections.<String>emptyList());
                }
                if (!channels.contains(channelId)) {
                    channels.add(channelId);
                }
                if (channels.size() > MAX_CHANNELS) {
                    return new Snapshot(OpengramSnapshotFile.Status.CORRUPT, Collections.<String>emptyList());
                }
                continue;
            }
            if (peer.startsWith(EXCLUDE_PREFIX)) {
                Long dialogId = parseExcludedDialogId(peer);
                if (dialogId == null) {
                    return new Snapshot(OpengramSnapshotFile.Status.CORRUPT, Collections.<String>emptyList());
                }
                if (!exclusions.contains(dialogId)) {
                    exclusions.add(dialogId);
                }
                if (exclusions.size() > MAX_EXCLUSIONS) {
                    return new Snapshot(OpengramSnapshotFile.Status.CORRUPT, Collections.<String>emptyList());
                }
                continue;
            }
            String token = peer.trim();
            if (token.isEmpty() || token.length() > MAX_KEYWORD_LENGTH) {
                return new Snapshot(OpengramSnapshotFile.Status.CORRUPT, Collections.<String>emptyList());
            }
            keywords.add(token);
            if (keywords.size() > MAX_KEYWORDS) {
                return new Snapshot(OpengramSnapshotFile.Status.CORRUPT, Collections.<String>emptyList());
            }
        }
        return new Snapshot(OpengramSnapshotFile.Status.OK, keywords, channels, exclusions);
    }

    private static Long parseExcludedDialogId(String peer) {
        if (peer.length() <= EXCLUDE_PREFIX.length()) {
            return null;
        }
        try {
            long id = Long.parseLong(peer.substring(EXCLUDE_PREFIX.length()));
            if (id == 0 || DialogObject.isEncryptedDialog(id)) {
                return null;
            }
            return id;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Long parseChannelId(String peer) {
        if (peer.length() <= CHANNEL_PREFIX.length()) {
            return null;
        }
        try {
            long id = Long.parseLong(peer.substring(CHANNEL_PREFIX.length()));
            if (id >= 0) {
                return null;
            }
            return id;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static Phase phase(int account) {
        if (!validAccount(account) || !filterOn(account)) {
            return Phase.DISABLED;
        }
        synchronized (lock) {
            State state = stateLocked(account);
            if (matchesAccount(state, account)) {
                return state.error ? Phase.ERROR : Phase.READY;
            }
        }
        if (onMainThread()) {
            scheduleLoad(account);
            return Phase.LOADING;
        }
        loadSnapshot(account);
        synchronized (lock) {
            State state = stateLocked(account);
            if (!matchesAccount(state, account)) {
                return Phase.ERROR;
            }
            return state.error ? Phase.ERROR : Phase.READY;
        }
    }

    public static ArrayList<String> keywords(int account) {
        ArrayList<String> copy = new ArrayList<>();
        if (phase(account) != Phase.READY) {
            return copy;
        }
        synchronized (lock) {
            copy.addAll(stateLocked(account).keywords);
        }
        return copy;
    }

    public static boolean addKeyword(int account, String raw) {
        if (phase(account) != Phase.READY) {
            return false;
        }
        List<String> parsed = parseKeywords(raw);
        if (parsed.isEmpty()) {
            return true;
        }
        int wrote = commitKeywords(account, parsed, KEYWORDS_ADD);
        if (wrote > 0) {
            notifyDialogs(account);
        }
        return wrote >= 0;
    }

    public static boolean removeKeyword(int account, String keyword) {
        if (phase(account) != Phase.READY || keyword == null) {
            return false;
        }
        ArrayList<String> parsed = new ArrayList<>();
        parsed.add(keyword);
        int wrote = commitKeywords(account, parsed, KEYWORDS_REMOVE);
        if (wrote > 0) {
            notifyDialogs(account);
        }
        return wrote >= 0;
    }

    public static int keywordCount(int account) {
        if (phase(account) != Phase.READY) {
            return 0;
        }
        synchronized (lock) {
            return stateLocked(account).keywords.size();
        }
    }

    public static String keywordsText(int account) {
        if (phase(account) != Phase.READY) {
            return "";
        }
        synchronized (lock) {
            ArrayList<String> keywords = stateLocked(account).keywords;
            StringBuilder builder = new StringBuilder();
            for (int i = 0; i < keywords.size(); i++) {
                if (i > 0) {
                    builder.append(", ");
                }
                builder.append(keywords.get(i));
            }
            return builder.toString();
        }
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
        if (!strongBoxReady(clientUserId, mode)) {
            return false;
        }
        synchronized (writeLock) {
            if (!writeKeywords(file(clientUserId), mode, clientUserId, Collections.<String>emptyList(), filterSealer(clientUserId, mode))) {
                return false;
            }
            setFilterPreference(account, true, mode);
            synchronized (lock) {
                State state = stateLocked(account);
                state.loaded = true;
                state.error = false;
                state.clientUserId = clientUserId;
                state.mode = mode;
                state.replaceKeywords(Collections.<String>emptyList());
                state.replaceChannels(Collections.<Long>emptyList());
                state.replaceExclusions(Collections.<Long>emptyList());
                state.generation++;
            }
        }
        notifyDialogs(account);
        return true;
    }

    public static void disable(int account) {
        if (!validAccount(account)) {
            return;
        }
        long clientUserId = clientUserId(account);
        synchronized (writeLock) {
            setFilterPreference(account, false, 0);
            synchronized (lock) {
                stateLocked(account).clear();
            }
            if (clientUserId > 0) {
                OpengramSnapshotFile.delete(file(clientUserId));
                if (hook == null) {
                    OpengramStrongBox.forFilter(clientUserId).deleteKey();
                }
            }
        }
        notifyDialogs(account);
    }

    public static boolean saveKeywords(int account, String raw) {
        if (phase(account) != Phase.READY) {
            return false;
        }
        if (clientUserId(account) <= 0) {
            return false;
        }
        List<String> keywords = parseKeywords(raw);
        int wrote = commitKeywords(account, keywords, KEYWORDS_REPLACE);
        if (wrote > 0) {
            notifyDialogs(account);
        }
        return wrote >= 0;
    }

    private static void notifyDialogs(int account) {
        if (hook != null) {
            return;
        }
        MessagesController.getInstance(account).sortDialogs(null);
        MessagesController.getInstance(account).clearVisibleDialogPreviews();
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.messageFilterChanged);
        NotificationsController.getInstance(account).removeFilteredPushMessages();
    }

    public static ArrayList<MessageObject> withoutHidden(int account, long dialogId, ArrayList<MessageObject> messages) {
        if (messages == null || messages.isEmpty()) {
            return messages;
        }
        boolean excluded = isExcluded(account, dialogId);
        List<String> keywords = excluded ? Collections.<String>emptyList() : keywordsForHide(account);
        boolean keywordsApply = !excluded && !keywords.isEmpty() && appliesToDialog(DialogObject.isEncryptedDialog(dialogId), isBroadcastChannel(account, dialogId, null), isBotChat(account, dialogId));
        HashSet<Long> hiddenGroups = keywordsApply ? hiddenGroups(messages, keywords) : new HashSet<Long>();
        for (int i = 0; i < messages.size(); i++) {
            MessageObject message = messages.get(i);
            if (message != null && isHiddenRepost(account, message) && message.getGroupId() != 0) {
                hiddenGroups.add(message.getGroupId());
            }
        }
        ArrayList<MessageObject> visible = null;
        for (int i = 0; i < messages.size(); i++) {
            MessageObject message = messages.get(i);
            boolean hide = message != null && (isHiddenRepost(account, message) || hiddenGroups.contains(message.getGroupId()) || keywordsApply && messageMatchesPrepared(message, keywords));
            if (hide) {
                if (visible == null) {
                    visible = new ArrayList<>(Math.max(0, messages.size() - 1));
                    for (int j = 0; j < i; j++) {
                        visible.add(messages.get(j));
                    }
                }
                continue;
            }
            if (visible != null) {
                visible.add(message);
            }
        }
        return visible == null ? messages : visible;
    }

    public static boolean previewIsHidden(int account, long dialogId, List<MessageObject> messages) {
        if (messages == null || messages.isEmpty()) {
            return false;
        }
        HashSet<Long> groups = hiddenGroups(account, dialogId, messages);
        for (int i = 0; i < messages.size(); i++) {
            MessageObject message = messages.get(i);
            if (message == null) {
                continue;
            }
            long groupId = message.getGroupId();
            if (shouldHide(account, dialogId, message) || groupId != 0 && groups.contains(groupId)) {
                return true;
            }
        }
        return false;
    }

    public static HashSet<Long> hiddenGroups(int account, long dialogId, List<MessageObject> messages) {
        List<String> keywords = keywordsForHide(account);
        if (isExcluded(account, dialogId) || keywords.isEmpty() || messages == null || !appliesToDialog(DialogObject.isEncryptedDialog(dialogId), isBroadcastChannel(account, dialogId, null), isBotChat(account, dialogId))) {
            return new HashSet<>();
        }
        return hiddenGroups(messages, keywords);
    }

    public static boolean isHiddenRepost(int account, TLRPC.Message message) {
        long dialogId = repostChannelDialogId(message);
        return dialogId != 0 && isHiddenChannel(account, dialogId);
    }

    public static boolean isHiddenRepost(int account, MessageObject message) {
        return message != null && isHiddenRepost(account, message.messageOwner);
    }

    static long repostChannelDialogId(TLRPC.Message message) {
        if (message == null || message.fwd_from == null) {
            return 0;
        }
        long dialogId = channelDialogId(message.fwd_from.from_id);
        if (dialogId != 0) {
            return dialogId;
        }
        dialogId = channelDialogId(message.fwd_from.saved_from_peer);
        if (dialogId != 0) {
            return dialogId;
        }
        return channelDialogId(message.fwd_from.saved_from_id);
    }

    private static long channelDialogId(TLRPC.Peer peer) {
        if (peer == null || peer.channel_id == 0) {
            return 0;
        }
        return -peer.channel_id;
    }

    static boolean shouldHideContent(boolean hiddenRepost, boolean excluded, boolean keywordsApply, boolean keywordMatch) {
        if (hiddenRepost) {
            return true;
        }
        if (excluded || !keywordsApply) {
            return false;
        }
        return keywordMatch;
    }

    public static boolean shouldHide(int account, long dialogId, MessageObject message) {
        if (message == null) {
            return false;
        }
        long id = dialogId;
        if (id == 0 && message.messageOwner != null) {
            id = message.getDialogId();
        }
        boolean hiddenRepost = isHiddenRepost(account, message);
        boolean excluded = isExcluded(account, id);
        if (hiddenRepost || excluded) {
            return shouldHideContent(hiddenRepost, excluded, false, false);
        }
        List<String> keywords = keywordsForHide(account);
        if (keywords.isEmpty()) {
            return false;
        }
        boolean encrypted = DialogObject.isEncryptedDialog(id);
        boolean userDialog = !encrypted && DialogObject.isUserDialog(id);
        TLRPC.User user = userDialog ? MessagesController.getInstance(account).getUser(id) : null;
        if (holdUntilUserLoaded(true, userDialog, user)) {
            return true;
        }
        boolean keywordsApply = appliesToDialog(encrypted, isBroadcastChannel(account, id, message), user != null && user.bot);
        return shouldHideContent(false, false, keywordsApply, keywordsApply && messageMatchesPrepared(message, keywords));
    }

    private static HashSet<Long> hiddenGroups(List<MessageObject> messages, List<String> keywords) {
        HashSet<Long> groups = new HashSet<>();
        for (int i = 0; i < messages.size(); i++) {
            MessageObject message = messages.get(i);
            if (message == null) {
                continue;
            }
            long groupId = message.getGroupId();
            if (groupId != 0 && messageMatchesPrepared(message, keywords)) {
                groups.add(groupId);
            }
        }
        return groups;
    }

    private static List<String> keywordsForHide(int account) {
        if (phase(account) != Phase.READY) {
            return Collections.emptyList();
        }
        synchronized (lock) {
            return new ArrayList<>(stateLocked(account).folded);
        }
    }

    public static boolean isHiddenChannel(int account, long dialogId) {
        if (dialogId >= 0) {
            return false;
        }
        if (!answered(account)) {
            if (onMainThread()) {
                scheduleLoad(account);
                return false;
            }
            loadSnapshot(account);
        }
        if (phase(account) != Phase.READY) {
            return false;
        }
        synchronized (lock) {
            return stateLocked(account).channels.contains(dialogId);
        }
    }

    public static final class MessagePageCursor {
        public final int offsetId;
        public final long dialogId;
        public final boolean hasCursor;
        public final boolean endReached;

        MessagePageCursor(int offsetId, long dialogId, boolean hasCursor, boolean endReached) {
            this.offsetId = offsetId;
            this.dialogId = dialogId;
            this.hasCursor = hasCursor;
            this.endReached = endReached;
        }
    }

    public static MessagePageCursor messagePageCursor(int lastMessageId, long lastDialogId, int pageSize, int limit) {
        if (pageSize <= 0) {
            return new MessagePageCursor(0, 0L, false, true);
        }
        return new MessagePageCursor(lastMessageId, lastDialogId, true, pageSize < limit);
    }

    public static boolean applyChannelPts(boolean hiddenChannel) {
        return !hiddenChannel;
    }

    public static ArrayList<Long> hiddenChannels(int account) {
        ArrayList<Long> copy = new ArrayList<>();
        if (phase(account) != Phase.READY) {
            return copy;
        }
        synchronized (lock) {
            copy.addAll(stateLocked(account).channels);
        }
        return copy;
    }

    public static boolean addChannel(int account, long dialogId) {
        if (phase(account) != Phase.READY || dialogId >= 0) {
            return false;
        }
        TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
        if (chat == null || !chat.broadcast) {
            return false;
        }
        int wrote = commitDialog(account, dialogId, DIALOG_ADD_CHANNEL);
        if (wrote <= 0) {
            return wrote == 0;
        }
        MessagesController.getInstance(account).dropHiddenChannel(dialogId);
        FileLoader.getInstance(account).cancelLoadsForDialog(dialogId);
        notifyDialogs(account);
        return true;
    }

    public static boolean removeChannel(int account, long dialogId) {
        if (phase(account) != Phase.READY) {
            return false;
        }
        int wrote = commitDialog(account, dialogId, DIALOG_REMOVE_CHANNEL);
        if (wrote > 0) {
            notifyDialogs(account);
        }
        return wrote >= 0;
    }

    public static boolean isExcluded(int account, long dialogId) {
        if (dialogId == 0 || DialogObject.isEncryptedDialog(dialogId) || phase(account) != Phase.READY) {
            return false;
        }
        synchronized (lock) {
            return stateLocked(account).exclusions.contains(dialogId);
        }
    }

    public static ArrayList<Long> excludedChats(int account) {
        ArrayList<Long> copy = new ArrayList<>();
        if (phase(account) != Phase.READY) {
            return copy;
        }
        synchronized (lock) {
            copy.addAll(stateLocked(account).exclusions);
        }
        return copy;
    }

    public static boolean addExclusion(int account, long dialogId) {
        if (phase(account) != Phase.READY || dialogId == 0 || DialogObject.isEncryptedDialog(dialogId)) {
            return false;
        }
        int wrote = commitDialog(account, dialogId, DIALOG_ADD_EXCLUSION);
        if (wrote > 0) {
            notifyDialogs(account);
        }
        return wrote >= 0;
    }

    public static boolean removeExclusion(int account, long dialogId) {
        if (phase(account) != Phase.READY) {
            return false;
        }
        int wrote = commitDialog(account, dialogId, DIALOG_REMOVE_EXCLUSION);
        if (wrote > 0) {
            notifyDialogs(account);
        }
        return wrote >= 0;
    }

    public static void preload(int account) {
        if (!validAccount(account)) {
            return;
        }
        scheduleLoad(account);
    }

    static boolean missingChatIsChannel(TLRPC.Chat chat, boolean localChannel, boolean localSupergroup) {
        if (chat != null) {
            return chat.broadcast;
        }
        return localChannel && !localSupergroup;
    }

    static boolean holdUntilUserLoaded(boolean filterOn, boolean userDialog, TLRPC.User user) {
        return filterOn && userDialog && user == null;
    }

    private static boolean isBroadcastChannel(int account, long dialogId, MessageObject message) {
        if (!DialogObject.isChatDialog(dialogId)) {
            return false;
        }
        TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
        return missingChatIsChannel(chat, message != null && message.localChannel, message != null && message.localSupergroup);
    }

    private static boolean isBotChat(int account, long dialogId) {
        if (!DialogObject.isUserDialog(dialogId) || DialogObject.isEncryptedDialog(dialogId)) {
            return false;
        }
        TLRPC.User user = MessagesController.getInstance(account).getUser(dialogId);
        return user != null && user.bot;
    }

    private static int commitKeywords(int account, List<String> parsed, int op) {
        return commit(account, op, parsed, 0L);
    }

    private static int commitDialog(int account, long dialogId, int op) {
        return commit(account, op, null, dialogId);
    }

    private static int commit(int account, int op, List<String> parsed, long dialogId) {
        synchronized (writeLock) {
            ArrayList<String> keywords;
            ArrayList<Long> channels;
            ArrayList<Long> exclusions;
            int generation;
            long clientUserId;
            int mode;
            synchronized (lock) {
                State state = stateLocked(account);
                if (!state.loaded || state.error) {
                    return -1;
                }
                keywords = new ArrayList<>(state.keywords);
                channels = new ArrayList<>(state.channels);
                exclusions = new ArrayList<>(state.exclusions);
                int edited = applyCommit(op, parsed, dialogId, keywords, channels, exclusions);
                if (edited <= 0) {
                    return edited;
                }
                generation = state.generation;
                clientUserId = clientUserId(account);
                mode = storedFilterMode(state, account);
                if (clientUserId <= 0 || mode == 0) {
                    return -1;
                }
            }
            if (!writeFilter(file(clientUserId), mode, clientUserId, keywords, channels, exclusions, filterSealer(clientUserId, mode))) {
                return -1;
            }
            ArrayList<String> repairKeywords = null;
            ArrayList<Long> repairChannels = null;
            ArrayList<Long> repairExclusions = null;
            long repairUser = 0L;
            int repairMode = 0;
            synchronized (lock) {
                State state = stateLocked(account);
                if (state.generation != generation || !state.loaded || state.error || state.clientUserId != clientUserId) {
                    if (state.loaded && !state.error) {
                        repairKeywords = new ArrayList<>(state.keywords);
                        repairChannels = new ArrayList<>(state.channels);
                        repairExclusions = new ArrayList<>(state.exclusions);
                        repairUser = state.clientUserId;
                        repairMode = state.mode;
                    }
                } else {
                    state.loaded = true;
                    state.error = false;
                    state.clientUserId = clientUserId;
                    state.mode = mode;
                    state.replaceKeywords(keywords);
                    state.replaceChannels(channels);
                    state.replaceExclusions(exclusions);
                    state.generation = generation + 1;
                    return 1;
                }
            }
            if (repairKeywords != null) {
                writeFilter(file(repairUser), repairMode, repairUser, repairKeywords, repairChannels, repairExclusions, filterSealer(repairUser, repairMode));
            }
            return -1;
        }
    }

    private static int applyCommit(int op, List<String> parsed, long dialogId, ArrayList<String> keywords, ArrayList<Long> channels, ArrayList<Long> exclusions) {
        if (op == KEYWORDS_ADD) {
            return addParsedKeywords(parsed, keywords) ? 1 : 0;
        }
        if (op == KEYWORDS_REMOVE) {
            if (parsed == null || parsed.isEmpty()) {
                return 0;
            }
            String keyword = parsed.get(0);
            for (int i = 0; i < keywords.size(); i++) {
                if (keywords.get(i).equals(keyword)) {
                    keywords.remove(i);
                    return 1;
                }
            }
            return 0;
        }
        if (op == KEYWORDS_REPLACE) {
            ArrayList<String> next = new ArrayList<>();
            if (parsed != null) {
                next.addAll(parsed);
            }
            if (sameStrings(keywords, next)) {
                return 0;
            }
            keywords.clear();
            keywords.addAll(next);
            return 1;
        }
        if (op == DIALOG_ADD_CHANNEL) {
            if (channels.contains(dialogId)) {
                return 0;
            }
            if (channels.size() >= MAX_CHANNELS) {
                return -1;
            }
            channels.add(dialogId);
            return 1;
        }
        if (op == DIALOG_REMOVE_CHANNEL) {
            return channels.remove(Long.valueOf(dialogId)) ? 1 : 0;
        }
        if (op == DIALOG_ADD_EXCLUSION) {
            if (exclusions.contains(dialogId)) {
                return 0;
            }
            if (exclusions.size() >= MAX_EXCLUSIONS) {
                return -1;
            }
            exclusions.add(dialogId);
            return 1;
        }
        if (op == DIALOG_REMOVE_EXCLUSION) {
            return exclusions.remove(Long.valueOf(dialogId)) ? 1 : 0;
        }
        return -1;
    }

    private static boolean addParsedKeywords(List<String> parsed, ArrayList<String> keywords) {
        boolean changed = false;
        if (parsed == null) {
            return false;
        }
        for (int i = 0; i < parsed.size(); i++) {
            String keyword = parsed.get(i);
            if (keywords.size() >= MAX_KEYWORDS) {
                break;
            }
            boolean exists = false;
            for (int j = 0; j < keywords.size(); j++) {
                if (keywords.get(j).equalsIgnoreCase(keyword)) {
                    exists = true;
                    break;
                }
            }
            if (!exists) {
                keywords.add(keyword);
                changed = true;
            }
        }
        return changed;
    }

    private static boolean sameStrings(List<String> left, List<String> right) {
        if (left.size() != right.size()) {
            return false;
        }
        for (int i = 0; i < left.size(); i++) {
            if (!left.get(i).equals(right.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static void loadSnapshot(int account) {
        synchronized (writeLock) {
            if (!filterOn(account)) {
                synchronized (lock) {
                    stateLocked(account).clear();
                }
                return;
            }
            long clientUserId = clientUserId(account);
            int mode = filterMode(account);
            synchronized (lock) {
                State state = stateLocked(account);
                if (state.loaded && !state.error && state.clientUserId == clientUserId && state.mode == mode) {
                    return;
                }
            }
            if (clientUserId <= 0 || (mode != OpengramSnapshotFile.MODE_STRONGBOX && mode != OpengramSnapshotFile.MODE_PLAINTEXT)) {
                synchronized (lock) {
                    stateLocked(account).fail(clientUserId, mode);
                }
                return;
            }
            Snapshot snapshot = readKeywords(file(clientUserId), mode, clientUserId, filterSealer(clientUserId, mode));
            synchronized (lock) {
                if (!filterOn(account)) {
                    stateLocked(account).clear();
                    return;
                }
                State state = stateLocked(account);
                long now = clientUserId(account);
                int nowMode = filterMode(account);
                if (state.loaded && !state.error && state.clientUserId == now && state.mode == nowMode) {
                    return;
                }
                if (now != clientUserId || nowMode != mode) {
                    return;
                }
                if (snapshot.status != OpengramSnapshotFile.Status.OK) {
                    state.fail(clientUserId, mode);
                    return;
                }
                state.loaded = true;
                state.error = false;
                state.clientUserId = clientUserId;
                state.mode = mode;
                state.replaceKeywords(snapshot.keywords);
                state.replaceChannels(snapshot.channels);
                state.replaceExclusions(snapshot.exclusions);
                state.generation++;
            }
        }
    }

    private static void scheduleLoad(int account) {
        synchronized (lock) {
            State state = stateLocked(account);
            if (state.loaded && state.clientUserId == clientUserId(account) && state.mode == filterMode(account)) {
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
                if (hook == null && filterOn(account)) {
                    AndroidUtilities.runOnUIThread(() -> {
                        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
                        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.messageFilterChanged);
                    });
                }
            }
        };
        if (hook != null) {
            pendingLoadForTest = load;
            return;
        }
        Utilities.globalQueue.postRunnable(load);
    }

    private static boolean answered(int account) {
        if (!validAccount(account) || !filterOn(account)) {
            return true;
        }
        synchronized (lock) {
            State state = stateLocked(account);
            return state.loaded && state.clientUserId == clientUserId(account) && state.mode == filterMode(account);
        }
    }

    private static boolean matchesAccount(State state, int account) {
        return state.loaded && state.clientUserId == clientUserId(account) && state.mode == filterMode(account);
    }

    private static boolean filterOn(int account) {
        if (hook != null) {
            return hook.messageFilter;
        }
        return UserConfig.getInstance(account).messageFilter;
    }

    private static int filterMode(int account) {
        if (hook != null) {
            return hook.messageFilterMode;
        }
        return UserConfig.getInstance(account).messageFilterMode;
    }

    private static long clientUserId(int account) {
        if (hook != null) {
            return hook.clientUserId;
        }
        return UserConfig.getInstance(account).getClientUserId();
    }

    private static void setFilterPreference(int account, boolean enabled, int mode) {
        if (hook != null) {
            hook.messageFilter = enabled;
            hook.messageFilterMode = mode;
            return;
        }
        UserConfig config = UserConfig.getInstance(account);
        config.messageFilter = enabled;
        config.messageFilterMode = mode;
        config.saveConfig(false);
    }

    private static boolean strongBoxReady(long clientUserId, int mode) {
        if (mode != OpengramSnapshotFile.MODE_STRONGBOX) {
            return mode == OpengramSnapshotFile.MODE_PLAINTEXT;
        }
        if (hook != null) {
            return hook.strongBoxAvailable;
        }
        return OpengramStrongBox.forFilter(clientUserId).probeKey() == OpengramStrongBox.Probe.AVAILABLE;
    }

    private static OpengramSnapshotFile.Sealer filterSealer(long clientUserId, int mode) {
        if (mode != OpengramSnapshotFile.MODE_STRONGBOX) {
            return null;
        }
        if (hook != null) {
            return hook.sealer;
        }
        return OpengramStrongBox.forFilter(clientUserId);
    }

    private static int storedFilterMode(State state, int account) {
        int mode = state.mode;
        if (mode != OpengramSnapshotFile.MODE_STRONGBOX && mode != OpengramSnapshotFile.MODE_PLAINTEXT) {
            mode = filterMode(account);
        }
        if (mode != OpengramSnapshotFile.MODE_STRONGBOX && mode != OpengramSnapshotFile.MODE_PLAINTEXT) {
            return 0;
        }
        return mode;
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

    static void resetForTest() {
        hook = null;
        directoryOverride = null;
        forceMainThread = false;
        pendingLoadForTest = null;
        for (int i = 0; i < states.length; i++) {
            states[i] = null;
        }
    }

    private static boolean validAccount(int account) {
        return account >= 0 && account < ACCOUNT_SLOTS && account < UserConfig.MAX_ACCOUNT_COUNT;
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
}
