package org.example.voicepitchlooper;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.zip.CRC32;

/** Base85 of big-endian slot count, BPM in tenths, rANS state,
 * renormalization bytes and CRC32. Slot zero is a rest, 1..72 are C1..B6.
 * The model and its rounding rules are part of the wire format. */
final class ScoreUm3 {
    private static final String ALPHABET =
        "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz!#$%&()*+-;[=]?@^_`{|}~";
    private static final String[] NAMES =
        {"C","C#","D","D#","E","F","F#","G","G#","A","A#","B"};
    private static final int LIMIT = 16384, N = 73, SCALE = 32768, LOW = 1 << 23;
    private ScoreUm3() {}

    private static void check(boolean ok) {
        if (!ok) throw new IllegalArgumentException("Invalid UM3 score");
    }

    // Allocate a histogram only for histories seen more than once.
    private static final class Counts {
        int total, distinct, first;
        short[] bins;
        void add(int x) {
            if (total == 0) {
                first = x;
                distinct = 1;
            } else {
                if (bins == null) {
                    bins = new short[N];
                    bins[first] = 1;
                }
                if (bins[x]++ == 0) distinct++;
            }
            total++;
        }
    }

    private static final class Model {
        final HashMap<Integer, Counts> histories = new HashMap<>();
        final Counts[] active = new Counts[5];
        final int[] f = new int[N + 1];

        // Blend progressively longer suffixes into the uniform distribution.
        // Each context key starts with a sentinel digit to preserve leading rests.
        void predict(int[] slots, int pos) {
            for (int j = 0; j <= N; ++j) f[j] = j;
            int scale = N, key = 1;
            for (int k = 0; k <= Math.min(pos, 4); ++k) {
                if (k > 0) key = key * N + slots[pos - k];
                Counts c = histories.get(key);
                if (c == null) {
                    c = new Counts();
                    histories.put(key, c);
                }
                active[k] = c;
                if (c.total == 0) continue;
                int weight = 4 * c.distinct;
                long denom = (long) scale * (c.total + weight);
                int sum = 0;
                for (int j = 0; j <= N; ++j) {
                    long blend = (long) sum * scale + (long) f[j] * weight;
                    f[j] = (int) (blend * SCALE / denom);
                    if (j < N) sum += c.bins == null ? (j == c.first ? 1 : 0) : c.bins[j];
                }
                scale = SCALE;
            }
            // Reserve one unit for each possible symbol.
            for (int j = 0; j <= N; ++j) f[j] = j + f[j] * (SCALE - N) / scale;
        }

        void observe(int pos, int x) {
            for (int k = 0; k <= Math.min(pos, 4); ++k) active[k].add(x);
        }
    }

    // A zero tempo reserves the same rANS coder for literal spelling.
    // The BPM is then part of the text. Common score characters use one
    // symbol each. Escape uncommon UTF-16 units with three base-73 digits.
    private static final int MAX_TEXT = LIMIT * 4 + 64;
    private static final String CHARS = " ABCDEFGabcdefg#1234567890@.,|[]_-";
    static String pack(String source, int count, int tempo) {
        check(count >= 1 && count <= LIMIT && tempo >= 100 && tempo <= 2000);
        check(source.length() <= MAX_TEXT);
        int[] slots = noteSlots(source, count, tempo);
        if (slots != null) return encode(slots, tempo);
        int[] literal = new int[source.length() * 4];
        int size = 0;
        for (int i = 0; i < source.length(); i++) {
            int c = source.charAt(i);
            int id = CHARS.indexOf(c);
            if (id >= 0) literal[size++] = id;
            else {
                literal[size++] = CHARS.length();
                literal[size++] = c / (N * N);
                literal[size++] = c / N % N;
                literal[size++] = c % N;
            }
        }
        return encode(Arrays.copyOf(literal, size), 0);
    }

    private static int[] noteSlots(String source, int count, int tempo) {
        int[] slots = new int[count];
        int pos = 0;
        for (int i = 0; i < count; i++) {
            if (pos >= source.length()) return null;
            if (source.charAt(pos) == ' ') { pos++; continue; }
            int start = pos++;
            if (pos < source.length() && source.charAt(pos) == '#') pos++;
            if (pos >= source.length()) return null;
            int pitch = Arrays.asList(NAMES).indexOf(source.substring(start, pos));
            int octave = source.charAt(pos++) - '1';
            if (pitch < 0 || octave < 0 || octave >= 6) return null;
            slots[i] = 1 + octave * 12 + pitch;
        }
        if (!source.substring(pos).equals(suffix(tempo))) return null;
        return slots;
    }

    private static String encode(int[] slots, int tempo) {
        int count = slots.length;
        Model model = new Model();
        int[] starts = new int[count], widths = new int[count];
        for (int i = 0; i < count; i++) {
            model.predict(slots, i);
            int x = slots[i];
            starts[i] = model.f[x];
            widths[i] = model.f[x + 1] - starts[i];
            model.observe(i, x);
        }
        int state = LOW;
        byte[] tail = new byte[2 * count];
        int cursor = tail.length;
        for (int i = count - 1; i >= 0; i--) {
            int width = widths[i];
            while (state >= ((LOW / SCALE) << 8) * width) {
                tail[--cursor] = (byte) state;
                state >>>= 8;
            }
            state = (state / width) * SCALE + state % width + starts[i];
        }
        ByteBuffer packet = ByteBuffer.allocate((tempo == 0 ? 16 : 12) + tail.length - cursor);
        if (tempo == 0) packet.putInt(0).putInt(count);
        else packet.putShort((short) count).putShort((short) tempo);
        packet.putInt(state);
        packet.put(tail, cursor, tail.length - cursor);
        packet.putInt(checksum(packet.array()));
        return encode85(packet.array());
    }

    private static String suffix(int tempo) {
        return "@" + (tempo / 10) + (tempo % 10 == 0 ? "" : "." + (tempo % 10));
    }

    private static int checksum(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes, 0, bytes.length - 4);
        return (int) crc.getValue();
    }

    static String unpack(String payload) {
        check(payload.length() >= 15 && payload.length() <= MAX_TEXT * 4);
        byte[] bytes = decode85(payload);
        ByteBuffer packet = ByteBuffer.wrap(bytes);
        int end = bytes.length - 4;
        check(packet.getInt(end) == checksum(bytes));
        packet.limit(end);
        int count = packet.getShort() & 65535, tempo = packet.getShort() & 65535;
        boolean literal = tempo == 0 && count == 0;
        if (literal) {
            check(packet.remaining() >= 8);
            count = packet.getInt();
            check(count >= 1 && count <= MAX_TEXT * 4);
        } else check(count >= 1 && count <= LIMIT && tempo >= 100 && tempo <= 2000);
        int state = packet.getInt();
        check(state >= LOW && packet.remaining() <= count * 2);
        Model model = new Model();
        int[] slots = new int[count];
        StringBuilder result = new StringBuilder(count * 3 + 6);
        boolean pitched = false;
        for (int i = 0; i < count; ++i) {
            model.predict(slots, i);
            int y = state % SCALE;
            int x = Arrays.binarySearch(model.f, y);
            if (x < 0) x = -x - 2;
            int start = model.f[x], width = model.f[x + 1] - start;
            state = width * (state / SCALE) + (y - start);
            while (state < LOW) {
                check(packet.hasRemaining());
                state = (state << 8) | (packet.get() & 255);
            }
            slots[i] = x;
            model.observe(i, x);
            if (literal) continue;
            if (x == 0) result.append(' ');
            else {
                pitched = true;
                result.append(NAMES[(x - 1) % 12]).append(1 + (x - 1) / 12);
            }
        }
        check(!packet.hasRemaining() && state == LOW);
        if (literal) {
            for (int i = 0; i < count; i++) {
                int id = slots[i];
                check(result.length() < MAX_TEXT && id <= CHARS.length());
                if (id < CHARS.length()) result.append(CHARS.charAt(id));
                else {
                    check(i + 3 < count);
                    int c = (slots[i + 1] * N + slots[i + 2]) * N + slots[i + 3];
                    check(c <= 65535);
                    result.append((char) c);
                    i += 3;
                }
            }
            return result.toString();
        }
        check(pitched);
        return result.append(suffix(tempo)).toString();
    }

    private static String encode85(byte[] bytes) {
        StringBuilder result = new StringBuilder();
        char[] group = new char[5];
        for (int i = 0; i < bytes.length; i += 4) {
            int n = Math.min(4, bytes.length - i);
            long value = 0;
            for (int j = 0; j < 4; j++)
                value = value * 256 + (j < n ? bytes[i + j] & 255 : 0);
            for (int j = 4; j >= 0; j--) {
                group[j] = ALPHABET.charAt((int) (value % 85));
                value /= 85;
            }
            result.append(group, 0, n + 1);
        }
        return result.toString();
    }

    private static byte[] decode85(String s) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i += 5) {
            int n = Math.min(5, s.length() - i);
            check(n >= 2);
            long value = 0;
            for (int j = 0; j < 5; j++) {
                int digit = j < n ? ALPHABET.indexOf(s.charAt(i + j)) : 84;
                check(digit >= 0);
                value = value * 85 + digit;
            }
            check(value <= 0xffffffffL);
            for (int j = 0; j < n - 1; j++) out.write((int) (value >>> (24 - 8 * j)));
        }
        byte[] bytes = out.toByteArray();
        check(encode85(bytes).equals(s));
        return bytes;
    }
}
