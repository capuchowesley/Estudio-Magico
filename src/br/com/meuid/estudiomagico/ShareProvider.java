package br.com.meuid.estudiomagico;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/** Entrega os WAV gravados para o compartilhamento (WhatsApp, Drive etc.). */
public class ShareProvider extends ContentProvider {

    static Uri uriFor(String fileName) {
        return Uri.parse("content://br.com.meuid.estudiomagico.files/" + fileName);
    }

    private File fileFor(Uri uri) {
        String name = uri.getLastPathSegment();
        if (name == null) name = "";
        // Só o nome do arquivo, sem caminho: nada de sair da pasta do app.
        name = new File(name).getName();
        return new File(new File(getContext().getFilesDir(), "gravacoes"), name);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {
        File file = fileFor(uri);
        if (!file.exists()) throw new FileNotFoundException(file.getName());
        return ParcelFileDescriptor.open(file,
                ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "audio/wav";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        File file = fileFor(uri);
        MatrixCursor cursor = new MatrixCursor(
                new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        cursor.addRow(new Object[]{file.getName(), file.length()});
        return cursor;
    }

    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) {
        return 0;
    }
}
