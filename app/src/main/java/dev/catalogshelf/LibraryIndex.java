package dev.catalogshelf;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;
import android.net.Uri;
import android.provider.DocumentsContract;
import java.io.File;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Collections;

final class LibraryIndex extends SQLiteOpenHelper {
    private static LibraryIndex instance;
    private final File metadataDirectory;

    static synchronized LibraryIndex get(Context context) {
        if (instance == null) instance = new LibraryIndex(context.getApplicationContext());
        return instance;
    }

    private LibraryIndex(Context context) {
        super(context,"library-index.db",null,2);
        metadataDirectory = new File(context.getFilesDir(),"book-metadata");
        setWriteAheadLoggingEnabled(true);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE snapshots (tree TEXT PRIMARY KEY, revision TEXT NOT NULL)");
        db.execSQL("CREATE TABLE folders (tree TEXT NOT NULL, id TEXT NOT NULL, parent TEXT NOT NULL,"
                + " PRIMARY KEY(tree,id))");
        db.execSQL("CREATE INDEX folders_parent ON folders(tree,parent)");
        db.execSQL("CREATE TABLE books (tree TEXT NOT NULL, id TEXT NOT NULL, name TEXT NOT NULL,"
                + " mime TEXT, modified INTEGER NOT NULL, size INTEGER NOT NULL, parent TEXT NOT NULL,"
                + " title TEXT NOT NULL, author TEXT NOT NULL, series TEXT NOT NULL, cover TEXT NOT NULL,"
                + " filename_search TEXT NOT NULL, metadata_search TEXT NOT NULL, PRIMARY KEY(tree,id))");
        db.execSQL("CREATE INDEX books_parent ON books(tree,parent)");
        createFolderListings(db);
    }

    @Override public void onUpgrade(SQLiteDatabase db,int oldVersion,int newVersion) {
        if (oldVersion < 2) createFolderListings(db);
    }

    private static void createFolderListings(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE folder_listing (tree TEXT NOT NULL, parent TEXT NOT NULL,"
                + " revision TEXT NOT NULL, id TEXT NOT NULL, name TEXT NOT NULL, mime TEXT,"
                + " modified INTEGER NOT NULL, size INTEGER NOT NULL, title TEXT NOT NULL,"
                + " author TEXT NOT NULL, series TEXT NOT NULL, metadata_valid INTEGER NOT NULL,"
                + " PRIMARY KEY(tree,parent,id))");
    }

    List<ShelfActivity.FileEntry> folderListing(Uri tree,String parent,String revision)
            throws InterruptedIOException {
        List<ShelfActivity.FileEntry> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT id AS document_id,name AS _display_name,mime AS mime_type,"
                + " modified AS last_modified,size AS _size,title,author,series,metadata_valid"
                + " FROM folder_listing WHERE tree=? AND parent=? AND revision=?",
                new String[]{tree.toString(),parent,revision})) {
            while (cursor.moveToNext()) {
                checkInterrupted();
                ShelfActivity.FileEntry file = new ShelfActivity.FileEntry(cursor);
                file.tree = tree;
                file.parentId = parent;
                file.book.title = cursor.getString(5);
                file.book.author = cursor.getString(6);
                file.book.series = cursor.getString(7);
                file.book.sortingMetadataValid = cursor.getInt(8) != 0;
                result.add(file);
            }
        }
        return result;
    }

    void saveFolderListing(Uri tree,String parent,String revision,List<ShelfActivity.FileEntry> entries)
            throws InterruptedIOException {
        SQLiteDatabase db = getWritableDatabase();
        String key = tree.toString();
        db.beginTransactionNonExclusive();
        try (SQLiteStatement row = db.compileStatement("INSERT INTO folder_listing"
                + "(tree,parent,revision,id,name,mime,modified,size,title,author,series,metadata_valid)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?)")) {
            db.delete("folder_listing","tree=? AND parent=?",new String[]{key,parent});
            for (ShelfActivity.FileEntry file : entries) {
                checkInterrupted();
                row.bindString(1,key);
                row.bindString(2,parent);
                row.bindString(3,revision);
                row.bindString(4,file.id);
                row.bindString(5,file.name);
                if (file.mime == null) row.bindNull(6);
                else row.bindString(6,file.mime);
                row.bindLong(7,file.modified);
                row.bindLong(8,file.size);
                row.bindString(9,file.book.title);
                row.bindString(10,file.book.author);
                row.bindString(11,file.book.series);
                row.bindLong(12,file.book.sortingMetadataValid ? 1 : 0);
                row.executeInsert();
            }
            checkInterrupted();
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    boolean isCurrent(Uri tree,String revision) {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT 1 FROM snapshots WHERE tree=? AND revision=?",new String[]{tree.toString(),revision})) {
            return cursor.moveToFirst();
        }
    }

    Set<String> cacheKeys(Uri tree) {
        Set<String> keys = new HashSet<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT id,name,modified,size FROM books WHERE tree=?",new String[]{tree.toString()})) {
            while (cursor.moveToNext()) {
                Uri document = DocumentsContract.buildDocumentUriUsingTree(tree,cursor.getString(0));
                keys.add(LibraryMetadata.cacheKey(document,cursor.getString(1),cursor.getLong(2),cursor.getLong(3)));
            }
        }
        return keys;
    }

    void remove(Uri tree) {
        SQLiteDatabase db = getWritableDatabase();
        String[] key = {tree.toString()};
        db.beginTransactionNonExclusive();
        try {
            db.delete("folders","tree=?",key);
            db.delete("books","tree=?",key);
            db.delete("snapshots","tree=?",key);
            db.delete("folder_listing","tree=?",key);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    Set<String> replace(Uri tree,String revision,Map<String,String> parents,List<ShelfActivity.FileEntry> books,
                        Map<String,Map<String,String>> childFolders)
            throws InterruptedIOException {
        String key = tree.toString();
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransactionNonExclusive();
        Set<String> staleListings;
        try (SQLiteStatement folder = db.compileStatement("INSERT INTO folders(tree,id,parent) VALUES (?,?,?)");
             SQLiteStatement book = db.compileStatement("INSERT OR REPLACE INTO books"
                     + "(tree,id,name,mime,modified,size,parent,title,author,series,cover,filename_search,metadata_search)"
                     + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            db.delete("folders","tree=?",new String[]{key});
            db.delete("books","tree=?",new String[]{key});
            for (Map.Entry<String,String> entry : parents.entrySet()) {
                checkInterrupted();
                folder.bindString(1,key);
                folder.bindString(2,entry.getKey());
                folder.bindString(3,entry.getValue());
                folder.executeInsert();
            }
            for (ShelfActivity.FileEntry file : books) {
                checkInterrupted();
                insertBook(book,key,file);
            }
            checkInterrupted();
            staleListings = invalidateChangedFolderListings(db,key,childFolders);
            db.execSQL("INSERT OR REPLACE INTO snapshots(tree,revision) VALUES (?,?)",new Object[]{key,revision});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return staleListings;
    }

    boolean addDownload(Uri tree,String revision,String nextRevision,ShelfActivity.FileEntry file) {
        SQLiteDatabase db = getWritableDatabase();
        String key = tree.toString();
        String root = DocumentsContract.getTreeDocumentId(tree);
        db.beginTransactionNonExclusive();
        try (SQLiteStatement book = db.compileStatement("INSERT OR REPLACE INTO books"
                + "(tree,id,name,mime,modified,size,parent,title,author,series,cover,filename_search,metadata_search)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            if (!isCurrent(tree,revision)) return false;
            if (!root.equals(file.parentId)) {
                db.execSQL("INSERT OR IGNORE INTO folders(tree,id,parent) VALUES (?,?,?)",
                        new Object[]{key,file.parentId,root});
            }
            insertBook(book,key,file);
            db.delete("folder_listing","tree=? AND (parent=? OR parent=?)",
                    new String[]{key,root,file.parentId});
            db.execSQL("UPDATE folder_listing SET revision=? WHERE tree=? AND revision=?",
                    new Object[]{nextRevision,key,revision});
            db.execSQL("UPDATE snapshots SET revision=? WHERE tree=?",new Object[]{nextRevision,key});
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }

    private static void insertBook(SQLiteStatement book,String key,ShelfActivity.FileEntry file) {
        book.bindString(1,key);
        book.bindString(2,file.id);
        book.bindString(3,file.name);
        if (file.mime == null) book.bindNull(4);
        else book.bindString(4,file.mime);
        book.bindLong(5,file.modified);
        book.bindLong(6,file.size);
        book.bindString(7,file.parentId);
        book.bindString(8,file.book.title);
        book.bindString(9,file.book.author);
        book.bindString(10,file.book.series);
        book.bindString(11,file.book.cover == null ? "" : file.book.cover.getName());
        book.bindString(12,file.name.toLowerCase(Locale.ROOT));
        book.bindString(13,(file.title()+" "+file.book.author).toLowerCase(Locale.ROOT));
        book.executeInsert();
    }

    private Set<String> invalidateChangedFolderListings(SQLiteDatabase db,String tree,
            Map<String,Map<String,String>> childFolders) throws InterruptedIOException {
        Map<String,Map<String,String>> cached = new HashMap<>();
        try (Cursor cursor = db.rawQuery("SELECT parent,id,name,mime FROM folder_listing WHERE tree=?",
                new String[]{tree})) {
            while (cursor.moveToNext()) {
                checkInterrupted();
                Map<String,String> folders = cached.computeIfAbsent(cursor.getString(0),key -> new HashMap<>());
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(3)))
                    folders.put(cursor.getString(1),cursor.getString(2));
            }
        }
        Set<String> stale = new HashSet<>();
        for (Map.Entry<String,Map<String,String>> entry : cached.entrySet()) {
            checkInterrupted();
            String parent = entry.getKey();
            if (entry.getValue().equals(childFolders.getOrDefault(parent,Collections.emptyMap()))) continue;
            db.delete("folder_listing","tree=? AND parent=?",new String[]{tree,parent});
            stale.add(parent);
        }
        return stale;
    }

    List<ShelfActivity.FileEntry> search(Uri tree,String start,String match,boolean byMetadata,
                                       boolean showMetadata) throws InterruptedIOException {
        String key = tree.toString();
        boolean subtree = !DocumentsContract.getTreeDocumentId(tree).equals(start);
        String sql = "SELECT id AS document_id,name AS _display_name,mime AS mime_type,"
                + "modified AS last_modified,size AS _size,parent,title,author,series,cover FROM books"
                + " WHERE tree=? AND instr(" + (byMetadata ? "metadata_search" : "filename_search") + ",?)>0";
        String[] args = {key,match};
        if (subtree) {
            sql = "WITH RECURSIVE descendants(id) AS (SELECT ? UNION ALL"
                    + " SELECT folders.id FROM folders JOIN descendants ON folders.parent=descendants.id"
                    + " WHERE folders.tree=?) " + sql + " AND parent IN (SELECT id FROM descendants)";
            args = new String[]{start,key,key,match};
        }
        List<ShelfActivity.FileEntry> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(sql,args)) {
            while (cursor.moveToNext()) {
                checkInterrupted();
                ShelfActivity.FileEntry file = new ShelfActivity.FileEntry(cursor);
                file.tree = tree;
                file.parentId = cursor.getString(5);
                if (showMetadata) {
                    file.book.title = cursor.getString(6);
                    file.book.author = cursor.getString(7);
                    file.book.series = cursor.getString(8);
                    String cover = cursor.getString(9);
                    if (!cover.isEmpty()) {
                        File scoped = new File(LibraryMetadata.cacheDirectory(metadataDirectory,tree),cover);
                        file.book.cover = scoped.isFile() ? scoped : new File(metadataDirectory,cover);
                    }
                }
                result.add(file);
            }
        }
        return result;
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
    }
}
