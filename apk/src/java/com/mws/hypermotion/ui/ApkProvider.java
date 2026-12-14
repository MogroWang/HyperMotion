package com.mws.hypermotion.ui;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;

/**
 * 把下载到缓存目录的 APK 交给系统安装器。
 *
 * <p>为什么不直接 {@code file://}：Android 7 起向别的应用暴露 {@code file://} 会抛
 * {@code FileUriExposedException}，安装器根本打不开。常规做法是 androidx 的 {@code FileProvider}，
 * 但本项目刻意不引第三方依赖（连 AndroidX 也没有），所以这里实现同一件事的最小版本：
 * 只读、只暴露 {@code cache/update/} 下的一个文件，URI 里带的是文件名，路径做过校验。
 */
public final class ApkProvider extends ContentProvider {

    public static final String AUTHORITY = "com.mws.hypermotion.apk";
    public static final String MIME = "application/vnd.android.package-archive";

    /** 下载目录固定为 cache/update，名字由下载器生成（只含字母、数字与 ._-）。 */
    public static Uri uriFor(String fileName) {
        return Uri.parse("content://" + AUTHORITY + "/" + fileName);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        return MIME;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws java.io.FileNotFoundException {
        File f = resolve(uri);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args,
                        String sortOrder) {
        String[] cols = projection != null ? projection
                : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        File f;
        try {
            f = resolve(uri);
        } catch (java.io.FileNotFoundException e) {
            // 有些安装器会先 query 再 openFile；这里给一个空游标比 null 更稳。
            return new MatrixCursor(cols, 0);
        }
        MatrixCursor c = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) {
                row[i] = f.getName();
            } else if (OpenableColumns.SIZE.equals(cols[i])) {
                row[i] = f.length();
            } else {
                row[i] = null;
            }
        }
        c.addRow(row);
        return c;
    }

    private File resolve(Uri uri) throws java.io.FileNotFoundException {
        if (getContext() == null) {
            throw new java.io.FileNotFoundException("没有上下文");
        }
        String name = uri.getLastPathSegment();
        if (name == null || name.length() == 0) {
            throw new java.io.FileNotFoundException("缺少文件名");
        }
        // 只允许下载器生成的那种名字，挡掉 ../ 之类的路径穿越。
        if (!name.matches("[A-Za-z0-9._-]+\\.apk")) {
            throw new java.io.FileNotFoundException("不接受的文件名：" + name);
        }
        File dir = new File(getContext().getCacheDir(), "update");
        File f = new File(dir, name);
        if (!f.isFile()) {
            throw new java.io.FileNotFoundException("没有这个文件：" + f);
        }
        return f;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        return 0;
    }
}
