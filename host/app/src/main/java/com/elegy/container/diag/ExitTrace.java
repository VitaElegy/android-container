package com.elegy.container.diag;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Reads only the diagnostic subset of debuggerd/proto/tombstone.proto. */
final class ExitTrace {
    static final int RAW_LIMIT = 64 * 1024;
    static final int TEXT_LIMIT = 24 * 1024;

    final String text;
    final int signalNumber;

    private ExitTrace(String text, int signalNumber) {
        this.text = limit(DiagRedactor.scrubSystemText(text));
        this.signalNumber = signalNumber;
    }

    static String limit(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= TEXT_LIMIT) return value;
        int end = TEXT_LIMIT - 3;
        while ((bytes[end] & 0xc0) == 0x80) end--;
        return new String(bytes, 0, end, StandardCharsets.UTF_8) + "…";
    }

    static ExitTrace read(InputStream stream) throws IOException {
        byte[] bytes = new byte[RAW_LIMIT];
        int size = 0;
        while (size < bytes.length) {
            int n = stream.read(bytes, size, bytes.length - size);
            if (n <= 0) break;
            size += n;
        }
        if (size == 0) return new ExitTrace("", 0);
        int signalNumber = 0;
        // A cut inside the last UTF-8 sequence is normal at the byte limit. Do not
        // ignore encoding errors anywhere else when distinguishing text from protobuf.
        String text = utf8(bytes, 0, size);
        for (int tail = 1; text == null && size == RAW_LIMIT && tail <= 3; tail++) {
            text = utf8(bytes, 0, size - tail);
        }
        if (text != null && text.chars().noneMatch(c -> Character.isISOControl(c)
                && c != '\n' && c != '\r' && c != '\t')) {
            if (size == RAW_LIMIT) {
                int end = text.length();
                while (end > 0 && !Character.isWhitespace(text.charAt(end - 1))) end--;
                text = text.substring(0, end) + "…";
            }
        } else {
            Message root = new Message(bytes, 0, size);
            Field signal = root.get(10, 2);
            if (signal != null) signalNumber = (int) signal.message().number(1);
            text = tombstone(root);
            if (size == RAW_LIMIT) text += "\n[64 KiB 读取上限]";
        }
        return new ExitTrace(text, signalNumber);
    }

    private static String utf8(byte[] bytes, int start, int end) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(bytes, start, end - start)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static String tombstone(Message root) {
        StringBuilder out = new StringBuilder();
        Field signal = root.get(10, 2);
        if (signal != null) {
            Message s = signal.message();
            out.append("signal ").append(s.text(2)).append('(').append(s.number(1))
                    .append("), code ").append(s.text(4)).append('(').append((int) s.number(3)).append(')');
            if (s.number(8) != 0 || s.get(9, 0) != null)
                out.append(", fault addr 0x").append(Long.toHexString(s.number(9)));
            out.append('\n');
        }
        String abort = root.text(14);
        if (!abort.isEmpty()) out.append("Abort message: ").append(abort).append('\n');
        long tid = root.number(6);
        for (Field entry : root.fields) {
            if (entry.id != 16 || entry.type != 2) continue;
            Message pair = entry.message();
            Field value = pair.get(2, 2);
            if (value == null || tid == 0 || pair.number(1) != tid) continue;
            Message thread = value.message();
            out.append("tid ").append(tid).append("  ").append(thread.text(2)).append('\n');
            int index = 0;
            for (Field field : thread.fields) {
                if (field.id != 4 || field.type != 2) continue;
                Message frame = field.message();
                out.append('#').append(index++).append(" pc ")
                        .append(Long.toHexString(frame.number(1))).append("  ")
                        .append(frame.text(6)).append("  ").append(frame.text(4))
                        .append('+').append(frame.number(5)).append('\n');
            }
        }
        return out.length() == 0 ? "[无可读 Tombstone 字段]" : out.toString();
    }

    // Length-delimited submessages may straddle the raw-read limit. Preserve their
    // complete fields, but never publish a partial string. Unknown fields are skipped.
    private static final class Message {
        final List<Field> fields = new ArrayList<>();
        Message(byte[] data, int start, int end) {
            ByteBuffer in = ByteBuffer.wrap(data, start, end - start);
            while (in.hasRemaining()) {
                try {
                    long tag = varint(in);
                    if (tag < 8 || tag > 0xffffffffL) break;
                    Field f = new Field(data, (int) (tag >>> 3), (int) (tag & 7));
                    if (f.type == 0) f.value = varint(in);
                    else {
                        long length;
                        switch (f.type) {
                            case 1: length = 8; break;
                            case 2: length = varint(in); break;
                            case 5: length = 4; break;
                            default: return;
                        }
                        if (length < 0 || length > Integer.MAX_VALUE) break;
                        f.complete = length <= in.remaining();
                        f.start = in.position();
                        f.end = f.start + (int) Math.min(length, in.remaining());
                        in.position(f.end);
                    }
                    fields.add(f);
                } catch (IOException ignored) {
                    break;
                }
            }
        }

        Field get(int id, int type) {
            for (Field f : fields) if (f.id == id && f.type == type) return f;
            return null;
        }

        long number(int id) {
            Field f = get(id, 0);
            return f == null ? 0 : f.value;
        }

        String text(int id) {
            Field f = get(id, 2);
            if (f == null || !f.complete) return "";
            String s = utf8(f.data, f.start, f.end);
            return s == null ? "" : s;
        }
    }

    private static final class Field {
        final byte[] data;
        final int id, type;
        int start, end;
        long value;
        boolean complete;
        Field(byte[] data, int id, int type) {
            this.data = data;
            this.id = id;
            this.type = type;
        }
        Message message() { return new Message(data, start, end); }
    }

    private static long varint(ByteBuffer in) throws IOException {
        long value = 0;
        for (int shift = 0; shift <= 63 && in.hasRemaining(); shift += 7) {
            int b = in.get() & 255;
            if (shift == 63 && b > 1) break;
            value |= (long) (b & 127) << shift;
            if (b < 128) return value;
        }
        throw new IOException("invalid varint");
    }
}
