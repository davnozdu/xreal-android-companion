package org.xrealstream;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Converts Media3's independent fMP4 files to HLS fragments on one decode timeline. */
final class FragmentTimeline {
    private static final int MOOV = tag("moov"), TRAK = tag("trak"), TKHD = tag("tkhd"),
            MDIA = tag("mdia"), MDHD = tag("mdhd"), MOOF = tag("moof"), TRAF = tag("traf"),
            TFHD = tag("tfhd"), TFDT = tag("tfdt"), TRUN = tag("trun");
    // Media3 writes an eight-byte absolute tfhd offset. Replace it with a 20-byte tfdt box.
    private static final int GROWTH_PER_TRACK = 12;

    static long writeHlsFragments(File file, long startMs) throws IOException {
        File rewritten = new File(file.getParentFile(), file.getName() + ".hls");
        long firstFragment = -1;
        try {
            try (RandomAccessFile data = new RandomAccessFile(file, "r");
                 OutputStream output = new BufferedOutputStream(new FileOutputStream(rewritten))) {
                long length = data.length();
                Map<Integer, Long> nextDecodeTime = new HashMap<>();
                byte[] buffer = new byte[65536];
                for (long offset = 0; offset < length;) {
                    Box box = Box.read(data, offset, length);
                    if (box.type == MOOV) readTracks(data, box, nextDecodeTime, startMs);
                    if (box.type == MOOF) {
                        if (firstFragment < 0) firstFragment = offset;
                        writeFragment(data, box, nextDecodeTime, output);
                    } else {
                        data.seek(offset);
                        long remaining = box.end - offset;
                        while (remaining > 0) {
                            int bytes = (int)Math.min(remaining, buffer.length);
                            data.readFully(buffer, 0, bytes);
                            output.write(buffer, 0, bytes);
                            remaining -= bytes;
                        }
                    }
                    offset = box.end;
                }
            }
            if (firstFragment <= 0) throw new IOException("Missing fMP4 initialization");
            Files.move(rewritten.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return firstFragment;
        } finally {
            rewritten.delete();
        }
    }

    private static void readTracks(RandomAccessFile data, Box movie, Map<Integer, Long> times, long startMs)
            throws IOException {
        for (Box track : movie.children(data)) {
            if (track.type != TRAK) continue;
            Box tkhd = track.child(data, TKHD), media = track.child(data, MDIA);
            Box mdhd = media == null ? null : media.child(data, MDHD);
            if (tkhd == null || mdhd == null) throw new IOException("Incomplete fMP4 track");
            int id = tkhd.readVersionedInt(data);
            long scale = Integer.toUnsignedLong(mdhd.readVersionedInt(data));
            if (id <= 0 || scale <= 0) throw new IOException("Invalid fMP4 track");
            times.put(id, startMs * scale / 1000);
        }
    }

    private static void writeFragment(RandomAccessFile data, Box fragment, Map<Integer, Long> times,
                                      OutputStream output) throws IOException {
        List<Box> children = fragment.children(data);
        int growth = 0;
        for (Box box : children) if (box.type == TRAF) growth += GROWTH_PER_TRACK;
        ByteBuffer updated = ByteBuffer.allocate(fragment.headerSize() + fragment.contentSize() + growth);
        updated.putInt(updated.capacity()).putInt(MOOF);
        for (Box track : children) {
            if (track.type != TRAF) {
                updated.put(track.bytes(data));
                continue;
            }
            Box header = track.child(data, TFHD), run = track.child(data, TRUN);
            if (header == null || run == null || track.contentSize() != header.size() + run.size() ||
                    header.contentSize() != 16)
                throw new IOException("Unexpected Media3 fMP4 fragment layout");
            data.seek(header.payload);
            if (data.readInt() != 1) throw new IOException("Unexpected Media3 frame offsets");
            int id = data.readInt();
            Long time = times.get(id);
            if (time == null) throw new IOException("Missing fMP4 track timescale");
            updated.putInt(track.size() + GROWTH_PER_TRACK).putInt(TRAF);
            updated.putInt(16).putInt(TFHD).putInt(0x020000).putInt(id); // default-base-is-moof
            updated.putInt(20).putInt(TFDT).putInt(0x01000000).putLong(time);
            ByteBuffer sampleRun = ByteBuffer.wrap(run.bytes(data));
            int content = run.headerSize();
            int flags = sampleRun.getInt(content) & 0xffffff;
            int count = sampleRun.getInt(content + 4);
            if ((flags != 0x701 && flags != 0xf01) || count < 1)
                throw new IOException("Unexpected Media3 sample run");
            int dataOffset = content + 8;
            sampleRun.putInt(dataOffset, sampleRun.getInt(dataOffset) + growth);
            int sampleStride = flags == 0x701 ? 12 : 16;
            if (dataOffset + 4L + (long)count * sampleStride != sampleRun.capacity())
                throw new IOException("Invalid Media3 samples");
            for (int i = 0; i < count; i++)
                time += Integer.toUnsignedLong(sampleRun.getInt(dataOffset + 4 + i * sampleStride));
            times.put(id, time);
            updated.put(sampleRun.array());
        }
        if (updated.hasRemaining()) throw new IOException("Incomplete HLS fragment");
        output.write(updated.array());
    }

    private static int tag(String value) {
        return value.charAt(0) << 24 | value.charAt(1) << 16 | value.charAt(2) << 8 | value.charAt(3);
    }

    private static final class Box {
        final int type;
        final long start, payload, end;

        Box(int type, long start, long payload, long end) {
            this.type = type; this.start = start; this.payload = payload; this.end = end;
        }

        static Box read(RandomAccessFile data, long offset, long limit) throws IOException {
            if (limit - offset < 8) throw new IOException("Incomplete fMP4 box");
            data.seek(offset);
            long size = Integer.toUnsignedLong(data.readInt());
            int type = data.readInt();
            int header = 8;
            if (size == 1) { size = data.readLong(); header = 16; }
            if (size == 0) size = limit - offset;
            if (size < header || size > limit - offset) throw new IOException("Invalid fMP4 box length");
            return new Box(type, offset, offset + header, offset + size);
        }

        List<Box> children(RandomAccessFile data) throws IOException {
            List<Box> boxes = new ArrayList<>();
            for (long offset = payload; offset < end;) {
                Box box = read(data, offset, end);
                boxes.add(box);
                offset = box.end;
            }
            return boxes;
        }

        Box child(RandomAccessFile data, int type) throws IOException {
            for (Box box : children(data)) if (box.type == type) return box;
            return null;
        }

        int size() { return (int)(end - start); }
        int contentSize() { return (int)(end - payload); }
        int headerSize() { return (int)(payload - start); }

        byte[] bytes(RandomAccessFile data) throws IOException {
            if (end - start > 1024 * 1024) throw new IOException("Oversized fragment metadata");
            byte[] bytes = new byte[size()];
            data.seek(start);
            data.readFully(bytes);
            return bytes;
        }

        int readVersionedInt(RandomAccessFile data) throws IOException {
            data.seek(payload);
            long field = payload + (data.readUnsignedByte() == 1 ? 20 : 12);
            if (end - field < 4) throw new IOException("Incomplete fMP4 timing field");
            data.seek(field);
            return data.readInt();
        }
    }
}
