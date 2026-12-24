package com.mekromn.shot;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ShotActivity extends Activity {
    private static final Set<String> AUDIO_EXTS = new HashSet<>(Arrays.asList(
            ".mp3", ".m4a", ".aac", ".wav", ".flac", ".ogg", ".opus",
            ".wma", ".amr", ".aiff", ".alac", ".ape", ".wv"
    ));

    private static final Set<String> PRESERVED = new HashSet<>(Arrays.asList(
            "bullets.txt", "ПУСТО.txt", "ОШИБКА.txt"
    ));

    private static final int REQ_STORAGE = 1001;

    private File workDir;
    private File pistolDir;
    private File accountingFile;
    private File emptyMarker;
    private File errorMarker;

    private TextView statusView;
    private TextView logView;
    private ScrollView scrollView;
    private Button shotButton;
    private Button permissionButton;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean running = new AtomicBoolean(false);

    private boolean autoRunOnGrant = false;
    private boolean autoRunDone = false;
    private boolean finishing = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        initPaths();
        setContentView(buildUi());
        getWindow().setStatusBarColor(Color.rgb(16, 17, 20));

        if (savedInstanceState == null) {
            if (hasStorageAccess()) {
                autoRunDone = true;
                runShot();
            } else {
                appendLog("Нужен доступ к файлам. Нажмите «Разрешить доступ».");
                appendLog("После выдачи доступа приложение автоматически выполнит выстрел.");
            }
        }

        updatePermissionUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updatePermissionUi();

        if (autoRunOnGrant && hasStorageAccess() && !autoRunDone && !finishing) {
            autoRunOnGrant = false;
            autoRunDone = true;
            runShot();
        }
    }

    @Override
    protected void onDestroy() {
        executor.shutdown();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        updatePermissionUi();

        if (requestCode == REQ_STORAGE && hasStorageAccess()
                && autoRunOnGrant && !autoRunDone && !finishing) {
            autoRunOnGrant = false;
            autoRunDone = true;
            runShot();
        }
    }

    private void initPaths() {
        File downloads = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS);
        workDir = new File(new File(downloads, "YTDLnis"), "Audio");
        pistolDir = new File(workDir, "Pistol");
        accountingFile = new File(pistolDir, "bullets.txt");
        emptyMarker = new File(pistolDir, "ПУСТО.txt");
        errorMarker = new File(pistolDir, "ОШИБКА.txt");
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(28), dp(16), dp(16));
        root.setBackgroundColor(Color.rgb(16, 17, 20));

        TextView title = text("Shot", 26, Color.rgb(241, 243, 244));
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        root.addView(title);

        statusView = text("", 15, Color.rgb(241, 243, 244));
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(dp(12), dp(12), dp(12), dp(12));
        statusView.setBackgroundColor(Color.rgb(34, 37, 43));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.topMargin = dp(12);
        root.addView(statusView, statusLp);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams buttonsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        buttonsLp.topMargin = dp(12);
        root.addView(buttons, buttonsLp);

        shotButton = new Button(this);
        shotButton.setText("Выстрел");
        shotButton.setAllCaps(false);
        shotButton.setTextSize(15);
        shotButton.setOnClickListener(v -> runShot());
        buttons.addView(shotButton, new LinearLayout.LayoutParams(0, dp(52), 1f));

        permissionButton = new Button(this);
        permissionButton.setText("Разрешить доступ");
        permissionButton.setAllCaps(false);
        permissionButton.setTextSize(15);
        permissionButton.setOnClickListener(v -> requestStorageAccess());
        LinearLayout.LayoutParams permLp = new LinearLayout.LayoutParams(0, dp(52), 1f);
        permLp.leftMargin = dp(8);
        buttons.addView(permissionButton, permLp);

        scrollView = new ScrollView(this);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        scrollLp.topMargin = dp(12);
        root.addView(scrollView, scrollLp);

        logView = text("", 11, Color.rgb(189, 193, 198));
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setPadding(dp(10), dp(10), dp(10), dp(10));
        logView.setBackgroundColor(Color.rgb(22, 24, 28));
        scrollView.addView(logView, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return root;
    }

    private void updatePermissionUi() {
        boolean ok = hasStorageAccess();
        if (statusView != null) {
            statusView.setText(ok ? "Доступ к файлам: есть" : "Доступ к файлам: нет");
        }
        if (permissionButton != null) {
            permissionButton.setVisibility(ok ? View.GONE : View.VISIBLE);
        }
        if (shotButton != null) {
            shotButton.setEnabled(ok && !running.get() && !finishing);
        }
    }

    private boolean hasStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestStorageAccess() {
        autoRunOnGrant = true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Intent intent = new Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            } catch (Exception e) {
                try {
                    startActivity(new Intent(
                            Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                } catch (Exception e2) {
                    appendLog("Не удалось открыть настройки доступа: " + e2);
                }
            }
        } else {
            requestPermissions(new String[]{
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, REQ_STORAGE);
        }
    }

    private void runShot() {
        if (!hasStorageAccess()) {
            appendLog("Нет доступа к файлам.");
            requestStorageAccess();
            return;
        }

        if (!running.compareAndSet(false, true)) return;

        runOnUiThread(() -> {
            if (shotButton != null) shotButton.setEnabled(false);
        });

        executor.execute(() -> {
            int code;
            try {
                code = performShot();
            } catch (Throwable t) {
                appendLog("❌ Непредвиденная ошибка: " + t);
                notifyUser("Ошибка", t.toString());
                code = 1;
            } finally {
                running.set(false);
            }

            appendLog("Код завершения: " + code);

            boolean stay = !hasStorageAccess()
                    || emptyMarker.exists()
                    || errorMarker.exists();

            if (stay) {
                runOnUiThread(this::updatePermissionUi);
            } else {
                finishQuietly();
            }
        });
    }

    private void finishQuietly() {
        runOnUiThread(() -> {
            if (finishing) return;
            finishing = true;
            updatePermissionUi();
            finish();
        });
    }

    private int performShot() {
        appendLog("=== Shot ===");

        if (!workDir.isDirectory()) {
            appendLog("❌ Рабочий каталог не найден: " + workDir);
            notifyUser("Ошибка", "Каталог не найден: " + workDir);
            return 1;
        }

        if (!pistolDir.exists() && !pistolDir.mkdirs()) {
            appendLog("❌ Не удалось создать Pistol: " + pistolDir);
            notifyUser("Ошибка", "Не удалось создать " + pistolDir);
            return 1;
        }

        appendLog("Рабочий каталог: " + workDir.getAbsolutePath());
        appendLog("Пистолет:        " + pistolDir.getAbsolutePath());
        appendLog("");

        boolean accountingExisted = accountingFile.exists();
        if (!ensureAccountingExists()) {
            notifyUser("Ошибка", "Не удалось создать файл учёта");
            return 1;
        }
        if (!accountingExisted) {
            appendLog("Файл учёта отсутствовал → создан пустой");
        }

        List<String> deleted = cleanupPistol();
        if (!deleted.isEmpty()) {
            appendLog("Удалено из Pistol (предыдущая пуля): " + deleted.size());
            for (int i = 0; i < Math.min(5, deleted.size()); i++) {
                appendLog("  • " + deleted.get(i));
            }
            if (deleted.size() > 5) {
                appendLog("  ... и ещё " + (deleted.size() - 5));
            }
        } else {
            appendLog("Pistol: удалять нечего");
        }

        Set<String> accounted = readAccounting();
        appendLog("Учёт: " + accounted.size() + " файлов");

        List<Candidate> candidates = findCandidates(accounted);
        int totalAudio = countAudio();
        appendLog("Аудио в WORKDIR: " + totalAudio + ", не учтено: " + candidates.size());

        if (candidates.isEmpty()) {
            appendLog("");
            if (writeEmptyMarker()) {
                appendLog("Нет файлов для копирования. Создан ПУСТО.txt");
            } else {
                appendLog("Нет файлов для копирования. ПУСТО.txt создать не удалось.");
            }
            notifyUser("Пусто", "Нет файлов для копирования");
            return 0;
        }

        Candidate c = candidates.get(0);
        File src = c.file;
        File dst = new File(pistolDir, c.name);

        double sizeMb = src.length() / (1024.0 * 1024.0);

        appendLog("");
        appendLog("→ Копирование: " + c.name);
        appendLog(String.format(Locale.US, "   Размер: %.1f МБ", sizeMb));
        appendLog("   mtime:  " + formatTime(c.mtime));

        try {
            copyAtomic(src, dst);
        } catch (Exception e) {
            appendLog("❌ Копирование не удалось: " + e);
            writeErrorMarker(c.name, e, "копирование");
            notifyUser("Ошибка", "Копирование: " + c.name);
            return 1;
        }

        appendLog("   ✅ Скопирован");

        try {
            appendAccounting(c.name);
        } catch (Exception e) {
            appendLog("❌ Запись в учёт не удалась: " + e);
            if (removeQuiet(dst)) {
                appendLog("   Откат: удалён " + c.name);
            }
            writeErrorMarker(c.name, e, "запись в учёт");
            notifyUser("Ошибка", "Учёт: " + c.name);
            return 1;
        }

        appendLog("   Учёт: дописано (стало " + (accounted.size() + 1) + ")");

        List<String> removed = new ArrayList<>();
        if (removeQuiet(emptyMarker)) removed.add("ПУСТО.txt");
        if (removeQuiet(errorMarker)) removed.add("ОШИБКА.txt");
        if (!removed.isEmpty()) {
            appendLog("   Удалено: " + String.join(", ", removed));
        }

        appendLog("");
        appendLog("Готово: " + c.name);
        notifyUser("Готово", c.name);
        return 0;
    }

    private boolean ensureAccountingExists() {
        if (accountingFile.exists()) return true;
        try {
            if (accountingFile.createNewFile()) return true;
            return accountingFile.exists();
        } catch (IOException e) {
            appendLog("  ⚠️ не удалось создать учёт: " + e);
            return false;
        }
    }

    private List<String> cleanupPistol() {
        List<String> deleted = new ArrayList<>();
        File[] files = pistolDir.listFiles();
        if (files == null) return deleted;

        Arrays.sort(files, Comparator.comparing(File::getName));
        for (File f : files) {
            if (f == null || !f.isFile()) continue;
            String name = f.getName();
            if (PRESERVED.contains(name)) continue;
            if (f.delete()) {
                deleted.add(name);
            } else {
                appendLog("  ⚠️ не удалось удалить " + name);
            }
        }
        return deleted;
    }

    private Set<String> readAccounting() {
        Set<String> set = new HashSet<>();
        if (!accountingFile.exists()) return set;

        try {
            List<String> lines = Files.readAllLines(
                    accountingFile.toPath(), StandardCharsets.UTF_8);
            for (String line : lines) {
                String s = line.trim();
                if (!s.isEmpty()) set.add(s);
            }
        } catch (Exception e) {
            appendLog("  ⚠️ чтение учёта: " + e);
        }
        return set;
    }

    private void appendAccounting(String name) throws IOException {
        Files.write(accountingFile.toPath(),
                (name + "\n").getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private boolean writeEmptyMarker() {
        try {
            Files.write(emptyMarker.toPath(),
                    "ПУСТО\n".getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (Exception e) {
            appendLog("  ⚠️ не удалось создать ПУСТО.txt: " + e);
            return false;
        }
    }

    private boolean writeErrorMarker(String srcName, Exception exc, String stage) {
        String now = new SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());

        String content = "ОШИБКА\n"
                + "Время: " + now + "\n"
                + "Файл: " + srcName + "\n"
                + "Этап: " + stage + "\n"
                + "Причина: " + exc.getClass().getSimpleName() + ": " + exc.getMessage() + "\n\n"
                + "Действие:\n"
                + "  1) Проверьте свободное место на устройстве.\n"
                + "  2) Проверьте разрешения (All Files Access).\n"
                + "  3) Повторите запуск Shot.\n"
                + "  Файл будет удалён после первого успешного копирования.\n";

        try {
            Files.write(errorMarker.toPath(), content.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (Exception e) {
            appendLog("  ⚠️ не удалось создать ОШИБКА.txt: " + e);
            return false;
        }
    }

    private List<Candidate> findCandidates(Set<String> accounted) {
        List<Candidate> list = new ArrayList<>();
        if (!workDir.isDirectory()) return list;

        File[] files = workDir.listFiles();
        if (files == null) return list;

        for (File f : files) {
            if (f == null || !f.isFile()) continue;
            String name = f.getName();
            if (!AUDIO_EXTS.contains(extension(name))) continue;
            if (accounted.contains(name)) continue;
            list.add(new Candidate(name, f, f.lastModified()));
        }

        list.sort((a, b) -> {
            int cmp = Long.compare(a.mtime, b.mtime);
            return cmp != 0 ? cmp : a.name.compareTo(b.name);
        });
        return list;
    }

    private int countAudio() {
        int count = 0;
        File[] files = workDir.listFiles();
        if (files == null) return 0;
        for (File f : files) {
            if (f != null && f.isFile() && AUDIO_EXTS.contains(extension(f.getName()))) {
                count++;
            }
        }
        return count;
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        if (dot <= 0) return "";
        return name.substring(dot).toLowerCase(Locale.ROOT);
    }

    private void copyAtomic(File src, File dst) throws IOException {
        Path srcPath = src.toPath();
        Path dstPath = dst.toPath();
        Path tmp = dst.getParentFile().toPath().resolve(dst.getName() + ".tmp");

        try {
            Files.copy(srcPath, tmp, StandardCopyOption.REPLACE_EXISTING);

            try {
                Files.move(tmp, dstPath,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException | UnsupportedOperationException e) {
                Files.move(tmp, dstPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (Exception ignored) { }

            if (e instanceof IOException) throw (IOException) e;
            throw new IOException(e);
        }
    }

    private boolean removeQuiet(File f) {
        try {
            if (f.exists()) return f.delete();
        } catch (Exception ignored) { }
        return false;
    }

    private String formatTime(long mtime) {
        return new SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(mtime));
    }

    private void appendLog(String msg) {
        runOnUiThread(() -> {
            logView.append(msg + "\n");
            scrollView.post(() -> scrollView.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void notifyUser(String title, String body) {
        appendLog("[" + title + "] " + body);
        runOnUiThread(() -> Toast.makeText(
                ShotActivity.this, title + ": " + body, Toast.LENGTH_SHORT).show());
    }

    private TextView text(String value, int sp, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sp);
        view.setTextColor(color);
        return view;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static final class Candidate {
        final String name;
        final File file;
        final long mtime;

        Candidate(String name, File file, long mtime) {
            this.name = name;
            this.file = file;
            this.mtime = mtime;
        }
    }
}
