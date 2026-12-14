// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputType;
import android.widget.EditText;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/** The local radio identity already paired with the receiver. */
final class CarPlayPhone {
    private static final String NAME = "carplay-phone";

    static String normalize(String text) {
        String s = text.trim().toUpperCase(Locale.ROOT);
        if (!s.matches("[0-9A-F]{12}|[0-9A-F]{2}([:-])[0-9A-F]{2}(?:\\1[0-9A-F]{2}){4}"))
            return null;
        s = s.replace(":", "").replace("-", "");
        return s.equals("000000000000") || s.equals("FFFFFFFFFFFF") || s.equals("020000000000") ? null : s;
    }

    static String read(File home) {
        File file = new File(home, NAME);
        if (!file.isFile() || file.length() > 20) return null;
        try {
            return normalize(new String(Files.readAllBytes(file.toPath()), StandardCharsets.US_ASCII));
        } catch (IOException unavailable) {
            return null;
        }
    }

    static void show(Activity activity, Runnable refresh) {
        File home = Kernel.home(activity);
        File file = new File(home, NAME);
        EditText input = new EditText(activity);
        input.setSingleLine();
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setHint("AA:BB:CC:DD:EE:FF");
        String old = read(home);
        if (old != null) input.setText(old);
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle("无线 CarPlay")
                .setMessage("填写与 WinPlay 配对的这台手机的蓝牙地址。保存或清除后需重启 iDroid 才能生效。")
                .setView(input)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("保存", null);
        if (file.exists()) builder.setNeutralButton("清除", null);
        AlertDialog dialog = builder.show();
        android.view.View.OnClickListener update = button -> {
            boolean clear = button == dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
            String value = normalize(input.getText().toString());
            if (!clear && value == null) {
                input.setError("请输入有效的本机蓝牙地址");
                return;
            }
            try {
                if (clear) Files.deleteIfExists(file.toPath());
                else {
                    File temp = File.createTempFile(NAME, ".tmp", home);
                    try {
                        Files.write(temp.toPath(), value.getBytes(StandardCharsets.US_ASCII));
                        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING);
                    } finally {
                        temp.delete();
                    }
                }
            } catch (IOException failure) {
                input.setError("无法更新配置");
                return;
            }
            dialog.dismiss();
            refresh.run();
            Toast.makeText(activity, "重启 iDroid 后生效", Toast.LENGTH_SHORT).show();
        };
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(update);
        if (dialog.getButton(AlertDialog.BUTTON_NEUTRAL) != null)
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(update);
    }
}
