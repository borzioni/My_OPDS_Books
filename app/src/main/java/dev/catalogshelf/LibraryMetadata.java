package dev.catalogshelf;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.AtomicFile;
import android.util.Xml;
import java.io.*;
import java.util.Locale;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipEntry;
import org.xmlpull.v1.XmlPullParser;

final class LibraryMetadata {
    private static final long LIMIT = 64L * 1024 * 1024;
    private static final long FB2_XML_LIMIT = 10L * 1024 * 1024;
    private static final long EPUB_XML_LIMIT = 2L * 1024 * 1024;
    private static final int COVER_TEXT_LIMIT = 6 * 1024 * 1024;
    private static final int TEXT_LIMIT = 2048;
    private final Context context;

    static final class Book {
        String title = "", author = "", series = "";
        File cover;
        byte[] coverData;
        boolean sortingMetadataValid;
    }

    LibraryMetadata(Context context) { this.context = context.getApplicationContext(); }

    File cachedCover(Uri uri,String name,long modified,long size) {
        if (modified <= 0 || size < 0 || size > LIMIT) return null;
        File root = new File(context.getFilesDir(),"book-metadata");
        String key = cacheKey(uri,name,modified,size);
        File record = new File(cacheDirectory(root,uri),key);
        if (!record.isFile()) record = new File(root,key);
        File cover = new File(record.getPath()+".png");
        return cover.isFile() ? cover : null;
    }

    static File cacheDirectory(File root,Uri tree) {
        Uri canonical = DocumentsContract.buildTreeDocumentUri(tree.getAuthority(),DocumentsContract.getTreeDocumentId(tree));
        return new File(root,cacheHash(canonical.toString()));
    }

    static String cacheKey(Uri uri,String name,long modified,long size) {
        boolean wrapped = name.toLowerCase(Locale.ROOT).endsWith(".epub.zip");
        return cacheHash((wrapped ? "3:" : "2:") + uri + "\n" + modified + "\n" + size);
    }

    private static String cacheHash(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return android.util.Base64.encodeToString(digest,android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP);
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    void prune(Uri tree,java.util.Set<String> kept,java.util.Set<String> oldKeys) {
        File root = new File(context.getFilesDir(),"book-metadata");
        File directory = cacheDirectory(root,tree);
        File[] files = directory.listFiles();
        if (files != null) {
            for (File file : files) {
                String key = file.getName().split("\\.",2)[0];
                if (file.isFile() && !kept.contains(key)) file.delete();
            }
            if (kept.isEmpty()) directory.delete();
        }
        for (String key : oldKeys) {
            if (kept.contains(key)) continue;
            new AtomicFile(new File(root,key)).delete();
            new AtomicFile(new File(root,key+".png")).delete();
        }
    }

    Book read(Uri uri, String name, long modified, long size) {
        return read(uri,name,modified,size,true);
    }

    Book readForSorting(Uri uri,String name,long modified,long size) {
        return read(uri,name,modified,size,false);
    }

    private Book read(Uri uri,String name,long modified,long size,boolean withCover) {
        Book book = new Book();
        String type = name.toLowerCase(Locale.ROOT);
        if (size > LIMIT || !(type.endsWith(".fb2") || type.endsWith(".epub")
                || type.endsWith(".fb2.zip") || type.endsWith(".epub.zip"))) {
            book.sortingMetadataValid = true;
            return book;
        }
        try {
            boolean wrappedEpub = type.endsWith(".epub.zip");
            File root = new File(context.getFilesDir(),"book-metadata");
            Uri tree = DocumentsContract.buildTreeDocumentUri(uri.getAuthority(),DocumentsContract.getTreeDocumentId(uri));
            File cache = cacheDirectory(root,tree);
            if (withCover && !cache.isDirectory() && !cache.mkdirs() && !cache.isDirectory()) return book;
            String key = cacheKey(uri,name,modified,size);
            AtomicFile record = new AtomicFile(new File(cache,key));
            File cover = new File(record.getBaseFile().getPath() + ".png");
            File legacyRecord = new File(root,key);
            AtomicFile readable = record.getBaseFile().isFile() ? record : new AtomicFile(legacyRecord);
            if (modified > 0 && size >= 0 && readable.getBaseFile().isFile()) {
                // Sorting only reads the committed record. AtomicFile.openRead can
                // clean up temporary files belonging to a concurrent cover write.
                try (DataInputStream saved = new DataInputStream(withCover ? readable.openRead()
                        : new FileInputStream(readable.getBaseFile()))) {
                    book.title = saved.readUTF();
                    book.author = saved.readUTF();
                    book.series = saved.readUTF();
                    if (!withCover) {
                        book.sortingMetadataValid = true;
                        return book;
                    }
                    File readableCover = new File(readable.getBaseFile().getPath()+".png");
                    book.cover = readableCover.isFile() ? readableCover : null;
                    if (saved.read() != 1 || book.cover != null) return book;
                    book = new Book();
                } catch (IOException ignored) { book = new Book(); }
            }
            ContentResolver resolver = context.getContentResolver();
            boolean fb2 = type.contains(".fb2");
            try (InputStream raw = resolver.openInputStream(uri)) {
                if (raw == null) return book;
                InputStream bounded = new Bounded(raw);
                if (type.endsWith(".fb2")) parse(new Bounded(raw,FB2_XML_LIMIT),true,book,withCover);
                else if (fb2) readFb2Archive(bounded,book,withCover);
                else readEpub(bounded,book,wrappedEpub,withCover);
            }
            if (!withCover) {
                book.sortingMetadataValid = true;
                return book;
            }
            boolean expectsCover = book.coverData != null;
            if (expectsCover) {
                try { book.cover = thumbnail(cover,book.coverData); }
                catch (IOException ignored) { }
                book.coverData = null;
            }
            if (modified <= 0 || size < 0 || Thread.currentThread().isInterrupted()) return book;
            FileOutputStream output = record.startWrite();
            try {
                DataOutputStream saved = new DataOutputStream(output);
                saved.writeUTF(book.title);
                saved.writeUTF(book.author);
                saved.writeUTF(book.series);
                saved.writeBoolean(expectsCover);
                saved.flush();
                record.finishWrite(output);
            } catch (IOException error) { record.failWrite(output); }
        } catch (Exception ignored) {
            // Keep the filename fallback when the document is unreadable.
        }
        return book;
    }

    private void readFb2Archive(InputStream input,Book book,boolean withCover) throws Exception {
        try (ZipInputStream zip = new ZipInputStream(input)) {
            Bounded expanded = new Bounded(zip);
            for (ZipEntry item; (item = zip.getNextEntry()) != null;) {
                if (!item.isDirectory() && item.getName().toLowerCase(Locale.ROOT).endsWith(".fb2")) {
                    parse(new Bounded(expanded,FB2_XML_LIMIT),true,book,withCover);
                    return;
                }
                drain(expanded);
            }
        }
    }

    private void readEpub(InputStream input,Book book,boolean allowWrapper,boolean withCover) throws Exception {
        File file = File.createTempFile("epub-", ".zip",context.getCacheDir());
        try {
            try (OutputStream out = new FileOutputStream(file)) {
                byte[] buffer = new byte[32768];
                for (int count; (count = input.read(buffer)) != -1;) out.write(buffer,0,count);
            }
            try (java.util.zip.ZipFile zip = BookZip.open(file)) {
                ZipEntry container = zip.getEntry("META-INF/container.xml");
                String packagePath = "";
                if (container != null) {
                    try (InputStream in = zip.getInputStream(container)) {
                        XmlPullParser xml = parser(new Bounded(in,EPUB_XML_LIMIT));
                        while (xml.next() != XmlPullParser.END_DOCUMENT) {
                            if (xml.getEventType() == XmlPullParser.START_TAG && "rootfile".equals(xml.getName())) {
                                packagePath = attr(xml,"full-path");
                                if (!packagePath.isEmpty()) break;
                            }
                        }
                    }
                }
                ZipEntry opf = zip.getEntry(packagePath);
                if (opf == null) opf = zip.stream().filter(e -> e.getName().endsWith(".opf")).findFirst().orElse(null);
                if (opf == null) {
                    if (allowWrapper) {
                        ZipEntry nested = zip.stream().filter(e -> !e.isDirectory()
                                && e.getName().toLowerCase(Locale.ROOT).endsWith(".epub"))
                                .findFirst().orElse(null);
                        if (nested != null) {
                            try (InputStream in = zip.getInputStream(nested)) {
                                readEpub(new Bounded(in),book,false,withCover);
                            }
                        }
                    }
                    return;
                }
                try (InputStream in = zip.getInputStream(opf)) {
                    parse(new Bounded(in,EPUB_XML_LIMIT),false,book,withCover);
                }
                if (!withCover) return;
                String coverId = "", coverHref = "";
                java.util.Map<String,String> images = new java.util.HashMap<>();
                try (InputStream in = zip.getInputStream(opf)) {
                    XmlPullParser xml = parser(new Bounded(in,EPUB_XML_LIMIT));
                    while (xml.next() != XmlPullParser.END_DOCUMENT) {
                        if (xml.getEventType() != XmlPullParser.START_TAG) continue;
                        if ("meta".equals(xml.getName()) && "cover".equals(attr(xml,"name"))) coverId = attr(xml,"content");
                        if ("item".equals(xml.getName()) && attr(xml,"media-type").startsWith("image/")) {
                            String href = attr(xml,"href");
                            if (images.size() < 4096) images.put(attr(xml,"id"),href);
                            if (java.util.Arrays.asList(attr(xml,"properties").split("\\s+")).contains("cover-image"))
                                coverHref = href;
                        }
                    }
                }
                if (coverHref.isEmpty()) coverHref = images.getOrDefault(coverId,"");
                ZipEntry cover = null;
                if (!coverHref.isEmpty()) {
                    try {
                        java.net.URI base = new java.net.URI("zip",null,"/"+opf.getName(),null);
                        java.net.URI resolved = base.resolve(coverHref.replace(" ","%20")).normalize();
                        String path = resolved.getPath();
                        if ("zip".equals(resolved.getScheme()) && path != null && path.startsWith("/"))
                            cover = zip.getEntry(path.substring(1));
                    } catch (IllegalArgumentException ignored) { }
                }
                if (cover == null) cover = zip.stream().filter(e -> e.getName().toLowerCase(Locale.ROOT)
                        .matches("(^|.*/)cover(?:[._-][^/]*)?\\.(png|jpe?g|webp)")).findFirst().orElse(null);
                if (cover != null && cover.getSize() <= 8 * 1024 * 1024) {
                    try (InputStream in = zip.getInputStream(cover)) {
                        book.coverData = pictureBytes(in);
                    }
                }
            }
        } finally {
            if (!file.delete()) file.deleteOnExit();
        }
    }

    private static XmlPullParser parser(InputStream input) throws Exception {
        XmlPullParser xml = Xml.newPullParser();
        xml.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES,true);
        xml.setInput(input,null);
        return xml;
    }

    private static String attr(XmlPullParser xml, String name) {
        String value = xml.getAttributeValue(null,name);
        return value == null ? "" : value;
    }

    private static void drain(InputStream input) throws IOException {
        byte[] buffer = new byte[8192];
        while (input.read(buffer) != -1) { }
    }

    private static void parse(InputStream input,boolean fb2,Book book,boolean withCover) throws Exception {
        XmlPullParser xml = Xml.newPullParser();
        xml.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
        xml.setInput(input, null);
        int section = -1;
        boolean finished = false;
        String coverId = "";
        StringBuilder author = new StringBuilder();
        for (int event = xml.next(); event != XmlPullParser.END_DOCUMENT; event = xml.next()) {
            String tag = xml.getName();
            if (event == XmlPullParser.END_TAG && section == xml.getDepth()) {
                if (!finished) book.author = trim(author.toString());
                if (!withCover || !fb2 || coverId.isEmpty()) break;
                finished = true;
                continue;
            }
            if (event != XmlPullParser.START_TAG) continue;
            if (finished) {
                if ("binary".equals(tag) && coverId.equals(xml.getAttributeValue(null,"id"))) {
                    String encoded = boundedText(xml,COVER_TEXT_LIMIT,false);
                    if (encoded != null) {
                        try { book.coverData = android.util.Base64.decode(encoded,android.util.Base64.DEFAULT); }
                        catch (IllegalArgumentException ignored) { }
                    }
                    break;
                }
                continue;
            }
            if (section < 0 && (fb2 ? "title-info" : "metadata").equals(tag)) section = xml.getDepth();
            if (section < 0) continue;
            if ((fb2 ? "book-title" : "title").equals(tag) && book.title.isEmpty()) book.title = text(xml);
            if (!fb2 && "creator".equals(tag)) append(author,text(xml),", ");
            if (fb2 && "author".equals(tag)) {
                StringBuilder name = new StringBuilder();
                int depth = xml.getDepth();
                for (int next = xml.next(); next != XmlPullParser.END_DOCUMENT; next = xml.next()) {
                    if (next == XmlPullParser.END_TAG && xml.getDepth() == depth) break;
                    if (next == XmlPullParser.START_TAG && xml.getDepth() == depth + 1
                            && ("first-name".equals(xml.getName()) || "middle-name".equals(xml.getName())
                            || "last-name".equals(xml.getName()) || "nickname".equals(xml.getName())))
                        append(name,text(xml)," ");
                }
                append(author,name.toString(),", ");
            }
            if (fb2 && "image".equals(tag)) {
                String href = xml.getAttributeValue("http://www.w3.org/1999/xlink","href");
                if (href != null && href.startsWith("#")) coverId = href.substring(1);
            }
            if (fb2 && "sequence".equals(tag) && book.series.isEmpty()) {
                String name = xml.getAttributeValue(null,"name");
                String number = xml.getAttributeValue(null,"number");
                if (name != null) book.series = trim(name + (number == null ? "" : " " + number));
            }
            if (!fb2 && "meta".equals(tag) && book.series.isEmpty()) {
                if ("calibre:series".equals(xml.getAttributeValue(null,"name"))) {
                    String value = xml.getAttributeValue(null,"content");
                    if (value != null) book.series = trim(value);
                } else if ("belongs-to-collection".equals(xml.getAttributeValue(null,"property"))) {
                    book.series = text(xml);
                }
            }
        }
        book.author = trim(author.toString());
    }

    private static byte[] pictureBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int count; (count = in.read(buffer)) != -1;) {
            if (out.size() + count > 8 * 1024 * 1024) return null;
            out.write(buffer,0,count);
        }
        return out.toByteArray();
    }

    private static File thumbnail(File path, byte[] bytes) throws IOException {
        android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.length,options);
        if (options.outWidth <= 0 || options.outHeight <= 0) return null;
        options.inSampleSize = 1;
        while (Math.max(options.outWidth,options.outHeight)/options.inSampleSize > 480) options.inSampleSize *= 2;
        options.inJustDecodeBounds = false;
        android.graphics.Bitmap image = android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.length,options);
        if (image == null) return null;
        AtomicFile file = new AtomicFile(path);
        FileOutputStream output = file.startWrite();
        try {
            if (!image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,output)) throw new IOException();
            file.finishWrite(output);
            return path;
        } catch (IOException e) { file.failWrite(output); throw e; }
        finally { image.recycle(); }
    }

    private static void append(StringBuilder output, String value, String separator) {
        if (value.isEmpty() || output.length() >= TEXT_LIMIT) return;
        if (output.length() > 0) output.append(separator);
        output.append(value);
    }

    private static String text(XmlPullParser xml) throws Exception {
        return trim(boundedText(xml,TEXT_LIMIT,true));
    }

    private static String boundedText(XmlPullParser xml,int limit,boolean truncate) throws Exception {
        StringBuilder text = new StringBuilder(Math.min(limit,4096));
        int depth = xml.getDepth();
        int[] range = new int[2];
        for (int token = xml.nextToken(); token != XmlPullParser.END_DOCUMENT; token = xml.nextToken()) {
            if (token == XmlPullParser.END_TAG && xml.getDepth() == depth) return text.toString();
            if (token == XmlPullParser.START_TAG) throw new IOException("Unexpected element in book metadata");
            if (token != XmlPullParser.TEXT && token != XmlPullParser.CDSECT
                    && token != XmlPullParser.ENTITY_REF && token != XmlPullParser.IGNORABLE_WHITESPACE) continue;
            char[] chars = xml.getTextCharacters(range);
            if (chars == null) continue;
            int remaining = limit - text.length();
            if (range[1] > remaining && !truncate) return null;
            text.append(chars,range[0],Math.min(remaining,range[1]));
        }
        throw new IOException("Incomplete book metadata");
    }

    private static String trim(String value) { return value.substring(0, Math.min(TEXT_LIMIT,value.length())).trim(); }

    private static final class Bounded extends FilterInputStream {
        long left;
        Bounded(InputStream input) { this(input,LIMIT); }
        Bounded(InputStream input,long limit) { super(input); left = limit; }
        @Override public int read() throws IOException {
            if (left <= 0 || Thread.currentThread().isInterrupted()) throw new IOException("Read stopped");
            int value = in.read();
            if (value >= 0) left--;
            return value;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (left <= 0 || Thread.currentThread().isInterrupted()) throw new IOException("Read stopped");
            int count = in.read(b, off, (int)Math.min(left,len));
            if (count > 0) left -= count;
            return count;
        }
    }
}
