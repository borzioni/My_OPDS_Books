package dev.catalogshelf;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

final class BookZip {
    private static final int MAX_DIRECTORY_BYTES = 4 * 1024 * 1024;
    private static final int MAX_ENTRIES = 10_000;
    private static final int END_BYTES = 22;
    private static final int ENTRY_BYTES = 46;
    private static final long END = 0x06054b50L;
    private static final long ENTRY = 0x02014b50L;
    private static final long ZIP64_LOCATOR = 0x07064b50L;

    // Both callers pass completed, private staging files that are no longer being written.
    static ZipFile open(File file) throws IOException {
        try (RandomAccessFile input = new RandomAccessFile(file,"r")) {
            checkDirectory(input);
        }
        return new ZipFile(file);
    }

    private static void checkDirectory(RandomAccessFile input) throws IOException {
        long length = input.length();
        if (length < END_BYTES) throw invalid();
        byte[] tail = new byte[(int)Math.min(length,END_BYTES+0xffff)];
        input.seek(length-tail.length);
        input.readFully(tail);
        for (int end = tail.length-END_BYTES; end >= 0; end--) {
            if (u32(tail,end) != END) continue;
            long endOffset = length-tail.length+end;
            if (end+END_BYTES+u16(tail,end+20) != tail.length
                    || u16(tail,end+4) != 0 || u16(tail,end+6) != 0
                    || u16(tail,end+8) != u16(tail,end+10)) throw invalid();
            if (endOffset >= 20) {
                input.seek(endOffset-20);
                if (Integer.toUnsignedLong(Integer.reverseBytes(input.readInt())) == ZIP64_LOCATOR)
                    throw invalid();
            }
            int count = u16(tail,end+10);
            long bytes = u32(tail,end+12);
            long offset = u32(tail,end+16);
            if (count > MAX_ENTRIES || bytes > MAX_DIRECTORY_BYTES || bytes < (long)count*ENTRY_BYTES
                    || offset+bytes != endOffset) throw invalid();
            checkEntries(input,offset,endOffset,count);
            return;
        }
        throw invalid();
    }

    private static void checkEntries(RandomAccessFile input,long offset,long end,int count) throws IOException {
        byte[] header = new byte[ENTRY_BYTES];
        for (int entry = 0; entry < count; entry++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            if (end-offset < ENTRY_BYTES) throw invalid();
            input.seek(offset);
            input.readFully(header);
            if (u32(header,0) != ENTRY || u16(header,34) != 0) throw invalid();
            offset += ENTRY_BYTES+u16(header,28)+u16(header,30)+u16(header,32);
        }
        if (offset != end) throw invalid();
    }

    private static int u16(byte[] bytes,int offset) {
        return (bytes[offset]&255) | ((bytes[offset+1]&255)<<8);
    }

    private static long u32(byte[] bytes,int offset) {
        return u16(bytes,offset) | ((long)u16(bytes,offset+2)<<16);
    }

    private static ZipException invalid() {
        return new ZipException("Unsupported or oversized book ZIP directory");
    }
}
