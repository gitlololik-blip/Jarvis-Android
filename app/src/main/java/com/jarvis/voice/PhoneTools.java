package com.jarvis.voice;

import android.Manifest;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.ContactsContract;
import android.provider.MediaStore;

import java.util.Locale;

/**
 * On-device read-only lookup tools (files & contacts) plus safe ACTION_DIAL launcher
 * for PhoneAgent. Never places calls automatically and never deletes/modifies files.
 */
public class PhoneTools {

    public static boolean hasContactsPermission(Context c) {
        return c.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean hasMediaPermission(Context c) {
        if (Build.VERSION.SDK_INT >= 33) {
            return c.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
                || c.checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
                || c.checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED;
        }
        return c.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    public static String findFiles(Context c, String query) {
        String q = query == null ? "" : query.trim().toLowerCase(CommandRouter.RU);
        if (q.isEmpty()) return "Пустой запрос для поиска файлов.";
        ContentResolver cr = c.getContentResolver();
        Uri uri = MediaStore.Files.getContentUri("external");
        String[] proj = new String[]{
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.RELATIVE_PATH
        };
        String sel = MediaStore.Files.FileColumns.DISPLAY_NAME + " LIKE ?";
        String[] args = new String[]{"%" + query.trim() + "%"};
        String sort = MediaStore.Files.FileColumns.DATE_MODIFIED + " DESC";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        try (Cursor cur = cr.query(uri, proj, sel, args, sort)) {
            if (cur != null) {
                int nameIdx = cur.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME);
                int mimeIdx = cur.getColumnIndex(MediaStore.Files.FileColumns.MIME_TYPE);
                int sizeIdx = cur.getColumnIndex(MediaStore.Files.FileColumns.SIZE);
                int pathIdx = cur.getColumnIndex(MediaStore.Files.FileColumns.RELATIVE_PATH);
                while (cur.moveToNext() && count < 8) {
                    String name = nameIdx >= 0 ? safe(cur.getString(nameIdx)) : "";
                    String mime = mimeIdx >= 0 ? safe(cur.getString(mimeIdx)) : "";
                    long size = sizeIdx >= 0 ? cur.getLong(sizeIdx) : 0L;
                    String rel = pathIdx >= 0 ? safe(cur.getString(pathIdx)) : "";
                    if (name.isEmpty()) continue;
                    count++;
                    sb.append(count).append(") ").append(name);
                    if (!rel.isEmpty()) sb.append(" [").append(rel).append("]");
                    if (!mime.isEmpty()) sb.append(" (").append(mime).append(")");
                    if (size > 0) sb.append(" ").append(formatSize(size));
                    sb.append("\n");
                }
            }
        } catch (Exception e) {
            return "Не удалось искать файлы: " + e.getMessage();
        }
        if (count == 0) {
            if (!hasMediaPermission(c)) {
                return "Файлы не найдены (выдайте доступ к файлам/медиа в ⚙ Настройках → Разрешения агента).";
            }
            return "Файлы по запросу «" + query.trim() + "» не найдены.";
        }
        return "Найдено файлов:\n" + sb.toString().trim();
    }

    public static String findContacts(Context c, String query) {
        if (!hasContactsPermission(c)) {
            return "Нет разрешения на контакты. Выдайте его в ⚙ Настройках → Разрешения агента.";
        }
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return "Пустое имя контакта.";
        ContentResolver cr = c.getContentResolver();
        String[] proj = new String[]{
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        };
        String sel = ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?";
        String[] args = new String[]{"%" + q + "%"};
        StringBuilder sb = new StringBuilder();
        int count = 0;
        try (Cursor cur = cr.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, proj, sel, args, null)) {
            if (cur != null) {
                int nIdx = cur.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME);
                int pIdx = cur.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER);
                while (cur.moveToNext() && count < 5) {
                    String name = nIdx >= 0 ? safe(cur.getString(nIdx)) : "";
                    String phone = pIdx >= 0 ? safe(cur.getString(pIdx)) : "";
                    if (name.isEmpty() || phone.isEmpty()) continue;
                    count++;
                    sb.append(count).append(") ").append(name).append(": ").append(phone).append("\n");
                }
            }
        } catch (Exception e) {
            return "Ошибка поиска контактов: " + e.getMessage();
        }
        if (count == 0) return "Контакт «" + q + "» не найден.";
        return "Найденные контакты:\n" + sb.toString().trim();
    }

    /**
     * Opens the system dialer prefilled with the number (ACTION_DIAL only — never places a call).
     */
    public static boolean openDialer(Context c, String phone) {
        if (phone == null) return false;
        String clean = phone.replaceAll("[^0-9+*#]", "");
        if (clean.isEmpty()) return false;
        try {
            Intent i = new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(clean)));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " Б";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f КБ", bytes / 1024.0);
        return String.format(Locale.US, "%.1f МБ", bytes / (1024.0 * 1024.0));
    }
}
