package org.musiccloud.android;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Build;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import java.util.List;

final class MusicReview {
    private static final String INTRO = "以下是我最近的歌曲\n"
            + "请根据歌曲的名称与演唱艺人信息，专业、深刻且幽默风趣地锐评下我的听歌品味，并解析下我的内心世界";

    static String prompt(List<MusicCatalog.Song> songs) {
        StringBuilder text = new StringBuilder(INTRO);
        for (MusicCatalog.Song song : songs) {
            text.append("\n歌名:").append(oneLine(song.title())).append(";歌手:").append(oneLine(song.artists()));
        }
        return text.toString();
    }

    private static String oneLine(String value) {
        return value.replace('\r', ' ').replace('\n', ' ').trim();
    }

    static AlertDialog show(NativeViews ui, List<MusicCatalog.Song> songs) {
        String prompt = prompt(songs);
        var form = ui.form();
        form.addView(ui.text("复制后粘贴到 AI 对话中，即可获取锐评。", 14, R.color.music_on_variant));
        var preview = ui.text(prompt, 15, R.color.music_on_surface);
        preview.setTextIsSelectable(true);
        preview.setHighlightColor(androidx.core.graphics.ColorUtils.setAlphaComponent(ui.color(R.color.music_primary), 72));
        preview.setLineSpacing(ui.dp(3), 1);
        ui.add(form, preview, 12);
        var dialog = ui.dialog("AI 锐评 · " + songs.size() + " 首").setView(ui.scroll(form))
                .setPositiveButton("复制到剪贴板", null)
                .setNegativeButton(android.R.string.cancel, null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            ClipboardManager clipboard = ui.context.getSystemService(ClipboardManager.class);
            if (clipboard == null) {
                Toast.makeText(ui.context, "无法访问剪贴板", Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                clipboard.setPrimaryClip(ClipData.newPlainText("AI 锐评", prompt));
            } catch (RuntimeException error) {
                Toast.makeText(ui.context, "复制失败，请长按预览分段复制或减少选曲。", Toast.LENGTH_LONG).show();
                return;
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                Toast.makeText(ui.context, "锐评提示词已复制", Toast.LENGTH_SHORT).show();
            }
            dialog.dismiss();
        });
        return dialog;
    }

    private MusicReview() { }
}
