package com.android.originchanger;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;

/**
 * 控制中心圆角配置的跨进程读取入口。
 *
 * 本机 SELinux 下 SystemUI(u0_a81) 无法直接读 App 私有目录或
 * /sdcard/Android/data/<pkg>/files/（实测 Permission denied），
 * 因此用标准 ContentProvider Binder 通道让 hook 侧实时查询：
 *   content://com.android.originchanger.corner/config
 * App 设置页保存后，SystemUI 下一次查询即拿到新值，无需重启。
 */
public class CornerConfigProvider extends ContentProvider {

    public static final String AUTHORITY = "com.android.originchanger.corner";
    public static final Uri URI = Uri.parse("content://" + AUTHORITY + "/config");
    private static final String[] COLUMNS = {"enabled", "g3N", "bigCardDp", "rowCardDp"};

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        CcCornerConfig.Config cfg = CcCornerConfig.load(getContext());
        MatrixCursor c = new MatrixCursor(COLUMNS);
        c.addRow(new Object[]{
                cfg.enabled ? 1 : 0,
                cfg.g3N,
                cfg.bigCardDp,
                cfg.rowCardDp,
        });
        return c;
    }

    @Override
    public String getType(Uri uri) {
        return "vnd.android.cursor.item/corner_config";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
                      String[] selectionArgs) {
        return 0;
    }
}
