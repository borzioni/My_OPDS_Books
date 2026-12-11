package dev.catalogshelf;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStatVfs;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

final class BookArchive {
    static final long MAX_BOOK_BYTES = 512L * 1024 * 1024;
    private static final long MAX_WORK_BYTES = 2 * MAX_BOOK_BYTES;
    private static final long SPACE_RESERVE = 32L * 1024 * 1024;
    private static final int SPACE_CHECK_INTERVAL = 1024 * 1024;

    // The input is a disposable staging file created for this download.
    static void export(File download, String extension, OutputStream output,FileDescriptor destination) throws IOException {
        boolean pdf = extension.equals("pdf");
        if (pdf && isPdf(download)) {
            checkSpace(destination,download.length());
            Files.copy(download.toPath(),output);
            return;
        }
        File extracted = null;
        try {
            try (ZipFile zip = BookZip.open(download)) {
                if (!pdf && isEpub(zip)) {
                    checkSpace(destination,download.length());
                    Files.copy(download.toPath(),output);
                    return;
                }
                ZipEntry entry = zip.stream().filter(item -> {
                    String name = item.getName().toLowerCase(Locale.ROOT);
                    return !item.isDirectory() && !name.startsWith("__macosx/")
                            && name.endsWith("."+extension);
                }).findFirst().orElseThrow(() -> new IOException("Book format missing in archive"));
                long limit = Math.min(MAX_BOOK_BYTES,MAX_WORK_BYTES-download.length());
                if (entry.getSize() > limit) throw new IOException("Book archive is too large");
                extracted = File.createTempFile("opds-book-", ".part", download.getParentFile());
                try (InputStream input = zip.getInputStream(entry);
                     FileOutputStream file = new FileOutputStream(extracted);
                     OutputStream unpacked = checkedOutput(file,file.getFD(),entry.getSize(),limit)) {
                    byte[] buffer = new byte[32768];
                    for (int n; (n = input.read(buffer)) != -1;) unpacked.write(buffer,0,n);
                }
            }
            if (pdf) {
                if (!isPdf(extracted)) throw new IOException("Invalid PDF");
            } else {
                try (ZipFile epub = BookZip.open(extracted)) {
                    if (!isEpub(epub)) throw new IOException("Invalid EPUB");
                }
            }
            Files.delete(download.toPath());
            checkSpace(destination,extracted.length());
            Files.copy(extracted.toPath(),output);
        } finally {
            if (extracted != null) extracted.delete();
        }
    }

    static OutputStream checkedOutput(OutputStream output,FileDescriptor fd,long expected,long limit)
            throws IOException {
        if (expected > limit) throw new IOException("Book is too large");
        checkSpace(fd,Math.max(0,expected));
        return new FilterOutputStream(output) {
            private long written;
            private long nextCheck;

            private void reserve(int count) throws IOException {
                if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                if (count > limit-written) throw new IOException("Book is too large");
                if (written+count > nextCheck) {
                    checkSpace(fd,count);
                    nextCheck = written+count+SPACE_CHECK_INTERVAL;
                }
                written += count;
            }

            @Override public void write(int value) throws IOException {
                reserve(1);
                out.write(value);
            }

            @Override public void write(byte[] buffer,int offset,int length) throws IOException {
                reserve(length);
                out.write(buffer,offset,length);
            }
        };
    }

    private static void checkSpace(FileDescriptor fd,long bytes) throws IOException {
        try {
            // Some document providers stream through a pipe, with no local volume to inspect.
            if (fd == null || !OsConstants.S_ISREG(Os.fstat(fd).st_mode)) return;
            StructStatVfs space = Os.fstatvfs(fd);
            if (space.f_frsize > 0 && space.f_bavail < (bytes+SPACE_RESERVE+space.f_frsize-1)/space.f_frsize)
                throw new IOException("Not enough free space for the book");
        } catch (ErrnoException error) {
            if (error.errno != OsConstants.ENOSYS && error.errno != OsConstants.EOPNOTSUPP)
                throw error.rethrowAsIOException();
        }
    }

    private static boolean isEpub(ZipFile zip) {
        ZipEntry container = zip.getEntry("META-INF/container.xml");
        return container != null && !container.isDirectory();
    }

    private static boolean isPdf(File file) throws IOException {
        try (InputStream input = Files.newInputStream(file.toPath())) {
            return input.read() == '%' && input.read() == 'P' && input.read() == 'D'
                    && input.read() == 'F' && input.read() == '-';
        }
    }
}
