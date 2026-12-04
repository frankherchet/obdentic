package de.obdentic.app;

import android.content.ContentResolver;
import android.content.Context;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import java.io.IOException;
import java.util.List;

/**
 * Local shared internal storage for agent audits: the user's chosen folder, else a dedicated subfolder of the recording export
 * folder (#410, #412). The subfolder keeps every audit listing small, however many recordings the export folder holds.
 */
public final class AgentAuditStorage {
    private static final String PREFS = "agent-audit", FOLDER = "folder";
    /** #412: name of the audit subfolder created inside the export folder. */
    public static final String SUBFOLDER = "Diagnoseprotokolle";
    private static final String INTERNAL_PROVIDER = "com.android.externalstorage.documents";
    private static volatile String testProvider = "";
    private static final Object CACHE_LOCK = new Object();
    private static String cachedExport = "";
    private static Uri cachedLocation;

    /** Acceptance seam: the test APK's own file-backed document provider counts as a local provider. Never set in the app. */
    public static void allowTestProvider(String authority) { testProvider = authority == null ? "" : authority; }
    private AgentAuditStorage() {}

    public static String folder(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(FOLDER, "");
    }

    /** The tree audits go to, for display: the chosen audit folder, else the export folder (audits in its {@link #SUBFOLDER}); "" when neither is set. */
    public static String effectiveFolder(Context context) {
        String saved = folder(context);
        return saved.isEmpty() ? RecordingExporter.folder(context) : saved;
    }

    /** Only the primary internal-storage tree is supported, not removable storage or cloud providers. */
    public static boolean isLocalTree(Uri tree) {
        if (tree == null || !"content".equals(tree.getScheme())
                || !(INTERNAL_PROVIDER.equals(tree.getAuthority()) || (!testProvider.isEmpty() && testProvider.equals(tree.getAuthority())))) return false;
        try {
            String id = DocumentsContract.getTreeDocumentId(tree);
            return id.startsWith("primary:") && DocumentsContract.isTreeUri(tree);
        } catch (IllegalArgumentException | UnsupportedOperationException e) { return false; }
    }

    public static void select(Context context, Uri tree) throws IOException {
        if (!isLocalTree(tree)) throw new IOException("Nur ein Ordner im internen Gerätespeicher ist erlaubt");
        requireGrant(context, tree);
        if (!context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(FOLDER, tree.toString()).commit())
            throw new IOException("Protokollordner konnte nicht gespeichert werden");
    }

    /**
     * Restore the chosen grant before every use; permission loss is a hard failure. Returns the audit location: the chosen tree
     * itself, or the export tree's audit subfolder as a document URI inside that tree (created on first use).
     */
    public static Uri selected(Context context) throws IOException { return locate(context, true); }

    /** Like {@link #selected}, but never creates the audit subfolder: null while no audit has been written there yet. */
    public static Uri existing(Context context) throws IOException { return locate(context, false); }

    private static Uri locate(Context context, boolean create) throws IOException {
        String chosen = folder(context);
        if (!chosen.isEmpty()) return granted(context, chosen);
        String export = RecordingExporter.folder(context);
        if (export.isEmpty()) throw new IOException("Kein Protokoll- oder Exportordner gewählt");
        Uri tree = granted(context, export);
        ContentResolver resolver = context.getContentResolver();
        synchronized (CACHE_LOCK) {
            if (export.equals(cachedExport) && cachedLocation != null && exists(resolver, cachedLocation)) return cachedLocation;
            Uri location = subfolder(resolver, tree, create);
            if (location != null) { cachedExport = export; cachedLocation = location; }
            return location;
        }
    }

    /** The document id whose children are the audit files of a location returned by {@link #selected}. */
    public static String rootId(Uri location) {
        List<String> path = location.getPathSegments();
        return path.size() >= 4 && "document".equals(path.get(2)) ? DocumentsContract.getDocumentId(location) : DocumentsContract.getTreeDocumentId(location);
    }

    private static Uri granted(Context context, String saved) throws IOException {
        Uri tree = Uri.parse(saved);
        if (!isLocalTree(tree)) throw new IOException("Protokollordner ist nicht lokal");
        requireGrant(context, tree);
        return tree;
    }

    private static Uri subfolder(ContentResolver resolver, Uri tree, boolean create) throws IOException {
        try {
            String root = DocumentsContract.getTreeDocumentId(tree);
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, root);
            try (Cursor c = resolver.query(children, new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
                if (c == null) throw new IOException("Exportordner nicht lesbar");
                while (c.moveToNext()) {
                    if (!SUBFOLDER.equals(c.getString(1))) continue;
                    if (!DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(2))) throw new IOException("Protokollunterordner ist kein Ordner");
                    return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0));
                }
            }
            if (!create) return null;
            Uri created = DocumentsContract.createDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, root),
                DocumentsContract.Document.MIME_TYPE_DIR, SUBFOLDER);
            if (created == null) throw new IOException("Protokollunterordner konnte nicht angelegt werden");
            return created;
        } catch (SecurityException | IllegalArgumentException | UnsupportedOperationException e) {
            throw new IOException("Exportordner nicht verfügbar");
        }
    }

    private static boolean exists(ContentResolver resolver, Uri location) {
        try (Cursor c = resolver.query(location, new String[]{DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
            return c != null && c.moveToFirst() && DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(0));
        } catch (RuntimeException e) { return false; }
    }

    private static void requireGrant(Context context, Uri tree) throws IOException {
        for (UriPermission grant : context.getContentResolver().getPersistedUriPermissions())
            if (tree.equals(grant.getUri()) && grant.isReadPermission() && grant.isWritePermission()) return;
        throw new IOException("Berechtigung für Protokollordner fehlt");
    }
}
